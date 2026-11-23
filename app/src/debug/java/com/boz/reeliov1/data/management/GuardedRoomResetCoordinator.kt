package com.boz.reeliov1.data.management

import android.content.Context
import androidx.room.withTransaction
import com.boz.reeliov1.data.local.*
import com.boz.reeliov1.data.sync.AccountSession
import com.boz.reeliov1.data.sync.EmulatorSyncRuntime
import com.boz.reeliov1.data.sync.R2ObjectKey
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Isolated Guarded ROOM Reset Coordinator for Stage 7G.
 *
 * Implements Contract B & Security Hardening:
 * 1. Explicit owner authorization with live AccountSession and generation fencing.
 * 2. Rejection of A->B, A->B->A, same-UID generation replacement, and sign-out races.
 * 3. Prevention of concurrent conflicting reset jobs using durable ResetJobJournal.
 * 4. Dual-confirmation verification with explicit confirmation keyword.
 * 5. Sync quiescence and durable Anti-Repopulation Fencing.
 * 6. Atomic, user-scoped Room metadata deletion in an isolated SQLite transaction.
 * 7. Foreign-owner data preservation and referential integrity protection.
 * 8. Safe scoped filesystem cache and staging cleanup without deleting other accounts or Keystore.
 * 9. Conservative process-death and failure recovery; no automatic continuation without fresh authorization.
 * 10. Strictly debug-only; zero production remote mutations (Firebase and R2 remain pristine).
 */
internal class GuardedRoomResetCoordinator(
    private val context: Context,
    private val runtime: EmulatorSyncRuntime,
    private val session: AccountSession,
    private val auth: OwnerArchiveAuthenticator,
    private val journal: ResetJobJournal,
    /** Test-only seam between the final generation check and destructive cleanup; production is no-op. */
    private val cleanupBarrier: suspend () -> Unit = {}
) {
    data class ConfirmationToken(
        val resetJobId: String,
        val ownerUid: String,
        val expectedKeyword: String = "RESET"
    )

    data class ResetExecutionResult(
        val resetJobId: String,
        val ownerUid: String,
        val resetEpoch: Long,
        val deletedReels: Int,
        val deletedCategories: Int,
        val deletedNotes: Int,
        val deletedMemberships: Int,
        val deletedAliases: Int,
        val deletedConflicts: Int,
        val deletedMutations: Int,
        val deletedTombstones: Int,
        val deletedSyncBases: Int,
        val deletedSyncDrafts: Int,
        val deletedSyncOutbox: Int,
        val deletedLocalNotes: Int,
        val deletedCompletions: Int,
        val deletedRecoveryReviews: Int,
        val deletedRecoveryActions: Int,
        val deletedKnowledgeStates: Int,
        val deletedObjects: Int,
        val deletedMediaLedger: Int,
        val cleanedFiles: Int
    )

    /**
     * Stage 1: Initiates a reset request and validates ownership and absence of active conflicting jobs.
     * Transitions state to OWNER_VERIFIED -> CONFIRMATION_PENDING.
     * Returns a ConfirmationToken required for step 2.
     */
    suspend fun initiateReset(): ConfirmationToken = withContext(Dispatchers.IO) {
        val evidence = auth.evidence
        val coroutineContext = kotlin.coroutines.coroutineContext

        fun fence() {
            coroutineContext.ensureActive()
            kotlinx.coroutines.runBlocking { auth.authorize() }
        }

        fence()

        // Check for active concurrent jobs
        val active = journal.findActiveJobForOwner(evidence.uid)
        if (active != null) {
            error("CONCURRENT_RESET_JOB_ACTIVE: ${active.identity.resetJobId}")
        }

        val resetJobId = UUID.randomUUID().toString()
        val identity = ResetJobIdentity(resetJobId, evidence)
        var record = journal.createJob(identity)

        fence()
        record = journal.transition(resetJobId, record.checkpoint.revision) {
            it.advance(ResetJobState.OWNER_VERIFIED, evidence)
        }

        fence()
        record = journal.transition(resetJobId, record.checkpoint.revision) {
            it.advance(ResetJobState.CONFIRMATION_PENDING, evidence)
        }

        ConfirmationToken(resetJobId, evidence.uid, "RESET")
    }

    /**
     * Re-authorization for steps that run after the purge committed. The purge transaction fenced
     * this session's persisted generation inactive, so [OwnerArchiveAuthenticator.authorize] — whose
     * `runtime.access` requires the persisted row active — would fence the reset itself out of its
     * own post-commit steps. What replacement detection still needs after the commit is checked here
     * directly: unchanged owner evidence, this exact session still the runtime's current one (a
     * same-UID replacement through the runtime also closes this session's database), and the
     * persisted generation still belonging to this session — it stays fenced-inactive as
     * `(uid, generation, active=false)` unless a replacement activated another generation over it.
     */
    private suspend fun postCommitFence(evidence: ExportSessionEvidence) {
        check(auth.evidence == evidence) { "RESET_SESSION_REVOKED" }
        check(runtime.session.value === session) { "RESET_RUNTIME_SESSION_REPLACED" }
        check(session.db.firebaseSyncDao().session(evidence.uid)?.generation == session.generation) {
            "RESET_SESSION_REPLACED"
        }
    }

    /**
     * Stage 2: Executes the confirmed reset.
     * Validates confirmation token and keyword, quiesces sync, establishes anti-repopulation fence,
     * deletes local Room metadata inside a transaction, and cleans scoped filesystem caches.
     */
    suspend fun executeReset(
        token: ConfirmationToken,
        inputKeyword: String,
        progress: suspend (ResetJobState) -> Unit = {}
    ): ResetExecutionResult = withContext(NonCancellable + Dispatchers.IO) {
        val evidence = auth.evidence
        check(session.uid == evidence.uid) { "RESET_SESSION_OWNER_MISMATCH" }

        suspend fun fence() {
            auth.authorize()
        }

        fence()

        check(token.ownerUid == evidence.uid) { "RESET_CONFIRMATION_WRONG_OWNER" }
        check(inputKeyword == token.expectedKeyword) { "RESET_CONFIRMATION_KEYWORD_MISMATCH" }

        var record = journal.getJob(token.resetJobId) ?: error("RESET_JOB_NOT_FOUND")
        check(record.checkpoint.session == evidence) { "RESET_SESSION_REVOKED" }
        check(record.checkpoint.state == ResetJobState.CONFIRMATION_PENDING) {
            "RESET_INVALID_STATE: ${record.checkpoint.state}"
        }

        progress(record.checkpoint.state)

        val resetEpoch = System.currentTimeMillis()

        try {
            // 1. QUIESCING_SYNC
            fence()
            record = journal.transition(token.resetJobId, record.checkpoint.revision) {
                it.copy(
                    checkpoint = ResetJobCheckpoint(ResetJobState.QUIESCING_SYNC, it.checkpoint.revision + 1, evidence),
                    resetEpoch = resetEpoch
                )
            }
            progress(record.checkpoint.state)

            // 2. READY_TO_RESET
            fence()
            record = journal.transition(token.resetJobId, record.checkpoint.revision) {
                it.advance(ResetJobState.READY_TO_RESET, evidence)
            }
            progress(record.checkpoint.state)

            // 3. RESETTING
            fence()
            record = journal.transition(token.resetJobId, record.checkpoint.revision) {
                it.advance(ResetJobState.RESETTING, evidence)
            }
            progress(record.checkpoint.state)

            // 4. ATOMIC LOCAL DATABASE RESET
            // Execute metadata purge in atomic Room transaction
            var dReels = 0
            var dCategories = 0
            var dNotes = 0
            var dMemberships = 0
            var dAliases = 0
            var dConflicts = 0
            var dMutations = 0
            var dTombstones = 0
            var dSyncBases = 0
            var dSyncDrafts = 0
            var dSyncOutbox = 0
            var dLocalNotes = 0
            var dCompletions = 0
            var dRecoveryReviews = 0
            var dRecoveryActions = 0
            var dKnowledgeStates = 0
            var dObjects = 0
            var dMediaLedger = 0

            // The purge runs inside the guarded session primitive: `store.guarded` re-validates the
            // persisted (uid, generation, active) row inside the deletion transaction itself, and the
            // owner mutex serializes it against sign-out. The property comparison below catches
            // re-authorization only, not a replaced session whose database happens still to be open.
            runtime.access(session) { session.db.withTransaction {
                // Re-verify session authority inside SQLite transaction
                check(auth.evidence == evidence) { "RESET_SESSION_REVOKED_IN_TRANSACTION" }

                val sDb = session.db.openHelper.writableDatabase
                // T10: unresolved recovery work can be the only durable explanation for retained
                // local edits. Ordinary RESET is not an authorization to discard it, and the same
                // check must run in the purge transaction so a conflict cannot race the delete.
                // Resolved reviews/actions/conflicts are retained history and do not block.
                check(!session.db.recoveryDao().hasUnresolvedRecoveryObligation(evidence.uid)) {
                    "RESET_RECOVERY_CONFLICT"
                }

                // Delete only rows belonging to this authenticated uid
                // Order: foreign keys respected
                // aliases, memberships, notes cascade or reference reel & category
                dAliases = sDb.delete("reel_alias", "userId = ?", arrayOf(evidence.uid))
                dMemberships = sDb.delete("membership", "userId = ?", arrayOf(evidence.uid))
                dNotes = sDb.delete("note", "userId = ?", arrayOf(evidence.uid))
                dReels = sDb.delete("reel", "userId = ?", arrayOf(evidence.uid))
                dCategories = sDb.delete("category", "userId = ?", arrayOf(evidence.uid))
                dConflicts = sDb.delete("conflict", "userId = ?", arrayOf(evidence.uid))
                dTombstones = sDb.delete("tombstone", "userId = ?", arrayOf(evidence.uid))
                dMutations = sDb.delete("pending_mutation", "userId = ?", arrayOf(evidence.uid))

                // Explicitly confirmed reset discards only this owner's recovery evidence,
                // in the same transaction as its source rows and durable reset fence.
                sDb.delete("recovery_component", "userId = ?", arrayOf(evidence.uid))
                sDb.delete("recovery_manifest", "userId = ?", arrayOf(evidence.uid))
                sDb.delete("recovery_conflict", "userId = ?", arrayOf(evidence.uid))
                // T10: the owner's new durable recovery state is part of the same authorized purge.
                // Resolved history was checked above and is retained until this explicit reset.
                dRecoveryReviews = sDb.delete("recovery_review", "userId = ?", arrayOf(evidence.uid))
                dRecoveryActions = sDb.delete("recovery_action", "userId = ?", arrayOf(evidence.uid))
                dKnowledgeStates = sDb.delete("knowledge_remote_state", "userId = ?", arrayOf(evidence.uid))
                // The reset also releases this owner's media bookkeeping. Both tables are
                // owner-scoped and name bytes the reset is about to clean; leaving them would make
                // a later sweep believe the owner still holds allocations that no longer exist.
                dObjects = sDb.delete("firebase_object", "uid = ?", arrayOf(evidence.uid))
                dMediaLedger = sDb.delete("media_ledger", "ownerUid = ?", arrayOf(evidence.uid))

                // Isolated emulator sync & completion tables
                dLocalNotes = sDb.delete("firebase_local_note", "uid = ?", arrayOf(evidence.uid))
                dSyncDrafts = sDb.delete("firebase_draft", "uid = ?", arrayOf(evidence.uid))
                dSyncOutbox = sDb.delete("firebase_outbox", "uid = ?", arrayOf(evidence.uid))
                dSyncBases = sDb.delete("firebase_base", "uid = ?", arrayOf(evidence.uid))
                dCompletions = sDb.delete("completion_handoff", "uid = ?", arrayOf(evidence.uid))

                // Durable anti-repopulation epoch fence recorded directly in the same transaction
                val syncDao = session.db.syncDao()
                syncDao.putSyncState(
                    SyncStateEntity(
                        userId = evidence.uid,
                        lastPullToken = null, // Invalidate pull token
                        lastFullSyncMs = resetEpoch, // Epoch fence
                        migrationState = "RESET_FENCED",
                        migrationCheckpoint = "epoch:$resetEpoch"
                    )
                )

                // Fence the exact reset session generation in the same atomic commit as the purge, so
                // every post-commit callback observes STALE_SESSION through [FirebaseSyncStore.guarded].
                // The comparison is on the persisted generation, never just the UID: a UID-only check
                // would let an A→B→A or same-UID replacement re-admit writes through the old fence.
                // The store's guarded requireSession already proved the row was this generation and
                // active at transaction entry, so the fence applies unless a replacement activated
                // first — in which case the purge itself was refused with STALE_SESSION.
                val syncSessionDao = session.db.firebaseSyncDao()
                if (syncSessionDao.session(evidence.uid)?.generation == session.generation) {
                    syncSessionDao.session(FirebaseSessionRow(evidence.uid, session.generation, false))
                }
            } }

            // 5. DATABASE_RESET_COMMITTED — post-commit: the purge fenced this generation, so the
            // pre-commit active-row authorize can no longer pass; replacement detection continues
            // through [postCommitFence].
            postCommitFence(evidence)
            record = journal.transition(token.resetJobId, record.checkpoint.revision) {
                it.copy(
                    checkpoint = ResetJobCheckpoint(ResetJobState.DATABASE_RESET_COMMITTED, it.checkpoint.revision + 1, evidence),
                    deletedReelsCount = dReels,
                    deletedCategoriesCount = dCategories,
                    deletedNotesCount = dNotes,
                    deletedMembershipsCount = dMemberships,
                    deletedAliasesCount = dAliases,
                    deletedConflictsCount = dConflicts,
                    deletedMutationsCount = dMutations,
                    deletedTombstonesCount = dTombstones,
                    deletedSyncBasesCount = dSyncBases,
                    deletedSyncDraftsCount = dSyncDrafts,
                    deletedSyncOutboxCount = dSyncOutbox,
                    deletedLocalNotesCount = dLocalNotes,
                    deletedCompletionsCount = dCompletions
                )
            }
            progress(record.checkpoint.state)

            // 6. CACHE_CLEANUP_PENDING — post-commit authorize.
            postCommitFence(evidence)
            record = journal.transition(token.resetJobId, record.checkpoint.revision) {
                it.advance(ResetJobState.CACHE_CLEANUP_PENDING, evidence)
            }
            progress(record.checkpoint.state)

            // 7. FILESYSTEM CACHE CLEANUP — sensitive, so it runs only while the persisted session row
            // still belongs to the reset generation. The user-<uid> cache directory is UID-scoped and
            // therefore shared with a same-UID replacement session: a replacement that activated after
            // the commit (directly through the store, or through the runtime, which also closes this
            // session's database) must keep its own newly created cache. A replaced generation, or a
            // database the replacement has closed, refuses the cleanup and fails the job — the reset
            // itself is already committed and the replacement manages its own cache.
            // T10: hold the generation lifecycle mutex across the final check and the destructive
            // filesystem work. A direct `FirebaseSyncStore.activate` replaces the persisted
            // generation under the same mutex, so it cannot land between the check and cleanup and
            // then lose the replacement session's cache. No Room transaction is open here.
            val cleanedFiles = OwnerGenerationFence.withOwner(
                OwnerGenerationFence.databaseKey(session.db), evidence.uid
            ) {
                val persistedSession = session.db.firebaseSyncDao().session(evidence.uid)
                check(persistedSession?.generation == session.generation) { "RESET_SESSION_REPLACED" }
                cleanupBarrier()
                performScopedFilesystemCleanup(context, evidence.uid)
            }

            // 8. COMPLETED — post-commit authorize.
            postCommitFence(evidence)
            record = journal.transition(token.resetJobId, record.checkpoint.revision) {
                it.copy(
                    checkpoint = ResetJobCheckpoint(ResetJobState.COMPLETED, it.checkpoint.revision + 1, evidence),
                    cleanedFilesCount = cleanedFiles
                )
            }
            progress(record.checkpoint.state)

            // The session-generation fence committed atomically with the purge transaction above;
            // every post-commit callback and the cleanup guard already enforce STALE_SESSION against
            // the fenced generation, so no post-commit store fence is needed here.

            ResetExecutionResult(
                resetJobId = token.resetJobId,
                ownerUid = evidence.uid,
                resetEpoch = resetEpoch,
                deletedReels = dReels,
                deletedCategories = dCategories,
                deletedNotes = dNotes,
                deletedMemberships = dMemberships,
                deletedAliases = dAliases,
                deletedConflicts = dConflicts,
                deletedMutations = dMutations,
                deletedTombstones = dTombstones,
                deletedSyncBases = dSyncBases,
                deletedSyncDrafts = dSyncDrafts,
                deletedSyncOutbox = dSyncOutbox,
                deletedLocalNotes = dLocalNotes,
                deletedCompletions = dCompletions,
                deletedRecoveryReviews = dRecoveryReviews,
                deletedRecoveryActions = dRecoveryActions,
                deletedKnowledgeStates = dKnowledgeStates,
                deletedObjects = dObjects,
                deletedMediaLedger = dMediaLedger,
                cleanedFiles = cleanedFiles
            )
        } catch (t: Throwable) {
            val failureReason = t.message ?: t.javaClass.simpleName
            runCatching {
                journal.transition(token.resetJobId, record.checkpoint.revision) {
                    it.failed(failureReason)
                }
            }
            throw t
        }
    }

}

    /**
     * Cleans files strictly owned by this account.
     * Preserves:
     * - Keystore material
     * - Export archives and commitments
     * - Import journals and reset journals
     * - Other accounts' data
     * - Active unrelated application configs
     */
    internal fun performScopedFilesystemCleanup(context: Context, ownerUid: String): Int {
        var count = 0
        // Import staging is shared and its directory names do not establish ownership
        // or whether a job is still active. Retain it rather than deleting another
        // owner's data; each import is responsible for cleaning its own staging.

        // Clean user-specific cache directory if present
        val userCache = File(context.cacheDir, "user-$ownerUid")
        if (userCache.exists()) {
            val files = userCache.listFiles()?.size ?: 0
            if (userCache.deleteRecursively()) {
                count += files + 1
            }
        }

        // Clean thumbnail caches owned by user
        val thumbsDir = File(context.filesDir, "thumbnails/$ownerUid")
        if (thumbsDir.exists()) {
            val files = thumbsDir.listFiles()?.size ?: 0
            if (thumbsDir.deleteRecursively()) {
                count += files + 1
            }
        }

        // Cloud media bytes are rooted at this owner's scope directory. The scope is derived from
        // the authenticated uid, so this path can only name this account's media.
        val cloudMedia = File(File(context.noBackupFilesDir, "cloud-media"), R2ObjectKey.ownerScopeOf(ownerUid))
        if (cloudMedia.exists()) {
            count += countFiles(cloudMedia)
            if (cloudMedia.deleteRecursively()) count += 1
        }

        // Completion staging is keyed by request id, not owner, so only the durable owner marker
        // establishes ownership. A directory without a marker, with a corrupt marker, or with
        // another owner's marker is retained: uncertain evidence is never destroyed by a reset.
        val completedRoot = File(context.noBackupFilesDir, "stage6-completed")
        val ownerMarkers = File(completedRoot, ".owners")
        ownerMarkers.listFiles()?.forEach { marker ->
            val markerOwner = runCatching { JSONObject(marker.readText()).optString("uid") }.getOrNull()
            if (markerOwner != ownerUid) return@forEach
            val request = File(completedRoot, marker.name)
            if (request.exists()) {
                count += countFiles(request)
                if (request.deleteRecursively()) count += 1
            }
            if (marker.delete()) count += 1
        }

        return count
    }

    /** Files (not directories) under [root], used only to report how much was cleaned. */
    private fun countFiles(root: File): Int = root.walkTopDown().count { it.isFile }

package com.boz.reeliov1.data.local

import com.boz.reeliov1.data.library.LinkFailure
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
import androidx.room.withTransaction
import com.boz.reeliov1.data.local.importer.ImportAlias
import com.boz.reeliov1.data.local.importer.ImportBatch
import com.boz.reeliov1.data.local.importer.ImportBatchResult
import com.boz.reeliov1.data.local.importer.ImportCounts
import com.boz.reeliov1.data.local.importer.ImportProgress
import com.boz.reeliov1.data.processing.VideoIdentity
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class RejectReason { TOMBSTONED, NOT_FOUND, ALREADY_EXISTS, ALREADY_DELETED, QUEUE_FULL, DUPLICATE,
    /** A committed Save-as-New copy archived this source as read-only recovery history. */
    RECOVERY_SOURCE_ARCHIVED,
    /** A durable review/action still needs this reel's exact bytes; a media mutation would make it stale. */
    MEDIA_RECOVERY_PINNED,
    LINK_INVALID, LINK_DUPLICATE, LINK_LIMIT_REACHED }
data class AliasInput(val kind: String, val value: String)
data class DuplicateMatch(val aliasHash: String, val existingReelId: String, val kind: String)

sealed interface WriteResult {
    data class Applied(val mutationId: String, val duplicates: List<DuplicateMatch> = emptyList()) : WriteResult
    /** Same command id replayed: nothing was changed, nothing was enqueued again. */
    data class AlreadyApplied(val mutationId: String) : WriteResult
    data class Rejected(val reason: RejectReason) : WriteResult
}

/**
 * The only writer. Each public mutation = ONE Room transaction containing the data change AND the durable
 * `pending_mutation` row. Any exception (including a failed queue insert) rolls the data change back and propagates
 * (storage failure is reported, never swallowed). No network or other slow work happens inside a transaction;
 * Room's `withTransaction` runs off the main thread.
 */
class LocalWriteStore(
    private val db: ReelioDatabase,
    private val now: () -> Long = System::currentTimeMillis,
    private val queueCap: Int = PENDING_QUEUE_CAP
) {
    private val lib = db.libraryDao()
    private val sync = db.syncDao()

    private class Reject(val reason: RejectReason) : RuntimeException(null, null, false, false)
    private class Draft(val payload: String, val baseVersion: Long, val duplicates: List<DuplicateMatch> = emptyList(), val changed: Boolean = true)

    private suspend fun commit(userId: String, commandId: String, type: String, entityId: String, op: String, body: suspend () -> Draft): WriteResult =
        try {
            db.withTransaction {
                val mutationId = MutationIds.derive(userId, commandId, type, entityId, op)
                if (sync.mutationExists(mutationId)) return@withTransaction WriteResult.AlreadyApplied(mutationId)
                if (sync.pendingCount(userId) >= queueCap) throw Reject(RejectReason.QUEUE_FULL)
                val draft = body()
                if (draft.changed && (type == EntityTypes.REEL || type == EntityTypes.NOTE)) {
                    lib.advanceRecoveryGeneration(userId, type, entityId)
                }
                sync.insertMutation(
                    PendingMutationEntity(
                        mutationId = mutationId, userId = userId, entityType = type, entityId = entityId, op = op,
                        payloadJson = draft.payload, baseVersion = draft.baseVersion, createdAtMs = now()
                    )
                )
                WriteResult.Applied(mutationId, draft.duplicates)
            }
        } catch (r: Reject) {
            WriteResult.Rejected(r.reason)
        }

    private fun revPayload(rev: Long, extra: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = null) =
        buildJsonObject { put("rev", rev); extra?.invoke(this) }.toString()

    /**
     * A committed Save-as-New action archives its source: further edits or deletions would change
     * the recovery history the copy was made from, and requeueing it would republish an archived ID.
     */
    private suspend fun guardNotArchived(userId: String, reelId: String) {
        if (db.recoveryDao().sourceArchived(userId, reelId)) throw Reject(RejectReason.RECOVERY_SOURCE_ARCHIVED)
    }

    private fun nextRev(revision: Long, remote: Long) = maxOf(revision, remote) + 1
    private fun baseOf(syncState: String, remote: Long, base: Long) = if (syncState == SyncStates.SYNCED) remote else base

    // ------------------------------------------------------------------ reads
    suspend fun findDuplicates(userId: String, aliases: List<AliasInput>): List<DuplicateMatch> = db.withTransaction {
        val hashes = aliases.map { AliasHasher.hash(it.kind, it.value) }.distinct()
        if (hashes.isEmpty()) return@withTransaction emptyList()
        val existing = hashes.chunked(500).flatMap { lib.aliasesByHash(userId, it) }
        val known = existing.map { it.aliasHash }.toSet()
        // Older pulled rows have no alias entries. Repair only a literal, independently
        // validated video identity; never infer one from an ambiguous share token.
        for (alias in aliases.filter { it.kind == AliasKinds.PLATFORM_ID }) {
            val hash = AliasHasher.hash(alias.kind, alias.value)
            if (hash in known) continue
            val platform = alias.value.substringBefore(':')
            val contentId = alias.value.substringAfter(':', "")
            if (platform.isBlank() || contentId.isBlank()) continue
            val candidate = lib.reelsForPlatformId(userId, platform, contentId).firstOrNull {
                VideoIdentity.of(it.originalUrl)?.platformId == alias.value
            } ?: continue
            // A separate-copy recovery deliberately left the occupied alias with its owner. Repair
            // must not silently re-index the excluded copy and undo that explicit choice (T06).
            if (db.recoveryDao().aliasExcludedTarget(userId, candidate.id)) continue
            lib.insertAlias(ReelAliasEntity(userId, hash, candidate.id, alias.kind, now()))
        }
        hashes.chunked(500).flatMap { lib.aliasesByHash(userId, it) }
            .map { DuplicateMatch(it.aliasHash, it.reelId, it.kind) }
    }

    // ------------------------------------------------------------------ reels
    /** [rejectDuplicates] (Stage 4, user-initiated saves): a clash with a live reel's alias rejects the save atomically instead of recording a conflict. */
    suspend fun saveReel(userId: String, commandId: String, reel: ReelEntity, aliases: List<AliasInput> = emptyList(), rejectDuplicates: Boolean = false): WriteResult =
        commit(userId, commandId, EntityTypes.REEL, reel.id, MutationOps.CREATE) {
            if (lib.tombstone(userId, EntityTypes.REEL, reel.id) != null) throw Reject(RejectReason.TOMBSTONED)
            if (lib.reel(userId, reel.id) != null) throw Reject(RejectReason.ALREADY_EXISTS)
            if (rejectDuplicates && findDuplicates(userId, aliases).any { it.existingReelId != reel.id }) throw Reject(RejectReason.DUPLICATE)
            val t = now()
            lib.insertReel(reel.copy(userId = userId, revision = 1, updatedAtMs = t, deletedAtMs = null, syncState = SyncStates.PENDING, remoteVersion = 0, baseRemoteVersion = 0))
            Draft(revPayload(1), 0, recordAliases(userId, reel.id, aliases, t))
        }

    /** Never merges: a clash with a different reel is recorded as a conflict; both reels stay. */
    private suspend fun recordAliases(userId: String, reelId: String, aliases: List<AliasInput>, t: Long): List<DuplicateMatch> {
        val byHash = aliases.associateBy { AliasHasher.hash(it.kind, it.value) }
        if (byHash.isEmpty()) return emptyList()
        val existing = byHash.keys.chunked(500).flatMap { lib.aliasesByHash(userId, it) }.associateBy { it.aliasHash }
        val dups = mutableListOf<DuplicateMatch>()
        for ((hash, input) in byHash) {
            val hit = existing[hash]
            if (hit == null) {
                lib.insertAlias(ReelAliasEntity(userId, hash, reelId, input.kind, t))
            } else if (hit.reelId != reelId) {
                dups += DuplicateMatch(hash, hit.reelId, hit.kind)
                lib.insertConflict(
                    ConflictEntity(
                        id = sha256Hex("dup|$userId|$reelId|$hash"), userId = userId, kind = ConflictKinds.DUPLICATE_ALIAS,
                        entityType = EntityTypes.REEL, entityId = reelId, otherEntityId = hit.reelId,
                        detail = "aliasKind=${input.kind}", createdAtMs = t
                    )
                )
            }
        }
        return dups
    }

    suspend fun updateReel(userId: String, commandId: String, reelId: String, change: (ReelEntity) -> ReelEntity): WriteResult =
        commitReelUpdate(userId, commandId, reelId, change, pinnedGuard = false)

    /**
     * Media-tier update that refuses **inside the same transaction** when a durable review/action
     * pins this reel. The check and the reference commit are one atomic decision: a review that
     * becomes durable before this transaction wins and the upload result is not recorded (the
     * object stays an orphan and the local bytes are retained); a review created after this commit
     * captures the new state. Without the in-transaction check, an upload could make an open review
     * stale between the cycle's pre-upload pin check and the reference commit.
     */
    suspend fun updateReelUnlessPinned(userId: String, commandId: String, reelId: String, change: (ReelEntity) -> ReelEntity): WriteResult =
        commitReelUpdate(userId, commandId, reelId, change, pinnedGuard = true)

    private suspend fun commitReelUpdate(
        userId: String,
        commandId: String,
        reelId: String,
        change: (ReelEntity) -> ReelEntity,
        pinnedGuard: Boolean
    ): WriteResult =
        commit(userId, commandId, EntityTypes.REEL, reelId, MutationOps.UPDATE) {
            if (pinnedGuard && db.recoveryDao().recoveryPinsReel(userId, reelId)) {
                throw Reject(RejectReason.MEDIA_RECOVERY_PINNED)
            }
            guardNotArchived(userId, reelId)
            val old = lib.reel(userId, reelId) ?: throw Reject(RejectReason.NOT_FOUND)
            if (old.deletedAtMs != null) throw Reject(RejectReason.ALREADY_DELETED)
            val changed = change(old).copy(id = old.id, userId = old.userId, createdAtMs = old.createdAtMs,
                deletedAtMs = old.deletedAtMs, revision = old.revision, updatedAtMs = old.updatedAtMs,
                syncState = old.syncState, remoteVersion = old.remoteVersion, baseRemoteVersion = old.baseRemoteVersion)
            val rev = nextRev(old.revision, old.remoteVersion)
            val base = baseOf(old.syncState, old.remoteVersion, old.baseRemoteVersion)
            lib.updateReel(changed.copy(id = old.id, userId = userId, createdAtMs = old.createdAtMs, deletedAtMs = null, revision = rev,
                updatedAtMs = now(), syncState = SyncStates.PENDING, remoteVersion = old.remoteVersion, baseRemoteVersion = base))
            Draft(revPayload(rev), base)
        }

    suspend fun deleteReel(userId: String, commandId: String, reelId: String): WriteResult =
        commit(userId, commandId, EntityTypes.REEL, reelId, MutationOps.DELETE) {
            guardNotArchived(userId, reelId)
            val old = lib.reel(userId, reelId) ?: throw Reject(RejectReason.NOT_FOUND)
            if (old.deletedAtMs != null) throw Reject(RejectReason.ALREADY_DELETED)
            val t = now(); val rev = nextRev(old.revision, old.remoteVersion)
            val base = baseOf(old.syncState, old.remoteVersion, old.baseRemoteVersion)
            lib.updateReel(old.copy(deletedAtMs = t, updatedAtMs = t, revision = rev, syncState = SyncStates.PENDING, baseRemoteVersion = base))
            lib.putTombstone(TombstoneEntity(userId, EntityTypes.REEL, reelId, rev, t))
            // Server cascades notes/membership on reel delete: mirror it locally in the same transaction.
            while (true) {
                val notes = lib.liveNotesOf(userId, reelId, NOTE_CASCADE_LIMIT)
                if (notes.isEmpty()) break
                notes.forEach { n ->
                    lib.updateNote(n.copy(deletedAtMs = t, updatedAtMs = t, revision = n.revision + 1))
                    lib.advanceRecoveryGeneration(userId, EntityTypes.NOTE, n.id)
                    lib.putTombstone(TombstoneEntity(userId, EntityTypes.NOTE, n.id, n.revision + 1, t))
                }
            }
            lib.deleteAliasesOf(userId, reelId)
            lib.membership(userId, reelId)?.let { lib.upsertMembership(it.copy(categoryId = null, deletedAtMs = t, updatedAtMs = t, syncState = SyncStates.PENDING)) }
            Draft(revPayload(rev), base)
        }

    // ------------------------------------------------------------------ categories
    suspend fun createCategory(userId: String, commandId: String, id: String, name: String): WriteResult =
        commit(userId, commandId, EntityTypes.CATEGORY, id, MutationOps.CREATE) {
            if (lib.tombstone(userId, EntityTypes.CATEGORY, id) != null) throw Reject(RejectReason.TOMBSTONED)
            if (lib.category(userId, id) != null) throw Reject(RejectReason.ALREADY_EXISTS)
            val t = now()
            lib.insertCategory(CategoryEntity(id, userId, name, t, t, null, SyncStates.PENDING, 0, 1))
            Draft(revPayload(1) { put("name", name) }, 0)
        }

    suspend fun renameCategory(userId: String, commandId: String, id: String, name: String): WriteResult =
        commit(userId, commandId, EntityTypes.CATEGORY, id, MutationOps.UPDATE) {
            val old = lib.category(userId, id) ?: throw Reject(RejectReason.NOT_FOUND)
            if (old.deletedAtMs != null) throw Reject(RejectReason.ALREADY_DELETED)
            val rev = nextRev(old.revision, old.remoteVersion)
            lib.updateCategory(old.copy(name = name, updatedAtMs = now(), revision = rev, syncState = SyncStates.PENDING))
            Draft(revPayload(rev) { put("name", name) }, old.remoteVersion)
        }

    /** Detaches memberships explicitly (RESTRICT FK), soft-deletes the category and writes a tombstone: one transaction. */
    suspend fun deleteCategory(userId: String, commandId: String, id: String): WriteResult =
        commit(userId, commandId, EntityTypes.CATEGORY, id, MutationOps.DELETE) {
            val old = lib.category(userId, id) ?: throw Reject(RejectReason.NOT_FOUND)
            if (old.deletedAtMs != null) throw Reject(RejectReason.ALREADY_DELETED)
            val t = now(); val rev = nextRev(old.revision, old.remoteVersion)
            while (true) {
                val batch = lib.membershipsOfCategory(userId, id, 500)
                if (batch.isEmpty()) break
                batch.forEach { lib.upsertMembership(it.copy(categoryId = null, updatedAtMs = t, syncState = SyncStates.PENDING)) }
            }
            lib.updateCategory(old.copy(deletedAtMs = t, updatedAtMs = t, revision = rev, syncState = SyncStates.PENDING))
            lib.putTombstone(TombstoneEntity(userId, EntityTypes.CATEGORY, id, rev, t))
            Draft(revPayload(rev), old.remoteVersion)
        }

    suspend fun setCategory(userId: String, commandId: String, reelId: String, categoryId: String?): WriteResult =
        commit(userId, commandId, EntityTypes.MEMBERSHIP, reelId, MutationOps.UPDATE) {
            guardNotArchived(userId, reelId)
            val reel = lib.reel(userId, reelId)?.takeIf { it.deletedAtMs == null } ?: throw Reject(RejectReason.NOT_FOUND)
            if (categoryId != null && lib.category(userId, categoryId)?.takeIf { it.deletedAtMs == null } == null) throw Reject(RejectReason.NOT_FOUND)
            lib.upsertMembership(MembershipEntity(reelId, userId, categoryId, now(), null, SyncStates.PENDING))
            Draft(buildJsonObject { put("categoryId", categoryId) }.toString(), reel.remoteVersion)
        }

    /** What an in-transaction links edit decided: a new list, or a typed refusal. */
    sealed interface LinkEdit {
        data class Apply(val links: RelatedLinks) : LinkEdit
        data class Refuse(val failure: LinkFailure) : LinkEdit
    }

    /**
     * Read-modify-write of one reel's links in ONE transaction with its mutation row. Like a note write, it
     * never opts a device-only (`IMPORTED`/`LOCAL_ONLY`) reel into sync: those keep their ledger state, because
     * a `PENDING` reel is published with its bodies. An already-synced reel becomes `PENDING` like any reel edit.
     */
    suspend fun editReelLinks(userId: String, commandId: String, reelId: String, edit: (RelatedLinks) -> LinkEdit): WriteResult =
        commit(userId, commandId, EntityTypes.REEL, reelId, MutationOps.UPDATE) {
            guardNotArchived(userId, reelId)
            val old = lib.reel(userId, reelId)?.takeIf { it.deletedAtMs == null } ?: throw Reject(RejectReason.NOT_FOUND)
            val current = RelatedLinksCodec.decode(old.linksJson).links
            val next = when (val decision = edit(current)) {
                is LinkEdit.Apply -> decision.links
                is LinkEdit.Refuse -> throw Reject(when (decision.failure) {
                    LinkFailure.INVALID -> RejectReason.LINK_INVALID
                    LinkFailure.DUPLICATE -> RejectReason.LINK_DUPLICATE
                    LinkFailure.LIMIT_REACHED -> RejectReason.LINK_LIMIT_REACHED
                })
            }
            val rev = nextRev(old.revision, old.remoteVersion)
            val base = baseOf(old.syncState, old.remoteVersion, old.baseRemoteVersion)
            if (next == current) return@commit Draft(revPayload(old.revision), base, changed = false)
            val deviceOnly = old.syncState == SyncStates.IMPORTED || old.syncState == SyncStates.LOCAL_ONLY
            lib.updateReel(old.copy(
                linksJson = RelatedLinksCodec.encode(next), revision = rev, updatedAtMs = now(),
                syncState = if (deviceOnly) old.syncState else SyncStates.PENDING,
                baseRemoteVersion = if (deviceOnly) old.baseRemoteVersion else base
            ))
            Draft(revPayload(rev), base)
        }

    // ------------------------------------------------------------------ notes
    //
    // A note mutation never flips its parent's ledger state. An `IMPORTED`/`LOCAL_ONLY` parent is
    // opted out of cloud backfill by contract (the two-installation knowledge-tier assertion and
    // `roomProcessingJourney...NeverPublishesPrivateContent` pin that a note write on such a row
    // must not publish the imported record's local bodies), and only an explicit reel edit —
    // [updateReel] — opts the record in. Note work on a opted-out parent therefore stays local,
    // symmetrically to how selection and `hasUnsettledNotes` treat it.

    suspend fun addNote(userId: String, commandId: String, note: NoteEntity): WriteResult =
        commit(userId, commandId, EntityTypes.NOTE, note.id, MutationOps.CREATE) {
            guardNotArchived(userId, note.reelId)
            if (lib.tombstone(userId, EntityTypes.NOTE, note.id) != null) throw Reject(RejectReason.TOMBSTONED)
            if (lib.note(userId, note.id) != null) throw Reject(RejectReason.ALREADY_EXISTS)
            lib.reel(userId, note.reelId)?.takeIf { it.deletedAtMs == null } ?: throw Reject(RejectReason.NOT_FOUND)
            val t = now()
            lib.insertNote(note.copy(userId = userId, updatedAtMs = t, deletedAtMs = null, syncState = SyncStates.PENDING, remoteVersion = 0, revision = 1))
            Draft(revPayload(1) { put("reelId", note.reelId) }, 0)
        }

    suspend fun editNote(userId: String, commandId: String, id: String, text: String): WriteResult =
        commit(userId, commandId, EntityTypes.NOTE, id, MutationOps.UPDATE) {
            val old = lib.note(userId, id) ?: throw Reject(RejectReason.NOT_FOUND)
            guardNotArchived(userId, old.reelId)
            if (old.deletedAtMs != null) throw Reject(RejectReason.ALREADY_DELETED)
            val rev = nextRev(old.revision, old.remoteVersion)
            lib.updateNote(old.copy(text = text, updatedAtMs = now(), revision = rev, syncState = SyncStates.PENDING))
            Draft(revPayload(rev), old.remoteVersion)
        }

    suspend fun deleteNote(userId: String, commandId: String, id: String): WriteResult =
        commit(userId, commandId, EntityTypes.NOTE, id, MutationOps.DELETE) {
            val old = lib.note(userId, id) ?: throw Reject(RejectReason.NOT_FOUND)
            guardNotArchived(userId, old.reelId)
            if (old.deletedAtMs != null) throw Reject(RejectReason.ALREADY_DELETED)
            val t = now(); val rev = nextRev(old.revision, old.remoteVersion)
            lib.updateNote(old.copy(deletedAtMs = t, updatedAtMs = t, revision = rev, syncState = SyncStates.PENDING))
            lib.putTombstone(TombstoneEntity(userId, EntityTypes.NOTE, id, rev, t))
            Draft(revPayload(rev), old.remoteVersion)
        }

    // ------------------------------------------------------------------ Stage 3: legacy import (bypasses the mutation queue)
    /**
     * Imports one batch of already-validated legacy rows in ONE transaction, together with its checkpoint.
     * Guarantees (all covered by instrumented tests):
     *  - never writes `pending_mutation` (historical data is not a user mutation, nothing is uploaded);
     *  - INSERT-only for data rows: existing rows are never updated, deleted or overwritten (existing local data wins;
     *    a differing existing row is reported as a conflict, not merged: revisions of independent sources are incomparable);
     *  - Room tombstones win: a tombstoned id is never re-created (delete wins, D2); a strictly higher imported revision
     *    additionally records a DELETE_VS_EDIT conflict for review;
     *  - dependants (notes/memberships/aliases) are attached only to reels that are live and in IMPORTED state;
     *  - idempotent: replaying a batch inserts nothing and records no new conflicts.
     * Any exception rolls back the whole batch including the checkpoint.
     */
    suspend fun importBatch(userId: String, batch: ImportBatch, progress: ImportProgress): ImportBatchResult = db.withTransaction {
        val t = now()
        var conflicts = 0
        suspend fun conflict(kind: String, type: String, id: String, other: String?, detail: String) {
            val row = ConflictEntity(sha256Hex("imp|$userId|$kind|$type|$id|${other.orEmpty()}"), userId, kind, type, id, other, detail, t)
            if (lib.insertConflict(row) != -1L) conflicts++
        }
        fun ImportCounts.ins() = copy(inserted = inserted + 1)
        fun ImportCounts.same() = copy(alreadyPresent = alreadyPresent + 1)
        fun ImportCounts.kept() = copy(keptLocal = keptLocal + 1)
        fun ImportCounts.tomb() = copy(tombstoneSkipped = tombstoneSkipped + 1)
        fun ImportCounts.parent() = copy(parentSkipped = parentSkipped + 1)

        var cats = ImportCounts()
        for (c in batch.categories) {
            val tomb = lib.tombstone(userId, EntityTypes.CATEGORY, c.id)
            val old = lib.category(userId, c.id)
            when {
                tomb != null -> cats = cats.tomb()
                old == null -> { lib.insertCategory(c.copy(userId = userId)); cats = cats.ins() }
                old.syncState == SyncStates.IMPORTED && old.name == c.name && old.deletedAtMs == null -> cats = cats.same()
                else -> { cats = cats.kept(); if (old.name != c.name) conflict(ConflictKinds.CONCURRENT_EDIT, EntityTypes.CATEGORY, c.id, null, "importKeptLocal") }
            }
        }
        var reels = ImportCounts()
        for (r in batch.reels) {
            val tomb = lib.tombstone(userId, EntityTypes.REEL, r.id)
            val old = lib.reel(userId, r.id)
            when {
                tomb != null -> {
                    reels = reels.tomb()
                    if (r.revision > tomb.revision) conflict(ConflictKinds.DELETE_VS_EDIT, EntityTypes.REEL, r.id, null, "importSkipped;importRevision=${r.revision};tombstoneRevision=${tomb.revision}")
                }
                old == null -> { lib.insertReel(r.copy(userId = userId)); lib.advanceRecoveryGeneration(userId, EntityTypes.REEL, r.id); reels = reels.ins() }
                old.syncState == SyncStates.IMPORTED && old.revision == r.revision && old.deletedAtMs == null -> reels = reels.same()
                else -> { reels = reels.kept(); conflict(ConflictKinds.CONCURRENT_EDIT, EntityTypes.REEL, r.id, null, "importKeptLocal;importRevision=${r.revision};localRevision=${old.revision}") }
            }
        }
        suspend fun owned(reelId: String) = lib.reel(userId, reelId)?.takeIf { it.deletedAtMs == null && it.syncState == SyncStates.IMPORTED } != null
        var notes = ImportCounts()
        for (n in batch.notes) {
            val tomb = lib.tombstone(userId, EntityTypes.NOTE, n.id)
            val old = lib.note(userId, n.id)
            when {
                tomb != null -> notes = notes.tomb()
                old != null && old.reelId == n.reelId && old.syncState == SyncStates.IMPORTED && old.text == n.text && old.deletedAtMs == null -> notes = notes.same()
                old != null -> { notes = notes.kept(); conflict(ConflictKinds.CONCURRENT_EDIT, EntityTypes.NOTE, n.id, n.reelId, "importKeptLocal") }
                !owned(n.reelId) -> { notes = notes.parent(); conflict(ConflictKinds.IMPORT_SKIPPED, EntityTypes.NOTE, n.id, n.reelId, "parentNotImported") }
                else -> { lib.insertNote(n.copy(userId = userId)); lib.advanceRecoveryGeneration(userId, EntityTypes.NOTE, n.id); notes = notes.ins() }
            }
        }
        var members = ImportCounts()
        for (m in batch.memberships) {
            val old = lib.membership(userId, m.reelId)
            val cat = m.categoryId?.let { lib.category(userId, it) }?.takeIf { it.deletedAtMs == null }
            when {
                !owned(m.reelId) -> { members = members.parent(); conflict(ConflictKinds.IMPORT_SKIPPED, EntityTypes.MEMBERSHIP, m.reelId, m.categoryId, "parentNotImported") }
                old != null && old.categoryId == m.categoryId && old.deletedAtMs == null -> members = members.same()
                old != null -> { members = members.kept(); conflict(ConflictKinds.CONCURRENT_EDIT, EntityTypes.MEMBERSHIP, m.reelId, m.categoryId, "importKeptLocal") }
                cat == null -> { members = members.parent(); conflict(ConflictKinds.IMPORT_SKIPPED, EntityTypes.MEMBERSHIP, m.reelId, m.categoryId, "categoryNotAvailable") }
                else -> { lib.upsertMembership(m.copy(userId = userId)); members = members.ins() }
            }
        }
        var aliases = ImportCounts()
        for ((reelId, group) in batch.aliases.groupBy { it.reelId }) {
            if (!owned(reelId)) { aliases = aliases.copy(parentSkipped = aliases.parentSkipped + group.size); continue }
            val hashes = group.map { AliasHasher.hash(it.input.kind, it.input.value) }.distinct()
            val same = hashes.chunked(500).flatMap { lib.aliasesByHash(userId, it) }.count { it.reelId == reelId }
            // A clash with another reel is kept (both reels stay) and recorded as DUPLICATE_ALIAS by recordAliases.
            val dups = recordAliases(userId, reelId, group.map { it.input }, t).size
            aliases = aliases.copy(inserted = aliases.inserted + hashes.size - same - dups, alreadyPresent = aliases.alreadyPresent + same,
                keptLocal = aliases.keptLocal + dups)
        }
        val prev = sync.syncState(userId)
        // Migration progress cannot silently lift a durable reset fence. Throwing here
        // rolls back this entire import transaction, including any preceding row writes.
        check(prev?.migrationState != "RESET_FENCED") { "RESET_FENCED" }
        sync.putSyncState(SyncStateEntity(userId, prev?.lastPullToken, prev?.lastFullSyncMs, progress.state, progress.checkpoint))
        ImportBatchResult(cats, reels, notes, members, aliases, conflicts)
    }

    // ------------------------------------------------------------------ queue lifecycle (no network here)
    /** Removes exactly the acknowledged operation; replays of an ack are no-ops. Returns true if a row was acknowledged. */
    suspend fun acknowledge(userId: String, mutationId: String, remoteRevision: Long): Boolean = db.withTransaction {
        val m = sync.mutation(userId, mutationId) ?: return@withTransaction false
        sync.deleteMutation(userId, mutationId)
        val clean = sync.pendingCountFor(userId, m.entityType, m.entityId) == 0
        when (m.entityType) {
            EntityTypes.REEL -> sync.markReelAcked(userId, m.entityId, remoteRevision, clean)
            EntityTypes.CATEGORY -> sync.markCategoryAcked(userId, m.entityId, remoteRevision, clean)
            EntityTypes.NOTE -> sync.markNoteAcked(userId, m.entityId, remoteRevision, clean)
        }
        true
    }

    /** Failure keeps the row and the local data; [errorCode] must be a code, never user content. */
    suspend fun recordFailure(userId: String, mutationId: String, errorCode: String, retryAtMs: Long) {
        sync.recordFailure(userId, mutationId, retryAtMs, errorCode.take(64))
    }

    // ------------------------------------------------------------------ inbound (remote) application
    suspend fun applyRemoteReel(userId: String, remote: ReelEntity): ConflictPolicy.RemoteUpsert = db.withTransaction {
        val local = lib.reel(userId, remote.id)
        val tomb = lib.tombstone(userId, EntityTypes.REEL, remote.id)
        val pending = sync.pendingCountFor(userId, EntityTypes.REEL, remote.id) > 0
        val decision = ConflictPolicy.decideRemoteUpsert(remote.revision, local?.remoteVersion ?: 0, pending, tomb?.revision)
        val t = now()
        val accepted = remote.copy(userId = userId, syncState = SyncStates.SYNCED, remoteVersion = remote.revision, baseRemoteVersion = remote.revision)
        suspend fun upsert() { if (local == null) lib.insertReel(accepted) else lib.updateReel(accepted) }
        when (decision) {
            ConflictPolicy.RemoteUpsert.APPLY -> upsert()
            ConflictPolicy.RemoteUpsert.KEEP_LOCAL_PENDING -> {
                lib.updateReel(local!!.copy(remoteVersion = remote.revision))
                recordConflict(userId, ConflictKinds.CONCURRENT_EDIT, remote.id, "remoteRevision=${remote.revision};localRevision=${local.revision}", remote.revision, t)
            }
            ConflictPolicy.RemoteUpsert.RESTORE_EDIT_WINS -> {
                lib.clearTombstone(userId, EntityTypes.REEL, remote.id)
                sync.deleteMutationsFor(userId, EntityTypes.REEL, remote.id, MutationOps.DELETE)
                upsert()
                recordConflict(userId, ConflictKinds.DELETE_VS_EDIT, remote.id, "restored;remoteRevision=${remote.revision};tombstoneRevision=${tomb!!.revision}", remote.revision, t)
            }
            ConflictPolicy.RemoteUpsert.IGNORE_STALE, ConflictPolicy.RemoteUpsert.REJECT_TOMBSTONED -> Unit
        }
        decision
    }

    /** Remote delete. Pending local mutations are never discarded here (kept as evidence); conflicts are recorded. */
    suspend fun applyRemoteReelDelete(userId: String, reelId: String, remoteRevision: Long): ConflictPolicy.RemoteDelete = db.withTransaction {
        val local = lib.reel(userId, reelId)
        val pending = sync.pendingCountFor(userId, EntityTypes.REEL, reelId) > 0
        val decision = ConflictPolicy.decideRemoteDelete(remoteRevision, local?.revision ?: 0, pending)
        val t = now()
        if (decision == ConflictPolicy.RemoteDelete.APPLY_DELETE) {
            if (local != null && local.deletedAtMs == null) {
                lib.updateReel(local.copy(deletedAtMs = t, updatedAtMs = t, revision = maxOf(local.revision, remoteRevision), remoteVersion = remoteRevision,
                    syncState = if (pending) SyncStates.PENDING else SyncStates.SYNCED))
            }
            val known = lib.tombstone(userId, EntityTypes.REEL, reelId)?.revision ?: 0
            lib.putTombstone(TombstoneEntity(userId, EntityTypes.REEL, reelId, maxOf(known, remoteRevision), t))
            if (pending) recordConflict(userId, ConflictKinds.DELETE_VS_EDIT, reelId, "remoteDelete;pendingLocalKept", remoteRevision, t)
        } else {
            recordConflict(userId, ConflictKinds.DELETE_VS_EDIT, reelId, "localEditKept;remoteDeleteRevision=$remoteRevision", remoteRevision, t)
        }
        decision
    }

    private suspend fun recordConflict(userId: String, kind: String, reelId: String, detail: String, rev: Long, t: Long) {
        lib.insertConflict(ConflictEntity(sha256Hex("c|$userId|$kind|$reelId|$rev"), userId, kind, EntityTypes.REEL, reelId, null, detail, t))
    }

    companion object {
        const val PENDING_QUEUE_CAP = 5_000
        private const val NOTE_CASCADE_LIMIT = 1_000
    }
}

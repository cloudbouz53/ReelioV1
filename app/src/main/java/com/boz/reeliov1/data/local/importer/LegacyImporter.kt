package com.boz.reeliov1.data.local.importer

import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.local.AliasHasher
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.SyncStates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Stage 3 legacy → Room importer. Reached in production through [LegacyRoomMigration]; it performs no
 * Firebase work and never enqueues mutations.
 *
 * Flow: load source (read-only) → block on malformed/ambiguous records (nothing written) → verified pre-import backup →
 * batched, checkpointed, transactional import (categories → reels → notes → memberships → aliases) → read-only verification →
 * only then `IMPORT_COMPLETED`. Never touches legacy storage, never enqueues mutations, never deletes or overwrites Room rows.
 */
class LegacyImporter(
    private val db: ReelioDatabase,
    private val store: LocalWriteStore,
    private val backup: ImportBackup,
    private val batchSize: Int = 200,
    private val now: () -> Long = System::currentTimeMillis,
    private val cpu: CoroutineDispatcher = Dispatchers.Default,
    /** Fault-injection / observation hook, called before each batch is committed (index counts batches of this run). */
    private val beforeBatch: suspend (Int) -> Unit = {}
) {
    private val mutex = Mutex()
    private val lib = db.libraryDao()
    private val sync = db.syncDao()

    private enum class Phase { CATEGORIES, REELS, NOTES, MEMBERSHIPS, ALIASES, DONE }

    suspend fun import(userId: String, source: LegacySource): ImportOutcome = mutex.withLock {
        val loaded = source.load()
        val parsed = when (loaded) {
            is SourceLoad.Failed -> return ImportOutcome.SourceFailed(loaded.code, loaded.retryable)
            is SourceLoad.Loaded -> loaded.parsed
        }
        if (parsed.issues.isNotEmpty()) return ImportOutcome.Blocked(parsed.issues)
        val snap = parsed.snapshot
        if (snap.categories.isEmpty() && snap.reels.isEmpty()) return ImportOutcome.EmptySource
        withContext(cpu) { run(userId, source.label, snap) }
    }

    private suspend fun run(userId: String, label: String, snap: LocalLibrarySnapshot): ImportOutcome {
        val fp = CanonicalSnapshot.fingerprint(snap)
        val bk = backup.create(label, snap, lib.liveReelCount(userId), now())
        val backupDir = when (bk) {
            is ImportBackup.Result.Failed -> return ImportOutcome.BackupFailed(bk.code)
            is ImportBackup.Result.Ok -> bk.dir
        }

        val categories = snap.categories.sortedBy { it.id }.map { LegacyMapper.category(userId, it) }
        val reelModels = snap.reels.sortedBy { it.id }
        val reels = reelModels.map { LegacyMapper.reel(userId, it) }
        val notes = reelModels.flatMap { r -> LegacyMapper.notes(userId, r).sortedBy { it.id } }
        val byId = reelModels.associateBy { it.id }
        val memberships = snap.memberships.toSortedMap().map { (reel, cat) -> LegacyMapper.membership(userId, byId.getValue(reel), cat) }
        val aliases = reelModels.flatMap { r -> LegacyMapper.aliases(r).map { ImportAlias(r.id, it) } }
        val sizes = mapOf(Phase.CATEGORIES to categories.size, Phase.REELS to reels.size, Phase.NOTES to notes.size,
            Phase.MEMBERSHIPS to memberships.size, Phase.ALIASES to aliases.size)

        // ---- resume point (the checkpoint is only an optimisation: every write is idempotent)
        var phase = Phase.CATEGORIES; var index = 0; var resumed = false
        sync.syncState(userId)?.let { s ->
            val parts = s.migrationCheckpoint?.split('|')
            if (parts != null && parts.size == 4 && parts[0] == "v1" && parts[1] == fp &&
                (s.migrationState == ImportStates.IN_PROGRESS || s.migrationState == ImportStates.COMPLETED || s.migrationState == ImportStates.VERIFY_FAILED)) {
                val p = runCatching { Phase.valueOf(parts[2]) }.getOrNull(); val i = parts[3].toIntOrNull()
                if (p != null && i != null && i >= 0) { phase = p; index = i; resumed = p != Phase.CATEGORIES || i > 0 }
            }
        }
        if (phase != Phase.DONE) while (sizes[phase] != null && index >= sizes.getValue(phase)) { phase = Phase.entries[phase.ordinal + 1]; index = 0; if (phase == Phase.DONE) break }

        var totals = ImportBatchResult(); var committed = 0
        try {
            while (phase != Phase.DONE) {
                val end = minOf(index + batchSize, sizes.getValue(phase))
                var nextPhase = phase; var nextIndex = end
                if (end >= sizes.getValue(phase)) { nextPhase = Phase.entries[phase.ordinal + 1]; nextIndex = 0 }
                // skip empty phases
                while (nextPhase != Phase.DONE && sizes.getValue(nextPhase) == 0) nextPhase = Phase.entries[nextPhase.ordinal + 1]
                val batch = when (phase) {
                    Phase.CATEGORIES -> ImportBatch(categories = categories.subList(index, end))
                    Phase.REELS -> ImportBatch(reels = reels.subList(index, end))
                    Phase.NOTES -> ImportBatch(notes = notes.subList(index, end))
                    Phase.MEMBERSHIPS -> ImportBatch(memberships = memberships.subList(index, end))
                    Phase.ALIASES -> ImportBatch(aliases = aliases.subList(index, end))
                    Phase.DONE -> error("unreachable")
                }
                beforeBatch(committed)
                totals += store.importBatch(userId, batch, ImportProgress(ImportStates.IN_PROGRESS, "v1|$fp|$nextPhase|$nextIndex"))
                committed++
                phase = nextPhase; index = nextIndex
            }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { return ImportOutcome.Interrupted(e.javaClass.simpleName, committed) }

        val verification = verify(userId, snap, reelModels, categories, reels, notes)
        val report = ImportReport(label, fp, resumed, totals, committed, verification, backupDir.path)
        val finalState = if (verification.passed) ImportStates.COMPLETED else ImportStates.VERIFY_FAILED
        return try {
            store.importBatch(userId, ImportBatch(), ImportProgress(finalState, "v1|$fp|DONE|0"))
            if (verification.passed) ImportOutcome.Completed(report) else ImportOutcome.VerificationFailed(report)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { ImportOutcome.Interrupted(e.javaClass.simpleName, committed) }
    }

    /** Read-only. Kept-local rows and tombstoned ids are legitimate outcomes (reported as conflicts); absence is not. */
    private suspend fun verify(
        userId: String, snap: LocalLibrarySnapshot, models: List<Reel>,
        categories: List<com.boz.reeliov1.data.local.CategoryEntity>, reels: List<com.boz.reeliov1.data.local.ReelEntity>,
        notes: List<com.boz.reeliov1.data.local.NoteEntity>
    ): VerificationReport {
        val missing = mutableListOf<String>(); val mismatched = mutableListOf<String>()
        suspend fun tomb(type: String, id: String) = lib.tombstone(userId, type, id) != null
        for (c in categories) {
            val row = lib.category(userId, c.id)
            if (row == null) { if (!tomb(com.boz.reeliov1.data.local.EntityTypes.CATEGORY, c.id)) missing += c.id }
            else if (row.syncState == SyncStates.IMPORTED && row != c) mismatched += c.id
        }
        val owned = mutableSetOf<String>()
        for (r in reels) {
            val row = lib.reel(userId, r.id)
            if (row == null) { if (!tomb(com.boz.reeliov1.data.local.EntityTypes.REEL, r.id)) missing += r.id }
            else if (row.syncState == SyncStates.IMPORTED && row.deletedAtMs == null) { owned += r.id; if (row != r) mismatched += r.id }
        }
        for (n in notes) {
            if (n.reelId !in owned) continue
            val row = lib.note(userId, n.id)
            if (row == null) { if (!tomb(com.boz.reeliov1.data.local.EntityTypes.NOTE, n.id)) missing += n.id }
            else if (row.syncState == SyncStates.IMPORTED && row != n) mismatched += n.id
        }
        val srcPairs = mutableListOf<Pair<String, String>>(); val roomPairs = mutableListOf<Pair<String, String>>()
        for ((reelId, catId) in snap.memberships) {
            if (reelId !in owned) continue
            val cat = lib.category(userId, catId)?.takeIf { it.deletedAtMs == null } ?: continue
            val row = lib.membership(userId, reelId)
            if (row == null) { missing += "membership:$reelId"; continue }
            if (row.syncState == SyncStates.IMPORTED) { srcPairs += reelId to cat.id; roomPairs += reelId to (row.categoryId ?: "") }
        }
        for (r in models) {
            if (r.id !in owned) continue
            val hashes = LegacyMapperAliases.hashes(r)
            val found = hashes.chunked(500).flatMap { lib.aliasesByHash(userId, it) }.map { it.aliasHash }.toSet()
            if (!found.containsAll(hashes)) missing += "alias:${r.id}"
        }
        return VerificationReport(missing, mismatched, snap.categories.size, snap.reels.size, snap.reels.sumOf { it.notes.size }, snap.memberships.size,
            CanonicalSnapshot.membershipChecksum(srcPairs), CanonicalSnapshot.membershipChecksum(roomPairs))
    }
}

internal object LegacyMapperAliases {
    fun hashes(r: Reel) = LegacyMapper.aliases(r).map { AliasHasher.hash(it.kind, it.value) }.distinct()
}

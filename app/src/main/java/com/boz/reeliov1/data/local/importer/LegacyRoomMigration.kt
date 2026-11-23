package com.boz.reeliov1.data.local.importer

import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.ReelioDatabase
import java.io.File

/** Stable, content-free outcome of one migration attempt. */
enum class MigrationStatus {
    /** Previously completed for this user: nothing was read, nothing was written. */
    ALREADY_COMPLETED,
    /** A first import that ran to completion and verified. */
    IMPORTED,
    /** Resumed from a durable checkpoint after an earlier interruption. */
    RESUMED,
    /** The legacy source holds no records. Never treated as permission to erase anything. */
    EMPTY,
    /** Source parsed but contains malformed/ambiguous records: nothing was written. */
    BLOCKED,
    /** No readable legacy source on this device. */
    SOURCE_UNAVAILABLE,
    /** Backup, interruption or post-import verification failure. Committed batches are kept. */
    FAILED
}

data class MigrationResult(
    val status: MigrationStatus,
    val report: ImportReport? = null,
    val issues: Int = 0,
    val code: String? = null
)

/**
 * The production entry point for preserving existing user data when an installation moves from the
 * legacy FastAPI/Redis-backed store to Room.
 *
 * It is a thin, deliberate wrapper around [LegacyImporter], which already does the hard work: read-only
 * source parsing, a verified pre-import backup, batched transactional writes with a checkpoint written in
 * the same transaction, idempotent row writes, tombstone-aware skipping, and read-only post-import
 * verification.
 *
 * Contract:
 *  - idempotent: re-running after completion is a no-op that reads nothing,
 *  - resumable: an interrupted run continues from its durable checkpoint,
 *  - non-destructive: the legacy snapshot is only ever read; nothing legacy is deleted or rewritten,
 *  - fail-closed: a blocked or unverifiable source leaves the existing library untouched.
 */
class LegacyRoomMigration(
    private val db: ReelioDatabase,
    private val store: LocalWriteStore,
    private val backupDir: File,
    private val batchSize: Int = 200,
    private val now: () -> Long = System::currentTimeMillis,
    private val beforeBatch: suspend (Int) -> Unit = {}
) {
    /** True when this user's migration already completed, so no second read of legacy data happens. */
    suspend fun isComplete(uid: String): Boolean =
        db.syncDao().syncState(uid)?.migrationState == ImportStates.COMPLETED

    suspend fun migrate(uid: String, snapshot: File): MigrationResult =
        migrate(uid, SnapshotFileSource(snapshot))

    /**
     * Source-agnostic migration. A completed checkpoint is honoured only when it belongs to the same
     * canonical source fingerprint; an earlier partial or different snapshot must not suppress a
     * genuine attempt to carry the current data across.
     */
    suspend fun migrate(uid: String, source: LegacySource): MigrationResult {
        val prior = db.syncDao().syncState(uid)
        if (prior?.migrationState == ImportStates.COMPLETED) {
            val loaded = source.load()
            val sameFingerprint = loaded is SourceLoad.Loaded &&
                prior.migrationCheckpoint?.contains("|${CanonicalSnapshot.fingerprint(loaded.parsed.snapshot)}|") == true
            if (sameFingerprint) return MigrationResult(MigrationStatus.ALREADY_COMPLETED)
        }
        val importer = LegacyImporter(
            db = db,
            store = store,
            backup = ImportBackup(backupDir),
            batchSize = batchSize,
            now = now,
            beforeBatch = beforeBatch
        )
        return when (val outcome = importer.import(uid, source)) {
            is ImportOutcome.Completed -> MigrationResult(
                status = if (outcome.report.resumedFromCheckpoint) MigrationStatus.RESUMED else MigrationStatus.IMPORTED,
                report = outcome.report
            )
            is ImportOutcome.VerificationFailed -> MigrationResult(
                status = MigrationStatus.FAILED,
                report = outcome.report,
                code = ImportStates.VERIFY_FAILED
            )
            is ImportOutcome.Blocked -> MigrationResult(MigrationStatus.BLOCKED, issues = outcome.issues.size)
            is ImportOutcome.EmptySource -> MigrationResult(MigrationStatus.EMPTY)
            is ImportOutcome.SourceFailed -> MigrationResult(
                status = MigrationStatus.SOURCE_UNAVAILABLE,
                code = outcome.code.name
            )
            is ImportOutcome.BackupFailed -> MigrationResult(MigrationStatus.FAILED, code = outcome.code)
            is ImportOutcome.Interrupted -> MigrationResult(
                status = MigrationStatus.FAILED,
                code = "${outcome.code}:${outcome.committedBatches}"
            )
        }
    }
}

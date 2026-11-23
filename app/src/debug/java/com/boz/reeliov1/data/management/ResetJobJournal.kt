package com.boz.reeliov1.data.management

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.Closeable
import java.io.File

/**
 * Durable SQLite journal for isolated ROOM reset execution.
 * Enforces atomic state transitions, revision CAS, and session generation fencing.
 */
internal class ResetJobJournal private constructor(
    private val helper: Helper
) : Closeable {

    private class Helper(context: Context, databaseFile: File) : SQLiteOpenHelper(
        context, databaseFile.path, null, 1
    ) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
            db.rawQuery("PRAGMA synchronous = FULL", null).close()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE reset_jobs (
                    resetJobId TEXT PRIMARY KEY,
                    ownerUid TEXT NOT NULL,
                    ownerSessionId TEXT NOT NULL,
                    ownerGeneration TEXT NOT NULL,
                    ownerProcessId TEXT NOT NULL,
                    state TEXT NOT NULL,
                    revision INTEGER NOT NULL,
                    resetEpoch INTEGER,
                    deletedReelsCount INTEGER,
                    deletedCategoriesCount INTEGER,
                    deletedNotesCount INTEGER,
                    deletedMembershipsCount INTEGER,
                    deletedAliasesCount INTEGER,
                    deletedConflictsCount INTEGER,
                    deletedMutationsCount INTEGER,
                    deletedTombstonesCount INTEGER,
                    deletedSyncBasesCount INTEGER,
                    deletedSyncDraftsCount INTEGER,
                    deletedSyncOutboxCount INTEGER,
                    deletedLocalNotesCount INTEGER,
                    deletedCompletionsCount INTEGER,
                    cleanedFilesCount INTEGER,
                    failureReason TEXT
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    fun createJob(
        identity: ResetJobIdentity,
        resetEpoch: Long? = null
    ): ResetJobRecord {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("resetJobId", identity.resetJobId)
            put("ownerUid", identity.owner.uid)
            put("ownerSessionId", identity.owner.sessionId)
            put("ownerGeneration", identity.owner.generation)
            put("ownerProcessId", identity.owner.processId)
            put("state", ResetJobState.CREATED.name)
            put("revision", 1L)
            if (resetEpoch != null) put("resetEpoch", resetEpoch) else putNull("resetEpoch")
            putNull("deletedReelsCount")
            putNull("deletedCategoriesCount")
            putNull("deletedNotesCount")
            putNull("deletedMembershipsCount")
            putNull("deletedAliasesCount")
            putNull("deletedConflictsCount")
            putNull("deletedMutationsCount")
            putNull("deletedTombstonesCount")
            putNull("deletedSyncBasesCount")
            putNull("deletedSyncDraftsCount")
            putNull("deletedSyncOutboxCount")
            putNull("deletedLocalNotesCount")
            putNull("deletedCompletionsCount")
            putNull("cleanedFilesCount")
            putNull("failureReason")
        }
        val inserted = db.insertWithOnConflict("reset_jobs", null, values, SQLiteDatabase.CONFLICT_ABORT)
        check(inserted != -1L) { "RESET_JOB_ALREADY_EXISTS" }
        return ResetJobRecord(
            identity = identity,
            checkpoint = ResetJobCheckpoint(ResetJobState.CREATED, 1L, identity.owner),
            resetEpoch = resetEpoch,
            deletedReelsCount = null,
            deletedCategoriesCount = null,
            deletedNotesCount = null,
            deletedMembershipsCount = null,
            deletedAliasesCount = null,
            deletedConflictsCount = null,
            deletedMutationsCount = null,
            deletedTombstonesCount = null,
            deletedSyncBasesCount = null,
            deletedSyncDraftsCount = null,
            deletedSyncOutboxCount = null,
            deletedLocalNotesCount = null,
            deletedCompletionsCount = null,
            cleanedFilesCount = null,
            failureReason = null
        )
    }

    fun transition(
        resetJobId: String,
        expectedRevision: Long,
        transform: (ResetJobRecord) -> ResetJobRecord
    ): ResetJobRecord {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val current = getJob(resetJobId) ?: error("RESET_JOB_NOT_FOUND: $resetJobId")
            check(current.checkpoint.revision == expectedRevision) {
                "RESET_JOURNAL_CAS_FAILED: expected rev $expectedRevision, got ${current.checkpoint.revision}"
            }
            val updated = transform(current)
            check(updated.checkpoint.revision == expectedRevision + 1L) {
                "RESET_JOURNAL_REVISION_MUST_INCREMENT"
            }

            val values = ContentValues().apply {
                put("state", updated.checkpoint.state.name)
                put("revision", updated.checkpoint.revision)
                put("ownerUid", updated.checkpoint.session.uid)
                put("ownerSessionId", updated.checkpoint.session.sessionId)
                put("ownerGeneration", updated.checkpoint.session.generation)
                put("ownerProcessId", updated.checkpoint.session.processId)
                if (updated.resetEpoch != null) put("resetEpoch", updated.resetEpoch) else putNull("resetEpoch")
                if (updated.deletedReelsCount != null) put("deletedReelsCount", updated.deletedReelsCount) else putNull("deletedReelsCount")
                if (updated.deletedCategoriesCount != null) put("deletedCategoriesCount", updated.deletedCategoriesCount) else putNull("deletedCategoriesCount")
                if (updated.deletedNotesCount != null) put("deletedNotesCount", updated.deletedNotesCount) else putNull("deletedNotesCount")
                if (updated.deletedMembershipsCount != null) put("deletedMembershipsCount", updated.deletedMembershipsCount) else putNull("deletedMembershipsCount")
                if (updated.deletedAliasesCount != null) put("deletedAliasesCount", updated.deletedAliasesCount) else putNull("deletedAliasesCount")
                if (updated.deletedConflictsCount != null) put("deletedConflictsCount", updated.deletedConflictsCount) else putNull("deletedConflictsCount")
                if (updated.deletedMutationsCount != null) put("deletedMutationsCount", updated.deletedMutationsCount) else putNull("deletedMutationsCount")
                if (updated.deletedTombstonesCount != null) put("deletedTombstonesCount", updated.deletedTombstonesCount) else putNull("deletedTombstonesCount")
                if (updated.deletedSyncBasesCount != null) put("deletedSyncBasesCount", updated.deletedSyncBasesCount) else putNull("deletedSyncBasesCount")
                if (updated.deletedSyncDraftsCount != null) put("deletedSyncDraftsCount", updated.deletedSyncDraftsCount) else putNull("deletedSyncDraftsCount")
                if (updated.deletedSyncOutboxCount != null) put("deletedSyncOutboxCount", updated.deletedSyncOutboxCount) else putNull("deletedSyncOutboxCount")
                if (updated.deletedLocalNotesCount != null) put("deletedLocalNotesCount", updated.deletedLocalNotesCount) else putNull("deletedLocalNotesCount")
                if (updated.deletedCompletionsCount != null) put("deletedCompletionsCount", updated.deletedCompletionsCount) else putNull("deletedCompletionsCount")
                if (updated.cleanedFilesCount != null) put("cleanedFilesCount", updated.cleanedFilesCount) else putNull("cleanedFilesCount")
                if (updated.failureReason != null) put("failureReason", updated.failureReason) else putNull("failureReason")
            }

            val rowsAffected = db.update(
                "reset_jobs",
                values,
                "resetJobId = ? AND revision = ?",
                arrayOf(resetJobId, expectedRevision.toString())
            )
            check(rowsAffected == 1) { "RESET_JOURNAL_UPDATE_CONCURRENCY_ERROR" }
            db.setTransactionSuccessful()
            return updated
        } finally {
            db.endTransaction()
        }
    }

    fun getJob(resetJobId: String): ResetJobRecord? {
        val db = helper.readableDatabase
        val cursor = db.query(
            "reset_jobs",
            null,
            "resetJobId = ?",
            arrayOf(resetJobId),
            null,
            null,
            null
        )
        cursor.use {
            if (!it.moveToFirst()) return null
            val owner = ExportSessionEvidence(
                uid = it.getString(it.getColumnIndexOrThrow("ownerUid")),
                sessionId = it.getString(it.getColumnIndexOrThrow("ownerSessionId")),
                generation = it.getString(it.getColumnIndexOrThrow("ownerGeneration")),
                processId = it.getString(it.getColumnIndexOrThrow("ownerProcessId"))
            )
            val state = ResetJobState.valueOf(it.getString(it.getColumnIndexOrThrow("state")))
            val revision = it.getLong(it.getColumnIndexOrThrow("revision"))
            val identity = ResetJobIdentity(resetJobId, owner)
            val checkpoint = ResetJobCheckpoint(state, revision, owner)

            fun getNullableInt(col: String): Int? {
                val idx = it.getColumnIndexOrThrow(col)
                return if (it.isNull(idx)) null else it.getInt(idx)
            }

            fun getNullableLong(col: String): Long? {
                val idx = it.getColumnIndexOrThrow(col)
                return if (it.isNull(idx)) null else it.getLong(idx)
            }

            fun getNullableString(col: String): String? {
                val idx = it.getColumnIndexOrThrow(col)
                return if (it.isNull(idx)) null else it.getString(idx)
            }

            return ResetJobRecord(
                identity = identity,
                checkpoint = checkpoint,
                resetEpoch = getNullableLong("resetEpoch"),
                deletedReelsCount = getNullableInt("deletedReelsCount"),
                deletedCategoriesCount = getNullableInt("deletedCategoriesCount"),
                deletedNotesCount = getNullableInt("deletedNotesCount"),
                deletedMembershipsCount = getNullableInt("deletedMembershipsCount"),
                deletedAliasesCount = getNullableInt("deletedAliasesCount"),
                deletedConflictsCount = getNullableInt("deletedConflictsCount"),
                deletedMutationsCount = getNullableInt("deletedMutationsCount"),
                deletedTombstonesCount = getNullableInt("deletedTombstonesCount"),
                deletedSyncBasesCount = getNullableInt("deletedSyncBasesCount"),
                deletedSyncDraftsCount = getNullableInt("deletedSyncDraftsCount"),
                deletedSyncOutboxCount = getNullableInt("deletedSyncOutboxCount"),
                deletedLocalNotesCount = getNullableInt("deletedLocalNotesCount"),
                deletedCompletionsCount = getNullableInt("deletedCompletionsCount"),
                cleanedFilesCount = getNullableInt("cleanedFilesCount"),
                failureReason = getNullableString("failureReason")
            )
        }
    }

    fun findActiveJobForOwner(ownerUid: String): ResetJobRecord? {
        val db = helper.readableDatabase
        val cursor = db.query(
            "reset_jobs",
            null,
            "ownerUid = ? AND state NOT IN ('COMPLETED', 'FAILED', 'INTERRUPTED')",
            arrayOf(ownerUid),
            null,
            null,
            "revision DESC",
            "1"
        )
        cursor.use {
            if (!it.moveToFirst()) return null
            return getJob(it.getString(it.getColumnIndexOrThrow("resetJobId")))
        }
    }

    override fun close() {
        helper.close()
    }

    companion object {
        private const val DB_NAME = "stage7g-reset-journal.db"

        fun open(context: Context): ResetJobJournal {
            val file = File(context.noBackupFilesDir, DB_NAME)
            return ResetJobJournal(Helper(context, file))
        }

        fun openCustom(context: Context, file: File): ResetJobJournal {
            return ResetJobJournal(Helper(context, file))
        }
    }
}

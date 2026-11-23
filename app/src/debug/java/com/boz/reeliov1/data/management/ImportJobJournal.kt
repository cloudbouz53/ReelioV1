package com.boz.reeliov1.data.management

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.Closeable
import java.io.File

/**
 * Durable SQLite journal for isolated ROOM import execution.
 * Enforces atomic state transitions, revision CAS, and session generation fencing.
 */
internal class ImportJobJournal private constructor(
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
                CREATE TABLE import_jobs (
                    importJobId TEXT PRIMARY KEY,
                    ownerUid TEXT NOT NULL,
                    ownerSessionId TEXT NOT NULL,
                    ownerGeneration TEXT NOT NULL,
                    ownerProcessId TEXT NOT NULL,
                    stagingDirId TEXT NOT NULL,
                    state TEXT NOT NULL,
                    revision INTEGER NOT NULL,
                    sourceUriString TEXT,
                    stagingZipSha256 TEXT,
                    stagingZipLength INTEGER,
                    parsedEntriesCount INTEGER,
                    failureReason TEXT
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    fun createJob(
        identity: ImportJobIdentity,
        sourceUriString: String? = null
    ): ImportJobRecord {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("importJobId", identity.importJobId)
            put("ownerUid", identity.owner.uid)
            put("ownerSessionId", identity.owner.sessionId)
            put("ownerGeneration", identity.owner.generation)
            put("ownerProcessId", identity.owner.processId)
            put("stagingDirId", identity.stagingDirId)
            put("state", ImportJobState.CREATED.name)
            put("revision", 1L)
            put("sourceUriString", sourceUriString)
            putNull("stagingZipSha256")
            putNull("stagingZipLength")
            putNull("parsedEntriesCount")
            putNull("failureReason")
        }
        val inserted = db.insertWithOnConflict("import_jobs", null, values, SQLiteDatabase.CONFLICT_ABORT)
        check(inserted != -1L) { "IMPORT_JOB_ALREADY_EXISTS" }
        return ImportJobRecord(
            identity = identity,
            checkpoint = ImportJobCheckpoint(ImportJobState.CREATED, 1L, identity.owner),
            sourceUriString = sourceUriString,
            stagingZipSha256 = null,
            stagingZipLength = null,
            parsedEntriesCount = null,
            failureReason = null
        )
    }

    fun read(importJobId: String): ImportJobRecord {
        val db = helper.readableDatabase
        val cursor = db.rawQuery(
            """
            SELECT importJobId, ownerUid, ownerSessionId, ownerGeneration, ownerProcessId,
                   stagingDirId, state, revision, sourceUriString, stagingZipSha256,
                   stagingZipLength, parsedEntriesCount, failureReason
            FROM import_jobs WHERE importJobId = ?
            """.trimIndent(),
            arrayOf(importJobId)
        )
        return cursor.use { c ->
            check(c.moveToFirst()) { "IMPORT_JOB_NOT_FOUND: $importJobId" }
            val identity = ImportJobIdentity(
                importJobId = c.getString(0),
                owner = ExportSessionEvidence(
                    uid = c.getString(1),
                    sessionId = c.getString(2),
                    generation = c.getString(3),
                    processId = c.getString(4)
                ),
                stagingDirId = c.getString(5)
            )
            val state = ImportJobState.valueOf(c.getString(6))
            val revision = c.getLong(7)
            val sourceUri = if (c.isNull(8)) null else c.getString(8)
            val sha256 = if (c.isNull(9)) null else c.getString(9)
            val length = if (c.isNull(10)) null else c.getLong(10)
            val count = if (c.isNull(11)) null else c.getInt(11)
            val failure = if (c.isNull(12)) null else c.getString(12)
            ImportJobRecord(
                identity = identity,
                checkpoint = ImportJobCheckpoint(state, revision, identity.owner),
                sourceUriString = sourceUri,
                stagingZipSha256 = sha256,
                stagingZipLength = length,
                parsedEntriesCount = count,
                failureReason = failure
            )
        }
    }

    fun transition(
        importJobId: String,
        expectedRevision: Long,
        mutate: (ImportJobRecord) -> ImportJobRecord
    ): ImportJobRecord {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val current = read(importJobId)
            check(current.checkpoint.revision == expectedRevision) { "IMPORT_REVISION_CAS_FAILED" }
            val updated = mutate(current)
            check(updated.checkpoint.revision == expectedRevision + 1) { "INVALID_REVISION_INCREMENT" }
            val values = ContentValues().apply {
                put("state", updated.checkpoint.state.name)
                put("revision", updated.checkpoint.revision)
                if (updated.stagingZipSha256 != null) put("stagingZipSha256", updated.stagingZipSha256)
                if (updated.stagingZipLength != null) put("stagingZipLength", updated.stagingZipLength)
                if (updated.parsedEntriesCount != null) put("parsedEntriesCount", updated.parsedEntriesCount)
                if (updated.failureReason != null) put("failureReason", updated.failureReason)
            }
            val rows = db.update(
                "import_jobs",
                values,
                "importJobId = ? AND revision = ?",
                arrayOf(importJobId, expectedRevision.toString())
            )
            check(rows == 1) { "IMPORT_TRANSITION_FAILED" }
            db.setTransactionSuccessful()
            return updated
        } finally {
            db.endTransaction()
        }
    }

    override fun close() {
        helper.close()
    }

    companion object {
        fun open(context: Context): ImportJobJournal {
            val parent = File(context.noBackupFilesDir, "stage7f-import-journal")
            if (!parent.exists()) check(parent.mkdirs())
            val dbFile = File(parent, "import-journal.db")
            return ImportJobJournal(Helper(context, dbFile))
        }
    }
}

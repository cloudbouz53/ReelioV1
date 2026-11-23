package com.boz.reeliov1.data.management

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File
import java.security.MessageDigest

/** Durable debug-only journal; deliberately has no URI, stream, scheduler or publisher API. */
internal class ExportJobJournal private constructor(
    private val auth: OwnerArchiveAuthenticator,
    private val storage: ExportJobStorage
) : Closeable {
    suspend fun create(): ExportJobRecord = auth.withJournalAuthority {
        storage.create(auth.evidence, System.currentTimeMillis())
    }

    suspend fun read(jobId: String): ExportJobRecord = auth.withJournalAuthority {
        storage.read(auth.evidence.uid, jobId)
    }

    /** CAS revision and original live authority are both required at the commit boundary. */
    suspend fun transition(jobId: String, revision: Long,
                           change: (ExportPublicationCheckpoint) -> ExportPublicationCheckpoint): ExportJobRecord =
        auth.withJournalAuthority {
            storage.change(auth.evidence, jobId, revision, System.currentTimeMillis()) { old ->
                change(old).also { next ->
                    check(next.state != ExportPublicationState.VERIFIED_PRIVATE) { "ARCHIVE_COORDINATOR_REQUIRED" }
                    next.commitment?.let { check(it.ownerEvidenceId == auth.bindingId) { "ARCHIVE_OWNER_MISMATCH" } }
                }
            }
        }

    /** Private snapshot coordinator; never enables the normal management export route. */
    suspend fun captureSnapshot(context: Context, jobId: String, revision: Long,
                                media: com.boz.reeliov1.data.sync.CloudMediaFetcher? = null,
                                exportLog: ExportLog = ExportLog.None,
                                onMediaNotIncluded: (Int) -> Unit = {},
                                onPhase: suspend (String) -> Unit = {}): PrivateRoomSnapshot =
        PrivateRoomSnapshotCapture.capture(context, auth, this, jobId, revision, media, exportLog, onMediaNotIncluded, onPhase)

    suspend fun prepareArchive(context: Context, jobId: String, revision: Long,
                               onPhase: suspend (String) -> Unit = {}): ExportJobRecord =
        PortableRoomZip.prepare(context, auth, this, jobId, revision, onPhase)

    /** Revalidate the exact private source before confirmation/result; never opens a destination. */
    suspend fun revalidateArchive(context: Context, jobId: String, revision: Long): ExportJobRecord =
        auth.withJournalAuthority {
            val record = storage.read(auth.evidence.uid, jobId)
            val checkpoint = record.checkpoint
            checkpoint.requireSession(auth.evidence)
            check(record.history.none { it.recovered } && checkpoint.revision == revision)
            check(checkpoint.state in setOf(ExportPublicationState.VERIFIED_PRIVATE, ExportPublicationState.PICKER_OUTSTANDING))
            val commitment = checkNotNull(checkpoint.commitment)
            check(commitment.ownerEvidenceId == auth.bindingId &&
                auth.verifyOwnerCommitmentBlocking(checkpoint.identity, commitment, storage.archiveTag(auth.evidence.uid, jobId)))
            val root = File(context.noBackupFilesDir, "stage7c-archives").canonicalFile
            val archive = File(File(root, checkpoint.identity.privateArchiveId), "archive.zip").canonicalFile
            check(archive.parentFile?.parentFile == root && archive.isFile)
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var length = 0L
            archive.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    length += count
                    check(length <= commitment.length)
                    digest.update(buffer, 0, count)
                }
            }
            check(length == commitment.length && digest.digest().joinToString("") { "%02x".format(it) } == commitment.sha256)
            record
        }

    internal suspend fun sealArchive(jobId: String, revision: Long, commitment: ExportArchiveCommitment, tag: String,
                                     manifestBytes: Long, manifestSha256: String): ExportJobRecord {
        val identity = read(jobId).checkpoint.identity
        check(auth.verifyOwnerCommitment(identity, commitment, tag)) { "ARCHIVE_AUTHENTICATION_FAILED" }
        return auth.withJournalAuthority { storage.sealArchive(auth.evidence, jobId, revision, commitment, tag, manifestBytes, manifestSha256) }
    }

    internal suspend fun sealSnapshot(jobId: String, revision: Long, evidence: String): ExportJobRecord =
        auth.withJournalAuthority { storage.sealSnapshot(auth.evidence, jobId, revision, evidence) }

    internal suspend fun snapshotEvidence(jobId: String): String = auth.withJournalAuthority {
        val job = storage.read(auth.evidence.uid, jobId)
        job.checkpoint.requireSession(auth.evidence)
        check(job.history.none { it.recovered } && job.checkpoint.state == ExportPublicationState.BUILDING) { "SNAPSHOT_NOT_READY" }
        storage.snapshotEvidence(auth.evidence.uid, jobId)
    }

    internal suspend fun archiveTag(jobId: String): String = auth.withJournalAuthority {
        val job = storage.read(auth.evidence.uid, jobId)
        job.checkpoint.requireSession(auth.evidence)
        storage.archiveTag(auth.evidence.uid, jobId)
    }

    override fun close() = storage.close()

    companion object {
        suspend fun open(context: Context, auth: OwnerArchiveAuthenticator): ExportJobJournal = auth.withJournalAuthority {
            val hash = MessageDigest.getInstance("SHA-256").digest(auth.evidence.uid.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val root = File(context.noBackupFilesDir, "stage7c-export-jobs")
            check(root.isDirectory || root.mkdirs()) { "EXPORT_JOURNAL_STORAGE_FAILURE" }
            val storage = ExportJobStorage(File(root, "$hash.db"))
            try {
                storage.recover(auth.evidence, System.currentTimeMillis())
                ExportJobJournal(auth, storage)
            } catch (failure: Throwable) {
                storage.close(); throw failure
            }
        }
    }
}

/** SQLite FULL synchronous rollback journal: record and complete history commit in one transaction.
 * Internal storage is not an authentication surface; only ExportJobJournal accepts live authority.
 * No destructive corruption recovery, migration fallback, retry, or replacement of an existing row.
 */
internal class ExportJobStorage(file: File) : Closeable {
    private val existed = file.exists()
    private val db = SQLiteDatabase.openOrCreateDatabase(file.path, null) {
        // Android's default corruption handler can delete a DB. Never discard journal evidence.
        throw android.database.sqlite.SQLiteDatabaseCorruptException("CORRUPT_EXPORT_JOURNAL")
    }.apply {
        try {
            rawQuery("PRAGMA journal_mode=DELETE", null).use {
                check(it.moveToFirst() && it.getString(0) == "delete")
            }
            execSQL("PRAGMA synchronous=FULL")
            if (version == 0) {
                check(!existed) { "AMBIGUOUS_EXPORT_JOURNAL_BOOTSTRAP" }
                beginTransaction()
                try {
                    execSQL("CREATE TABLE jobs (id TEXT PRIMARY KEY NOT NULL, owner TEXT NOT NULL, record BLOB NOT NULL)")
                    version = 1
                    setTransactionSuccessful()
                } finally { endTransaction() }
            }
            if (version == 1) {
                beginTransaction()
                try {
                    execSQL("CREATE TABLE snapshots (jobId TEXT PRIMARY KEY NOT NULL, owner TEXT NOT NULL, evidence TEXT NOT NULL)")
                    version = 2
                    setTransactionSuccessful()
                } finally { endTransaction() }
            }
            if (version == 2) {
                beginTransaction()
                try {
                    execSQL("CREATE TABLE archives (jobId TEXT PRIMARY KEY NOT NULL, owner TEXT NOT NULL, tag TEXT NOT NULL, manifestBytes INTEGER NOT NULL, manifestSha256 TEXT NOT NULL)")
                    version = 3
                    setTransactionSuccessful()
                } finally { endTransaction() }
            }
            check(version == 3) { "UNSUPPORTED_EXPORT_JOURNAL" }
            rawQuery("PRAGMA quick_check", null).use {
                check(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()) { "CORRUPT_EXPORT_JOURNAL" }
            }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    private fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try { return block().also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }

    fun create(owner: ExportSessionEvidence, at: Long): ExportJobRecord = transaction {
        val record = ExportJobRecord.create(owner, at)
        db.execSQL("INSERT INTO jobs(id, owner, record) VALUES (?, ?, ?)", arrayOf(record.checkpoint.identity.jobId, owner.uid, record.encode()))
        record
    }

    fun read(owner: String, id: String): ExportJobRecord = db.rawQuery("SELECT owner, record FROM jobs WHERE id = ?", arrayOf(id)).use {
        check(it.moveToFirst() && it.getString(0) == owner) { "EXPORT_JOB_NOT_FOUND" }
        val record = ExportJobRecord.decode(it.getBlob(1))
        check(record.checkpoint.identity.jobId == id && record.checkpoint.identity.owner.uid == owner) { "AMBIGUOUS_EXPORT_JOB" }
        check(!it.moveToNext())
        record
    }

    fun change(owner: ExportSessionEvidence, id: String, revision: Long, at: Long,
               change: (ExportPublicationCheckpoint) -> ExportPublicationCheckpoint): ExportJobRecord = transaction {
        val old = read(owner.uid, id)
        val next = old.advance(revision, owner, maxOf(at, old.updatedAt), change)
        persist(next)
        next
    }

    fun sealSnapshot(owner: ExportSessionEvidence, id: String, revision: Long, evidence: String): ExportJobRecord = transaction {
        check(evidence.toByteArray(Charsets.UTF_8).size in 1..4096) { "SNAPSHOT_EVIDENCE_LIMIT" }
        val old = read(owner.uid, id)
        val next = old.advance(revision, owner, maxOf(System.currentTimeMillis(), old.updatedAt)) {
            it.advancePrivate(ExportPublicationState.BUILDING, owner)
        }
        db.execSQL("INSERT INTO snapshots(jobId, owner, evidence) VALUES (?, ?, ?)", arrayOf(id, owner.uid, evidence))
        persist(next)
        next
    }

    fun sealArchive(owner: ExportSessionEvidence, id: String, revision: Long,
                    commitment: ExportArchiveCommitment, tag: String, manifestBytes: Long, manifestSha256: String): ExportJobRecord = transaction {
        check(tag.matches(Regex("[0-9a-f]{64}")) && manifestSha256.matches(Regex("[0-9a-f]{64}")) && manifestBytes in 1..131072)
        val old = read(owner.uid, id)
        val next = old.advance(revision, owner, maxOf(System.currentTimeMillis(), old.updatedAt)) { it.verified(commitment, owner) }
        db.execSQL("INSERT INTO archives(jobId, owner, tag, manifestBytes, manifestSha256) VALUES (?, ?, ?, ?, ?)",
            arrayOf<Any>(id, owner.uid, tag, manifestBytes, manifestSha256))
        persist(next)
        next
    }

    fun archiveTag(owner: String, id: String): String =
        db.rawQuery("SELECT tag FROM archives WHERE jobId=? AND owner=?", arrayOf(id, owner)).use {
            check(it.moveToFirst()) { "ARCHIVE_AUTHENTICATION_MISSING" }
            val tag = it.getString(0)
            check(!it.moveToNext()) { "AMBIGUOUS_ARCHIVE_AUTHENTICATION" }
            tag
        }

    fun snapshotEvidence(owner: String, id: String): String =
        db.rawQuery("SELECT evidence FROM snapshots WHERE jobId=? AND owner=?", arrayOf(id, owner)).use {
            check(it.moveToFirst()) { "SNAPSHOT_CHECKPOINT_MISSING" }
            it.getString(0).also { _ -> check(!it.moveToNext()) }
        }

    /** Recover mismatched original sessions/processes only; never acquires publication authority. */
    fun recover(current: ExportSessionEvidence, at: Long): List<ExportJobRecord> = transaction {
        val ids = db.rawQuery("SELECT id FROM jobs WHERE owner = ?", arrayOf(current.uid)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        ids.map { id ->
            val old = read(current.uid, id)
            if (old.checkpoint.identity.owner == current) old else old.recover(maxOf(at, old.updatedAt)).also(::persist)
        }
    }

    private fun persist(record: ExportJobRecord) {
        db.execSQL("UPDATE jobs SET record = ? WHERE id = ? AND owner = ?", arrayOf(record.encode(), record.checkpoint.identity.jobId, record.checkpoint.identity.owner.uid))
    }
    override fun close() = db.close()
}

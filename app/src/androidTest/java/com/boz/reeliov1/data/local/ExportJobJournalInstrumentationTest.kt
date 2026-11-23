package com.boz.reeliov1.data.local

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import com.boz.reeliov1.data.management.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Callable

class ExportJobJournalInstrumentationTest {
    private val owner = ExportSessionEvidence("synthetic-owner", "session", "generation", "process")
    private fun path(): File = File(ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir, "journal-test-${UUID.randomUUID()}.db")

    @Test fun upgradesVersionOneWithoutReplacingJournalHistory() {
        val file = path()
        val record = ExportJobRecord.create(owner, 100)
        try {
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE jobs (id TEXT PRIMARY KEY NOT NULL, owner TEXT NOT NULL, record BLOB NOT NULL)")
                db.execSQL("INSERT INTO jobs VALUES (?, ?, ?)", arrayOf(record.checkpoint.identity.jobId, owner.uid, record.encode()))
                db.version = 1
            }
            ExportJobStorage(file).use { db ->
                assertEquals(record, db.read(owner.uid, record.checkpoint.identity.jobId))
                assertThrows(IllegalStateException::class.java) { db.snapshotEvidence(owner.uid, record.checkpoint.identity.jobId) }
            }
        } finally { android.database.sqlite.SQLiteDatabase.deleteDatabase(file) }
    }

    @Test fun snapshotEvidenceAndBuildingTransitionCommitTogetherAndCannotReplay() {
        val file = path()
        try {
            ExportJobStorage(file).use { db ->
                val job = db.create(owner, 100); val id = job.checkpoint.identity.jobId
                db.change(owner, id, 0, 101) { it.advancePrivate(ExportPublicationState.SNAPSHOTTING, owner) }
                assertThrows(IllegalStateException::class.java) { db.sealSnapshot(owner, id, 0, "checkpoint") }
                assertThrows(IllegalStateException::class.java) { db.snapshotEvidence(owner.uid, id) }
                val sealed = db.sealSnapshot(owner, id, 1, "checkpoint")
                assertEquals(ExportPublicationState.BUILDING, sealed.checkpoint.state)
                assertEquals("checkpoint", db.snapshotEvidence(owner.uid, id))
                assertThrows(IllegalStateException::class.java) { db.sealSnapshot(owner, id, 1, "replacement") }
                assertEquals("checkpoint", db.snapshotEvidence(owner.uid, id))
            }
        } finally { android.database.sqlite.SQLiteDatabase.deleteDatabase(file) }
    }

    @Test fun persistsAndRecoveryRevokesPublicationAuthority() {
        val file = path()
        try {
            val first = ExportJobStorage(file)
            val job = first.create(owner, 100)
            first.close()
            ExportJobStorage(file).use { db ->
                assertEquals(job, db.read(owner.uid, job.checkpoint.identity.jobId))
                val recovered = db.recover(owner.copy(processId = "replacement"), 101).single()
                assertEquals(ExportPublicationState.ABORTED_PRIVATE, recovered.checkpoint.state)
                assertThrows(IllegalStateException::class.java) { db.change(owner, job.checkpoint.identity.jobId, 1, 102) { it.advancePrivate(ExportPublicationState.SNAPSHOTTING, owner) } }
                assertThrows(IllegalStateException::class.java) { db.read("different-owner", job.checkpoint.identity.jobId) }
            }
        } finally { android.database.sqlite.SQLiteDatabase.deleteDatabase(file) }
    }

    @Test fun concurrentCompareAndSetHasOneWinner() {
        val file = path(); val pool = Executors.newFixedThreadPool(2)
        try {
            ExportJobStorage(file).use { db ->
                val job = db.create(owner, 100); val id = job.checkpoint.identity.jobId
                val results = pool.invokeAll((1..2).map { Callable {
                    runCatching { db.change(owner, id, 0, 101) { it.advancePrivate(ExportPublicationState.SNAPSHOTTING, owner) } }.isSuccess
                } }).map { it.get() }
                assertEquals(1, results.count { it })
                assertEquals(1L, db.read(owner.uid, id).checkpoint.revision)
            }
        } finally { pool.shutdownNow(); android.database.sqlite.SQLiteDatabase.deleteDatabase(file) }
    }

    @Test fun ambiguousBootstrapAndDamagedDatabaseAreNeverRecreated() {
        val file = path()
        try {
            file.writeBytes(byteArrayOf())
            assertThrows(Exception::class.java) { ExportJobStorage(file) }
            assertTrue(file.exists())
            file.writeBytes(ByteArray(8192) { 42 })
            val damaged = file.readBytes()
            assertThrows(Exception::class.java) { ExportJobStorage(file) }
            assertArrayEquals(damaged, file.readBytes())
        } finally { android.database.sqlite.SQLiteDatabase.deleteDatabase(file) }
    }

    @Test fun failedMutationLeavesPersistedHistoryUntouched() {
        val file = path()
        try {
            ExportJobStorage(file).use { db ->
                val original = db.create(owner, 100)
                val id = original.checkpoint.identity.jobId
                assertThrows(java.io.IOException::class.java) { db.change(owner, id, 0, 101) { throw java.io.IOException("injected interruption") } }
                assertEquals(original, db.read(owner.uid, id))
            }
            ExportJobStorage(file).use { db -> assertEquals(0L, db.recover(owner, 101).single().checkpoint.revision) }
        } finally { android.database.sqlite.SQLiteDatabase.deleteDatabase(file) }
    }

    @Test fun interruptedTransactionRollsBackAndCorruptionFailsClosed() {
        val file = path()
        try {
            var id: String
            ExportJobStorage(file).use { db ->
                id = db.create(owner, 100).checkpoint.identity.jobId
            }
            val raw = android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null, 0)
            raw.beginTransaction()
            raw.execSQL("UPDATE jobs SET record = ? WHERE id = ?", arrayOf(byteArrayOf(1, 2), id))
            raw.endTransaction() // no successful marker: simulates interrupted commit
            raw.close()
            ExportJobStorage(file).use { assertEquals(0L, it.read(owner.uid, id).checkpoint.revision) }
            android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null, 0).use {
                it.execSQL("UPDATE jobs SET record = ? WHERE id = ?", arrayOf(byteArrayOf(1, 2), id))
            }
            ExportJobStorage(file).use { db -> assertThrows(Exception::class.java) { db.read(owner.uid, id) } }
        } finally { android.database.sqlite.SQLiteDatabase.deleteDatabase(file) }
    }
}

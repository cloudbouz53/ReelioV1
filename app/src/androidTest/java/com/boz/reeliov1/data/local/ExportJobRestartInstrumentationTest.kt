package com.boz.reeliov1.data.local

import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Invoked in two separate processes by the acceptance commands, with force-stop during seed. */
class ExportJobRestartInstrumentationTest {
    @Test fun forceStopRollsBackInterruptedWriteAndRevokesOldJob() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("exportJobRestartPhase") != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.noBackupFilesDir, "exportjob-restart-test.db")
        val marker = File(context.noBackupFilesDir, "exportjob-restart-test-ready")
        val owner = ExportSessionEvidence("synthetic-restart-owner", "original-session", "original-generation", FirebaseSyncStore.PROCESS)
        when (args.getString("exportJobRestartPhase")) {
            "seed" -> {
                check(!file.exists() && !marker.exists()) { "RESTART_FIXTURE_ALREADY_EXISTS" }
                val record = ExportJobStorage(file).use { db ->
                    var r = db.create(owner, 100)
                    val id = r.checkpoint.identity.jobId
                    for (state in listOf(ExportPublicationState.SNAPSHOTTING, ExportPublicationState.BUILDING, ExportPublicationState.VERIFYING)) {
                        r = db.change(owner, id, r.checkpoint.revision, 100) { it.advancePrivate(state, owner) }
                    }
                    r = db.change(owner, id, 3, 100) { it.verified(ExportArchiveCommitment(12, "a".repeat(64), "synthetic-binding"), owner) }
                    r = db.change(owner, id, r.checkpoint.revision, 100) { it.confirm(owner) }
                    r = db.change(owner, id, r.checkpoint.revision, 100) { it.receive(it.pickerTicket(), owner) }
                    db.change(owner, id, r.checkpoint.revision, 100) { it.advanceExternal(ExportPublicationState.OPENING_DESTINATION, owner) }
                }
                val raw = SQLiteDatabase.openDatabase(file.path, null, 0)
                raw.beginTransaction()
                raw.execSQL("UPDATE jobs SET record = ?", arrayOf(byteArrayOf(1, 2, 3)))
                java.io.FileOutputStream(marker).use { it.write(record.checkpoint.identity.jobId.toByteArray()); it.fd.sync() }
                // Harness must force-stop us while this SQLite transaction is uncommitted.
                Thread.sleep(120_000)
                raw.endTransaction(); raw.close()
                fail("Harness did not kill seed process")
            }
            "restore" -> {
                val id = marker.readText()
                ExportJobStorage(file).use { db ->
                    val original = db.read(owner.uid, id)
                    assertNotEquals(owner.processId, original.checkpoint.identity.owner.processId)
                    assertEquals(7L, original.checkpoint.revision)
                    val recovered = db.recover(owner, 101).single()
                    assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, recovered.checkpoint.state)
                    assertEquals(ExportExternalEffect.OUTPUT_UNCERTAIN, recovered.externalEffect)
                    assertThrows(IllegalStateException::class.java) { db.change(owner, id, 8, 102) { it.confirm(owner) } }
                }
                assertTrue(marker.delete())
                assertTrue(SQLiteDatabase.deleteDatabase(file))
            }
            else -> error("UNKNOWN_RESTART_PHASE")
        }
    }
}

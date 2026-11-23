package com.boz.reeliov1.data.local

import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

/** Host force-stops the seed once its synced marker exists; seed is intentionally terminated. */
class PrivateSnapshotRestartInstrumentationTest {
    @Test fun interruptedSnapshotNeverResumesAcrossActualProcessDeath(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stage5Emulators") == "true")
        val phase = args.getString("snapshotRestartPhase")
        assumeTrue(phase in listOf("seed", "restore"))
        val point = args.getString("snapshotKillPoint") ?: "PROJECTED"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val marker = File(context.noBackupFilesDir, "snapshot-restart-test")
        fun archiveEvidence(): Map<String, String> = File(context.noBackupFilesDir, "stage7c-archives")
            .walkTopDown().filter { it.isFile }.associate {
                it.relativeTo(context.noBackupFilesDir).path to PortableRoomProjection.digest(it.readBytes())
            }
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        if (phase == "seed") runtime.signOut()
        val session = runtime.start()
        val auth = OwnerArchiveAuthenticator.capture(context, runtime, session)
        val journal = ExportJobJournal.open(context, auth)
        if (phase == "seed") {
            val zipPoint = point in setOf("ZIP_CLOSED", "VERIFYING_ZIP", "VERIFYING_CHUNK", "VERIFIED_BYTES", "ARCHIVE_SEALED")
            if (point == "FILE_COPIED" || point == "SEALED" || zipPoint) PrivateRoomSnapshotInstrumentationTest().completed(runtime, session)
            val job = journal.create()
            delay(2000) // Isolate snapshot interruption from asynchronous SDK credential persistence.
            suspend fun ready() {
                val json = JSONObject().put("jobId", job.checkpoint.identity.jobId).put("uid", session.uid)
                    .put("generation", session.generation).put("process", FirebaseSyncStore.PROCESS)
                    .put("archiveEvidence", JSONObject(archiveEvidence())).toString()
                FileOutputStream(marker).use { it.write(json.toByteArray()); it.fd.sync() }
                awaitCancellation()
            }
            journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) { if (it == point) ready() }
            if (zipPoint) {
                journal.prepareArchive(context, job.checkpoint.identity.jobId, 2) { if (it == point) ready() }
                check(point == "ARCHIVE_SEALED")
            } else check(point == "SEALED")
            ready()
        } else {
            try {
                val old = JSONObject(marker.readText())
                assertEquals(old.getString("uid"), session.uid)
                assertNotEquals(old.getString("generation"), session.generation)
                assertNotEquals(old.getString("process"), FirebaseSyncStore.PROCESS)
                val retained = old.getJSONObject("archiveEvidence")
                val expected = retained.keys().asSequence().associateWith { retained.getString(it) }
                assertEquals("Restart must retain private evidence without automatic retry", expected, archiveEvidence())
                val id = old.getString("jobId")
                val record = journal.read(id)
                assertEquals(ExportPublicationState.ABORTED_PRIVATE, record.checkpoint.state)
                assertTrue(record.history.last().recovered)
                var rejected = false
                try { PrivateRoomSnapshotCapture.inspect(context, auth, journal, id) } catch (_: Exception) { rejected = true }
                assertTrue(rejected)
                rejected = false
                try { journal.prepareArchive(context, id, record.checkpoint.revision) } catch (_: Exception) { rejected = true }
                assertTrue(rejected)
                assertTrue(session.db.firebaseSyncDao().operations(session.uid).isEmpty())
                assertEquals("Rejected recovery must not delete protected archive bytes", expected, archiveEvidence())
                assertEquals(record, journal.read(id))
            } finally { marker.delete(); journal.close(); runtime.signOut(); runtime.shutdown() }
        }
    }
}

package com.boz.reeliov1.data.sync

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.local.FirebaseLibraryRouter
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.processing.CompletedReelStore
import com.boz.reeliov1.data.processing.RemoteProcessingRepository
import com.boz.reeliov1.data.processing.RoomCompletionHandoff
import com.boz.reeliov1.data.processing.RoomCompletionSink
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertNotNull
import com.boz.reeliov1.data.local.LibraryRepositoryProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Clear data across two installations, run after the X06 phases by `firebase/run-two-installation-tests.sh`
 * on the same run id and uid: A clears, B converges to an empty library, and later pulls repopulate nothing.
 */
@RunWith(AndroidJUnit4::class)
class ClearTwoInstallationInstrumentationTest {
    private fun <T> DataResult<T>.ok(): T = (this as DataResult.Success).value
    private fun importedReel(run: String) = java.util.UUID.nameUUIDFromBytes("reel-$run".toByteArray()).toString()
    private fun importedCategory(run: String) = "import-cat-$run"
    private fun importedNote(run: String) = java.util.UUID.nameUUIDFromBytes("note-$run".toByteArray()).toString()
    private val empty = FirebaseLibraryRouter.ClearOutcome(0, 0, 0)

    @Test fun clearPhases(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stage5TwoInstallations") == "true")
        val phase = requireNotNull(args.getString("phase"))
        val run = requireNotNull(args.getString("runId")).also { require(it.matches(Regex("[a-z0-9-]{1,60}"))) }
        val uid = "two-install-$run"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        val s = runtime.start()
        assertEquals(uid, s.uid)
        val repository = LibraryRepositoryProvider.create(context.applicationContext as Application) as FirebaseLibraryRouter
        val dao = s.db.firebaseSyncDao()
        try {
            when (phase) {
                "x06-clear-a" -> {
                    runtime.run(s)
                    val outcome = repository.clearLibrary().ok()
                    assertEquals("clear must leave nothing live: $outcome", 0, outcome.remaining)
                    var rounds = 0; var more = runtime.run(s)
                    while (more && rounds < 10) { rounds++; more = runtime.run(s) }
                    println("CLEAR_A_ROUNDS=$rounds remaining=$more")
                    assertEquals(empty, repository.clearLibrary().ok())
                }
                "x06-clear-b", "x06-clear-final" -> {
                    // Pull the other device's deletions (several rounds, so a late echo would show), then prove
                    // the library is empty and that a further pull does not bring anything back.
                    repeat(3) { runtime.run(s) }
                    assertEquals("the cleared library must be empty here", empty, repository.clearLibrary().ok())
                    repeat(2) { runtime.run(s) }
                    assertEquals("a later pull must not repopulate", empty, repository.clearLibrary().ok())
                    assertTrue(dao.readBases(uid).none { it.kind == "reels" && !it.deleted })
                }
                "x06-import-a" -> {
                    // Restore a small archive on A through the real importer, then publish it.
                    val work = File(context.cacheDir, "x06-import-$run").also { it.mkdirs() }
                    val video = File(work, "v.mp4").also { it.writeBytes(byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112, 105, 115, 111, 109, 1, 2, 3)) }
                    val reelId = importedReel(run)
                    val lang = JSONObject().put("title", "T").put("explanation", "e").put("summary", "s")
                        .put("key_points", JSONArray().put("k")).put("tags", JSONArray())
                    val archive = ArchiveContents(
                        reels = listOf(ArchiveReel(reelId, "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "YOUTUBE", "dQw4w9WgXcQ",
                            "youtube:dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "video", JSONObject().put("title", "Imported"),
                            JSONObject().put("text", "hello").put("language", "en").put("segments", JSONArray())
                                .put("started_at", "2026-01-01T00:00:00Z").put("completed_at", "2026-01-01T00:00:05Z"),
                            JSONObject().put("groq_model", "m").put("started_at", "2026-01-01T00:00:00Z")
                                .put("completed_at", "2026-01-01T00:00:09Z").put("ar", lang).put("en", lang), video, null)),
                        categories = listOf(ArchiveCategory(importedCategory(run), "Imported")),
                        notes = listOf(ArchiveNote(importedNote(run), reelId, "imported note")),
                        memberships = listOf(ArchiveMembership(reelId, importedCategory(run))))
                    val handoff = RoomCompletionHandoff { runtime }
                    val completed = CompletedReelStore(File(context.noBackupFilesDir, "stage6-completed"))
                    val processing = RemoteProcessingRepository(completed = completed, completionHandoff = handoff,
                        mediaChannels = MediaChannels(File(context.noBackupFilesDir, "cloud-media")),
                        completionSink = RoomCompletionSink(handoff), log = {})
                    val ports = RoomImportPorts({ runtime }, repository, completed, handoff, processing, File(work, "stage").also { it.mkdirs() })
                    val summary = RoomBackupImporter(ports).import(archive)
                    assertEquals(summary.toString(), 0, summary.failed)
                    var rounds = 0; var more = runtime.run(s)
                    while (more && rounds < 10) { rounds++; more = runtime.run(s) }
                    assertEquals(1L, dao.base(uid, "categories", importedCategory(run))!!.revision)
                    // The reel's own publication (knowledge + media) belongs to the Worker tier, exactly as for any newly
                    // processed reel; here we prove the import left it live with its membership and note intact and queued.
                    assertNotNull(s.db.libraryDao().reel(uid, importedReel(run))?.takeIf { it.deletedAtMs == null })
                    assertEquals(importedCategory(run), (repository.loadMembership(importedReel(run)) as DataResult.Success).value)
                    assertTrue("imported note is present",
                        (repository.loadReel(importedReel(run)) as DataResult.Success).value.notes.any { it.text == "imported note" })
                    work.deleteRecursively()
                }
                "x06-import-b" -> {
                    repeat(4) { runtime.run(s) }
                    assertEquals("Imported", (repository.loadCategory(importedCategory(run)) as DataResult.Success).value.name)
                }
                else -> error("UNKNOWN_PHASE")
            }
            println("APPLICATION_TWO_INSTALLATION_PHASE_PASSED=$phase")
        } finally { LibraryRepositoryProvider.deactivateRoom(); runtime.shutdown() }
    }
}

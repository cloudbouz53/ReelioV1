package com.boz.reeliov1.data.management

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.local.*
import com.boz.reeliov1.data.processing.CompletedReelStore
import com.boz.reeliov1.data.processing.RemoteProcessingRepository
import com.boz.reeliov1.data.processing.RoomCompletionHandoff
import com.boz.reeliov1.data.processing.RoomCompletionSink
import com.boz.reeliov1.data.sync.MediaChannels
import com.boz.reeliov1.data.sync.SyncRuntime
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Import through the real completion pipeline and router, against an isolated Room database (no network, no emulator). */
@RunWith(AndroidJUnit4::class)
class RoomBackupImportInstrumentationTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private class GuardedRuntime(private val active: LocalSessionAdmission.Session) : SyncRuntime {
        override val session: StateFlow<LocalSessionAdmission.Session?> = MutableStateFlow(active)
        override suspend fun <T> access(s: LocalSessionAdmission.Session, block: suspend () -> T): T = s.store.guarded { block() }
        override fun schedule(s: LocalSessionAdmission.Session, periodic: Boolean) = Unit
        override suspend fun start(): LocalSessionAdmission.Session = active
        override suspend fun foreground(started: Boolean) = Unit
        override suspend fun deactivate() = Unit
    }

    private inner class Fixture(val work: File) {
        val db = ReelioDatabase.createCloud(app, File(work, "import.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"
        private val generation = UUID.randomUUID().toString()
        val runtime: SyncRuntime
        val router: FirebaseLibraryRouter
        val channelsRoot = File(work, "channels")
        val ports: RoomImportPorts
        init {
            val store = FirebaseSyncStore(db, uid, generation)
            runBlocking { store.activate() }
            runtime = GuardedRuntime(LocalSessionAdmission.Session(uid, generation, store, db))
            router = FirebaseLibraryRouter(runtime)
            val handoff = RoomCompletionHandoff { runtime }
            val completed = CompletedReelStore(File(work, "completed"))
            val repository = RemoteProcessingRepository(
                completed = completed, completionHandoff = handoff, mediaChannels = MediaChannels(channelsRoot),
                completionSink = RoomCompletionSink(handoff), log = {})
            ports = RoomImportPorts({ runtime }, router, completed, handoff, repository, File(work, "stage").also { it.mkdirs() })
        }
    }

    private fun reelRow(id: String, videoName: String?, thumbName: String?) = JSONObject()
        .put("id", id).put("platform", "YOUTUBE").put("platformContentId", "dQw4w9WgXcQ").put("canonicalIdentity", "youtube:dQw4w9WgXcQ")
        .put("contentType", "video").put("originalUrl", "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        .put("canonicalUrl", "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        .put("metadata", JSONObject().put("title", "Imported reel"))
        .put("transcript", JSONObject().put("text", "hello world").put("language", "en").put("segments", JSONArray())
            .put("started_at", "2026-01-01T00:00:00Z").put("completed_at", "2026-01-01T00:00:05Z"))
        .put("content", JSONObject().put("status", "completed").put("groq_model", "m")
            .put("started_at", "2026-01-01T00:00:00Z").put("completed_at", "2026-01-01T00:00:09Z")
            .put("ar", lang("عنوان")).put("en", lang("Title")))
        .put("media", JSONObject().put("video", videoName?.let { "LOCAL:$it" } ?: "MISSING_LOCAL")
            .put("thumbnail", thumbName?.let { "LOCAL:$it" } ?: "MISSING_LOCAL"))
        .put("deletedAtMs", JSONObject.NULL)

    private fun lang(title: String) = JSONObject().put("title", title).put("explanation", "e").put("summary", "s")
        .put("key_points", JSONArray().put("k")).put("tags", JSONArray())

    private val mp4 = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112, 105, 115, 111, 109, 0, 0, 2, 0, 1, 2, 3, 4)

    private fun contents(reelId: String, work: File): ArchiveContents {
        val video = File(work, "v.mp4").also { it.writeBytes(mp4) }
        val row = reelRow(reelId, "content-0", null)
        return ArchiveContents(
            reels = listOf(ArchiveReel(reelId, "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "YOUTUBE", "dQw4w9WgXcQ",
                "youtube:dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "video", row.getJSONObject("metadata"),
                row.getJSONObject("transcript"), row.getJSONObject("content"), video, null)),
            categories = listOf(ArchiveCategory("cat-1", "Restored")),
            notes = listOf(ArchiveNote(UUID.randomUUID().toString(), reelId, "my note")),
            memberships = listOf(ArchiveMembership(reelId, "cat-1")))
    }

    @Test fun importRestoresReelMediaCategoryMembershipAndNote() = runBlocking {
        val work = File(app.cacheDir, "import-${UUID.randomUUID()}").also { it.mkdirs() }
        try {
            val f = Fixture(work)
            val reelId = UUID.randomUUID().toString()
            val summary = RoomBackupImporter(f.ports).import(contents(reelId, work))
            assertEquals(summary.toString(), 0, summary.failed)
            assertEquals(4, summary.imported) // reel + category + membership + note

            val lib = f.db.libraryDao()
            assertNotNull("reel must be live in Room", lib.reel(f.uid, reelId)?.takeIf { it.deletedAtMs == null })
            val reel = (f.router.loadReel(reelId) as DataResult.Success).value
            assertEquals("cat-1", (f.router.loadMembership(reelId) as DataResult.Success).value)
            assertTrue("note restored", reel.notes.any { it.text == "my note" })
            assertTrue("category and note writes are queued for sync",
                f.db.firebaseSyncDao().operations(f.uid).isNotEmpty())
            val adopted = f.channelsRoot.walkTopDown().filter { it.isFile && it.name == "video.bin" }.toList()
            assertEquals("video bytes are adopted for normal media upload", 1, adopted.size)
            assertArrayEquals(mp4, adopted.single().readBytes())

            // Importing the same archive again changes nothing: the reel is live, so it is skipped.
            val again = RoomBackupImporter(f.ports).import(contents(reelId, work))
            assertEquals(again.toString(), 2, again.skipped) // reel and category
            assertEquals(0, again.imported)
        } finally { work.deleteRecursively() }
    }

    @Test fun restoreAfterClearGivesTheTombstonedReelAFreshIdentity() = runBlocking {
        val work = File(app.cacheDir, "import-${UUID.randomUUID()}").also { it.mkdirs() }
        try {
            val f = Fixture(work)
            val reelId = UUID.randomUUID().toString()
            RoomBackupImporter(f.ports).import(contents(reelId, work))
            assertTrue(f.router.clearLibrary() is DataResult.Success)
            assertNotNull(f.db.libraryDao().tombstone(f.uid, EntityTypes.REEL, reelId))

            val summary = RoomBackupImporter(f.ports).import(contents(reelId, work))
            assertEquals(summary.toString(), 0, summary.failed)
            val live = f.db.libraryDao().liveReels(f.uid, 10)
            assertEquals(1, live.size)
            assertNotEquals("the tombstone stays and the restored reel is new", reelId, live.single().id)
            assertNotNull(f.db.libraryDao().tombstone(f.uid, EntityTypes.REEL, reelId))
        } finally { work.deleteRecursively() }
    }
}

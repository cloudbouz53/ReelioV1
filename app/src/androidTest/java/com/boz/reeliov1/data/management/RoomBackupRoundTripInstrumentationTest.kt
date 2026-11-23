package com.boz.reeliov1.data.management

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.LinkDetection
import com.boz.reeliov1.data.library.LinkKind
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.RelatedLink
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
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
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The whole user journey on one isolated Room database: a reel with media, category and note exists,
 * Export writes a verified ZIP, Clear empties the library, Import of that same ZIP restores it, media included.
 */
@RunWith(AndroidJUnit4::class)
class RoomBackupRoundTripInstrumentationTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val created = mutableListOf<Uri>()

    private class GuardedRuntime(private val active: LocalSessionAdmission.Session) : SyncRuntime {
        override val session: StateFlow<LocalSessionAdmission.Session?> = MutableStateFlow(active)
        override suspend fun <T> access(s: LocalSessionAdmission.Session, block: suspend () -> T): T = s.store.guarded { block() }
        override fun schedule(s: LocalSessionAdmission.Session, periodic: Boolean) = Unit
        override suspend fun start(): LocalSessionAdmission.Session = active
        override suspend fun foreground(started: Boolean) = Unit
        override suspend fun deactivate() = Unit
    }

    @Before fun setup() { EmulatorRuntimeLookup.testProject = "reelio-roundtrip-test" }
    @After fun tearDown() {
        EmulatorRuntimeLookup.testProject = null
        created.forEach { runCatching { app.contentResolver.delete(it, null, null) } }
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

    private val links = RelatedLinks(LinkDetection.DONE, listOf(
        RelatedLink("d1", "https://github.com/acme/widget", LinkKind.GITHUB, LinkOrigin.DETECTED, 5L),
        RelatedLink("u1", "https://widget.dev/docs", LinkKind.WEBSITE, LinkOrigin.USER, 9L),
    ))

    private fun contents(reelId: String, work: File): ArchiveContents {
        val video = File(work, "v.mp4").also { it.writeBytes(mp4) }
        val row = reelRow(reelId, "content-0", null)
        return ArchiveContents(
            reels = listOf(ArchiveReel(reelId, "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "YOUTUBE", "dQw4w9WgXcQ",
                "youtube:dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "video", row.getJSONObject("metadata"),
                row.getJSONObject("transcript"), row.getJSONObject("content"), video, null,
                JSONObject(RelatedLinksCodec.encode(links)))),
            categories = listOf(ArchiveCategory("cat-1", "Restored")),
            notes = listOf(ArchiveNote(UUID.randomUUID().toString(), reelId, "my note")),
            memberships = listOf(ArchiveMembership(reelId, "cat-1")))
    }

    @Test fun exportThenClearThenImportRestoresTheLibraryWithMedia(): Unit = runBlocking {
        val work = File(app.cacheDir, "roundtrip-${UUID.randomUUID()}").also { it.mkdirs() }
        val db = ReelioDatabase.createCloud(app, File(work, "rt.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"; val generation = UUID.randomUUID().toString()
        val store = FirebaseSyncStore(db, uid, generation); store.activate()
        val session = LocalSessionAdmission.Session(uid, generation, store, db)
        val runtime = GuardedRuntime(session)
        val router = FirebaseLibraryRouter(runtime)
        val handoff = RoomCompletionHandoff { runtime }
        // The same directories production uses, because export reads them: scope everything to this fixture's uid.
        val completed = CompletedReelStore(File(app.noBackupFilesDir, "stage6-completed"))
        val channels = MediaChannels(File(app.noBackupFilesDir, "cloud-media"))
        val repository = RemoteProcessingRepository(completed = completed, completionHandoff = handoff,
            mediaChannels = channels, completionSink = RoomCompletionSink(handoff), log = {})
        val ports = RoomImportPorts({ runtime }, router, completed, handoff, repository, File(work, "stage").also { it.mkdirs() })
        val controller = LiveRoomExportCoordinator.create(app, runtime, session)
        try {
            // 1. A library with a reel (video bytes), a category, a membership and a note.
            val original = UUID.randomUUID().toString()
            val seeded = RoomBackupImporter(ports).import(contents(original, work))
            assertEquals(seeded.toString(), 0, seeded.failed)

            // 2. Export to a real ContentResolver destination.
            controller.prepare(); controller.confirm()
            val destination = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "reelio-roundtrip-${UUID.randomUUID()}.zip")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
            }.let { checkNotNull(app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, it)).also { uri -> created += uri } }
            controller.receivePickerResult(destination)
            assertEquals(PrivateExportUiStage.VERIFIED_COMPLETION, controller.publish(destination))
            val zip = File(work, "export.zip")
            app.contentResolver.openInputStream(destination)!!.use { i -> zip.outputStream().use { i.copyTo(it) } }
            val exported = RoomArchiveReader.read(zip, File(work, "x").also { it.mkdirs() })
            assertEquals(listOf(original), exported.reels.map { it.id })
            assertNotNull("the exported reel must carry its video from the media channel", exported.reels.single().video)
            assertArrayEquals(mp4, exported.reels.single().video!!.readBytes())
            assertEquals("export carries the related links", links,
                RelatedLinksCodec.decode(exported.reels.single().links.toString()).links)

            // 3. Clear: nothing live remains.
            assertTrue(router.clearLibrary() is DataResult.Success)
            assertTrue(db.libraryDao().liveReels(uid, 10).isEmpty())

            // 4. Import the exported ZIP: the library is back, with a fresh identity for the tombstoned reel.
            val restoredArchive = RoomArchiveReader.read(zip, File(work, "y").also { it.mkdirs() })
            val summary = RoomBackupImporter(ports).import(restoredArchive)
            assertEquals(summary.toString(), 0, summary.failed)
            val live = db.libraryDao().liveReels(uid, 10)
            assertEquals(1, live.size)
            val restored = live.single().id
            assertNotEquals(original, restored)
            // The cleared category is tombstoned, so it comes back under a fresh id with the same name.
            val category = (router.loadMembership(restored) as DataResult.Success).value
            assertNotNull(category); assertNotEquals("cat-1", category)
            assertEquals("Restored", (router.loadCategory(category!!) as DataResult.Success).value.name)
            assertTrue((router.loadReel(restored) as DataResult.Success).value.notes.any { it.text == "my note" })
            assertEquals("detected and user-added links survive in order with their origin", links,
                (router.loadReel(restored) as DataResult.Success).value.links)
            val adopted = File(app.noBackupFilesDir, "cloud-media").walkTopDown()
                .filter { it.isFile && it.name == "video.bin" && it.parentFile.name == restored }.toList()
            assertEquals("restored video bytes are adopted for upload", 1, adopted.size)
            assertArrayEquals(mp4, adopted.single().readBytes())
        } finally { controller.close(); db.close(); work.deleteRecursively() }
    }
}

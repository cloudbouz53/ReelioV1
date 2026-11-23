package com.boz.reeliov1.data.management

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.local.*
import com.boz.reeliov1.data.sync.SyncRuntime
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Full ROOM export (prepare → confirm → picker result → guarded publish → readback) to a real
 * ContentResolver destination, then the written ZIP is read back with the importer's validator.
 * Isolated Room database; no Firebase emulator and no network.
 */
@RunWith(AndroidJUnit4::class)
class RoomExportPublishInstrumentationTest {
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

    @Before fun setup() { EmulatorRuntimeLookup.testProject = "reelio-export-test" }
    @After fun tearDown() {
        EmulatorRuntimeLookup.testProject = null
        created.forEach { runCatching { app.contentResolver.delete(it, null, null) } }
    }

    private fun newDestination(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "reelio-export-${UUID.randomUUID()}.zip")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
        }
        return checkNotNull(app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)).also { created += it }
    }

    @Test fun exportWritesAVerifiedZipThatTheImporterValidatorAccepts(): Unit = runBlocking {
        val db = ReelioDatabase.createCloud(app, File(app.cacheDir, "export-${UUID.randomUUID()}.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"; val generation = UUID.randomUUID().toString()
        val store = FirebaseSyncStore(db, uid, generation); store.activate()
        val session = LocalSessionAdmission.Session(uid, generation, store, db)
        val reelId = UUID.randomUUID().toString()
        db.libraryDao().insertCategory(CategoryEntity("cat-1", uid, "Exported", 1_000, 1_000, null, SyncStates.SYNCED, 0, 1))
        db.libraryDao().insertReel(ReelEntity(reelId, uid, "YOUTUBE", "dQw4w9WgXcQ", "youtube:dQw4w9WgXcQ", "video",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            """{"title":"Exported reel"}""", """{"thumbnail":null,"video":null}""", "null",
            """{"status":"completed","version":1}""", 1, 1, 1_000, 1_000, null, SyncStates.SYNCED, 0, 0))
        db.libraryDao().insertNote(NoteEntity("n-1", reelId, uid, "exported note", 1_000, 1_000, null, SyncStates.SYNCED, 0, 1))

        val controller = LiveRoomExportCoordinator.create(app, GuardedRuntime(session), session)
        try {
            assertEquals(uid, controller.prepare().accountUid)
            assertNotNull(controller.confirm())
            val destination = newDestination()
            controller.receivePickerResult(destination)
            assertEquals(PrivateExportUiStage.VERIFIED_COMPLETION, controller.publish(destination))

            val copy = File(app.cacheDir, "read-back-${UUID.randomUUID()}.zip")
            app.contentResolver.openInputStream(destination)!!.use { input -> copy.outputStream().use { input.copyTo(it) } }
            val staging = File(app.cacheDir, "read-back-staging-${UUID.randomUUID()}").also { it.mkdirs() }
            val contents = RoomArchiveReader.read(copy, staging)
            assertEquals(listOf(reelId), contents.reels.map { it.id })
            assertEquals(listOf("cat-1"), contents.categories.map { it.id })
            assertEquals(listOf("exported note"), contents.notes.map { it.text })
            assertNull("no local media was stored for this reel", contents.reels.single().video)
            copy.delete(); staging.deleteRecursively()
        } finally { controller.close(); db.close() }
    }

    @Test fun cancelledPickerPublishesNothing(): Unit = runBlocking {
        val db = ReelioDatabase.createCloud(app, File(app.cacheDir, "export-${UUID.randomUUID()}.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"; val generation = UUID.randomUUID().toString()
        val store = FirebaseSyncStore(db, uid, generation); store.activate()
        val session = LocalSessionAdmission.Session(uid, generation, store, db)
        val controller = LiveRoomExportCoordinator.create(app, GuardedRuntime(session), session)
        try {
            controller.prepare(); controller.confirm()
            controller.receivePickerResult(null)
            val failure = runCatching { controller.publish(newDestination()) }.exceptionOrNull()
            assertNotNull("publishing after a cancelled picker must be refused", failure)
        } finally { controller.close(); db.close() }
    }
}

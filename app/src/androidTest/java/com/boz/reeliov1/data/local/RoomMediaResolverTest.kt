package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.MediaKind
import com.boz.reeliov1.data.sync.R2ObjectKey
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Owner-resolved thumbnail reads, with no network and no Firebase project in this build.
 *
 * These cover the two states a reel can be in when the details screen opens: bytes still held on
 * this device (a completion that has not uploaded yet), and a verified copy already resolved once
 * (a later view, or a process restart). A Worker fallback cannot run here — the debug build binds no
 * project — so a failure would mean the local-first path is not being taken.
 */
@RunWith(AndroidJUnit4::class)
class RoomMediaResolverTest {
    private val app
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private class Fixture(val db: ReelioDatabase, val session: LocalSessionAdmission.Session, val uid: String)

    private fun fixture(tag: String): Fixture {
        val db = ReelioDatabase.createCloud(
            app, File(app.cacheDir, "resolver-$tag-${UUID.randomUUID()}.db").absolutePath
        )
        val uid = "owner-${UUID.randomUUID()}"
        val generation = UUID.randomUUID().toString()
        return Fixture(db, LocalSessionAdmission.Session(uid, generation, FirebaseSyncStore(db, uid, generation), db), uid)
    }

    private suspend fun insertReel(fixture: Fixture, reelId: String, mediaJson: String) {
        fixture.db.libraryDao().insertReel(
            ReelEntity(
                reelId, fixture.uid, "YOUTUBE", reelId, null, "video",
                "https://example.com/reel", null,
                """{"title":"Saved"}""", mediaJson, "null",
                """{"status":"completed","version":1}""", 1, 1, 1L, 1L, null, SyncStates.SYNCED, 0, 0
            )
        )
    }

    private fun persistedThumbnail(uid: String, objectId: String, size: Long): String =
        """{"thumbnail":{"state":"persisted","source_url":null,"source_expires_at":null,""" +
            """"persistent":{"storage":"r2","bucket":"primary",""" +
            """"object_key":"u/${R2ObjectKey.ownerScopeOf(uid)}/image/$objectId.jpg",""" +
            """"mime_type":"image/jpeg","size_bytes":$size,""" +
            """"persisted_at":"2026-11-15T00:00:00Z","sha256":"$objectId"}},"video":null}"""

    @Test
    fun locallyHeldThumbnailBytesAreServedBeforeAnyUpload() = runBlocking {
        val fixture = fixture("local")
        val reelId = UUID.randomUUID().toString()
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val directory = File(
            File(File(app.noBackupFilesDir, "cloud-media"), R2ObjectKey.ownerScopeOf(fixture.uid)), reelId
        )
        assertTrue(directory.mkdirs())
        File(directory, "thumbnail.bin").writeBytes(bytes)
        File(directory, "media.json").writeText(
            """{"thumbnail":{"mime":"image/jpeg","sha256":"${"d".repeat(64)}","sizeBytes":${bytes.size}}}"""
        )
        insertReel(fixture, reelId, """{"thumbnail":null,"video":null}""")

        val result = RoomMediaResolver(app).resolve(fixture.session, reelId, MediaKind.THUMBNAIL)

        assertTrue("expected the adopted bytes, got $result", result is DataResult.Success)
        assertTrue((result as DataResult.Success).value.url.startsWith("content://"))
    }

    @Test
    fun aPreviouslyResolvedCopyIsServedWithoutANetworkRoundTrip() = runBlocking {
        val fixture = fixture("cache")
        val reelId = UUID.randomUUID().toString()
        val objectId = "c".repeat(64)
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        insertReel(fixture, reelId, persistedThumbnail(fixture.uid, objectId, bytes.size.toLong()))
        File(app.cacheDir, "resolved-media/thumbnail-$reelId-${R2ObjectKey.ownerScopeOf(fixture.uid)}-$objectId").apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }

        // Firebase is unconfigured in this build, so the Worker fallback cannot succeed. A Success
        // therefore proves the cache was read before any authenticated transfer.
        val result = RoomMediaResolver(app).resolve(fixture.session, reelId, MediaKind.THUMBNAIL)

        assertTrue("expected a cached copy, got $result", result is DataResult.Success)
        assertTrue((result as DataResult.Success).value.url.startsWith("content://"))
    }

    @Test
    fun aPersistedReferenceWithNoLocalCopyFailsClosedWithoutAProject() = runBlocking {
        val fixture = fixture("network")
        val reelId = UUID.randomUUID().toString()
        insertReel(fixture, reelId, persistedThumbnail(fixture.uid, "e".repeat(64), 5L))

        val result = RoomMediaResolver(app).resolve(fixture.session, reelId, MediaKind.THUMBNAIL)

        assertEquals(DataResult.Failure(DataFailure.CONFIGURATION), result)
    }
}
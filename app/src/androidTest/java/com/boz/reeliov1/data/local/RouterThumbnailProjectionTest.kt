package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.UNFILED
import com.boz.reeliov1.data.sync.SyncRuntime
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The list card's thumbnail flag.
 *
 * A reel that has both a canonical Room row and a published metadata document renders from the
 * metadata projection (the canonical row is deduplicated out), so the flag cannot be derived from the
 * metadata payload — which carries no media. It must come from the canonical row's media document,
 * which is exactly what the details screen already trusts.
 */
@RunWith(AndroidJUnit4::class)
class RouterThumbnailProjectionTest {
    private val app
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private class FakeRuntime(private val active: LocalSessionAdmission.Session) : SyncRuntime {
        override val session: StateFlow<LocalSessionAdmission.Session?> = MutableStateFlow(active)
        override suspend fun <T> access(s: LocalSessionAdmission.Session, block: suspend () -> T): T = block()
        override fun schedule(s: LocalSessionAdmission.Session, periodic: Boolean) = Unit
        override suspend fun start(): LocalSessionAdmission.Session = active
        override suspend fun foreground(started: Boolean) = Unit
        override suspend fun deactivate() = Unit
    }

    private fun persistedThumbnailMedia(): String =
        """{"thumbnail":{"state":"persisted","source_url":null,"source_expires_at":null,""" +
            """"persistent":{"storage":"r2","bucket":"primary",""" +
            """"object_key":"u/${"a".repeat(32)}/image/${"b".repeat(64)}.jpg",""" +
            """"mime_type":"image/jpeg","size_bytes":1234,""" +
            """"persisted_at":"2026-11-15T00:00:00Z","sha256":"${"b".repeat(64)}"}},"video":null}"""

    @Test fun aMetadataBackedCardAdvertisesTheCanonicalRowsPersistedThumbnail() = runBlocking {
        val db = ReelioDatabase.createCloud(
            app, File(app.cacheDir, "router-thumbnail-${UUID.randomUUID()}.db").absolutePath
        )
        val uid = "owner-${UUID.randomUUID()}"
        val reelId = UUID.randomUUID().toString()
        val generation = UUID.randomUUID().toString()
        val session = LocalSessionAdmission.Session(uid, generation, FirebaseSyncStore(db, uid, generation), db)
        val router = FirebaseLibraryRouter(FakeRuntime(session))

        db.libraryDao().insertReel(
            ReelEntity(
                reelId, uid, "YOUTUBE", reelId, null, "video",
                "https://example.com/reel", null,
                """{"title":"Saved"}""", persistedThumbnailMedia(), "null",
                """{"status":"completed","version":1}""", 1, 1, 1L, 1L, null, SyncStates.SYNCED, 0, 0
            )
        )
        db.firebaseSyncDao().base(
            FirebaseBase(
                uid, "reels", reelId, 1, false,
                """{"title":"Saved","originalUrl":"https://example.com/reel","platform":"youtube"}"""
            )
        )

        val page = (router.libraryReels(UNFILED, "", true, null) as DataResult.Success).value
        val item = page.items.single()
        assertTrue("the persisted thumbnail must reach the list card", item.hasThumbnail)
    }

    @Test fun aReelWithNoMediaDoesNotAdvertiseOne() = runBlocking {
        val db = ReelioDatabase.createCloud(
            app, File(app.cacheDir, "router-nothumb-${UUID.randomUUID()}.db").absolutePath
        )
        val uid = "owner-${UUID.randomUUID()}"
        val reelId = UUID.randomUUID().toString()
        val generation = UUID.randomUUID().toString()
        val session = LocalSessionAdmission.Session(uid, generation, FirebaseSyncStore(db, uid, generation), db)
        val router = FirebaseLibraryRouter(FakeRuntime(session))

        db.libraryDao().insertReel(
            ReelEntity(
                reelId, uid, "YOUTUBE", reelId, null, "video",
                "https://example.com/reel", null,
                """{"title":"Saved"}""", """{"thumbnail":null,"video":null}""", "null",
                """{"status":"completed","version":1}""", 1, 1, 1L, 1L, null, SyncStates.SYNCED, 0, 0
            )
        )
        db.firebaseSyncDao().base(
            FirebaseBase(
                uid, "reels", reelId, 1, false,
                """{"title":"Saved","originalUrl":"https://example.com/reel","platform":"youtube"}"""
            )
        )

        val page = (router.libraryReels(UNFILED, "", true, null) as DataResult.Success).value
        assertFalse("no media must not trigger a resolve", page.items.single().hasThumbnail)
    }

    @Test fun locallyHeldBytesStillAdvertiseAThumbnailBeforeAnyCloudReference() = runBlocking {
        val db = ReelioDatabase.createCloud(
            app, File(app.cacheDir, "router-local-${UUID.randomUUID()}.db").absolutePath
        )
        val uid = "owner-${UUID.randomUUID()}"
        val reelId = UUID.randomUUID().toString()
        val generation = UUID.randomUUID().toString()
        val session = LocalSessionAdmission.Session(uid, generation, FirebaseSyncStore(db, uid, generation), db)
        // The device still holds the bytes (adopted by the completion, not yet uploaded): no persisted
        // reference exists, but the resolver can serve this reel.
        val router = FirebaseLibraryRouter(FakeRuntime(session)) { _, id -> id == reelId }

        db.libraryDao().insertReel(
            ReelEntity(
                reelId, uid, "YOUTUBE", reelId, null, "video",
                "https://example.com/reel", null,
                """{"title":"Saved"}""", """{"thumbnail":null,"video":null}""", "null",
                """{"status":"completed","version":1}""", 1, 1, 1L, 1L, null, SyncStates.LOCAL_ONLY, 0, 0
            )
        )

        val page = (router.libraryReels(UNFILED, "", true, null) as DataResult.Success).value
        assertTrue("locally held media must be offered to the card", page.items.single().hasThumbnail)
    }

    }
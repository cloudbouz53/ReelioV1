package com.boz.reeliov1.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Independent local stores, NOT proof of two authenticated Android installations. */
@RunWith(AndroidJUnit4::class)
class MetadataProjectionInstrumentationTest : RoomTestBase() {
    @Test fun independentStoresRetainMissingContentAndPendingOverlayAcrossOfflineReopen() = runBlocking {
        val first = memoryDb()
        val name = "metadata-projection-${UUID.randomUUID()}.db"
        var second = fileDb(name)
        try {
            val payload = """{"title":"User label","originalUrl":"https://example.com/reel","platform":"youtube"}"""
            val remote = FirebaseBase(U1, "reels", "r", 1, false, payload)
            first.firebaseSyncDao().base(remote)
            second.firebaseSyncDao().base(remote)
            val local = reel("r").copy(transcriptJson = """{"text":"private"}""")
            first.libraryDao().insertReel(local)
            fun projection(base: FirebaseBase, localRows: List<ReelEntity>) =
                MetadataLibraryProjection.project(U1, listOf(base), emptyList(), localRows).single()
            assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement(local.transcriptJson)),
                projection(first.firebaseSyncDao().base(U1, "reels", "r")!!, listOf(local)).local!!.transcript)
            assertEquals(DeviceContent.UnavailableOnThisDevice,
                projection(second.firebaseSyncDao().base(U1, "reels", "r")!!, emptyList()).local!!.transcript)
            val store = FirebaseSyncStore(second, U1, "before-restart")
            store.activate()
            val operation = store.edit("reels", "r", Json.parseToJsonElement(payload).jsonObject)
            val immutable = second.firebaseSyncDao().operation(U1, operation)!!.envelope
            second.close()
            second = fileDb(name)
            // No SDK, network or sync required to read the retained base/overlay after reopening.
            val dao = second.firebaseSyncDao()
            val reopened = MetadataLibraryProjection.project(U1, listOf(dao.base(U1, "reels", "r")!!),
                listOf(dao.draft(U1, "reels", "r")!!)).single()
            assertEquals(DeviceContent.UnavailableOnThisDevice, reopened.local!!.transcript)
            assertEquals("QUEUED", reopened.pendingReason)
            assertEquals(immutable, dao.operation(U1, operation)!!.envelope)
            assertNull(dao.base(U2, "reels", "r"))
            assertTrue(MetadataLibraryProjection.project(U2, listOf(remote), emptyList(), listOf(local)).isEmpty())
            assertEquals(local, first.libraryDao().reel(U1, "r"))
        } finally {
            second.close()
            context.deleteDatabase(name)
        }
    }
}

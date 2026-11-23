package com.boz.reeliov1.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.library.LinkDetection
import com.boz.reeliov1.data.library.LinkKind
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.RelatedLink
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The store write behind `FirebaseLibraryRouter.restoreRelatedLinks`: a full link list applied like a user edit. */
@RunWith(AndroidJUnit4::class)
class RestoredRelatedLinksInstrumentationTest : RoomTestBase() {
    private val restored = RelatedLinks(LinkDetection.DONE, listOf(
        RelatedLink("d1", "https://github.com/acme/widget", LinkKind.GITHUB, LinkOrigin.DETECTED, 5L),
        RelatedLink("u1", "https://widget.dev/docs", LinkKind.WEBSITE, LinkOrigin.USER, 9L),
    ))

    private fun apply(db: ReelioDatabase) = runBlocking {
        store(db).editReelLinks(U1, "restore-1", "r1") { LocalWriteStore.LinkEdit.Apply(restored) }
    }

    @Test fun restoredLinksKeepIdsOriginAndOrderAndBumpRevisionWithAMutationRow() = runBlocking {
        val db = memoryDb(); db.libraryDao().insertReel(reel("r1"))
        val before = db.libraryDao().reel(U1, "r1")!!; val queued = db.syncDao().pendingCount(U1)

        apply(db)

        val after = db.libraryDao().reel(U1, "r1")!!
        assertEquals(restored, RelatedLinksCodec.decode(after.linksJson).links)
        assertTrue(after.revision > before.revision)
        assertEquals(SyncStates.PENDING, after.syncState)
        assertEquals(queued + 1, db.syncDao().pendingCount(U1))
    }

    @Test fun anImportedReelStaysDeviceOnlyAfterTheRestore() = runBlocking {
        val db = memoryDb(); db.libraryDao().insertReel(reel("r1").copy(syncState = SyncStates.IMPORTED))

        apply(db)

        val after = db.libraryDao().reel(U1, "r1")!!
        assertEquals(SyncStates.IMPORTED, after.syncState)
        assertEquals(restored, RelatedLinksCodec.decode(after.linksJson).links)
    }
}

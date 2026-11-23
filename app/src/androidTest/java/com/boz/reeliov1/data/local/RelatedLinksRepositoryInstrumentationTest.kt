package com.boz.reeliov1.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.data.local.importer.LegacyFixtures
import com.boz.reeliov1.data.local.importer.LegacyFixtures.uuid
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RelatedLinksRepositoryInstrumentationTest : RoomTestBase() {
    private fun repo(db: ReelioDatabase) = RoomLibraryRepository(db, store(db), U1, now = { clock++ })
    private fun newReel(n: Int) =
        LegacyFixtures.reel(n, canonical = "https://example.com/c/$n", identity = "youtube:$n").copy(createdAt = null, updatedAt = null, revision = 0)
    private fun <T> DataResult<T>.ok(): T = (this as? DataResult.Success ?: throw AssertionError("expected success but was $this")).value
    private fun LinkEditResult.done(): RelatedLinks = (this as? LinkEditResult.Done ?: throw AssertionError("expected Done but was $this")).links
    private fun pending(db: ReelioDatabase) = runBlocking { db.syncDao().pendingCount(U1) }

    private suspend fun setState(db: ReelioDatabase, id: String, state: String, linksJson: String? = null) {
        val row = db.libraryDao().reel(U1, id)!!
        db.libraryDao().updateReel(row.copy(syncState = state, linksJson = linksJson ?: row.linksJson))
    }

    @Test fun addCommitsLocallyIncrementsRevisionAndQueuesOneMutation() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        setState(db, uuid(1), SyncStates.SYNCED)
        val before = db.libraryDao().reel(U1, uuid(1))!!; val queued = pending(db)
        val links = r.addRelatedLink(uuid(1), "  https://Widget.dev/docs ").done()
        assertEquals(listOf("https://Widget.dev/docs"), links.items.map { it.url })
        assertEquals(LinkOrigin.USER, links.items.single().origin)
        val after = db.libraryDao().reel(U1, uuid(1))!!
        assertTrue(after.revision > before.revision)
        assertEquals(SyncStates.PENDING, after.syncState)
        assertEquals(queued + 1, pending(db))
        assertEquals(links, r.loadReel(uuid(1)).ok().links)
    }

    @Test fun linkEditOnADeviceOnlyReelNeverMakesItEligibleForUpload() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok(); r.saveReel(newReel(2)).ok()
        setState(db, uuid(1), SyncStates.LOCAL_ONLY); setState(db, uuid(2), SyncStates.IMPORTED)
        for (id in listOf(uuid(1), uuid(2))) {
            val added = r.addRelatedLink(id, "https://widget.dev").done()
            assertEquals(1, added.items.size)
            r.deleteRelatedLink(id, added.items.single().id).done()
        }
        assertEquals(SyncStates.LOCAL_ONLY, db.libraryDao().reel(U1, uuid(1))!!.syncState)
        assertEquals(SyncStates.IMPORTED, db.libraryDao().reel(U1, uuid(2))!!.syncState)
    }

    @Test fun invalidDuplicateAndLimitReturnTypedFailuresAndChangeNothing() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        assertEquals(LinkEditResult.Rejected(LinkFailure.INVALID), r.addRelatedLink(uuid(1), "javascript:alert(1)"))
        r.addRelatedLink(uuid(1), "https://widget.dev").done()
        val queued = pending(db)
        assertEquals(LinkEditResult.Rejected(LinkFailure.DUPLICATE), r.addRelatedLink(uuid(1), "https://Widget.dev/"))
        repeat(RelatedLinks.MAX_ITEMS - 1) { r.addRelatedLink(uuid(1), "https://site$it.dev").done() }
        assertEquals(LinkEditResult.Rejected(LinkFailure.LIMIT_REACHED), r.addRelatedLink(uuid(1), "https://extra.dev"))
        assertEquals(RelatedLinks.MAX_ITEMS, r.loadReel(uuid(1)).ok().links.items.size)
        assertTrue(pending(db) > queued)
    }

    @Test fun rejectedEditDoesNotQueueOrBumpTheRevision() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        val before = db.libraryDao().reel(U1, uuid(1))!!; val queued = pending(db)
        r.addRelatedLink(uuid(1), "not a url")
        assertEquals(before, db.libraryDao().reel(U1, uuid(1)))
        assertEquals(queued, pending(db))
    }

    @Test fun deletedDetectedLinkStaysDeletedAfterReload() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        val detected = RelatedLink("d1", "https://github.com/acme/widget", LinkKind.GITHUB, LinkOrigin.DETECTED, 5L)
        setState(db, uuid(1), SyncStates.SYNCED, RelatedLinksCodec.encode(RelatedLinks(LinkDetection.DONE, listOf(detected))))
        assertEquals(1, r.loadReel(uuid(1)).ok().links.items.size)
        val after = r.deleteRelatedLink(uuid(1), "d1").done()
        assertTrue(after.items.isEmpty())
        val reloaded = repo(db).loadReel(uuid(1)).ok()
        assertTrue(reloaded.links.items.isEmpty())
        assertEquals(LinkDetection.DONE, reloaded.links.detection)
    }

    @Test fun deletingAnUnknownLinkIsAnIdempotentSuccess() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        assertTrue(r.deleteRelatedLink(uuid(1), "nope").done().items.isEmpty())
    }

    @Test fun missingOrDeletedReelFailsAsNotFound() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        assertEquals(LinkEditResult.Failed(DataFailure.NOT_FOUND), r.addRelatedLink(uuid(9), "https://widget.dev"))
        r.deleteReel(uuid(1)).ok()
        assertEquals(LinkEditResult.Failed(DataFailure.NOT_FOUND), r.addRelatedLink(uuid(1), "https://widget.dev"))
        assertEquals(LinkEditResult.Failed(DataFailure.NOT_FOUND), r.deleteRelatedLink(uuid(1), "x"))
    }

    @Test fun malformedStoredLinksAreReplacedByAnEmptyListOnTheNextEdit() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        setState(db, uuid(1), SyncStates.SYNCED, "{broken")
        assertEquals(RelatedLinksCodec.MALFORMED, r.loadReel(uuid(1)).ok().linksErrorCode)
        assertEquals(1, r.addRelatedLink(uuid(1), "https://widget.dev").done().items.size)
    }
}

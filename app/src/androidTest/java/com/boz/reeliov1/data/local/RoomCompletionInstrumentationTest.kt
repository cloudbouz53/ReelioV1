package com.boz.reeliov1.data.local

import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class RoomCompletionInstrumentationTest : RoomTestBase() {
    private val request = "00000000-0000-4000-8000-000000000606"
    private val url = "https://example.com/owned"
    private fun candidate(id: String = request) = """{"id":"$id","schema_version":1,"revision":1,"identity":{"platform":"YOUTUBE","platform_content_id":"owned","canonical_identity":"YOUTUBE:owned","content_type":"video","original_url":"$url","canonical_url":"$url","aliases":[]},"metadata":{"title":"Private AI title"},"media":{},"transcript":{"text":"Private transcript","segments":[]},"processing":{"status":"completed","version":1,"started_at":"2026-11-01T00:00:00Z","completed_at":"2026-11-01T00:01:00Z","ar":{"explanation":"شرح","summary":"ملخص","key_points":["نقطة"]},"en":{"explanation":"Private explanation","summary":"Private summary","key_points":["Point"]}},"created_at":"2026-11-01T00:00:00Z","updated_at":"2026-11-01T00:01:00Z","notes":[]}"""

    private fun reelGeneration(db: ReelioDatabase): Long? =
        db.openHelper.readableDatabase.query(
            "SELECT localGeneration FROM recovery_component WHERE userId=? AND componentType=? AND componentId=?",
            arrayOf(U1, EntityTypes.REEL, request)
        ).use { if (it.moveToFirst()) it.getLong(0) else null }

    private suspend fun reject(block: suspend () -> Unit) {
        var rejected = false
        try { block() } catch (_: IllegalArgumentException) { rejected = true } catch (_: IllegalStateException) { rejected = true }
        assertTrue("operation must fail closed", rejected)
    }

    @Test fun originalOwnerAndCandidateSurviveFileReopenAndSessionRenewal() = runBlocking {
        val name = "stage6-${UUID.randomUUID()}.db"
        try {
            val first = fileDb(name)
            FirebaseSyncStore(first, U1, "original").activate()
            val store = RoomCompletionStore(first, U1, "original")
            val owner = store.begin(request, url)
            store.stage(owner, candidate())
            val before = first.completionDao().find(U1, request)
            first.close()
            val reopened = fileDb(name)
            FirebaseSyncStore(reopened, U1, "renewed").activate()
            val renewed = RoomCompletionStore(reopened, U1, "renewed")
            assertEquals(owner, renewed.begin(request, url))
            renewed.authorize(owner)
            renewed.stage(owner, candidate())
            assertEquals(before, reopened.completionDao().find(U1, request))
            assertEquals(0, reopened.firebaseSyncDao().pendingCount(U1))
            assertNull(reopened.libraryDao().reel(U1, request))
            val backendId = UUID.randomUUID().toString()
            renewed.commit(owner, backendId)
            reopened.close()
            val committedDb = fileDb(name)
            FirebaseSyncStore(committedDb, U1, "third-session").activate()
            val third = RoomCompletionStore(committedDb, U1, "third-session")
            assertEquals("Private transcript", third.completed(owner)!!.transcript!!.text)
            assertEquals(request, third.commit(owner, backendId).id)
            assertEquals(1, committedDb.libraryDao().liveReelCount(U1))
            Unit
        } finally { context.deleteDatabase(name) }
    }

    @Test fun commitAtomicallyPersistsContentAliasesAndEvidence() = runBlocking {
        val db = memoryDb()
        FirebaseSyncStore(db, U1, "g").activate()
        val store = RoomCompletionStore(db, U1, "g")
        val owner = store.begin(request, url)
        store.stage(owner, candidate())
        val staged = db.completionDao().find(U1, request)!!
        val backendId = "00000000-0000-4000-8000-000000000607"
        val expectedAliases = setOf(
            AliasHasher.hash(AliasKinds.CANONICAL_URL, url),
            AliasHasher.hash(AliasKinds.PLATFORM_ID, "YOUTUBE:owned")
        )
        var boundaryReached = false
        val result = store.commit(owner, backendId) {
            boundaryReached = true
            assertNotNull(db.libraryDao().reel(U1, request))
            assertEquals(1L, reelGeneration(db))
            assertEquals(expectedAliases, db.libraryDao().aliasesOf(U1, request, 501).map { it.aliasHash }.toSet())
            assertEquals(staged, db.completionDao().find(U1, request))
        }
        assertTrue(boundaryReached)
        assertEquals(request, result.id)
        assertEquals("Private transcript", result.transcript!!.text)
        assertEquals(expectedAliases, db.libraryDao().aliasesOf(U1, request, 501).map { it.aliasHash }.toSet())
        assertEquals(staged.copy(state = "COMMITTED", backendReelId = backendId), db.completionDao().find(U1, request))
        assertNotNull(db.libraryDao().reel(U1, request))
        assertEquals(1L, reelGeneration(db))
        assertEquals(0, db.firebaseSyncDao().pendingCount(U1))
        assertEquals(0, db.syncDao().pendingCount(U1))
        Unit
    }

    @Test fun failureAfterContentWriteRollsBackEveryWriteAndAllowsRetry() = runBlocking {
        val db = memoryDb()
        FirebaseSyncStore(db, U1, "g").activate()
        val store = RoomCompletionStore(db, U1, "g")
        val owner = store.begin(request, url)
        store.stage(owner, candidate())
        val staged = db.completionDao().find(U1, request)!!
        val backendId = "00000000-0000-4000-8000-000000000607"
        val failure = IllegalStateException("forced failure after content write")
        var boundaryReached = false
        try {
            store.commit(owner, backendId) {
                boundaryReached = true
                assertNotNull(db.libraryDao().reel(U1, request))
                assertEquals(1L, reelGeneration(db))
                assertEquals(2, db.libraryDao().aliasesOf(U1, request, 501).size)
                assertEquals(staged, db.completionDao().find(U1, request))
                throw failure
            }
            fail("commit must propagate the injected failure")
        } catch (actual: IllegalStateException) {
            assertSame(failure, actual)
        }
        assertTrue(boundaryReached)
        assertNull(db.libraryDao().reel(U1, request))
        assertNull(reelGeneration(db))
        assertTrue(db.libraryDao().aliasesOf(U1, request, 501).isEmpty())
        assertEquals(staged, db.completionDao().find(U1, request))
        assertEquals(0, db.firebaseSyncDao().pendingCount(U1))
        assertEquals(0, db.syncDao().pendingCount(U1))
        assertEquals(request, store.commit(owner, backendId).id)
        assertEquals(1L, reelGeneration(db))
        assertEquals(staged.copy(state = "COMMITTED", backendReelId = backendId), db.completionDao().find(U1, request))
        Unit
    }

    @Test fun commitIsAtomicReplayKeepsNewerContentAndNeverCreatesCloudIntents() = runBlocking {
        val db = memoryDb()
        FirebaseSyncStore(db, U1, "g").activate()
        val store = RoomCompletionStore(db, U1, "g")
        val owner = store.begin(request, url)
        store.stage(owner, candidate())
        val noOutboxCapacity = FirebaseSyncStore(db, U1, "g", queueCap = 0)
        reject { noOutboxCapacity.edit("categories", "blocked", kotlinx.serialization.json.buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive("No capacity")) }) }
        val backendId = UUID.randomUUID().toString()
        reject { store.commit(owner, backendId) { error("INJECTED_DISK_FAILURE") } }
        assertNull(db.libraryDao().reel(U1, request))
        assertTrue(db.libraryDao().aliasesOf(U1, request, 501).isEmpty())
        assertEquals("STAGED", db.completionDao().find(U1, request)!!.state)
        val committed = store.commit(owner, backendId)
        assertEquals(request, committed.id)
        assertEquals("Private transcript", committed.transcript!!.text)
        assertEquals("COMMITTED", db.completionDao().find(U1, request)!!.state)
        val row = db.libraryDao().reel(U1, request)!!
        db.libraryDao().updateReel(row.copy(metadataJson = row.metadataJson.replace("Private AI title", "Newer local title"), revision = row.revision + 1))
        assertEquals("Newer local title", store.commit(owner, backendId).metadata.title)
        assertEquals(1, db.libraryDao().liveReelCount(U1))
        assertEquals(0, db.firebaseSyncDao().pendingCount(U1))
        assertEquals(0, db.syncDao().pendingCount(U1))
        assertTrue(db.firebaseSyncDao().readBases(U1).isEmpty())
        assertTrue(db.firebaseSyncDao().readDrafts(U1).isEmpty())
        reject { store.commit(owner, UUID.randomUUID().toString()) }
        Unit
    }

    @Test fun concurrentReplayAndMalformedCandidatesDoNotCreatePartialRecords() = runBlocking {
        val db = memoryDb()
        FirebaseSyncStore(db, U1, "g").activate()
        val store = RoomCompletionStore(db, U1, "g")
        val owner = store.begin(request, url)
        reject { store.stage(owner, candidate().replace("\"text\":\"Private transcript\"", "\"text\":\"\"")) }
        reject { store.stage(owner, candidate().replace("\"status\":\"completed\"", "\"status\":\"pending\"")) }
        assertEquals("OWNER_BOUND", db.completionDao().find(U1, request)!!.state)
        store.stage(owner, candidate())
        val backendId = UUID.randomUUID().toString()
        val results = (1..8).map { async { store.commit(owner, backendId) } }.awaitAll()
        assertTrue(results.all { it.id == request })
        assertEquals(1, db.libraryDao().liveReelCount(U1))
        db.libraryDao().putTombstone(TombstoneEntity(U1, EntityTypes.REEL, request, 8, 1))
        reject { store.commit(owner, backendId) }
        assertEquals("COMMITTED", db.completionDao().find(U1, request)!!.state)
        Unit
    }

    @Test fun tombstoneAndAliasConflictKeepCandidateWithoutResurrectionOrMerge() = runBlocking {
        val db = memoryDb()
        FirebaseSyncStore(db, U1, "g").activate()
        val store = RoomCompletionStore(db, U1, "g")
        val owner = store.begin(request, url)
        store.stage(owner, candidate())
        db.libraryDao().putTombstone(TombstoneEntity(U1, EntityTypes.REEL, request, 9, 1))
        reject { store.commit(owner, UUID.randomUUID().toString()) }
        assertNull(db.libraryDao().reel(U1, request))
        assertEquals(candidate(), db.completionDao().find(U1, request)!!.candidateJson)
        val secondId = UUID.randomUUID().toString()
        val second = store.begin(secondId, url)
        store.stage(second, candidate(secondId))
        val existingId = UUID.randomUUID().toString()
        db.libraryDao().insertReel(reel(existingId))
        db.libraryDao().insertAlias(ReelAliasEntity(U1, AliasHasher.hash(AliasKinds.CANONICAL_URL, url), existingId, AliasKinds.CANONICAL_URL, 1))
        reject { store.commit(second, UUID.randomUUID().toString()) }
        assertNull(db.libraryDao().reel(U1, secondId))
        assertEquals("STAGED", db.completionDao().find(U1, secondId)!!.state)
        Unit
    }

    @Test fun wrongUidStaleGenerationChangedUrlAndChangedCandidateAreRejected() = runBlocking {
        val db = memoryDb()
        FirebaseSyncStore(db, U1, "g1").activate()
        val store = RoomCompletionStore(db, U1, "g1")
        val owner = store.begin(request, url)
        store.stage(owner, candidate())
        val before = db.completionDao().find(U1, request)
        reject { store.authorize(owner.copy(uid = U2)) }
        reject { store.authorize(owner.copy(generation = "invented")) }
        reject { store.begin(request, "https://example.com/changed") }
        reject { store.stage(owner, candidate().replace("Private summary", "Changed summary")) }
        reject { store.stage(owner, candidate(UUID.randomUUID().toString())) }
        FirebaseSyncStore(db, U1, "g2").activate()
        reject { store.authorize(owner) }
        assertEquals(before, db.completionDao().find(U1, request))
        assertNull(db.completionDao().find(U2, request))
        Unit
    }
}

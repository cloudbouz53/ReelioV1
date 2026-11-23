package com.boz.reeliov1.data.local

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class FirebaseSyncStoreInstrumentationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun database(name: String = UUID.randomUUID().toString()) = Room.databaseBuilder(context, ReelioDatabase::class.java, "stage5-test-$name.db").addMigrations(ReelioDatabase.MIGRATION_1_2, ReelioDatabase.MIGRATION_2_3, ReelioDatabase.MIGRATION_3_4).build()
    private val payload = buildJsonObject { put("name", "Synthetic") }
    private fun result(uid: String = "alice", id: String = "c", rev: Long = 1, deleted: Boolean = false, payload: JsonObject = this.payload) = buildJsonObject {
        put("id", id); put("uid", uid); put("schemaVersion", 1); put("revision", rev); put("deleted", deleted); put("payload", payload)
    }
    private fun receipt(op: FirebaseOperation, accepted: Boolean = true, result: JsonElement = result()) = buildJsonObject {
        put("schemaVersion", 1); put("request", Json.parseToJsonElement(op.envelope)); put("status", if (accepted) "ACCEPTED" else "CONFLICT"); put("result", result)
    }
    private suspend fun fixture(test: suspend (ReelioDatabase, FirebaseSyncStore) -> Unit) {
        val name = UUID.randomUUID().toString(); val db = database(name)
        try { val store = FirebaseSyncStore(db, "alice", "session-a"); store.activate(); test(db, store) }
        finally { db.close(); context.deleteDatabase("stage5-test-$name.db") }
    }
    @Test fun offlineEditAndImmutableEnvelopeSurviveFileReopen() = runBlocking {
        val name = UUID.randomUUID().toString(); var db = database(name)
        try {
            val store = FirebaseSyncStore(db, "alice", "old"); store.activate()
            val id = store.edit("categories", "c", payload)
            val before = db.firebaseSyncDao().operation("alice", id)!!
            db.close(); db = database(name)
            val resumed = FirebaseSyncStore(db, "alice", "new"); resumed.activate()
            val op = resumed.claim(1, "new-process")!!
            assertEquals(before.envelope, op.envelope); assertEquals(id, op.operationId)
            assertEquals(payload.toString(), db.firebaseSyncDao().draft("alice", "categories", "c")!!.payload)
        } finally { db.close(); context.deleteDatabase("stage5-test-$name.db") }
    }
    @Test fun twoClaimantsHaveOneWinnerAndStaleClaimCannotAck() = runBlocking { fixture { db, store ->
        store.edit("categories", "c", payload)
        val claims = coroutineScope { (1..2).map { async(Dispatchers.IO) { store.claim(10, "same-process") } }.awaitAll() }
        assertEquals(1, claims.count { it != null })
        val first = claims.filterNotNull().single()
        assertNull(store.claim(20, "same-process"))
        val second = store.claim(60_011, "same-process")!!
        assertNotEquals(first.claim, second.claim)
        assertTrue(runCatching { store.receipt(first, receipt(first)) }.isFailure)
        store.receipt(second, receipt(second)); assertEquals("ACKED", db.firebaseSyncDao().operation("alice", first.operationId)!!.state)
    } }
    @Test fun processRestartReclaimsEvenWithMonotonicClockReset() = runBlocking { fixture { _, store ->
        store.edit("categories", "c", payload)
        val a = store.claim(9_000_000, "dead-process")!!
        val b = store.claim(1, "new-process")!!
        assertEquals(a.envelope, b.envelope); assertNotEquals(a.claim, b.claim)
    } }
    @Test fun failedTransportRetainsEnvelopeAndBackoff() = runBlocking { fixture { db, store ->
        val id = store.edit("categories", "c", payload); val op = store.claim(10, "p")!!
        store.fail(op, 10, "UNAVAILABLE")
        assertNull(store.claim(11, "p"))
        val retry = store.claim(999_999, "p")!!
        assertEquals(op.envelope, retry.envelope); assertEquals(1, retry.attempt)
        assertEquals(id, db.firebaseSyncDao().operation("alice", id)!!.operationId)
    } }
    @Test fun ackPreservesNewerDraftAndRequiresExplicitPromotion() = runBlocking { fixture { db, store ->
        store.edit("categories", "c", payload); val op = store.claim(1)!!
        val newer = buildJsonObject { put("name", "Newer") }
        assertEquals("HELD", store.edit("categories", "c", newer))
        store.receipt(op, receipt(op)); store.receipt(op, receipt(op))
        val draft = db.firebaseSyncDao().draft("alice", "categories", "c")!!
        assertEquals(newer.toString(), draft.payload); assertEquals("REVIEW_REQUIRED", draft.reason)
        val next = store.promote("categories", "c", draft.version, 1)
        val envelope = Json.parseToJsonElement(db.firebaseSyncDao().operation("alice", next)!!.envelope).jsonObject
        assertEquals(1, envelope.getValue("baseRevision").jsonPrimitive.int)
        assertEquals(newer, envelope["payload"])
    } }
    @Test fun resetFenceBlocksInboundAndReceiptsAcrossReopen() = runBlocking {
        val name = UUID.randomUUID().toString(); var db = database(name)
        try {
            val old = FirebaseSyncStore(db, "alice", "old"); old.activate()
            old.edit("categories", "c", payload)
            val op = old.claim(1)!!
            db.syncDao().putSyncState(SyncStateEntity("alice", null, 123L, "RESET_FENCED", "epoch:123"))
            assertTrue(runCatching { old.inbound("categories", listOf(result())) }.isFailure)
            assertTrue(runCatching { old.receipt(op, receipt(op)) }.isFailure)
            assertNull(db.firebaseSyncDao().base("alice", "categories", "c"))
            assertEquals("CLAIMED", db.firebaseSyncDao().operation("alice", op.operationId)!!.state)
            db.close(); db = database(name)
            val resumed = FirebaseSyncStore(db, "alice", "new"); resumed.activate()
            assertTrue(runCatching { resumed.inbound("categories", listOf(result())) }.isFailure)
            assertNull(db.firebaseSyncDao().base("alice", "categories", "c"))
            val bob = FirebaseSyncStore(db, "bob", "bob-session"); bob.activate()
            bob.inbound("categories", listOf(result(uid = "bob")))
            assertNotNull(db.firebaseSyncDao().base("bob", "categories", "c"))
            assertEquals("RESET_FENCED", db.syncDao().syncState("alice")!!.migrationState)
        } finally { db.close(); context.deleteDatabase("stage5-test-$name.db") }
    }
    @Test fun staleSessionCannotEditClaimOrApplyInbound() = runBlocking { fixture { db, old ->
        old.edit("categories", "c", payload)
        val current = FirebaseSyncStore(db, "alice", "session-b"); current.activate()
        assertTrue(runCatching { old.edit("categories", "x", payload) }.isFailure)
        assertTrue(runCatching { old.claim(1) }.isFailure)
        assertTrue(runCatching { old.inbound("categories", listOf(result())) }.isFailure)
        assertNull(db.firebaseSyncDao().base("alice", "categories", "c"))
    } }
    @Test fun sameIdsAndMutationsRemainAccountIsolated() = runBlocking { fixture { db, alice ->
        val bob = FirebaseSyncStore(db, "bob", "b"); bob.activate()
        val a = alice.edit("categories", "c", payload)
        val b = bob.edit("categories", "c", buildJsonObject { put("name", "Bob") })
        assertNotEquals(a, b); assertNull(db.firebaseSyncDao().operation("bob", a))
        assertTrue(runCatching { bob.inbound("categories", listOf(result())) }.isFailure)
        assertEquals(1, db.firebaseSyncDao().pendingCount("alice")); assertEquals(1, db.firebaseSyncDao().pendingCount("bob"))
    } }
    @Test fun absentAndOlderRemoteRowsNeverDeleteOrOverwrite() = runBlocking { fixture { db, store ->
        store.inbound("categories", listOf(result(rev = 3)))
        store.inbound("categories", emptyList()); store.inbound("categories", listOf(result(rev = 1)))
        assertEquals(3L, db.firebaseSyncDao().base("alice", "categories", "c")!!.revision)
    } }
    @Test fun conflictRetainsLocalCandidateAndRemoteEvidence() = runBlocking { fixture { db, store ->
        val id = store.edit("categories", "c", payload); val op = store.claim(1)!!
        store.receipt(op, receipt(op, false, result(rev = 2, payload = buildJsonObject { put("name", "Remote") })))
        assertEquals("CONFLICT", db.firebaseSyncDao().operation("alice", id)!!.state)
        assertEquals(payload.toString(), db.firebaseSyncDao().draft("alice", "categories", "c")!!.payload)
        assertNull(store.claim(999_999))
    } }
    @Test fun malformedReceiptRollsBackAndPreservesPending() = runBlocking { fixture { db, store ->
        val id = store.edit("categories", "c", payload); val op = store.claim(1)!!
        assertTrue(runCatching { store.receipt(op, receipt(op, result = result(uid = "bob"))) }.isFailure)
        assertNull(db.firebaseSyncDao().base("alice", "categories", "c")); assertEquals("CLAIMED", db.firebaseSyncDao().operation("alice", id)!!.state)
    } }
    @Test fun tombstoneCannotBeResurrectedAndPendingOverlaySurvivesPull() = runBlocking { fixture { db, store ->
        store.edit("categories", "c", payload)
        store.inbound("categories", listOf(result(deleted = true, payload = buildJsonObject {})))
        assertNotNull(db.firebaseSyncDao().draft("alice", "categories", "c"))
        assertTrue(runCatching { store.inbound("categories", listOf(result(rev = 2))) }.isFailure)
        assertTrue(db.firebaseSyncDao().base("alice", "categories", "c")!!.deleted)
    } }
    @Test fun queueCapRejectsAtomicallyButKeepsPreviouslySavedDrafts() = runBlocking { fixture { db, _ ->
        val store = FirebaseSyncStore(db, "alice", "session-a", queueCap = 1)
        store.edit("categories", "c", payload)
        assertTrue(runCatching { store.edit("categories", "d", payload) }.isFailure)
        assertNull(db.firebaseSyncDao().draft("alice", "categories", "d"))
        assertEquals(1, db.firebaseSyncDao().pendingCount("alice"))
        assertEquals("HELD", store.edit("categories", "c", buildJsonObject { put("name", "Later") }))
    } }
    @Test fun authAndRejectedOperationsAreRetainedAndNotRetriedBlindly() = runBlocking { fixture { db, store ->
        val id = store.edit("categories", "c", payload); val op = store.claim(1)!!
        store.fail(op, 2, "AUTH_REQUIRED", auth = true)
        assertNull(store.claim(999_999)); assertNotNull(db.firebaseSyncDao().draft("alice", "categories", "c"))
        store.resumeAuth()
        val again = store.claim(3)!!
        assertEquals(op.envelope, again.envelope)
        store.fail(again, 4, "INVALID_SCHEMA", terminal = true)
        assertNull(store.claim(999_999)); assertEquals("REJECTED", db.firebaseSyncDao().operation("alice", id)!!.state)
    } }
    @Test fun reviewedConflictRetainsEvidenceAndPromotesOnlyAgainstReviewedBase() = runBlocking { fixture { db, store ->
        val id = store.edit("categories", "c", payload); val op = store.claim(1)!!
        val evidence = receipt(op, false, result(rev = 2, payload = buildJsonObject { put("name", "Remote") }))
        store.receipt(op, evidence)
        store.resolveConflict(id, evidence.toString())
        val draft = db.firebaseSyncDao().draft("alice", "categories", "c")!!
        assertTrue(runCatching { store.promote("categories", "c", draft.version, 1) }.isFailure)
        val promoted = store.promote("categories", "c", draft.version, 2)
        assertNotEquals(id, promoted); assertEquals(evidence.toString(), db.firebaseSyncDao().operation("alice", id)!!.receipt)
    } }
    @Test fun oversizedOrInvalidInboundPageDoesNotPartiallyCommit() = runBlocking { fixture { db, store ->
        assertTrue(runCatching { store.inbound("categories", listOf(result(), result(uid = "bob", id = "d"))) }.isFailure)
        assertNull(db.firebaseSyncDao().base("alice", "categories", "c"))
        val wrongType = JsonObject(result().toMutableMap().apply { put("revision", JsonPrimitive("1")) })
        assertTrue(runCatching { store.inbound("categories", listOf(wrongType)) }.isFailure)
        assertNull(db.firebaseSyncDao().base("alice", "categories", "c"))
        assertTrue(runCatching { store.inbound("categories", List(501) { result() }) }.isFailure)
    } }

    /** An ACCEPTED DELETE receipt: exactly one revision above the request's base and deleted. */
    private fun deleteReceipt(op: FirebaseOperation, id: String, revision: Long) = buildJsonObject {
        put("schemaVersion", 1); put("request", Json.parseToJsonElement(op.envelope)); put("status", "ACCEPTED")
        put("result", buildJsonObject {
            put("id", id); put("uid", "alice"); put("schemaVersion", 1)
            put("revision", revision); put("deleted", true); put("payload", buildJsonObject {})
        })
    }

    /**
     * R11/X07 (R tier): a delete intent queued offline survives a database reopen byte-identically,
     * and a delayed older remote snapshot neither resurrects the row nor rewrites the envelope.
     */
    @Test fun offlineCategoryDeleteSurvivesReopenAndDelayedStaleSnapshot() = runBlocking {
        val name = UUID.randomUUID().toString(); var db = database(name)
        try {
            val store = FirebaseSyncStore(db, "alice", "old"); store.activate()
            // The cloud already holds this category at revision 3 before the device goes offline.
            store.inbound("categories", listOf(result(rev = 3)))
            val id = store.edit("categories", "c", buildJsonObject {}, delete = true)
            val before = db.firebaseSyncDao().operation("alice", id)!!
            assertEquals("READY", before.state)
            assertEquals("DELETE",
                Json.parseToJsonElement(before.envelope).jsonObject.getValue("kind").jsonPrimitive.content)
            // Process death + file reopen.
            db.close(); db = database(name)
            val resumed = FirebaseSyncStore(db, "alice", "new"); resumed.activate()
            val claimed = requireNotNull(resumed.claim(1, "new-process"))
            assertEquals("the delete intent must survive the reopen byte-identically", before.envelope, claimed.envelope)
            assertEquals(id, claimed.operationId)
            // A delayed, older live snapshot arrives first: retained work wins, no resurrection.
            runCatching { resumed.inbound("categories", listOf(result(rev = 1))) }
            assertNotNull("the pending delete stays a draft", db.firebaseSyncDao().draft("alice", "categories", "c"))
            assertEquals(3L, db.firebaseSyncDao().base("alice", "categories", "c")!!.revision)
            assertFalse(db.firebaseSyncDao().base("alice", "categories", "c")!!.deleted)
            // The same immutable envelope settles the deletion at base+1.
            resumed.receipt(claimed, deleteReceipt(claimed, "c", 4))
            assertEquals("ACKED", db.firebaseSyncDao().operation("alice", id)!!.state)
            val settled = db.firebaseSyncDao().base("alice", "categories", "c")!!
            assertTrue(settled.deleted); assertEquals(4L, settled.revision)
            // A late snapshot at the old revision is ignored; a newer live one is refused outright.
            runCatching { resumed.inbound("categories", listOf(result(rev = 2))) }
            assertTrue(db.firebaseSyncDao().base("alice", "categories", "c")!!.deleted)
            assertTrue("a newer live snapshot must not resurrect a tombstone",
                runCatching { resumed.inbound("categories", listOf(result(rev = 5))) }.isFailure)
            assertTrue(db.firebaseSyncDao().base("alice", "categories", "c")!!.deleted)
        } finally { db.close(); context.deleteDatabase("stage5-test-$name.db") }
    }

    /** The same R11/X07 delete-reopen leg for a Reel identity, whose delete also detaches children. */
    @Test fun offlineReelDeleteSurvivesReopenAndDelayedStaleSnapshot() = runBlocking {
        val name = UUID.randomUUID().toString(); var db = database(name)
        val reelPayload = buildJsonObject {
            put("title", "Delete me"); put("originalUrl", "https://example.invalid/r"); put("platform", "other")
        }
        try {
            val store = FirebaseSyncStore(db, "alice", "old"); store.activate()
            store.inbound("reels", listOf(result(id = "r", rev = 3, payload = reelPayload)))
            val id = store.edit("reels", "r", buildJsonObject {}, delete = true)
            val before = db.firebaseSyncDao().operation("alice", id)!!
            assertEquals("READY", before.state)
            db.close(); db = database(name)
            val resumed = FirebaseSyncStore(db, "alice", "new"); resumed.activate()
            val claimed = requireNotNull(resumed.claim(1, "new-process"))
            assertEquals(before.envelope, claimed.envelope)
            runCatching { resumed.inbound("reels", listOf(result(id = "r", rev = 1, payload = reelPayload))) }
            assertNotNull(db.firebaseSyncDao().draft("alice", "reels", "r"))
            assertEquals(3L, db.firebaseSyncDao().base("alice", "reels", "r")!!.revision)
            resumed.receipt(claimed, deleteReceipt(claimed, "r", 4))
            assertEquals("ACKED", db.firebaseSyncDao().operation("alice", id)!!.state)
            val settled = db.firebaseSyncDao().base("alice", "reels", "r")!!
            assertTrue(settled.deleted); assertEquals(4L, settled.revision)
            assertTrue("a newer live snapshot must not resurrect a tombstone",
                runCatching { resumed.inbound("reels", listOf(result(id = "r", rev = 5, payload = reelPayload))) }.isFailure)
            assertTrue(db.firebaseSyncDao().base("alice", "reels", "r")!!.deleted)
        } finally { db.close(); context.deleteDatabase("stage5-test-$name.db") }
    }
}

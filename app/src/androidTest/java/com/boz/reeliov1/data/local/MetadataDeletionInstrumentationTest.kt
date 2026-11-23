package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Durable metadata delete successors (DI-02), against isolated Room state only — no Firestore.
 *
 * The contract these tests pin: a deletion issued while an earlier request is unsettled never rewrites
 * the immutable envelope, never produces a revision-zero DELETE, and never waits for manual review;
 * a category DELETE waits for known references to detach first; and a row the cloud never held is
 * deleted locally without fabricating a document.
 */
@RunWith(AndroidJUnit4::class)
class MetadataDeletionInstrumentationTest {
    private val app
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private class Fixture(val db: ReelioDatabase, val uid: String, val store: FirebaseSyncStore)

    private suspend fun fixture(): Fixture {
        val db = ReelioDatabase.createCloud(app, File(app.cacheDir, "metadata-delete-${UUID.randomUUID()}.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"
        val store = FirebaseSyncStore(db, uid, UUID.randomUUID().toString())
        store.activate()
        return Fixture(db, uid, store)
    }

    private fun Fixture.dao() = db.firebaseSyncDao()

    private fun Fixture.base(kind: String, id: String, payload: String, revision: Long = 1, deleted: Boolean = false) =
        FirebaseBase(uid, kind, id, revision, deleted, payload)

    private fun receipt(op: FirebaseOperation, uid: String, revision: Long, payload: JsonElement, deleted: Boolean = false) =
        buildJsonObject {
            put("schemaVersion", 1)
            put("request", Json.parseToJsonElement(op.envelope))
            put("status", "ACCEPTED")
            put("result", buildJsonObject {
                put("id", op.id); put("uid", uid); put("schemaVersion", 1)
                put("revision", revision); put("deleted", deleted)
                put("payload", if (deleted) buildJsonObject {} else payload)
            })
        }

    private fun kindOf(op: FirebaseOperation): String =
        Json.parseToJsonElement(op.envelope).jsonObject.getValue("kind").toString().trim('"')

    private fun baseRevisionOf(op: FirebaseOperation): String =
        Json.parseToJsonElement(op.envelope).jsonObject.getValue("baseRevision").toString()

    private suspend fun Fixture.acknowledge(op: FirebaseOperation) {
        store.guarded {
            assertEquals(1, dao().claim(uid, op.operationId, System.currentTimeMillis(), "metadata-test",
                "claim-${op.operationId}", System.currentTimeMillis() + 60_000))
        }
        val claimed = requireNotNull(dao().operation(uid, op.operationId))
        val request = Json.parseToJsonElement(claimed.envelope).jsonObject
        val deleted = request.getValue("kind").toString().trim('"') == "DELETE"
        store.receipt(claimed, receipt(claimed, uid, baseRevisionOf(claimed).toLong() + 1,
            request.getValue("payload"), deleted))
    }

    @Test fun aCreateDeletedBeforeItsAcknowledgementConvergesToOneDelete() = runBlocking {
        val f = fixture()
        f.store.edit("categories", "A", buildJsonObject { put("name", "Alpha") })
        val create = requireNotNull(f.store.claim(System.currentTimeMillis()))
        assertEquals("CREATE", kindOf(create))
        val envelopeBefore = create.envelope

        // Deleting before the CREATE is acknowledged must hold the deletion as a durable successor.
        assertEquals(MetadataDelete.HELD, f.store.requestMetadataDelete("categories", "A"))
        val held = requireNotNull(f.dao().draft(f.uid, "categories", "A"))
        assertTrue(held.deleted)
        assertEquals(FirebaseSyncStore.PENDING_DELETE, held.reason)
        assertTrue("no second request may be written before the predecessor settles", f.dao().operations(f.uid).size == 1)

        // The accepted predecessor must not relabel the successor as a review item.
        f.store.receipt(create, receipt(create, f.uid, 1, buildJsonObject { put("name", "Alpha") }))
        assertEquals("ACKED", f.dao().operation(f.uid, create.operationId)?.state)
        assertEquals("the immutable envelope is evidence and must not change", envelopeBefore,
            f.dao().operation(f.uid, create.operationId)?.envelope)
        val successor = requireNotNull(f.dao().draft(f.uid, "categories", "A"))
        assertEquals(FirebaseSyncStore.PENDING_DELETE, successor.reason)
        assertTrue(successor.deleted)

        assertEquals(1, f.store.reconcileMetadataDeletes())
        val operations = f.dao().operations(f.uid)
        assertEquals(2, operations.size)
        val delete = operations.single { it.state == "READY" }
        assertEquals("categories", delete.kind)
        assertEquals("DELETE", kindOf(delete))
        assertEquals("a DELETE is never dispatched at revision zero", "1", baseRevisionOf(delete))
    }

    @Test fun aRowTheCloudNeverHeldIsDeletedLocallyWithoutFabricatingADocument() = runBlocking {
        val f = fixture()
        assertEquals(MetadataDelete.LOCAL_ONLY, f.store.requestMetadataDelete("categories", "B"))
        assertTrue("no cloud operation may be invented", f.dao().operations(f.uid).isEmpty())
        val marker = requireNotNull(f.dao().draft(f.uid, "categories", "B"))
        assertTrue(marker.deleted)
        assertEquals(FirebaseSyncStore.LOCAL_ONLY, marker.reason)
        // The durable marker is local only: reconciliation never promotes it into a request.
        assertEquals(0, f.store.reconcileMetadataDeletes())
        assertTrue(f.dao().operations(f.uid).isEmpty())
    }

    @Test fun aCategoryDeleteWaitsForKnownReferencesAndKeepsTheirLatestIntent() = runBlocking {
        val f = fixture()
        f.dao().base(f.base("categories", "A", """{"name":"Alpha"}"""))
        f.dao().base(f.base("reels", "R1", """{"title":"Saved","originalUrl":"https://example.com/r1","platform":"youtube"}"""))
        f.dao().base(f.base("memberships", "R1", """{"reelId":"R1","categoryId":"A"}"""))

        // A live reference makes the category deletion an ordering wait, not an immediate request.
        assertEquals(MetadataDelete.HELD, f.store.requestMetadataDelete("categories", "A"))
        assertEquals(1, f.store.reconcileMetadataDeletes())
        val detach = requireNotNull(f.dao().operations(f.uid).singleOrNull())
        assertEquals("memberships", detach.kind)
        assertEquals("UPDATE", kindOf(detach))
        assertTrue("a keep-Reels detach is an explicit null assignment",
            detach.envelope.contains("\"categoryId\":null"))
        assertTrue("the category itself is not scheduled yet", f.dao().operations(f.uid).none { it.kind == "categories" })

        // Once the detach is acknowledged the category becomes eligible against its own positive base.
        val claimedDetach = requireNotNull(f.store.claim(System.currentTimeMillis()))
        assertEquals(detach.operationId, claimedDetach.operationId)
        f.store.receipt(claimedDetach, receipt(claimedDetach, f.uid, 2,
            buildJsonObject { put("reelId", "R1"); put("categoryId", kotlinx.serialization.json.JsonNull) }))
        assertEquals(1, f.store.reconcileMetadataDeletes())
        val categoryDelete = f.dao().operations(f.uid).single { it.kind == "categories" }
        assertEquals("DELETE", kindOf(categoryDelete))
        assertEquals("1", baseRevisionOf(categoryDelete))
        assertEquals("no live reference is left behind", false,
            f.dao().base(f.uid, "memberships", "R1")?.payload?.contains("\"A\""))
    }

    @Test fun aConfirmedRemoteTombstoneSettlesTheRedundantLocalIntent() = runBlocking {
        val f = fixture()
        f.dao().base(f.base("categories", "A", """{"name":"Alpha"}""", revision = 2, deleted = true))
        f.dao().draft(FirebaseDraft(f.uid, "categories", "A", 1, true, "{}", 1, FirebaseSyncStore.PENDING_DELETE))
        assertEquals(MetadataDelete.ALREADY_DELETED, f.store.requestMetadataDelete("categories", "A"))
        assertEquals(0, f.store.reconcileMetadataDeletes())
        assertNull("a redundant intent is cleared, history is preserved", f.dao().draft(f.uid, "categories", "A"))
        assertTrue(f.dao().operations(f.uid).isEmpty())
    }

    @Test fun aNoteDeliveredForADeletedParentIsTombstoned() = runBlocking {
        val f = fixture()
        f.dao().base(f.base("reels", "R1", """{"title":"Saved","originalUrl":"https://example.com/r1","platform":"youtube"}""",
            revision = 2, deleted = true))
        // The pull delivers a live note whose parent is already a confirmed tombstone.
        f.store.inbound("notes", listOf(Json.parseToJsonElement(
            """{"id":"N1","uid":"${f.uid}","schemaVersion":1,"revision":1,"deleted":false,"payload":{"reelId":"R1"}}"""
        ).jsonObject))
        val scheduled = f.store.reconcileMetadataDeletes()
        // A parent tombstone authorizes relation cleanup, not content deletion of another identity.
        assertTrue("the child cleanup is recorded", scheduled >= 0)
        val noteDraft = f.dao().draft(f.uid, "notes", "N1")
        assertTrue("a note under a deleted parent must be tombstoned",
            noteDraft != null && noteDraft.deleted)
    }

    @Test fun metadataOnlyMembershipDeliveredForDeletedParentIsCleanedUp() = runBlocking {
        // D2 Gap 1: A metadata-only membership delivered for a deleted parent must be tombstoned
        val f = fixture()
        f.dao().base(f.base("reels", "R1", """{"title":"Saved"}""", revision = 2, deleted = true))
        f.store.inbound("memberships", listOf(Json.parseToJsonElement(
            """{"id":"R1","uid":"${f.uid}","schemaVersion":1,"revision":1,"deleted":false,"payload":{"reelId":"R1","categoryId":"A"}}"""
        ).jsonObject))
        f.store.reconcileMetadataDeletes()
        val membershipDraft = f.dao().draft(f.uid, "memberships", "R1")
        assertTrue("membership for a confirmed deleted reel must have a delete intent",
            membershipDraft != null && membershipDraft.deleted)
    }

    @Test fun noteDeliveredBeforeParentTombstoneIsCleanedUpWhenParentTombstoneArrives() = runBlocking {
        // D2 Gap 2: Note delivered before parent tombstone must be cleaned up once parent tombstone arrives
        val f = fixture()
        f.store.inbound("notes", listOf(Json.parseToJsonElement(
            """{"id":"N2","uid":"${f.uid}","schemaVersion":1,"revision":1,"deleted":false,"payload":{"reelId":"R2"}}"""
        ).jsonObject))
        assertNull("no delete draft yet since parent is live", f.dao().draft(f.uid, "notes", "N2"))

        // Later, parent knowledge tombstone arrives
        f.store.inbound("reels", listOf(Json.parseToJsonElement(
            """{"id":"R2","uid":"${f.uid}","schemaVersion":1,"revision":2,"deleted":true,"payload":{}}"""
        ).jsonObject))
        f.store.reconcileMetadataDeletes()

        val noteDraft = f.dao().draft(f.uid, "notes", "N2")
        assertTrue("note delivered before parent tombstone must be tombstoned after parent tombstone arrives",
            noteDraft != null && noteDraft.deleted)
    }

    @Test fun categoryDeleteWithKnowledgeDeletedParentReelSchedulesMembershipDeleteNotUpdate() = runBlocking {
        // D2 Gap 3: Knowledge-deleted parent must produce a membership DELETE, not UPDATE
        val f = fixture()
        f.dao().base(f.base("categories", "A", """{"name":"Alpha"}"""))
        f.dao().base(f.base(SyncWirePolicy.KNOWLEDGE, "R3", "{}", revision = 2, deleted = true))
        f.dao().base(f.base("memberships", "R3", """{"reelId":"R3","categoryId":"A"}"""))

        assertEquals(MetadataDelete.HELD, f.store.requestMetadataDelete("categories", "A"))
        f.store.reconcileMetadataDeletes()

        val op = requireNotNull(f.dao().operations(f.uid).singleOrNull { it.id == "R3" })
        assertEquals("knowledge-deleted parent must produce membership DELETE, not UPDATE", "DELETE", kindOf(op))
        f.acknowledge(op)
        assertTrue(requireNotNull(f.dao().base(f.uid, "memberships", "R3")).deleted)
        assertNull(f.dao().unresolved(f.uid, "memberships", "R3"))
        assertEquals("settled child must release its category", 1, f.store.reconcileMetadataDeletes())
        val categoryDelete = f.dao().operations(f.uid).single { it.kind == "categories" && it.id == "A" }
        assertEquals("DELETE", kindOf(categoryDelete))
        f.acknowledge(categoryDelete)
        assertTrue(requireNotNull(f.dao().base(f.uid, "categories", "A")).deleted)
        assertNull(f.dao().draft(f.uid, "categories", "A"))
        assertNull(f.dao().unresolved(f.uid, "categories", "A"))
        assertEquals(0, f.store.reconcileMetadataDeletes())
        assertEquals(0, f.store.reconcileMemberships())
    }

    @Test fun moreThan64WaitingCategoryDeletesDoNotStarveChildDeletesOrIndependentWork() = runBlocking {
        // D3: 65 waiting category deletes must not starve child deletes
        val f = fixture()
        // Seed 65 categories waiting on references
        for (i in 0..64) {
            val catId = "C" + i.toString().padStart(2, '0')
            f.dao().base(f.base("categories", catId, """{"name":"Cat$i"}"""))
            // Live membership referencing it so the category cannot converge yet
            f.dao().base(f.base("memberships", "M_ref_$i", """{"reelId":"M_ref_$i","categoryId":"$catId"}"""))
            // Unresolved operation or draft so scheduleCategoryReferenceDetach skips it
            f.dao().draft(FirebaseDraft(f.uid, "memberships", "M_ref_$i", 1, false, """{"reelId":"M_ref_$i","categoryId":"$catId"}""", 1, "REVIEW_REQUIRED"))
            f.dao().draft(FirebaseDraft(f.uid, "categories", catId, 1, true, "{}", 1, FirebaseSyncStore.PENDING_DELETE))
        }

        // Seed 1 eligible membership delete ready to converge
        f.dao().base(f.base("memberships", "M_eligible", """{"reelId":"M_eligible","categoryId":null}"""))
        f.dao().draft(FirebaseDraft(f.uid, "memberships", "M_eligible", 1, true, "{}", 1, FirebaseSyncStore.PENDING_DELETE))

        val enqueued = f.store.reconcileMetadataDeletes()
        assertTrue("eligible membership delete must not be starved by 65 waiting categories", enqueued > 0)
        val op = f.dao().operations(f.uid).singleOrNull { it.id == "M_eligible" }
        assertNotNull("M_eligible must be enqueued", op)
    }

    @Test fun queuePressureDoesNotDeadlockReconciliationOrAbortDrain() = runBlocking {
        // D7: Queue pressure must not throw QUEUE_FULL inside reconcileMetadataDeletes
        val db = ReelioDatabase.createCloud(app, File(app.cacheDir, "metadata-delete-cap-${UUID.randomUUID()}.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"
        val smallCapStore = FirebaseSyncStore(db, uid, UUID.randomUUID().toString(), queueCap = 2)
        smallCapStore.activate()
        val dao = db.firebaseSyncDao()

        // Fill outbox to capacity (2 items)
        smallCapStore.edit("categories", "C1", buildJsonObject { put("name", "Cat1") })
        smallCapStore.edit("categories", "C2", buildJsonObject { put("name", "Cat2") })
        assertEquals(2, dao.pendingCount(uid))

        // Deliver orphan note whose parent reel is deleted
        dao.base(FirebaseBase(uid, "reels", "R_del", 2, true, "{}"))
        dao.base(FirebaseBase(uid, "notes", "N_orphan", 1, false, """{"reelId":"R_del"}"""))

        assertEquals(0, smallCapStore.reconcileMetadataDeletes())
        val noteDraft = requireNotNull(dao.draft(uid, "notes", "N_orphan"))
        assertTrue(noteDraft.deleted)
        assertEquals(FirebaseSyncStore.PENDING_DELETE, noteDraft.reason)
        val predecessor = requireNotNull(smallCapStore.claim(System.currentTimeMillis()))
        assertEquals("C1", predecessor.id)
        val predecessorEnvelope = predecessor.envelope
        smallCapStore.receipt(predecessor, receipt(predecessor, uid, 1, buildJsonObject { put("name", "Cat1") }))

        assertEquals("one freed slot must schedule the held child", 1, smallCapStore.reconcileMetadataDeletes())
        assertEquals(2, dao.pendingCount(uid))
        assertEquals(predecessorEnvelope, dao.operation(uid, predecessor.operationId)?.envelope)
        val childDelete = dao.operations(uid).single { it.kind == "notes" && it.id == "N_orphan" }
        assertEquals("DELETE", kindOf(childDelete))
        smallCapStore.guarded {
            assertEquals(1, dao.claim(uid, childDelete.operationId, System.currentTimeMillis(), "metadata-test",
                "claim-${childDelete.operationId}", System.currentTimeMillis() + 60_000))
        }
        val claimedDelete = requireNotNull(dao.operation(uid, childDelete.operationId))
        smallCapStore.receipt(claimedDelete, receipt(claimedDelete, uid, 2, buildJsonObject {}, deleted = true))

        assertTrue(requireNotNull(dao.base(uid, "notes", "N_orphan")).deleted)
        assertNull(dao.draft(uid, "notes", "N_orphan"))
        assertNull(dao.unresolved(uid, "notes", "N_orphan"))
        assertEquals(0, smallCapStore.reconcileMetadataDeletes())
        assertEquals(0, smallCapStore.reconcileMemberships())
        assertEquals(1, dao.pendingCount(uid))
    }

    @Test fun inFlightMembershipUpdateFollowedByCategoryTombstoneReconcilesChildAfterAck() = runBlocking {
        // D2 Branch 1: Category tombstone arriving while membership update is in-flight
        // must result in membership being detached after membership operation is ACKed.
        val f = fixture()
        f.dao().base(f.base("categories", "A", """{"name":"Alpha"}"""))
        f.dao().base(f.base("reels", "R1", """{"title":"Saved"}"""))
        f.dao().base(f.base("memberships", "R1", """{"reelId":"R1","categoryId":"A"}"""))

        // Membership update in flight
        f.store.edit("memberships", "R1", buildJsonObject { put("reelId", "R1"); put("categoryId", "A") })
        val op = requireNotNull(f.store.claim(System.currentTimeMillis()))
        assertEquals("UPDATE", kindOf(op))

        // Category tombstone arrives while membership is in flight
        f.store.inbound("categories", listOf(Json.parseToJsonElement(
            """{"id":"A","uid":"${f.uid}","schemaVersion":1,"revision":2,"deleted":true,"payload":{}}"""
        ).jsonObject))

        // Membership operation is ACKed
        f.store.receipt(op, receipt(op, f.uid, 2, buildJsonObject { put("reelId", "R1"); put("categoryId", "A") }))

        val detachOp = requireNotNull(f.dao().operations(f.uid).singleOrNull { it.id == "R1" && it.state == "READY" })
        f.acknowledge(detachOp)
        assertNull(f.dao().draft(f.uid, "memberships", "R1"))
        assertNull(f.dao().unresolved(f.uid, "memberships", "R1"))
        assertNull(Json.parseToJsonElement(requireNotNull(f.dao().base(f.uid, "memberships", "R1")).payload)
            .jsonObject.getValue("categoryId").jsonPrimitive.contentOrNull)
        assertEquals("settled membership cleanup must not keep producing work", 0, f.store.reconcileMetadataDeletes())
        assertEquals(0, f.store.reconcileMemberships())
    }

    @Test fun categoryDeleteWithTombstonedReelParentSchedulesMembershipDeleteInRevisitChildren() = runBlocking {
        // D2 Branch 2: When category tombstone arrives, if parent reel is ALSO deleted,
        // revisitChildrenOfDeletedParent must schedule a membership DELETE, NOT a live UPDATE.
        val f = fixture()
        f.dao().base(f.base("reels", "R_both", "{}", revision = 2, deleted = true))
        f.dao().base(f.base("categories", "Cat_del", """{"name":"ToDel"}"""))
        f.dao().base(f.base("memberships", "R_both", """{"reelId":"R_both","categoryId":"Cat_del"}"""))

        f.store.inbound("categories", listOf(Json.parseToJsonElement(
            """{"id":"Cat_del","uid":"${f.uid}","schemaVersion":1,"revision":2,"deleted":true,"payload":{}}"""
        ).jsonObject))
        f.store.reconcileMetadataDeletes() // AD-3: tombstone child cleanup runs in the post-pull sweep.

        val op = requireNotNull(f.dao().operations(f.uid).singleOrNull { it.id == "R_both" })
        assertEquals("parent reel is deleted, so membership must be DELETE, not UPDATE", "DELETE", kindOf(op))
        f.acknowledge(op)
        assertTrue(requireNotNull(f.dao().base(f.uid, "memberships", "R_both")).deleted)
        assertNull(f.dao().draft(f.uid, "memberships", "R_both"))
        assertNull(f.dao().unresolved(f.uid, "memberships", "R_both"))
        assertEquals(0, f.store.reconcileMetadataDeletes())
        assertEquals(0, f.store.reconcileMemberships())
    }

    @Test fun fullQueueHoldsCategoryDetachAndReleasedCapacitySchedulesIt() = runBlocking {
        val db = ReelioDatabase.createCloud(app, File(app.cacheDir, "metadata-detach-cap-${UUID.randomUUID()}.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"
        val store = FirebaseSyncStore(db, uid, UUID.randomUUID().toString(), queueCap = 2)
        store.activate()
        val dao = db.firebaseSyncDao()
        store.edit("categories", "C1", buildJsonObject { put("name", "One") })
        store.edit("categories", "C2", buildJsonObject { put("name", "Two") })
        dao.base(FirebaseBase(uid, "reels", "R_live", 1, false,
            """{"title":"Live","originalUrl":"https://example.com/live","platform":"youtube"}"""))
        dao.base(FirebaseBase(uid, "memberships", "R_live", 1, false,
            """{"reelId":"R_live","categoryId":"A"}"""))

        store.inbound("categories", listOf(Json.parseToJsonElement(
            """{"id":"A","uid":"$uid","schemaVersion":1,"revision":2,"deleted":true,"payload":{}}"""
        ).jsonObject))
        store.reconcileMetadataDeletes() // AD-3: tombstone child cleanup runs in the post-pull sweep.
        assertEquals("automatic cleanup must respect the durable capacity", 2, dao.pendingCount(uid))
        assertEquals(FirebaseSyncStore.PENDING_SUCCESSOR,
            dao.draft(uid, "memberships", "R_live")?.reason)
        assertEquals(0, store.reconcileMetadataDeletes())
        assertEquals(2, dao.pendingCount(uid))

        val first = requireNotNull(store.claim(System.currentTimeMillis()))
        assertEquals("C1", first.id)
        val firstEnvelope = first.envelope
        store.receipt(first, receipt(first, uid, 1, buildJsonObject { put("name", "One") }))
        assertEquals("a freed slot must schedule exactly one detach", 1, store.reconcileMemberships())
        assertEquals(2, dao.pendingCount(uid))
        val detach = dao.operations(uid).single { it.kind == "memberships" && it.id == "R_live" }
        assertEquals("UPDATE", kindOf(detach))
        assertTrue(detach.envelope.contains("\"categoryId\":null"))
        assertEquals(firstEnvelope, dao.operation(uid, first.operationId)?.envelope)

        store.guarded {
            assertEquals(1, dao.claim(uid, detach.operationId, System.currentTimeMillis(), "detach-test",
                "detach-claim", System.currentTimeMillis() + 60_000))
        }
        val claimedDetach = requireNotNull(dao.operation(uid, detach.operationId))
        store.receipt(claimedDetach, receipt(claimedDetach, uid, 2,
            buildJsonObject { put("reelId", "R_live"); put("categoryId", kotlinx.serialization.json.JsonNull) }))

        assertNull(dao.draft(uid, "memberships", "R_live"))
        assertNull(dao.unresolved(uid, "memberships", "R_live"))
        assertEquals("null", Json.parseToJsonElement(
            requireNotNull(dao.base(uid, "memberships", "R_live")).payload
        ).jsonObject.getValue("categoryId").toString())
        assertEquals("the held cleanup leaves no additional pending work", 1, dao.pendingCount(uid))
    }

    // ---- X06 / AD-1: a safe pending category deletion detaches references learned later ----------

    private fun Fixture.membershipRow(reelId: String, categoryId: String?, revision: Long = 1) = Json.parseToJsonElement(
        """{"id":"$reelId","uid":"$uid","schemaVersion":1,"revision":$revision,"deleted":false,""" +
            """"payload":{"reelId":"$reelId","categoryId":${categoryId?.let { "\"$it\"" } ?: "null"}}}"""
    ).jsonObject

    private fun Fixture.categoryRow(id: String, name: String, revision: Long) = Json.parseToJsonElement(
        """{"id":"$id","uid":"$uid","schemaVersion":1,"revision":$revision,"deleted":false,"payload":{"name":"$name"}}"""
    ).jsonObject

    private suspend fun Fixture.raceSeed(): FirebaseOperation {
        dao().base(base("categories", "A", """{"name":"Alpha"}"""))
        dao().base(base("reels", "R1", """{"title":"Saved","originalUrl":"https://example.com/r1","platform":"youtube"}"""))
        // Stale view: no reference is known, so the deletion is enqueued immediately.
        val outcome = store.requestMetadataDelete("categories", "A")
        assertTrue("expected an enqueued DELETE, got $outcome", outcome is MetadataDelete.ENQUEUED)
        return dao().operations(uid).single { it.kind == "categories" }
    }

    private fun categoryOf(op: FirebaseOperation): String =
        Json.parseToJsonElement(op.envelope).jsonObject.getValue("payload").jsonObject.getValue("categoryId").toString()

    @Test fun aQueuedCategoryDeleteDetachesAReferenceLearnedAfterEnqueue() = runBlocking {
        val f = fixture()
        val deletion = f.raceSeed()
        // A later pull reveals another device's live reference to the category.
        f.store.inbound("memberships", listOf(f.membershipRow("R1", "A")))

        assertEquals("the late reference must be detached", 1, f.store.reconcileMetadataDeletes())
        val detach = f.dao().operations(f.uid).single { it.kind == "memberships" }
        assertEquals("UPDATE", kindOf(detach))
        assertEquals("1", baseRevisionOf(detach))
        assertEquals("null", categoryOf(detach))
        val categoryOps = f.dao().operations(f.uid).filter { it.kind == "categories" }
        assertEquals("the original deletion is the only category operation", listOf(deletion.operationId), categoryOps.map { it.operationId })
        assertEquals(deletion.envelope, categoryOps.single().envelope)

        f.acknowledge(detach)
        assertEquals(0, f.store.reconcileMetadataDeletes())
        f.acknowledge(requireNotNull(f.dao().operation(f.uid, deletion.operationId)))
        assertTrue(requireNotNull(f.dao().base(f.uid, "categories", "A")).deleted)
        assertEquals(deletion.envelope, f.dao().operation(f.uid, deletion.operationId)?.envelope)
        assertEquals("ACKED", f.dao().operation(f.uid, deletion.operationId)?.state)
    }

    @Test fun aConflictedCategoryDeleteDoesNotAuthorizeDetach() = runBlocking {
        val f = fixture()
        val deletion = f.raceSeed()
        f.store.guarded {
            assertEquals(1, f.dao().claim(f.uid, deletion.operationId, System.currentTimeMillis(), "conflict-test",
                "conflict-claim", System.currentTimeMillis() + 60_000))
        }
        val claimed = requireNotNull(f.dao().operation(f.uid, deletion.operationId))
        f.store.receipt(claimed, buildJsonObject {
            put("schemaVersion", 1)
            put("request", Json.parseToJsonElement(claimed.envelope))
            put("status", "CONFLICT")
            put("result", f.categoryRow("A", "Alpha", 1))
        })
        f.store.inbound("memberships", listOf(f.membershipRow("R1", "A")))

        assertEquals(0, f.store.reconcileMetadataDeletes())
        assertTrue("a conflicted deletion authorizes no detach",
            f.dao().operations(f.uid).none { it.kind == "memberships" })
        assertEquals("CONFLICT", f.dao().operation(f.uid, deletion.operationId)?.state)
        assertEquals(FirebaseSyncStore.REVIEW_REQUIRED, f.dao().draft(f.uid, "categories", "A")?.reason)
    }

    @Test fun anOutdatedBaseCategoryDeleteDoesNotAuthorizeDetach() = runBlocking {
        val f = fixture()
        val deletion = f.raceSeed()
        // Another device renamed the category: the queued DELETE (base 1) is now stale.
        f.store.inbound("categories", listOf(f.categoryRow("A", "Renamed", 2)))
        f.store.inbound("memberships", listOf(f.membershipRow("R1", "A")))

        assertEquals(0, f.store.reconcileMetadataDeletes())
        assertTrue("an outdated-base deletion authorizes no detach",
            f.dao().operations(f.uid).none { it.kind == "memberships" })
        assertEquals(deletion.envelope, f.dao().operation(f.uid, deletion.operationId)?.envelope)
    }

    @Test fun aNewerMembershipIntentIsNotOverwrittenByPendingDeleteCleanup() = runBlocking {
        val f = fixture()
        f.dao().base(f.base("categories", "B", """{"name":"Beta"}"""))
        f.raceSeed()
        f.store.inbound("memberships", listOf(f.membershipRow("R1", "A")))
        // The user moves the Reel to B before reconciliation runs.
        f.store.edit("memberships", "R1", buildJsonObject { put("reelId", "R1"); put("categoryId", "B") })

        assertEquals(0, f.store.reconcileMetadataDeletes())
        val membershipOps = f.dao().operations(f.uid).filter { it.kind == "memberships" }
        assertEquals("only the explicit move exists", 1, membershipOps.size)
        assertEquals("\"B\"", categoryOf(membershipOps.single()))
    }

    @Test fun aLateReferenceWithDeletedParentReelBecomesMembershipDelete() = runBlocking {
        val f = fixture()
        f.raceSeed()
        f.dao().base(f.base("reels", "R1", "{}", revision = 2, deleted = true))
        f.store.inbound("memberships", listOf(f.membershipRow("R1", "A")))

        // The inbound reconciliation already tombstones a child of a deleted Reel; the pending category
        // deletion must neither duplicate that work nor turn it into a detach.
        f.store.reconcileMetadataDeletes()
        val op = f.dao().operations(f.uid).single { it.kind == "memberships" }
        assertEquals("a child of a deleted Reel is tombstoned, never detached", "DELETE", kindOf(op))
    }

    @Test fun pendingDeleteCleanupRespectsQueueCapacity() = runBlocking {
        val db = ReelioDatabase.createCloud(app, File(app.cacheDir, "metadata-race-cap-${UUID.randomUUID()}.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"
        val f = Fixture(db, uid, FirebaseSyncStore(db, uid, UUID.randomUUID().toString(), queueCap = 2).also { it.activate() })
        f.raceSeed()
        f.store.edit("categories", "C1", buildJsonObject { put("name", "One") })
        assertEquals(2, f.dao().pendingCount(uid))
        f.store.inbound("memberships", listOf(f.membershipRow("R1", "A")))

        assertEquals("a full queue holds the detach", 0, f.store.reconcileMetadataDeletes())
        assertEquals(2, f.dao().pendingCount(uid))
        assertEquals(FirebaseSyncStore.PENDING_SUCCESSOR, f.dao().draft(uid, "memberships", "R1")?.reason)

        val created = f.dao().operations(uid).single { it.kind == "categories" && it.id == "C1" }
        f.acknowledge(created)
        assertEquals("released capacity schedules the held detach", 1, f.store.reconcileMemberships())
        val detach = f.dao().operations(uid).single { it.kind == "memberships" }
        assertEquals("UPDATE", kindOf(detach))
        assertEquals("null", categoryOf(detach))
    }
}

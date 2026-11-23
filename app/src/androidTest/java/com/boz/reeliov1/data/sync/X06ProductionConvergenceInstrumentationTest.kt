package com.boz.reeliov1.data.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.MetadataDelete
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * X06 on the production path: [FirestoreSyncTransport] + [SyncEngine] + the store's reconciliation
 * sweeps, against the demo Firestore emulator and the production rules.
 *
 * The pass below replicates the metadata order of `AndroidCloudStartup.CloudSync.pass`
 * (`AndroidCloudStartup.kt:692-727`): delete reconciliation, a synchronize, a second synchronize
 * (media and knowledge are not exercised here), then delete + membership reconciliation and one
 * successor drain. Keep it aligned with that source when either changes.
 *
 * "Another device" is modelled as a second writer pushing envelopes straight through the transport:
 * this installation's Room store never sees those writes until it pulls them, which is exactly the
 * stale view the X06 race needs.
 */
@RunWith(AndroidJUnit4::class)
class X06ProductionConvergenceInstrumentationTest {
    private val f = Stage5TransportFixture

    /** Deterministic clock: each pass advances past the maximum outbox backoff (300 s). */
    private class Clock { var now: Long = System.currentTimeMillis() }

    private suspend fun pass(store: FirebaseSyncStore, engine: SyncEngine, clock: Clock) {
        store.reconcileMetadataDeletes()
        engine.synchronize()
        engine.synchronize()
        val deletes = store.reconcileMetadataDeletes()
        val moves = store.reconcileMemberships()
        if (deletes > 0 || moves > 0) engine.pushOnce()
        clock.now += BACKOFF_CEILING_MS
    }

    private fun firestore() = FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))

    private fun categoryId(payload: JsonObject): String? =
        payload["categoryId"]?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonPrimitive.content }

    // ---- D-3: CAS before the reference wait ------------------------------------------------------

    @Test fun aStaleCategoryDeleteWithALiveReferenceIsAConflict() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val cat = "sc$id"; val reel = "sr$id"
            f.receipt(transport.push(f.envelope("scc$id", "categories", cat, "CREATE", 0, buildJsonObject { put("name", "Alpha") })))
            f.receipt(transport.push(f.envelope("scr$id", "reels", reel, "CREATE", 0, f.reelPayload(reel))))
            f.receipt(transport.push(f.envelope("scm$id", "memberships", reel, "CREATE", 0, f.membershipPayload(reel, cat))))
            // Another device renames the category: a DELETE built on revision 1 is now stale.
            f.receipt(transport.push(f.envelope("scu$id", "categories", cat, "UPDATE", 1, buildJsonObject { put("name", "Beta") })))

            val outcome = transport.push(f.deleteEnvelope("scd$id", "categories", cat, 1))
            val receipt = f.receipt(outcome)
            assertEquals("a stale DELETE is a recorded conflict, not a references wait", "CONFLICT", f.status(receipt))
            assertEquals(2L, f.resultRevision(receipt))
            assertTrue(f.receiptExists(s.uid, "scd$id"))
            assertFalse(f.doc(s.uid, "categories", cat).getBoolean("deleted") == true)
        }
    }

    @Test fun aDeleteOfATombstonedCategoryIsAConflictNotAWait() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val cat = "tc$id"; val reel = "tr$id"
            f.receipt(transport.push(f.envelope("tcc$id", "categories", cat, "CREATE", 0, buildJsonObject { put("name", "Alpha") })))
            f.receipt(transport.push(f.envelope("tcr$id", "reels", reel, "CREATE", 0, f.reelPayload(reel))))
            f.receipt(transport.push(f.envelope("tcm$id", "memberships", reel, "CREATE", 0, f.membershipPayload(reel, cat))))
            // The documented check-then-commit race (AD-2): a tombstone committed while a live reference
            // exists. Produced here by a rules-compliant tombstoning write that skips the client precheck.
            firestore().collection("users/${s.uid}/categories").document(cat).set(mapOf(
                "id" to cat, "uid" to s.uid, "schemaVersion" to 1L, "revision" to 2L, "deleted" to true,
                "payload" to emptyMap<String, Any>()
            )).awaitResult()

            val receipt = f.receipt(transport.push(f.deleteEnvelope("tcd$id", "categories", cat, 1)))
            assertEquals("a tombstoned target is a recorded conflict even with a live reference", "CONFLICT", f.status(receipt))
            assertTrue(f.receiptExists(s.uid, "tcd$id"))
        }
    }

    @Test fun aDeleteOfAMissingCategoryIsAConflict() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val receipt = f.receipt(transport.push(f.deleteEnvelope("mcd$id", "categories", "mc$id", 1)))
            assertEquals("CONFLICT", f.status(receipt))
            assertTrue(f.receiptExists(s.uid, "mcd$id"))
        }
    }

    // ---- D-1: a stale-view category delete converges -------------------------------------------

    @Test fun aStaleViewCategoryDeleteConvergesOnTheProductionTransport() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val cat = "vc$id"; val reel = "vr$id"
            val clock = Clock()
            val store = s.store
            val dao = s.db.firebaseSyncDao()
            val engine = SyncEngine(store, transport, now = { clock.now })

            // This installation publishes a category and a reel; nobody references the category yet.
            store.edit("categories", cat, buildJsonObject { put("name", "Race category") })
            store.edit("reels", reel, f.reelPayload(reel))
            engine.pushOnce()
            assertEquals(1L, dao.base(s.uid, "categories", cat)?.revision)
            assertEquals(1L, dao.base(s.uid, "reels", reel)?.revision)

            // Another device files the reel under the category; this device has not pulled it.
            f.receipt(transport.push(f.envelope("vbm$id", "memberships", reel, "CREATE", 0, f.membershipPayload(reel, cat))))

            // The stale-view deletion: no reference is known locally, so the DELETE is enqueued at once.
            val outcome = store.requestMetadataDelete("categories", cat)
            assertTrue("expected an enqueued DELETE, got $outcome", outcome is MetadataDelete.ENQUEUED)
            val deletion = dao.operations(s.uid).single {
                it.kind == "categories" && it.id == cat &&
                    Json.parseToJsonElement(it.envelope).jsonObject["kind"]?.jsonPrimitive?.content == "DELETE"
            }

            pass(store, engine, clock)
            // While the reference exists the deletion waits: retained, retryable, no receipt.
            val waiting = dao.operation(s.uid, deletion.operationId)
            assertTrue("the deletion must not be retired while it waits: $waiting",
                waiting?.state in setOf("RETRY", "READY", "ACKED"))
            if (waiting?.state != "ACKED") assertFalse(f.receiptExists(s.uid, deletion.operationId))

            repeat(MAX_PASSES) { pass(store, engine, clock) }

            assertTrue("the cloud category must be a tombstone",
                f.doc(s.uid, "categories", cat).getBoolean("deleted") == true)
            val membership = f.doc(s.uid, "memberships", reel)
            assertFalse(membership.getBoolean("deleted") == true)
            assertNull("no live cloud membership may reference the deleted category",
                membership.getString("payload.categoryId"))
            val categoryOps = dao.operations(s.uid).filter { it.kind == "categories" && it.id == cat }
            assertEquals("exactly one category operation (the original CREATE excluded): $categoryOps",
                1, categoryOps.count { Json.parseToJsonElement(it.envelope).jsonObject["kind"]?.jsonPrimitive?.content == "DELETE" })
            val settled = requireNotNull(dao.operation(s.uid, deletion.operationId))
            assertEquals("ACKED", settled.state)
            assertEquals("the original request is retried, never replaced",
                deletion.envelope, settled.envelope)
            assertEquals(Json.parseToJsonElement(deletion.envelope),
                Json.parseToJsonElement(requireNotNull(settled.receipt)).jsonObject["request"])
            val refused = dao.operations(s.uid).filter { it.state in setOf("CONFLICT", "REJECTED") }
            assertTrue("no conflict or rejection may be fabricated: $refused", refused.isEmpty())
        }
    }

    // ---- D-4: the receiving device files no false conflict -------------------------------------

    @Test fun aReceivingDeviceDoesNotConflictWhenTheTombstonePrecedesTheDetachedMembership() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val cat = "rc$id"; val reel = "rr$id"
            val clock = Clock()
            val store = s.store
            val dao = s.db.firebaseSyncDao()
            val engine = SyncEngine(store, transport, now = { clock.now })

            store.edit("categories", cat, buildJsonObject { put("name", "Shared") })
            store.edit("reels", reel, f.reelPayload(reel))
            engine.pushOnce()
            // Another device files the reel; this device learns it (membership base revision 1).
            f.receipt(transport.push(f.envelope("rbm$id", "memberships", reel, "CREATE", 0, f.membershipPayload(reel, cat))))
            pass(store, engine, clock)
            assertEquals(1L, dao.base(s.uid, "memberships", reel)?.revision)

            // The other device performs a correct keep-Reels delete: detach first, then the category.
            f.receipt(transport.push(f.envelope("rbu$id", "memberships", reel, "UPDATE", 1, f.membershipPayload(reel, null))))
            assertEquals("ACCEPTED", f.status(f.receipt(transport.push(f.deleteEnvelope("rbd$id", "categories", cat, 1)))))

            repeat(2) { pass(store, engine, clock) }

            val membershipOps = dao.operations(s.uid).filter { it.kind == "memberships" && it.id == reel }
            assertTrue("no membership work may be refused or left unsettled: ${membershipOps.map { it.state to it.error }}",
                membershipOps.all { it.state == "ACKED" || it.state == "RESOLVED" })
            assertTrue("no review-required membership draft may be created",
                dao.draft(s.uid, "memberships", reel)?.reason != FirebaseSyncStore.REVIEW_REQUIRED)
            val base = requireNotNull(dao.base(s.uid, "memberships", reel))
            assertEquals(2L, base.revision)
            assertNull(categoryId(Json.parseToJsonElement(base.payload).jsonObject))
            assertTrue(requireNotNull(dao.base(s.uid, "categories", cat)).deleted)
        }
    }

    private companion object {
        const val BACKOFF_CEILING_MS = 301_000L
        const val MAX_PASSES = 6
    }
}

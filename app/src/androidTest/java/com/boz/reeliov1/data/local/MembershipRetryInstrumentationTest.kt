package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.sync.AccountSession
import com.boz.reeliov1.data.sync.EmulatorEndpoints
import com.boz.reeliov1.data.sync.EmulatorSyncRuntime
import com.boz.reeliov1.data.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * T01 retry and ordering evidence.
 *
 * Three gaps are closed here, and every case below is written to fail against the behaviour it
 * replaces:
 *
 *  1. `membershipParentsVisible()` ORed a metadata parent with a knowledge parent, so a tombstoned
 *     metadata reel could still schedule a membership when `knowledge/{reelId}` was live. Metadata is
 *     authoritative in the transport and the rules; it must be authoritative locally too.
 *  2. The production transport classified *every* membership without a resolvable `reelId` as
 *     `PARENT_PENDING`. A membership **DELETE** carries an empty payload by protocol, so it waited
 *     forever rather than settling through the CAS/tombstone decision.
 *  3. Rapid A→B→null was only proven for A→B. The successor must carry the latest null intent and
 *     the first operation must stay the single immutable request until it settles.
 *
 * The transport cases run the real [com.boz.reeliov1.data.sync.FirestoreSyncTransport] against the
 * demo Firestore emulator — not the acceptance service's fabricated receipts — so ordering and
 * tombstone classification are proven against actual documents and rules.
 */
@RunWith(AndroidJUnit4::class)
class MembershipRetryInstrumentationTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private val reelPayload = buildJsonObject {
        put("title", "Retry fixture")
        put("originalUrl", "https://example.invalid/reel")
        put("platform", "other")
    }

    private suspend fun emulatorFixture(block: suspend (EmulatorSyncRuntime, AccountSession, FirebaseLibraryRouter) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        LibraryRepositoryProvider.deactivateRoom()
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        val session = runtime.start()
        val repository = LibraryRepositoryProvider.create(app) as FirebaseLibraryRouter
        try {
            block(runtime, session, repository)
        } finally {
            LibraryRepositoryProvider.deactivateRoom()
        }
    }

    private fun canonicalReel(uid: String, id: String, syncState: String) = ReelEntity(
        id = id, userId = uid, platform = "other", platformContentId = id, canonicalIdentity = null,
        contentType = "video", originalUrl = "https://example.invalid/reel", canonicalUrl = null,
        metadataJson = "{}", mediaJson = "{}", transcriptJson = "{}", processingJson = "{}",
        schemaVersion = 1, revision = 1, createdAtMs = 1, updatedAtMs = 1, deletedAtMs = null,
        syncState = syncState, remoteVersion = 0, baseRemoteVersion = 0
    )

    private fun base(uid: String, kind: String, id: String, revision: Long, deleted: Boolean, payload: String) =
        FirebaseBase(uid, kind, id, revision, deleted, payload)

    private fun successorDraft(uid: String, reelId: String, categoryId: String?) = FirebaseDraft(
        uid = uid, kind = "memberships", id = reelId, version = 1, deleted = false,
        payload = membershipPayload(reelId, categoryId), basis = 0,
        reason = FirebaseSyncStore.PENDING_SUCCESSOR
    )

    private fun membershipPayload(reelId: String, categoryId: String?) = buildJsonObject {
        put("reelId", reelId)
        put("categoryId", categoryId?.let(::JsonPrimitive) ?: JsonNull)
    }.toString()

    /** Claims the next due operation and settles it with the exact receipt the transport would. */
    private suspend fun acknowledgeNext(s: AccountSession): FirebaseOperation {
        val op = requireNotNull(s.store.claim(System.currentTimeMillis(), "membership-retry-test"))
        val request = Json.parseToJsonElement(op.envelope).jsonObject
        val deleting = request.getValue("kind").jsonPrimitive.content == "DELETE"
        val result = buildJsonObject {
            put("id", op.id)
            put("uid", s.uid)
            put("schemaVersion", 1)
            put("revision", request.getValue("baseRevision").jsonPrimitive.content.toLong() + 1)
            put("deleted", deleting)
            put("payload", if (deleting) buildJsonObject { } else request.getValue("payload"))
        }
        s.store.receipt(op, buildJsonObject {
            put("schemaVersion", 1)
            put("request", request)
            put("status", "ACCEPTED")
            put("result", result)
        })
        return op
    }

    private fun receiptStatus(operation: FirebaseOperation): String =
        Json.parseToJsonElement(requireNotNull(operation.receipt)).jsonObject.getValue("status").jsonPrimitive.content

    // --- local parent precedence ---------------------------------------------------------------

    @Test fun aMetadataTombstoneBlocksASuccessorEvenWhileKnowledgeIsLive(): Unit = runBlocking {
        emulatorFixture { _, s, _ ->
            val dao = s.db.firebaseSyncDao()
            val reel = UUID.randomUUID().toString()
            val category = UUID.randomUUID().toString()
            dao.base(base(s.uid, "reels", reel, 2, deleted = true, payload = "{}"))
            dao.base(base(s.uid, "knowledge", reel, 3, deleted = false, payload = """{"title":"Live"}"""))
            dao.base(base(s.uid, "categories", category, 1, deleted = false, payload = """{"name":"C"}"""))
            dao.draft(successorDraft(s.uid, reel, category))

            // The old OR-expression saw the live knowledge row and scheduled the move anyway.
            assertEquals(0, s.store.reconcileMemberships())
            assertTrue(dao.operations(s.uid).none { it.kind == "memberships" })
            assertEquals(FirebaseSyncStore.PENDING_SUCCESSOR, dao.draft(s.uid, "memberships", reel)!!.reason)
        }
    }

    @Test fun liveKnowledgeIsTheParentOnlyWhenNoMetadataDocumentExists(): Unit = runBlocking {
        emulatorFixture { _, s, _ ->
            val dao = s.db.firebaseSyncDao()
            val reel = UUID.randomUUID().toString()
            val category = UUID.randomUUID().toString()
            dao.base(base(s.uid, "knowledge", reel, 3, deleted = false, payload = """{"title":"Live"}"""))
            dao.base(base(s.uid, "categories", category, 1, deleted = false, payload = """{"name":"C"}"""))
            dao.draft(successorDraft(s.uid, reel, category))

            assertEquals(1, s.store.reconcileMemberships())
            val operation = dao.operations(s.uid).single { it.kind == "memberships" }
            val request = Json.parseToJsonElement(operation.envelope).jsonObject
            assertEquals(category, request.getValue("payload").jsonObject.getValue("categoryId").jsonPrimitive.content)
        }
    }

    @Test fun anAcknowledgedKnowledgeParentLetsTheHeldSuccessorSettle(): Unit = runBlocking {
        emulatorFixture { _, s, r ->
            val dao = s.db.firebaseSyncDao()
            val reel = UUID.randomUUID().toString()
            val category = UUID.randomUUID().toString()
            s.db.libraryDao().insertReel(canonicalReel(s.uid, reel, SyncStates.PENDING))
            dao.base(base(s.uid, "categories", category, 1, deleted = false, payload = """{"name":"C"}"""))

            // The first move is an immutable request even though its canonical parent is unpublished.
            r.setCategory(reel, category)
            val first = dao.operations(s.uid).single { it.kind == "memberships" }
            // A later move waits behind it as a successor draft, never as a second overlapping request.
            r.setCategory(reel, null)
            assertEquals(1, dao.operations(s.uid).count { it.kind == "memberships" })
            assertEquals(FirebaseSyncStore.PENDING_SUCCESSOR, dao.draft(s.uid, "memberships", reel)!!.reason)
            assertEquals(0, s.store.reconcileMemberships())

            // The second drain acknowledges the knowledge parent and the first move together.
            dao.base(base(s.uid, "knowledge", reel, 1, deleted = false, payload = """{"title":"Live"}"""))
            acknowledgeNext(s)
            assertEquals("ACKED", dao.operation(s.uid, first.operationId)!!.state)

            assertEquals(1, s.store.reconcileMemberships())
            val successor = dao.operations(s.uid).single {
                it.kind == "memberships" && it.operationId != first.operationId
            }
            val request = Json.parseToJsonElement(successor.envelope).jsonObject
            assertEquals(1L, request.getValue("baseRevision").jsonPrimitive.content.toLong())
            assertTrue(request.getValue("payload").jsonObject.getValue("categoryId") is JsonNull)
            acknowledgeNext(s)
            assertEquals("ACKED", dao.operation(s.uid, successor.operationId)!!.state)
            assertEquals(JsonNull, Json.parseToJsonElement(dao.base(s.uid, "memberships", reel)!!.payload).jsonObject["categoryId"])
        }
    }

    @Test fun aConflictNeverAutoPromotesTheHeldSuccessor(): Unit = runBlocking {
        emulatorFixture { _, s, _ ->
            val dao = s.db.firebaseSyncDao()
            val reel = UUID.randomUUID().toString()
            val category = UUID.randomUUID().toString()
            dao.base(base(s.uid, "reels", reel, 1, deleted = false, payload = "{}"))
            dao.base(base(s.uid, "categories", category, 1, deleted = false, payload = """{"name":"C"}"""))
            dao.draft(successorDraft(s.uid, reel, category))
            dao.insert(
                FirebaseOperation(
                    uid = s.uid, operationId = "op-conflict", kind = "memberships", id = reel,
                    envelope = "{}", draftVersion = 1, state = "CONFLICT",
                    receipt = """{"schemaVersion":1,"request":{},"status":"CONFLICT","result":null}"""
                )
            )

            // A conflict is explicit evidence awaiting review: the successor must not rebase itself.
            assertEquals(0, s.store.reconcileMemberships())
            assertEquals(1, dao.operations(s.uid).count { it.kind == "memberships" })
            assertEquals(FirebaseSyncStore.PENDING_SUCCESSOR, dao.draft(s.uid, "memberships", reel)!!.reason)
        }
    }

    @Test fun aTerminalRefusalBecomesAReviewItemInsteadOfBeingRetried(): Unit = runBlocking {
        emulatorFixture { _, s, _ ->
            val dao = s.db.firebaseSyncDao()
            val reel = UUID.randomUUID().toString()
            val category = UUID.randomUUID().toString()
            dao.base(base(s.uid, "reels", reel, 1, deleted = false, payload = "{}"))
            dao.base(base(s.uid, "categories", category, 1, deleted = false, payload = """{"name":"C"}"""))
            dao.draft(successorDraft(s.uid, reel, category))
            dao.insert(
                FirebaseOperation(
                    uid = s.uid, operationId = "op-rejected", kind = "memberships", id = reel,
                    envelope = "{}", draftVersion = 1, state = "REJECTED", error = "INVALID_ENVELOPE"
                )
            )

            assertEquals(0, s.store.reconcileMemberships())
            assertEquals(1, dao.operations(s.uid).count { it.kind == "memberships" })
            assertEquals("REVIEW_REQUIRED", dao.draft(s.uid, "memberships", reel)!!.reason)
        }
    }

    @Test fun aNewerSuccessorDraftSurvivesReopeningTheDatabase(): Unit = runBlocking {
        val path = java.io.File(app.noBackupFilesDir, "membership-retry-reopen/${UUID.randomUUID()}.db")
        requireNotNull(path.parentFile).mkdirs()
        val uid = "owner-reopen"
        val reel = UUID.randomUUID().toString()
        val draft = FirebaseDraft(
            uid = uid, kind = "memberships", id = reel, version = 2, deleted = false,
            payload = membershipPayload(reel, "second"), basis = 1,
            reason = FirebaseSyncStore.PENDING_SUCCESSOR
        )
        val first = ReelioDatabase.createEmulator(app, path.absolutePath, VerifiedMediaPublicationPolicy)
        try {
            first.firebaseSyncDao().draft(draft)
        } finally {
            first.close()
        }
        val reopened = ReelioDatabase.createEmulator(app, path.absolutePath, VerifiedMediaPublicationPolicy)
        try {
            assertEquals(draft, reopened.firebaseSyncDao().draft(uid, "memberships", reel))
        } finally {
            reopened.close()
        }
    }

    @Test fun rapidAToBToNullConvergesOnTheLatestNullIntent(): Unit = runBlocking {
        emulatorFixture { _, s, r ->
            val dao = s.db.firebaseSyncDao()
            val reel = UUID.randomUUID().toString()
            val first = UUID.randomUUID().toString()
            val second = UUID.randomUUID().toString()
            s.db.libraryDao().insertReel(canonicalReel(s.uid, reel, SyncStates.PENDING))
            dao.base(base(s.uid, "reels", reel, 1, deleted = false, payload = reelPayload.toString()))
            dao.base(base(s.uid, "categories", first, 1, deleted = false, payload = """{"name":"A"}"""))
            dao.base(base(s.uid, "categories", second, 1, deleted = false, payload = """{"name":"B"}"""))

            r.setCategory(reel, first)
            r.setCategory(reel, second)
            r.setCategory(reel, null)
            val operations = dao.operations(s.uid).filter { it.kind == "memberships" }
            assertEquals(1, operations.size)
            assertEquals(FirebaseSyncStore.PENDING_SUCCESSOR, dao.draft(s.uid, "memberships", reel)!!.reason)

            acknowledgeNext(s)
            assertEquals(1, s.store.reconcileMemberships())
            val successor = dao.operations(s.uid).single {
                it.kind == "memberships" && it.operationId != operations.single().operationId
            }
            assertTrue(
                Json.parseToJsonElement(successor.envelope).jsonObject
                    .getValue("payload").jsonObject.getValue("categoryId") is JsonNull
            )
            acknowledgeNext(s)
            assertEquals("ACKED", dao.operation(s.uid, successor.operationId)!!.state)
            val settled = dao.base(s.uid, "memberships", reel)!!
            assertEquals(JsonNull, Json.parseToJsonElement(settled.payload).jsonObject["categoryId"])
            assertTrue(!settled.deleted)
            assertEquals(2L, settled.revision)
        }
    }

    // --- production transport against the demo Firestore emulator -------------------------------

    @Test fun theProductionTransportRetriesAnAbsentParentWithTheSameImmutableEnvelope(): Unit = runBlocking {
        emulatorFixture { runtime, s, _ ->
            val dao = s.db.firebaseSyncDao()
            val reel = UUID.randomUUID().toString()
            s.store.edit("memberships", reel, buildJsonObject {
                put("reelId", reel)
                put("categoryId", JsonNull)
            })
            val transport = runtime.productionTransport(s)
            val original = dao.operations(s.uid).single()
            SyncEngine(s.store, transport).pushOnce()

            val retried = dao.operation(s.uid, original.operationId)!!
            assertEquals("RETRY", retried.state)
            assertEquals("PARENT_PENDING", retried.error)
            assertEquals(original.envelope, retried.envelope)
            assertNull(retried.receipt)
            assertEquals(1, dao.operations(s.uid).count { it.kind == "memberships" })

            // Publish the reel parent. The retry deadline is real; advancing the clock is how the
            // worker's wake calculation reaches it without rewriting durable state.
            s.store.edit("reels", reel, reelPayload)
            // One drain for the parent itself; the membership is not yet due (the retry deadline is
            // real, about two seconds out), so the two operations cannot race in a single claim loop.
            SyncEngine(s.store, transport).pushOnce()
            assertEquals("ACKED", dao.operations(s.uid).single { it.kind == "reels" }.state)
            SyncEngine(s.store, transport, now = { System.currentTimeMillis() + 60_000 }).pushOnce()
            val settled = dao.operation(s.uid, original.operationId)!!
            assertEquals("ACKED", settled.state)
            assertEquals("ACCEPTED", receiptStatus(settled))
            assertEquals(original.envelope, settled.envelope)
        }
    }

    @Test fun theProductionTransportSettlesAMembershipDeleteInsteadOfWaitingForParents(): Unit = runBlocking {
        emulatorFixture { runtime, s, _ ->
            val dao = s.db.firebaseSyncDao()
            val reel = UUID.randomUUID().toString()
            val transport = runtime.productionTransport(s)
            val engine = SyncEngine(s.store, transport)

            s.store.edit("reels", reel, reelPayload)
            engine.pushOnce()
            assertEquals("ACKED", dao.operations(s.uid).single { it.kind == "reels" }.state)

            s.store.edit("memberships", reel, buildJsonObject {
                put("reelId", reel)
                put("categoryId", JsonNull)
            })
            engine.pushOnce()
            val create = dao.operations(s.uid).single { it.kind == "memberships" }
            assertEquals("ACKED", create.state)

            // A DELETE carries an empty payload. The old classifier read that as "parent absent" and
            // retried forever; it must instead reach the CAS decision and tombstone the document.
            s.store.edit("memberships", reel, buildJsonObject { }, delete = true)
            engine.pushOnce()
            val settled = dao.operations(s.uid).single { it.kind == "memberships" && it.envelope.contains("\"DELETE\"") }
            assertEquals("ACKED", settled.state)
            assertEquals("ACCEPTED", receiptStatus(settled))
            assertNotNull(settled.receipt)
            assertNull(settled.error)
        }
    }
}
package com.boz.reeliov1.data.sync

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.FirebaseOperation
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.SyncWirePolicy
import com.boz.reeliov1.data.local.WriteResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase I T03 — a receipt is not a verdict on the user's work.
 *
 * The server may have accepted an operation while the local receipt transaction fails (disk full,
 * busy database). The old engine turned every such failure into `REJECTED`, retiring a request the
 * cloud had already committed and making recovery from it impossible. These tests use the real
 * Room store, a recording transport and SQL triggers as deterministic fault injection — no sleeps.
 */
@RunWith(AndroidJUnit4::class)
class IssueAReceiptFailureTest {
    private lateinit var db: ReelioDatabase
    private lateinit var store: FirebaseSyncStore
    private val uid = "uid-receipt-failure"
    private val reelId = "6f1c1f7e-0000-4000-8000-000000000101"
    private var nowMs = 1_000L

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ReelioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = FirebaseSyncStore(db, uid, "generation-1")
        store.activate()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun acceptedServerWriteAndLocalSqlFailureReplaysSameOperation() = runBlocking {
        val operation = publishAndGetOperation()
        val transport = RecordingTransport()
        val engine = SyncEngine(store, transport, now = { nowMs })
        // The receipt transaction writes the base, the knowledge observation and the component
        // ledger. Aborting the component update proves the *whole* receipt rolls back.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER inject_receipt_failure BEFORE UPDATE ON recovery_component BEGIN SELECT RAISE(ABORT, 'INJECTED_STORAGE_FAILURE'); END"
        )
        try {
            val outcome = engine.pushOnce()

            assertEquals("a local persistence failure is not a rejected operation", 1, outcome.failed)
            assertNotNull(outcome.failure)
            val afterFailure = operation(operation.operationId)
            assertEquals("RETRY", afterFailure.state)
            assertNull("no partial base may survive the rolled-back receipt", db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
            assertNull(ackedGeneration("REEL", reelId))
            assertNull(ackedGeneration("NOTE", noteId))
            assertNull(knowledgeRevision())
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS inject_receipt_failure")
        }

        // The identical immutable request is still the only work item; replaying its exact receipt
        // settles it once, and there is exactly one server effect (one push, one base revision).
        nowMs = 61_000L
        val reclaimed = requireNotNull(store.claim(nowMs))
        assertEquals(operation.operationId, reclaimed.operationId)
        assertEquals(operation.envelope, reclaimed.envelope)
        store.receipt(reclaimed, requireNotNull(transport.lastReceipt))

        assertEquals("ACKED", operation(operation.operationId).state)
        assertEquals(1, transport.pushes)
        assertEquals(1L, db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId)?.revision)
        assertEquals(1L, knowledgeRevision())
        assertEquals(1L, ackedGeneration("REEL", reelId))
    }

    @Test
    fun diskFailureWhileRecordingRetryLeavesClaimRecoverable() = runBlocking {
        val operation = publishAndGetOperation()
        val transport = RecordingTransport()
        val engine = SyncEngine(store, transport, now = { nowMs })
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER inject_receipt_failure BEFORE UPDATE ON recovery_component BEGIN SELECT RAISE(ABORT, 'INJECTED_STORAGE_FAILURE'); END"
        )
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER inject_retry_failure BEFORE UPDATE ON firebase_outbox WHEN NEW.state = 'RETRY' BEGIN SELECT RAISE(ABORT, 'INJECTED_RETRY_FAILURE'); END"
        )
        try {
            val outcome = engine.pushOnce()

            // A second storage fault must be reported, not crash the drain and not fabricate state.
            assertEquals(1, outcome.failed)
            assertNotNull(outcome.failure)
            val afterFailure = operation(operation.operationId)
            assertEquals("a failed RETRY write leaves the claim for lease/process reclaim", "CLAIMED", afterFailure.state)
            assertNotNull(afterFailure.claim)
            assertNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS inject_retry_failure")
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS inject_receipt_failure")
        }

        // The lease expires; the same operation is reclaimed and settles with its exact receipt.
        nowMs = 62_000L
        val reclaimed = requireNotNull(store.claim(nowMs))
        assertEquals(operation.operationId, reclaimed.operationId)
        store.receipt(reclaimed, requireNotNull(transport.lastReceipt))
        assertEquals("ACKED", operation(operation.operationId).state)
        assertEquals(1, transport.pushes)
    }

    @Test
    fun integrityFailureIsTerminalWithoutAcknowledgement() = runBlocking {
        val operation = publishAndGetOperation()
        // A receipt whose request bytes are not the immutable envelope is an explicit integrity
        // violation: it is retained as terminal evidence and no component/base is settled.
        val engine = SyncEngine(store, RecordingTransport(forgedRequest = true), now = { nowMs })

        val outcome = engine.pushOnce()

        assertEquals(1, outcome.failed)
        assertEquals("REJECTED", operation(operation.operationId).state)
        assertEquals("a terminal rejection retains the diagnostic code", operation(operation.operationId).attempt, 1)
        assertNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertNull(ackedGeneration("REEL", reelId))
        assertNull(knowledgeRevision())
    }

    @Test
    fun staleOwnerNeverRejectsReplacementWork() = runBlocking {
        val operation = publishAndGetOperation()
        val replacement = FirebaseSyncStore(db, uid, "generation-2")
        // The push is the last moment before receipt application; the session is replaced while the
        // request is in flight. The old attempt must stop without mutating the replacement's work.
        val engine = SyncEngine(store, RecordingTransport(onPush = { replacement.activate() }), now = { nowMs })

        val outcome = engine.pushOnce()

        assertEquals(1, outcome.failed)
        val afterFailure = operation(operation.operationId)
        assertEquals("a stale owner never turns an accepted request into a rejection", "CLAIMED", afterFailure.state)
        assertEquals(operation.envelope, afterFailure.envelope)
        assertNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertNull(ackedGeneration("REEL", reelId))
        assertNull(knowledgeRevision())
    }

    // ------------------------------------------------------------------ fixture

    private val noteId = "6f1c1f7e-0000-4000-8000-000000000102"

    private suspend fun publishAndGetOperation(): FirebaseOperation {
        val local = LocalWriteStore(db)
        assertTrue(local.saveReel(uid, "save-reel", reel()) is WriteResult.Applied)
        assertTrue(local.addNote(uid, "add-note", NoteEntity(noteId, reelId, uid, "keep this text", 1, 2, null, SyncStates.PENDING, 0, 1)) is WriteResult.Applied)
        val runtime = KnowledgeRuntime(db, store, transfer())
        val published = runtime.bridge.publish(uid, reelId)
        assertTrue("expected enqueue, got $published", published is KnowledgeSyncBridge.Publish.Enqueued)
        return db.firebaseSyncDao().operations(uid).single()
    }

    private suspend fun operation(operationId: String): FirebaseOperation =
        requireNotNull(db.firebaseSyncDao().operation(uid, operationId))

    private fun knowledgeRevision(): Long? = db.openHelper.readableDatabase.query(
        "SELECT appliedRevision FROM knowledge_remote_state WHERE userId=? AND reelId=?",
        arrayOf(uid, reelId)
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    private fun ackedGeneration(type: String, id: String): Long? = db.openHelper.readableDatabase.query(
        "SELECT ackedGeneration FROM recovery_component WHERE userId=? AND componentType=? AND componentId=?",
        arrayOf(uid, type, id)
    ).use { cursor -> if (!cursor.moveToFirst()) null else if (cursor.isNull(0)) null else cursor.getLong(0) }

    private fun transfer() = R2Transfer(
        "https://worker.test",
        R2Transfer.TokenSource { "id-token" },
        R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }
    )

    private fun reel() = ReelEntity(
        id = reelId, userId = uid, platform = "INSTAGRAM", platformContentId = "ABC123",
        canonicalIdentity = "instagram:ABC123", contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/ABC123", canonicalUrl = "https://www.instagram.com/reel/ABC123",
        metadataJson = """{"title":"A reel"}""", mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"a transcript","segments":[]}""",
        processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"summary","explanation":"why","key_points":["point"]},"en":{"summary":"summary","explanation":"why","key_points":["point"]}}""",
        schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null, syncState = SyncStates.PENDING, remoteVersion = 0, baseRemoteVersion = 0
    )

    /**
     * A transport that records the exact receipt it produced. [forgedRequest] answers with a request
     * that is not the envelope; [onPush] runs the moment the server has answered, before the receipt
     * is persisted — the crash/session-replacement window the engine must survive.
     */
    private class RecordingTransport(
        private val forgedRequest: Boolean = false,
        private val onPush: suspend () -> Unit = {}
    ) : SyncTransport {
        var pushes = 0
        var lastReceipt: JsonObject? = null

        override suspend fun push(envelope: String): PushOutcome {
            pushes += 1
            val request = Json.parseToJsonElement(envelope).jsonObject
            val base = request.getValue("baseRevision").jsonPrimitive.long
            val entityId = requireNotNull(request["entityId"]?.jsonPrimitive?.contentOrNull)
            val receipt = buildJsonObject {
                put("schemaVersion", 1)
                put("request", if (forgedRequest) buildJsonObject { put("forged", true) } else request)
                put("status", "ACCEPTED")
                put("result", buildJsonObject {
                    put("id", entityId)
                    put("uid", UID)
                    put("schemaVersion", 1)
                    put("revision", base + 1)
                    put("deleted", false)
                    put("payload", request.getValue("payload"))
                })
            }
            lastReceipt = receipt
            onPush()
            return PushOutcome.Receipt(receipt)
        }

        override suspend fun pull(kind: String, limit: Int, cursorId: String?): PullOutcome =
            PullOutcome.Collection(emptyList(), complete = true)

        companion object { const val UID = "uid-receipt-failure" }
    }
}

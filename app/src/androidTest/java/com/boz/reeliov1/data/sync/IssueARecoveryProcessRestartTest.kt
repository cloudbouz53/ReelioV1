package com.boz.reeliov1.data.sync

import android.os.Process
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.local.FirebaseLibraryRouter
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryActionStates
import com.boz.reeliov1.data.local.RecoveryAliasPolicies
import com.boz.reeliov1.data.local.RecoveryConflictEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.SyncWirePolicy
import com.boz.reeliov1.data.local.WriteResult
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.FirebaseFirestore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * T16 — five real-process phases for Save-as-New, lost receipt and successor scheduling.
 *
 * The wrapper (`firebase/run-phase-i-acceptance.sh --process`) force-stops the isolated validation
 * package between phases. Identity crosses the boundary only through the private fixture file and
 * durable Room rows; no phase may rely on another phase's process memory.
 */
@RunWith(AndroidJUnit4::class)
class IssueARecoveryProcessRestartTest {
    private val fixtureName = "phase-i-recovery-process.json"
    private val commitMarker = "phase-i-recovery-commit-ready"
    private val receiptMarker = "phase-i-recovery-lost-receipt-ready"
    private val deleteReceiptMarker = "phase-i-delete-lost-receipt-ready"

    @Test
    fun phases() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stage5Emulators") == "true")
        val phase = args.getString("phaseIProcess") ?: error("phaseIProcess is required")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = context.noBackupFilesDir
        val fixtureFile = File(root, fixtureName)
        // R12 keeps its own handoff file so a delete run never inherits the T16 fixture.
        val deleteFixtureFile = File(root, "phase-i-delete-process.json")
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        when (phase) {
            "prepare" -> {
                runtime.signOut()
                val session = runtime.start()
                val reelId = UUID.randomUUID().toString()
                val noteId = UUID.randomUUID().toString()
                val deletedId = UUID.randomUUID().toString()
                session.db.withTransaction {
                    session.db.libraryDao().insertReel(reel(session.uid, reelId))
                    session.db.libraryDao().advanceRecoveryGeneration(session.uid, "REEL", reelId)
                    session.db.libraryDao().insertNote(note(noteId, reelId, session.uid, "live copy body"))
                    session.db.libraryDao().insertNote(note(deletedId, reelId, session.uid, "deleted copy body", 1_700_000_000_500L))
                    session.db.libraryDao().advanceRecoveryGeneration(session.uid, "NOTE", noteId)
                    session.db.libraryDao().advanceRecoveryGeneration(session.uid, "NOTE", deletedId)
                    session.db.libraryDao().insertRecoveryConflict(RecoveryConflictEntity(
                        session.uid, reelId, 2, false, "REMOTE_TOMBSTONE_BLOCKS_PUBLISH", "OPEN", "{}", "{}"
                    ))
                }
                val recovery = KnowledgeConflictRecovery(session.db, session.store)
                val review = recovery.review(reelId)
                val actionId = UUID.randomUUID().toString()
                val reserved = recovery.reserve(review.reviewId, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
                assertTrue("reserve failed: $reserved", reserved is ReservationResult.Reserved)
                val preparation = RecoveryContentPreparation(
                    session.db, session.store, channels = null, transfer = null
                ).prepare(review.reviewId, actionId)
                assertTrue("preparation failed: $preparation", preparation is RecoveryContentPreparation.PreparationResult.Prepared)
                fixtureFile.writeText(buildJsonObject {
                    put("uid", session.uid)
                    put("generation", session.generation)
                    put("reelId", reelId)
                    put("reviewId", review.reviewId)
                    put("digest", review.digest)
                    put("actionId", actionId)
                    put("targetReelId", (reserved as ReservationResult.Reserved).reservation.targetReelId)
                    put("pid", Process.myPid())
                }.toString())
                // Let the SDK's asynchronous credential persistence settle before the harness stops
                // this process; otherwise the next phase cannot recover the same owner.
                delay(2_000)
            }

            "commit-copy" -> {
                val expected = read(fixtureFile)
                val session = runtime.start()
                assertEquals(expected.getValue("uid").jsonPrimitive.content, session.uid)
                assertNotEquals(expected.getValue("pid").content().toInt(), Process.myPid())
                val result = KnowledgeConflictRecovery(session.db, session.store).saveAsNew(
                    expected.getValue("reviewId").content(),
                    expected.getValue("digest").content(),
                    expected.getValue("actionId").content(),
                    RecoveryAliasPolicy.REQUIRE_AVAILABLE
                )
                assertTrue("commit failed: $result", result is RecoveryResult.Saved)
                val target = expected.getValue("targetReelId").content()
                assertEquals(target, (result as RecoveryResult.Saved).targetReelId)
                // Marker written immediately after the transaction commit, before any UI success.
                File(root, commitMarker).writeText(buildJsonObject {
                    put("targetReelId", target)
                    put("pid", Process.myPid())
                }.toString())
                delay(3_000) // The wrapper force-stops at the marker; this only bounds the run.
            }

            "send-lost-receipt" -> {
                val expected = read(fixtureFile)
                val session = runtime.start()
                val target = expected.getValue("targetReelId").content()
                KnowledgeRuntime(session.db, session.store, null).cycle()
                val op = session.db.firebaseSyncDao().operations(session.uid)
                    .firstOrNull { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == target && it.state == "READY" }
                    ?: error("no READY copy CREATE")
                val claimed = requireNotNull(session.store.claim(System.currentTimeMillis(), "phase-i-send"))
                assertEquals(op.operationId, claimed.operationId)
                val firestore = FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
                val outcome = FirestoreSyncTransport(firestore, session.uid).push(claimed.envelope)
                assertTrue("server did not accept the copy CREATE: $outcome", outcome is PushOutcome.Receipt)
                val receipt = (outcome as PushOutcome.Receipt).receipt
                // Deliberately do NOT call store.receipt: the receipt is lost to Room.
                assertNull(session.db.firebaseSyncDao().base(session.uid, SyncWirePolicy.KNOWLEDGE, target))
                fixtureFile.writeText(buildJsonObject {
                    expected.forEach { (key, value) -> put(key, value) }
                    put("operationId", claimed.operationId)
                    put("claim", requireNotNull(claimed.claim))
                    put("receipt", receipt.toString())
                    put("pid", Process.myPid())
                }.toString())
                File(root, receiptMarker).writeText("ready")
                delay(3_000)
            }

            "restore-receipt" -> {
                val expected = read(fixtureFile)
                val session = runtime.start()
                val target = expected.getValue("targetReelId").content()
                val operationId = expected.getValue("operationId").content()
                assertNotEquals(expected.getValue("pid").content().toInt(), Process.myPid())
                val op = requireNotNull(session.db.firebaseSyncDao().operation(session.uid, operationId))
                assertEquals("the copy CREATE is still the same immutable operation", target, op.id)
                val claimed = requireNotNull(session.store.claim(System.currentTimeMillis(), "phase-i-restore"))
                session.store.receipt(claimed, Json.parseToJsonElement(expected.getValue("receipt").content()).jsonObject)
                assertEquals("ACKED", session.db.firebaseSyncDao().operation(session.uid, operationId)?.state)
                assertEquals(1L, session.db.firebaseSyncDao().base(session.uid, SyncWirePolicy.KNOWLEDGE, target)?.revision)
                val action = requireNotNull(session.db.recoveryDao().actionForTarget(session.uid, target))
                assertEquals(RecoveryActionStates.ACKED, action.state)
                // A newer edit on the accepted copy must stay dirty and produce exactly one successor.
                val copiedNote = session.db.libraryDao().liveNotesOf(session.uid, target, 1).firstOrNull()?.id
                    ?: error("copied target has no live note")
                val edited = session.store.guarded {
                    LocalWriteStore(session.db).editNote(session.uid, "phase-i-successor", copiedNote, "edited after acceptance")
                }
                assertTrue("successor edit failed: $edited", edited is WriteResult.Applied)
                KnowledgeRuntime(session.db, session.store, null).cycle()
                val operations = session.db.firebaseSyncDao().operations(session.uid).filter { it.id == target }
                assertEquals("one CREATE plus one successor", 2, operations.size)
                assertEquals(1, operations.count { it.state == "ACKED" })
                assertEquals(1, operations.count { it.state != "ACKED" })
                assertEquals("PENDING", session.db.libraryDao().note(session.uid, copiedNote)?.syncState)
            }

            "restore-again" -> {
                val expected = read(fixtureFile)
                val session = runtime.start()
                val target = expected.getValue("targetReelId").content()
                assertEquals(1, session.db.recoveryDao().actionCount(session.uid))
                assertEquals(
                    1,
                    session.db.firebaseSyncDao().operations(session.uid).count { it.id == target && it.state == "ACKED" }
                )
                assertEquals(2, session.db.firebaseSyncDao().operations(session.uid).count { it.id == target })
                // Replaying the reviewed action converges on the same target, never a second copy.
                val replay = KnowledgeConflictRecovery(session.db, session.store).saveAsNew(
                    expected.getValue("reviewId").content(),
                    expected.getValue("digest").content(),
                    expected.getValue("actionId").content(),
                    RecoveryAliasPolicy.REQUIRE_AVAILABLE
                )
                assertTrue("replay: $replay", replay is RecoveryResult.Saved)
                assertEquals(target, (replay as RecoveryResult.Saved).targetReelId)
                assertEquals(1, session.db.recoveryDao().actionCount(session.uid))
                assertEquals(1, session.db.libraryDao().reelsIncludingDeleted(session.uid, 10).count { it.id == target })
            }

            // ---- R12: delete-specific lost-receipt variant (category identity, no children) ----
            "delete-prepare" -> {
                runtime.signOut()
                val session = runtime.start()
                val repository = FirebaseLibraryRouter(runtime)
                val categoryId = "del-" + UUID.randomUUID().toString()
                repository.createCategory(categoryId, "Delete variant")
                assertEquals("the category must be created locally",
                    true, repository.loadCategory(categoryId) is DataResult.Success)
                // This harness does not start the HTTP acceptance service, so publish through the
                // production transport exactly as the other process phases do.
                val firestore = FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
                val transport = FirestoreSyncTransport(firestore, session.uid)
                while (true) {
                    val op = session.store.claim(System.currentTimeMillis(), "phase-i-delete-prepare") ?: break
                    when (val outcome = transport.push(op.envelope)) {
                        is PushOutcome.Receipt -> session.store.receipt(op, outcome.receipt)
                        is PushOutcome.Refused -> {
                            session.store.fail(op, System.currentTimeMillis(), outcome.code, outcome.terminal, outcome.auth)
                            break
                        }
                    }
                }
                val publishOps = session.db.firebaseSyncDao().operations(session.uid)
                assertEquals("category CREATE did not settle: ${publishOps.map { "${it.kind}:${it.state}:${it.error}" }}",
                    1L, session.db.firebaseSyncDao().base(session.uid, "categories", categoryId)?.revision)
                val batch = repository.libraryBatch("delete_categories", setOf(categoryId))
                assertTrue("delete batch: $batch", batch is DataResult.Success)
                val deleteOp = session.db.firebaseSyncDao().operations(session.uid)
                    .firstOrNull { it.kind == "categories" && it.id == categoryId && it.envelope.contains("\"kind\":\"DELETE\"") }
                    ?: error("no queued category DELETE")
                deleteFixtureFile.writeText(buildJsonObject {
                    put("uid", session.uid)
                    put("generation", session.generation)
                    put("categoryId", categoryId)
                    put("operationId", deleteOp.operationId)
                    put("pid", Process.myPid())
                }.toString())
                delay(2_000)
            }

            "delete-send" -> {
                val expected = read(deleteFixtureFile)
                val session = runtime.start()
                assertEquals(expected.getValue("uid").content(), session.uid)
                assertNotEquals(expected.getValue("pid").content().toInt(), Process.myPid())
                val operationId = expected.getValue("operationId").content()
                val claimed = requireNotNull(session.store.claim(System.currentTimeMillis(), "phase-i-delete-send"))
                assertEquals(operationId, claimed.operationId)
                assertTrue("the immutable request is a DELETE", claimed.envelope.contains("\"kind\":\"DELETE\""))
                val firestore = FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
                val outcome = FirestoreSyncTransport(firestore, session.uid).push(claimed.envelope)
                assertTrue("server did not accept the delete: $outcome", outcome is PushOutcome.Receipt)
                val receipt = (outcome as PushOutcome.Receipt).receipt
                // Deliberately do NOT call store.receipt: this process dies holding the receipt.
                assertNull(session.db.firebaseSyncDao()
                    .base(session.uid, "categories", expected.getValue("categoryId").content())?.takeIf { it.deleted })
                deleteFixtureFile.writeText(buildJsonObject {
                    expected.forEach { (key, value) -> put(key, value) }
                    put("claim", requireNotNull(claimed.claim))
                    put("receipt", receipt.toString())
                    put("pid", Process.myPid())
                }.toString())
                File(root, deleteReceiptMarker).writeText("ready")
                delay(3_000)
            }

            "delete-restore" -> {
                val expected = read(deleteFixtureFile)
                val session = runtime.start()
                val categoryId = expected.getValue("categoryId").content()
                val operationId = expected.getValue("operationId").content()
                assertNotEquals(expected.getValue("pid").content().toInt(), Process.myPid())
                val op = requireNotNull(session.db.firebaseSyncDao().operation(session.uid, operationId))
                assertEquals("the delete is still the same immutable operation", categoryId, op.id)
                val claimed = requireNotNull(session.store.claim(System.currentTimeMillis(), "phase-i-delete-restore"))
                assertEquals(operationId, claimed.operationId)
                session.store.receipt(claimed, Json.parseToJsonElement(expected.getValue("receipt").content()).jsonObject)
                assertEquals("ACKED", session.db.firebaseSyncDao().operation(session.uid, operationId)?.state)
                val base = requireNotNull(session.db.firebaseSyncDao().base(session.uid, "categories", categoryId))
                assertTrue("the acknowledged delete settles as a tombstone", base.deleted)
                assertEquals(2L, base.revision)
                // No successor operation was manufactured to replace the settled immutable one.
                assertEquals(0, session.db.firebaseSyncDao().operations(session.uid)
                    .count { it.kind == "categories" && it.id == categoryId && it.state != "ACKED" })
            }

            "delete-restore-again" -> {
                val expected = read(deleteFixtureFile)
                val session = runtime.start()
                val categoryId = expected.getValue("categoryId").content()
                val operationId = expected.getValue("operationId").content()
                val before = session.db.firebaseSyncDao().operations(session.uid)
                    .count { it.kind == "categories" && it.id == categoryId }
                session.store.receipt(
                    requireNotNull(session.db.firebaseSyncDao().operation(session.uid, operationId)),
                    Json.parseToJsonElement(expected.getValue("receipt").content()).jsonObject
                )
                assertEquals("ACKED", session.db.firebaseSyncDao().operation(session.uid, operationId)?.state)
                assertEquals("an exact receipt replay manufactures no operation", before,
                    session.db.firebaseSyncDao().operations(session.uid)
                        .count { it.kind == "categories" && it.id == categoryId })
                val base = requireNotNull(session.db.firebaseSyncDao().base(session.uid, "categories", categoryId))
                assertTrue(base.deleted); assertEquals(2L, base.revision)
            }

            else -> error("unknown phase $phase")
        }
        runtime.shutdown()
    }

    private fun read(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject
    private fun kotlinx.serialization.json.JsonElement.content(): String = jsonPrimitive.content

    private fun reel(uid: String, id: String) = ReelEntity(
        id = id, userId = uid, platform = "INSTAGRAM", platformContentId = "p-$id",
        canonicalIdentity = "instagram:$id", contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/$id", canonicalUrl = "https://www.instagram.com/reel/$id",
        metadataJson = """{"title":"Process recovery source"}""",
        mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"transcript","segments":[]}""",
        processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"ملخص","explanation":"شرح","key_points":["نقطة"]},"en":{"summary":"summary","explanation":"why","key_points":["point"]}}""",
        schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null, syncState = SyncStates.SYNCED, remoteVersion = 0, baseRemoteVersion = 0
    )

    private fun note(id: String, reelId: String, uid: String, text: String, deletedAtMs: Long? = null) = NoteEntity(
        id, reelId, uid, text, 1_700_000_000_000L, 1_700_000_000_000L, deletedAtMs,
        SyncStates.SYNCED, 0, 1
    )
}

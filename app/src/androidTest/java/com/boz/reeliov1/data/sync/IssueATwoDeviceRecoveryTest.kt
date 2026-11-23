package com.boz.reeliov1.data.sync

import android.app.Application
import android.util.Base64
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.UNFILED
import com.boz.reeliov1.data.local.FirebaseLibraryRouter
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryActionStates
import com.boz.reeliov1.data.local.RecoveryAliasPolicies
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.SyncWirePolicy
import com.boz.reeliov1.data.local.WriteResult
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * T17 — two real installations, same explicitly authenticated owner, distinct databases.
 *
 * The wrapper drives each phase in a fresh process on A (API 37) and B (API 24). Offline phases
 * remove A's adb reverse ports; reconnect restores them. No anonymous credential is copied: both
 * devices mint the same owner from a demo-only custom token.
 */
@RunWith(AndroidJUnit4::class)
class IssueATwoDeviceRecoveryTest {
    private fun <T> DataResult<T>.ok(): T {
        require(this is DataResult.Success) { "unexpected failure: $this" }
        return value
    }

    @Test
    fun twoDeviceRecoveryPhases(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stage5TwoInstallations") == "true")
        assumeTrue(args.getString("phaseITwoDevice") == "true")
        val phase = requireNotNull(args.getString("phase"))
        val run = requireNotNull(args.getString("runId")).also { require(it.matches(Regex("[a-z0-9-]{1,60}"))) }
        val uid = "two-device-$run"
        fun stableId(seed: String) = UUID.nameUUIDFromBytes("$seed:$run".toByteArray(Charsets.UTF_8)).toString()
        val reelId = stableId("reel")
        val liveNote = stableId("note-live")
        val secondNote = stableId("note-second")
        val deletedNote = stableId("note-deleted")
        val addedNote = stableId("note-added")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as Application
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        val auth = FirebaseAuth.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
        val fixture = File(context.noBackupFilesDir, "phase-i-two-device.json")

        suspend fun signIn() {
            runtime.signOut()
            fun encode(s: String) = Base64.encodeToString(
                s.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            val now = System.currentTimeMillis() / 1000
            val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(buildJsonObject {
                put("iss", "two-device@demo-reelio-stage5.iam.gserviceaccount.com")
                put("sub", "two-device@demo-reelio-stage5.iam.gserviceaccount.com")
                put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit")
                put("iat", now); put("exp", now + 3600); put("uid", uid)
            }.toString()) + "."
            assertEquals(uid, auth.signInWithCustomToken(token).awaitResult().user!!.uid)
        }

        when (phase) {
            "a-seed" -> {
                signIn()
                val s = runtime.start()
                s.db.withTransaction {
                    s.db.libraryDao().insertReel(reel(s.uid, reelId))
                    s.db.libraryDao().advanceRecoveryGeneration(s.uid, "REEL", reelId)
                    listOf(
                        liveNote to ("live body" to null),
                        secondNote to ("second body" to null),
                        deletedNote to ("deleted history" to 1_700_000_000_500L)
                    ).forEach { (id, body) ->
                        s.db.libraryDao().insertNote(note(id, reelId, s.uid, body.first, body.second))
                        s.db.libraryDao().advanceRecoveryGeneration(s.uid, "NOTE", id)
                    }
                }
                val shape = runCatching {
                    com.boz.reeliov1.data.local.RoomReelMapper.toReel(
                        s.db.libraryDao().reel(s.uid, reelId)!!,
                        s.db.libraryDao().notesIncludingDeleted(s.uid, reelId)
                    )
                }
                assertTrue("fixture shape=${shape.exceptionOrNull()}", shape.isSuccess)
                val cycle = KnowledgeRuntime(s.db, s.store, null).cycle()
                val queued = s.db.firebaseSyncDao().operations(s.uid)
                assertTrue("cycle=$cycle ops=$queued", queued.any { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == reelId })
                syncThroughFirestore(s)
                val knowledgeOp = s.db.firebaseSyncDao().operations(s.uid).first { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == reelId }
                assertEquals("op=$knowledgeOp", "ACKED", knowledgeOp.state)
                assertEquals(1L, s.db.firebaseSyncDao().base(s.uid, SyncWirePolicy.KNOWLEDGE, reelId)?.revision)
            }

            "b-join" -> {
                signIn()
                val s = runtime.start()
                runtime.run(s)
                runtime.run(s)
                val reel = requireNotNull(s.db.libraryDao().reel(s.uid, reelId))
                assertEquals(SyncStates.SYNCED, reel.syncState)
                assertNotNull(s.db.libraryDao().note(s.uid, liveNote))
                assertEquals("live body", s.db.libraryDao().note(s.uid, liveNote)?.text)
                assertEquals(1L, s.db.recoveryDao().knowledgeRevision(s.uid, reelId))
                // The application repository lists the knowledge row offline.
                val repository = FirebaseLibraryRouter(runtime)
                assertTrue(repository.libraryReels(UNFILED, "", true, null).ok().items.any { it.id == reelId })
            }

            "a-offline-edit" -> {
                val s = runtime.start()
                val repository = FirebaseLibraryRouter(runtime)
                val edit = repository.saveNote(reelId, liveNote, "offline edit kept")
                assertTrue("offline edit: $edit", edit is DataResult.Success)
                val added = repository.saveNote(reelId, addedNote, "offline added")
                assertTrue("offline add: $added", added is DataResult.Success)
                val deleted = repository.deleteNote(reelId, secondNote)
                assertTrue("offline delete: $deleted", deleted is DataResult.Success)
                assertEquals("offline edit kept", s.db.libraryDao().note(s.uid, liveNote)?.text)
                assertNotNull(s.db.libraryDao().note(s.uid, secondNote)?.deletedAtMs)
                assertTrue("offline work stays pending, not ACKed",
                    s.db.libraryDao().note(s.uid, liveNote)?.syncState != SyncStates.SYNCED)
                // A run while disconnected keeps the work queued/retryable.
                runCatching { runtime.run(s) }
                assertNotNull(s.db.libraryDao().reel(s.uid, reelId))
            }

            "b-delete" -> {
                val s = runtime.start()
                runtime.run(s)
                val toDelete = requireNotNull(s.db.libraryDao().reel(s.uid, reelId))
                dbDelete(s, toDelete)
                KnowledgeRuntime(s.db, s.store, null).cycle()
                syncThroughFirestore(s)
                val base = requireNotNull(s.db.firebaseSyncDao().base(s.uid, SyncWirePolicy.KNOWLEDGE, reelId))
                assertTrue("B's remote deletion is acknowledged", base.deleted)
                assertNull("a cross-device delete does not fabricate local notes", s.db.libraryDao().note(s.uid, addedNote))
            }

            "a-reconnect" -> {
                val s = runtime.start()
                runtime.run(s)
                val local = requireNotNull(s.db.libraryDao().reel(s.uid, reelId))
                assertNull("local edits are never silently deleted by the tombstone", local.deletedAtMs)
                assertEquals("offline edit kept", s.db.libraryDao().note(s.uid, liveNote)?.text)
                assertNotNull("the local deletion remains pending evidence", s.db.libraryDao().note(s.uid, secondNote)?.deletedAtMs)
                val conflicts = s.db.recoveryDao().conflictsForReel(s.uid, reelId)
                assertTrue("durable conflict evidence: $conflicts",
                    conflicts.any { it.reason == "PENDING_LOCAL_VS_REMOTE_DELETE" })
            }

            "a-offline-review" -> {
                val s = runtime.start()
                val recovery = KnowledgeConflictRecovery(s.db, s.store)
                val review = recovery.review(reelId)
                assertEquals(ReviewValidity.VALID, recovery.validate(review.reviewId))
                val actionId = "action-$run"
                val reserved = recovery.reserve(review.reviewId, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
                assertTrue("reserve: $reserved", reserved is ReservationResult.Reserved)
                val preparation = RecoveryContentPreparation(
                    s.db, s.store, channels = null, transfer = null
                ).prepare(review.reviewId, actionId)
                assertTrue("prepare: $preparation", preparation is RecoveryContentPreparation.PreparationResult.Prepared)
                val first = recovery.saveAsNew(review.reviewId, review.digest, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
                assertTrue("offline save: $first", first is RecoveryResult.Saved)
                val target = (first as RecoveryResult.Saved).targetReelId
                assertEquals("a repeated call converges on the reserved copy", target,
                    (recovery.saveAsNew(review.reviewId, review.digest, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
                        as RecoveryResult.Saved).targetReelId)
                assertEquals(1, s.db.recoveryDao().actionCount(s.uid))
                assertEquals("offline edit survives the copy", "offline edit kept",
                    s.db.libraryDao().notesIncludingDeleted(s.uid, target).first { it.id != liveNote && it.text == "offline edit kept" }.text)
                assertTrue("deleted source note stays deleted history",
                    s.db.libraryDao().notesIncludingDeleted(s.uid, target).any { it.deletedAtMs != null && it.text == "deleted history" })
                fixture.writeText(buildJsonObject {
                    put("uid", uid); put("reviewId", review.reviewId); put("digest", review.digest)
                    put("actionId", actionId); put("targetReelId", target); put("pid", android.os.Process.myPid())
                }.toString())
            }

            "a-retap" -> {
                val saved = Json.parseToJsonElement(fixture.readText()).jsonObject
                val s = runtime.start()
                assertNotEquals(saved.getValue("pid").jsonPrimitive.content.toInt(), android.os.Process.myPid())
                val recovery = KnowledgeConflictRecovery(s.db, s.store)
                val again = recovery.saveAsNew(
                    saved.getValue("reviewId").jsonPrimitive.content,
                    saved.getValue("digest").jsonPrimitive.content,
                    saved.getValue("actionId").jsonPrimitive.content,
                    RecoveryAliasPolicy.REQUIRE_AVAILABLE
                )
                assertTrue("retap: $again", again is RecoveryResult.Saved)
                assertEquals(saved.getValue("targetReelId").jsonPrimitive.content,
                    (again as RecoveryResult.Saved).targetReelId)
                assertEquals(1, s.db.recoveryDao().actionCount(s.uid))
                assertEquals(1, s.db.libraryDao().reelsIncludingDeleted(s.uid, 50).count {
                    it.id == saved.getValue("targetReelId").jsonPrimitive.content
                })
            }

            "a-publish" -> {
                val saved = Json.parseToJsonElement(fixture.readText()).jsonObject
                val s = runtime.start()
                val target = saved.getValue("targetReelId").jsonPrimitive.content
                KnowledgeRuntime(s.db, s.store, null).cycle()
                syncThroughFirestore(s)
                val action = requireNotNull(s.db.recoveryDao().actionForTarget(s.uid, target))
                assertEquals(RecoveryActionStates.ACKED, action.state)
                assertEquals(1L, s.db.firebaseSyncDao().base(s.uid, SyncWirePolicy.KNOWLEDGE, target)?.revision)
                assertTrue("the reviewed source conflict is settled",
                    s.db.recoveryDao().conflictsForReel(s.uid, reelId).none { it.status == "OPEN" || it.status == "COPY_PENDING_SYNC" })
            }

            "b-final" -> {
                val s = runtime.start()
                runtime.run(s)
                runtime.run(s)
                val firestore = FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
                val docs = firestore.collection("users/${s.uid}/knowledge").get().awaitResult()
                val copyIds = docs.documents.filter { it.id != reelId && it.getBoolean("deleted") != true }.map { it.id }
                assertEquals("exactly one cross-device copy", 1, copyIds.size)
                val copy = copyIds.single()
                assertEquals("the old id remains tombstoned",
                    true, s.db.firebaseSyncDao().base(s.uid, SyncWirePolicy.KNOWLEDGE, reelId)?.deleted)
                assertNull("no same-ID resurrection", s.db.libraryDao().reel(s.uid, reelId)?.takeIf { it.deletedAtMs == null })
                val copiedNotes = s.db.libraryDao().notesIncludingDeleted(s.uid, copy)
                assertTrue(copiedNotes.any { it.text == "offline edit kept" })
                assertTrue(copiedNotes.any { it.text == "offline added" })
                assertTrue("B observes the supported knowledge content", copiedNotes.isNotEmpty())
            }

            else -> error("unknown phase $phase")
        }
        runtime.shutdown()
    }

    /**
     * Drives the durable outbox straight through the production Firestore transport. The debug
     * service accepts metadata kinds only; knowledge operations are claimed and receipted here so
     * the two-device flow exercises the real direct-write path for both tiers.
     */
    private suspend fun syncThroughFirestore(s: AccountSession) {
        val firestore = FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
        val transport = FirestoreSyncTransport(firestore, s.uid)
        while (true) {
            val op = s.store.claim(System.currentTimeMillis(), "two-device-${java.util.UUID.randomUUID()}") ?: break
            when (val outcome = transport.push(op.envelope)) {
                is PushOutcome.Receipt -> s.store.receipt(op, outcome.receipt)
                is PushOutcome.Refused -> {
                    s.store.fail(op, System.currentTimeMillis(), outcome.code, terminal = outcome.terminal, auth = outcome.auth)
                    if (!outcome.terminal) break
                }
            }
        }
    }

    private suspend fun dbDelete(s: AccountSession, reel: ReelEntity) {
        s.store.guarded {
            val result = LocalWriteStore(s.db).deleteReel(s.uid, "two-device-delete-${reel.id}", reel.id)
            assertTrue("remote delete: $result", result is WriteResult.Applied)
        }
    }

    private fun reel(uid: String, id: String) = ReelEntity(
        id = id, userId = uid, platform = "INSTAGRAM", platformContentId = "p-$id",
        canonicalIdentity = "instagram:$id", contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/$id", canonicalUrl = "https://www.instagram.com/reel/$id",
        metadataJson = """{"title":"Two device source"}""",
        mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"transcript","segments":[]}""",
        processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"ملخص","explanation":"شرح","key_points":["نقطة"]},"en":{"summary":"summary","explanation":"why","key_points":["point"]}}""",
        schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null, syncState = SyncStates.PENDING, remoteVersion = 0, baseRemoteVersion = 0
    )

    private fun note(id: String, reelId: String, uid: String, text: String, deletedAtMs: Long? = null) = NoteEntity(
        id, reelId, uid, text, 1_700_000_000_000L, 1_700_000_000_000L, deletedAtMs,
        SyncStates.SYNCED, 0, 1
    )
}

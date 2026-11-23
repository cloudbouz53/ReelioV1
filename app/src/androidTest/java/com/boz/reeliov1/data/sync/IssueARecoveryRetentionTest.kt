package com.boz.reeliov1.data.sync

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.FirebaseOperation
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.MediaLedgerEntry
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryActionEntity
import com.boz.reeliov1.data.local.RecoveryActionStates
import com.boz.reeliov1.data.local.RecoveryAliasPolicies
import com.boz.reeliov1.data.local.RecoveryCodecs
import com.boz.reeliov1.data.local.RecoveryReviewEntity
import com.boz.reeliov1.data.local.RecoveryReviewStatuses
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.SyncWirePolicy
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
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
 * T11 — conservative retention and lossless review compaction.
 *
 * The policy may change a resolved review's storage representation and nothing else. Unresolved,
 * unknown, terminal, note-tombstone and media evidence is retained indefinitely in this phase.
 */
@RunWith(AndroidJUnit4::class)
class IssueARecoveryRetentionTest {
    private lateinit var db: ReelioDatabase
    private lateinit var store: FirebaseSyncStore
    private val uid = "uid-retention"
    private val reelId = "6f1c1f7e-0000-4000-8000-000000000401"
    private val targetId = "6f1c1f7e-0000-4000-8000-000000000402"

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ReelioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = FirebaseSyncStore(db, uid, "retention-1")
        store.activate()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun unresolvedAndUnknownWorkNeverEligibleForDeletion() = runBlocking {
        db.libraryDao().insertReel(reel(reelId))
        insertReview("open-review", RecoveryReviewStatuses.OPEN)
        insertAction("open-action", "open-review", RecoveryActionStates.PREPARED)
        db.firebaseSyncDao().insert(FirebaseOperation(uid, "rejected-op", SyncWirePolicy.KNOWLEDGE, reelId, "{}", 1, "REJECTED"))
        db.libraryDao().insertRecoveryManifest(
            com.boz.reeliov1.data.local.RecoveryManifestEntity(uid, "unknown-op", "UNKNOWN", null, null, null, null)
        )
        db.libraryDao().insertNote(NoteEntity(
            "deleted-note", reelId, uid, "retained body", 1_700_000_000_000L, 1_700_000_000_000L,
            1_700_000_000_500L, SyncStates.SYNCED, 0, 1
        ))
        db.mediaLedgerDao().insert(MediaLedgerEntry(
            "media-1", uid, reelId, "video", "media/retention-1", "a".repeat(64), 10,
            "PENDING", 1_700_000_000_000L, 1_700_000_000_000L
        ))
        val policy = policy()

        val plan = policy.plan()

        assertTrue("no unresolved review is compactable", plan.compactableReviews.isEmpty())
        val reasons = plan.retained.map { it.reason }.toSet()
        assertTrue(reasons.containsAll(setOf(
            "REVIEW_OPEN", "ACTION_PREPARED", "TERMINAL_REJECTED_OPERATION",
            "UNKNOWN_MANIFEST", "DELETED_NOTE_HISTORY", "INCOMPLETE_MEDIA_LEDGER"
        )))
        assertEquals(1, plan.incompleteMediaReferences)

        assertEquals(CompactionOutcome.Skipped("open-review", "UNRESOLVED_REVIEW"), policy.compactReview("open-review"))
        assertEquals(RecoveryCodecs.PLAIN, db.recoveryDao().review(uid, "open-review")?.codec)
        assertNotNull(db.firebaseSyncDao().operation(uid, "rejected-op"))
        assertNotNull(db.libraryDao().note(uid, "deleted-note"))
        assertNotNull(db.mediaLedgerDao().find(uid, "media-1"))
    }

    @Test
    fun resolvedReviewCompactionRoundTripsExactBytesAndDigest() = runBlocking {
        val bytes = """{"review":"exact bytes","notes":[{"id":"n1","text":"body"}]}""".toByteArray(Charsets.UTF_8)
        insertReview("resolved-review", RecoveryReviewStatuses.RESOLVED, bytes)
        insertAction("acked-action", "resolved-review", RecoveryActionStates.ACKED)
        val before = requireNotNull(db.recoveryDao().review(uid, "resolved-review"))
        val policy = policy()

        assertEquals(listOf("resolved-review"), policy.plan().compactableReviews)
        val outcome = policy.compactReview("resolved-review")
        assertTrue("expected compaction, got $outcome", outcome is CompactionOutcome.Compacted)

        val after = requireNotNull(db.recoveryDao().review(uid, "resolved-review"))
        assertEquals(RecoveryCodecs.GZIP, after.codec)
        assertTrue("the stored blob is no longer plain bytes", !after.contentBlob.contentEquals(bytes))
        assertEquals(before.reviewId, after.reviewId)
        assertEquals(before.sourceReelId, after.sourceReelId)
        assertEquals(before.sourceToken, after.sourceToken)
        assertEquals(before.decodedDigest, after.decodedDigest)
        assertEquals(before.decodedBytes, after.decodedBytes)
        assertEquals(before.conflictKeysJson, after.conflictKeysJson)
        assertTrue("replay reads both codecs and the exact bytes", RecoveryReviewCodec.decodeBytes(after).contentEquals(bytes))
        assertEquals(
            kotlinx.serialization.json.Json.parseToJsonElement(String(bytes)),
            kotlinx.serialization.json.Json.parseToJsonElement(String(RecoveryReviewCodec.decodeBytes(after)))
        )
        assertEquals(CompactionOutcome.Skipped("resolved-review", "ALREADY_COMPACTED"), policy.compactReview("resolved-review"))
    }

    @Test
    fun interruptedCompactionLeavesReadableSnapshot() = runBlocking {
        val bytes = """{"keep":"original"}""".toByteArray(Charsets.UTF_8)
        insertReview("interrupted-review", RecoveryReviewStatuses.RESOLVED, bytes)
        insertAction("interrupted-action", "interrupted-review", RecoveryActionStates.ACKED)
        var calls = 0
        val failingAccess = object : RecoveryOwnerAccess {
            override suspend fun <T> access(block: suspend () -> T): T {
                calls++
                // The write transaction is the third access: fail it after the checks passed.
                if (calls == 3) throw RecoveryRefused("INJECTED_FAILURE")
                return db.withTransaction { block() }
            }
        }
        val policy = RecoveryRetentionPolicy(db, uid, failingAccess)

        val outcome = policy.compactReview("interrupted-review")

        assertEquals(CompactionOutcome.Failed("interrupted-review", "INJECTED_FAILURE"), outcome)
        val stored = requireNotNull(db.recoveryDao().review(uid, "interrupted-review"))
        assertEquals(RecoveryCodecs.PLAIN, stored.codec)
        assertTrue("the original snapshot stays readable", RecoveryReviewCodec.decodeBytes(stored).contentEquals(bytes))
    }

    @Test
    fun retainedSourceAndTargetPinSharedMedia() = runBlocking {
        db.libraryDao().insertReel(reel(reelId))
        insertReview("pinned-review", RecoveryReviewStatuses.OPEN)
        insertAction("pinned-action", "pinned-review", RecoveryActionStates.LOCAL_COMMITTED)

        assertTrue("the reviewed source stays pinned", db.recoveryDao().recoveryPinsReel(uid, reelId))
        assertTrue("the reserved copy target stays pinned", db.recoveryDao().recoveryPinsReel(uid, targetId))
        val plan = policy().plan()
        assertTrue(plan.retained.any { it.reason == "REVIEW_OPEN" })
        assertTrue(plan.retained.any { it.reason == "ACTION_LOCAL_COMMITTED" })
    }

    @Test
    fun incompleteReferenceIndexAlwaysRetains() = runBlocking {
        db.mediaLedgerDao().insert(MediaLedgerEntry(
            "media-incomplete", uid, reelId, "thumbnail", "media/incomplete-1", "b".repeat(64), 5,
            "PENDING", 1_700_000_000_000L, 1_700_000_000_000L
        ))

        val plan = policy().plan()

        assertEquals(1, plan.incompleteMediaReferences)
        assertTrue(plan.retained.any { it.reason == "INCOMPLETE_MEDIA_LEDGER" && it.count == 1 })
    }

    @Test
    fun terminalHistoryDoesNotExhaustQueueAfterRestart() = runBlocking {
        db.withTransaction {
            repeat(1_000) { index ->
                db.firebaseSyncDao().insert(FirebaseOperation(
                    uid, "terminal-%04d".format(index), SyncWirePolicy.KNOWLEDGE, "terminal-reel",
                    "{}", 1, "REJECTED"
                ))
            }
        }
        assertEquals(0, db.firebaseSyncDao().pendingCount(uid))
        val first = FirebaseSyncStore(db, uid, "restart-1")
        first.activate()
        val firstOp = first.edit("notes", "note-after-terminal", buildJsonObject { put("schemaVersion", 1) })
        assertTrue(firstOp.isNotBlank())

        store.fence()
        val reopened = FirebaseSyncStore(db, uid, "restart-2")
        reopened.activate()
        val secondOp = reopened.edit("notes", "note-after-restart", buildJsonObject { put("schemaVersion", 1) })
        assertTrue(secondOp.isNotBlank())
        assertEquals(1_000, db.firebaseSyncDao().operations(uid).count { it.state == "REJECTED" })
    }

    @Test
    fun deletedNoteHistoryRemainsCompleteAfterStress() = runBlocking {
        db.libraryDao().insertReel(reel(reelId))
        db.withTransaction {
            repeat(200) { index ->
                db.libraryDao().insertNote(NoteEntity(
                    "live-%04d".format(index), reelId, uid, "live body $index",
                    1_700_000_000_000L, 1_700_000_000_000L, null, SyncStates.SYNCED, 0, 1
                ))
            }
            repeat(1_000) { index ->
                db.libraryDao().insertNote(NoteEntity(
                    "deleted-%04d".format(index), reelId, uid, "deleted body $index",
                    1_700_000_000_000L, 1_700_000_000_000L, 1_700_000_000_900L, SyncStates.SYNCED, 0, 1
                ))
            }
            repeat(60) { index ->
                val reviewId = "stress-review-%03d".format(index)
                db.recoveryDao().insertReview(reviewEntity(reviewId, RecoveryReviewStatuses.RESOLVED))
                db.recoveryDao().insertAction(
                    actionEntity("stress-action-$index", reviewId, RecoveryActionStates.ACKED, "stress-target-$index")
                )
            }
        }

        val seen = mutableListOf<String>()
        var afterSource: String? = null
        var afterReview: String? = null
        while (true) {
            val page = db.recoveryDao().reviewsPage(uid, afterSource, afterReview, 25)
            if (page.isEmpty()) break
            seen += page.map { it.reviewId }
            afterSource = page.last().sourceReelId
            afterReview = page.last().reviewId
            if (page.size < 25) break
        }
        assertEquals("bounded pages enumerate every review exactly once", 60, seen.toSet().size)

        val plan = policy().plan()
        assertEquals(1_000, plan.retained.first { it.reason == "DELETED_NOTE_HISTORY" }.count)
        assertEquals(200, db.libraryDao().liveNoteCount(uid, reelId))
        assertEquals(0, db.firebaseSyncDao().pendingCount(uid))
        assertEquals(60, db.recoveryDao().reviewCount(uid))
    }

    // ---------------------------------------------------------------------------------------------

    private fun policy(access: RecoveryOwnerAccess = directAccess()) =
        RecoveryRetentionPolicy(db, uid, access)

    private fun directAccess() = object : RecoveryOwnerAccess {
        override suspend fun <T> access(block: suspend () -> T): T = db.withTransaction { block() }
    }

    private suspend fun insertReview(
        reviewId: String,
        status: String,
        bytes: ByteArray = """{"entry":"$reviewId"}""".toByteArray(Charsets.UTF_8)
    ) {
        db.recoveryDao().insertReview(reviewEntity(reviewId, status, bytes))
    }

    private fun reviewEntity(
        reviewId: String,
        status: String,
        bytes: ByteArray = """{"entry":"$reviewId"}""".toByteArray(Charsets.UTF_8)
    ) = RecoveryReviewEntity(
        userId = uid,
        reviewId = reviewId,
        sourceReelId = reelId,
        status = status,
        conflictKeysJson = "[]",
        sourceToken = sha256HexOf(bytes),
        contentBlob = bytes,
        codec = RecoveryCodecs.PLAIN,
        decodedDigest = sha256HexOf(bytes),
        decodedBytes = bytes.size.toLong(),
        availabilityJson = "{}",
        createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L
    )

    private suspend fun insertAction(actionId: String, reviewId: String, state: String) {
        db.recoveryDao().insertAction(actionEntity(actionId, reviewId, state))
    }

    private fun actionEntity(
        actionId: String,
        reviewId: String,
        state: String,
        target: String = targetId
    ) = RecoveryActionEntity(
        userId = uid,
        actionId = actionId,
        reviewId = reviewId,
        sourceReelId = reelId,
        targetReelId = target,
        noteIdMapJson = "{}",
        aliasPolicy = RecoveryAliasPolicies.REQUIRE_AVAILABLE,
        preparationManifestJson = null,
        state = state,
        errorCode = null,
        createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L
    )

    private fun reel(id: String) = ReelEntity(
        id = id, userId = uid, platform = "INSTAGRAM", platformContentId = "R$id",
        canonicalIdentity = "instagram:$id", contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/$id", canonicalUrl = "https://www.instagram.com/reel/$id",
        metadataJson = """{"title":"retention"}""", mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"t","segments":[]}""", processingJson = """{"status":"pending"}""",
        schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L, deletedAtMs = null, syncState = SyncStates.SYNCED,
        remoteVersion = 0, baseRemoteVersion = 0
    )

    private fun sha256HexOf(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

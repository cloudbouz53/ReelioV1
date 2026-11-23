package com.boz.reeliov1.data.sync

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.AliasHasher
import com.boz.reeliov1.data.local.AliasInput
import com.boz.reeliov1.data.local.AliasKinds
import com.boz.reeliov1.data.local.FirebaseDraft
import com.boz.reeliov1.data.local.FirebaseLocalNote
import com.boz.reeliov1.data.local.FirebaseOperation
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryActionStates
import com.boz.reeliov1.data.local.RecoveryConflictEntity
import com.boz.reeliov1.data.local.RecoveryReviewStatuses
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.SyncWirePolicy
import com.boz.reeliov1.data.local.WriteResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Phase I T04 — discovery and a frozen, complete review.
 *
 * The old `recovery_conflict.localSnapshot` was a pointer, not content, and the ordinary library
 * query hides confirmed tombstones. These tests use the real Room schema and the real recovery
 * service; no fixture writes a placeholder body for missing content.
 */
@RunWith(AndroidJUnit4::class)
class IssueAConflictRecoveryTest {
    private lateinit var db: ReelioDatabase
    private lateinit var store: FirebaseSyncStore
    private val uid = "uid-recovery"
    private val reelId = "6f1c1f7e-0000-4000-8000-000000000201"
    private val sourceNoteId = "6f1c1f7e-0000-4000-8000-0000000003cc"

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
    fun discoverySurvivesReopenAndIncludesDeletedSource() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "recovery-discovery-" + UUID.randomUUID() + ".db"
        var disk = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
        try {
            var diskStore = FirebaseSyncStore(disk, uid, "disk-generation-1")
            diskStore.activate()
            disk.libraryDao().insertReel(reel().copy(deletedAtMs = 5_000L))
            disk.libraryDao().insertRecoveryConflict(conflict(reelId, revision = 9, reason = "REMOTE_TOMBSTONE_BLOCKS_PUBLISH"))
            disk.firebaseSyncDao().insert(FirebaseOperation(uid, "op-rejected", SyncWirePolicy.KNOWLEDGE, reelId, "{}", 1, "REJECTED"))
            disk.firebaseSyncDao().draft(FirebaseDraft(uid, SyncWirePolicy.KNOWLEDGE, reelId, 1, false, "{}", 0, "REVIEW_REQUIRED"))

            val before = KnowledgeConflictRecovery(disk, diskStore).list(null)
            assertEquals(1, before.total)
            assertFalse(before.items.single().reasons.contains("ORPHAN_SOURCE_MISSING"))
            assertTrue(before.items.single().reasons.contains("TERMINAL_OPERATION_AWAITING_REVIEW"))

            disk.close()
            disk = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
            diskStore = FirebaseSyncStore(disk, uid, "disk-generation-2")
            diskStore.activate()
            val after = KnowledgeConflictRecovery(disk, diskStore).list(null)
            assertEquals("discovery must survive a full database reopen", 1, after.total)
            val item = after.items.single()
            assertTrue(item.reasons.contains("REMOTE_TOMBSTONE_BLOCKS_PUBLISH"))
            assertTrue(item.reasons.contains("HELD_DRAFT"))
            assertTrue("a confirmed tombstone source is still discoverable", item.sourcePresent)
            assertEquals(RecoveryReviewStatuses.OPEN, item.status)
        } finally {
            disk.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun reviewCapturesDeletedNotesAndDeviceBodies() = runBlocking {
        db.libraryDao().insertReel(reel())
        // More than the old 500-note read page: the review must capture every note, deleted included.
        db.withTransaction {
            for (i in 0 until 510) {
                val deleted = i % 2 == 0
                db.libraryDao().insertNote(note("note-%04d".format(i), "body-$i", deletedAtMs = if (deleted) 3_000L else null))
            }
        }
        db.firebaseSyncDao().localNote(FirebaseLocalNote(uid, "device-note", reelId, "device-only body", "1", "2"))

        val review = KnowledgeConflictRecovery(db, store).review(reelId)

        assertEquals(RecoveryReviewStatuses.OPEN, review.status)
        val stored = requireNotNull(db.recoveryDao().review(uid, review.reviewId))
        val decoded = String(stored.contentBlob, Charsets.UTF_8)
        val content = Json.parseToJsonElement(decoded).jsonObject
        assertEquals(510, content.getValue("notes").jsonArray.size)
        assertTrue("deleted note bodies must survive the review", decoded.contains("body-0"))
        assertTrue(decoded.contains("device-only body"))
        assertEquals(sha256HexOf(stored.contentBlob), stored.decodedDigest)
        assertEquals(stored.decodedDigest, stored.sourceToken)
        assertTrue(review.notes.any { it.text == "body-0" && it.deleted })
        assertTrue(review.notes.any { it.text == "device-only body" })
    }

    @Test
    fun sameIdDivergentLiveBodiesAreBothRetained() = runBlocking {
        db.libraryDao().insertReel(reel())
        db.libraryDao().insertNote(note("note-x", "room body"))
        db.firebaseSyncDao().localNote(FirebaseLocalNote(uid, "note-x", reelId, "device body", "1", "2"))

        val review = KnowledgeConflictRecovery(db, store).review(reelId)

        assertEquals(RecoveryReviewStatuses.OPEN, review.status)
        val bodies = review.notes.filter { it.id == "note-x" }
        assertEquals("both divergent live bodies must be visible", 2, bodies.size)
        assertEquals(setOf("room body", "device body"), bodies.map { it.text }.toSet())
        assertTrue(bodies.any { it.origin == "ROOM" })
        assertTrue(bodies.any { it.origin == "DEVICE_DIVERGENT" })
    }

    @Test
    fun deletedNoteOverlayBlocksWithoutOmission() = runBlocking {
        db.libraryDao().insertReel(reel())
        db.libraryDao().insertNote(note("note-y", "deleted room body", deletedAtMs = 4_000L))
        db.firebaseSyncDao().localNote(FirebaseLocalNote(uid, "note-y", reelId, "live device body", "1", "2"))

        val review = KnowledgeConflictRecovery(db, store).review(reelId)

        assertEquals(RecoveryReviewStatuses.BLOCKED, review.status)
        assertTrue(review.reasons.contains("NOTE_DELETION_OVERLAY_CONFLICT"))
        assertTrue("the blocked review must not omit either body",
            review.notes.any { it.text == "deleted room body" } && review.notes.any { it.text == "live device body" })
        val stored = requireNotNull(db.recoveryDao().review(uid, review.reviewId))
        val decoded = String(stored.contentBlob, Charsets.UTF_8)
        assertTrue(decoded.contains("deleted room body") && decoded.contains("live device body"))
    }

    @Test
    fun reviewIsOwnerScopedAndCompleteAcrossPages() = runBlocking {
        for (i in 0 until 60) {
            db.libraryDao().insertRecoveryConflict(
                conflict("6f1c1f7e-0000-4000-8000-%012x".format(i), revision = 3, reason = "PENDING_LOCAL_VS_REMOTE_UPSERT")
            )
        }
        val foreign = FirebaseSyncStore(db, "other-owner", "foreign-generation")
        foreign.activate()
        for (i in 0 until 3) {
            db.libraryDao().insertRecoveryConflict(
                RecoveryConflictEntity("other-owner", "6f1c1f7e-0000-4000-8000-%012x".format(900 + i), 3, false, "FOREIGN", "OPEN", "{}", "{}")
            )
        }

        val service = KnowledgeConflictRecovery(db, store)
        val first = service.list(null, limit = 50)
        assertEquals(60, first.total)
        assertEquals(50, first.items.size)
        assertNotNull(first.nextCursor)
        val second = service.list(first.nextCursor, limit = 50)
        assertEquals(10, second.items.size)
        assertNull(second.nextCursor)
        val ids = (first.items + second.items).map { it.reelId }.toSet()
        assertEquals(60, ids.size)
        assertFalse("another owner's evidence must never leak", ids.any { it.endsWith("000000000384") })

        val foreignPage = KnowledgeConflictRecovery(db, foreign).list(null)
        assertEquals(3, foreignPage.total)
        assertEquals(3, foreignPage.items.size)
    }

    @Test
    fun sourceEditOrNewNoteInvalidatesReview() = runBlocking {
        val local = LocalWriteStore(db)
        assertTrue(local.saveReel(uid, "save", reel()) is WriteResult.Applied)
        assertTrue(local.addNote(uid, "add-note", note("note-valid", "original body")) is WriteResult.Applied)
        val service = KnowledgeConflictRecovery(db, store)
        val review = service.review(reelId)
        assertEquals(ReviewValidity.VALID, service.validate(review.reviewId))

        assertTrue(local.editNote(uid, "edit-note", "note-valid", "edited body") is WriteResult.Applied)
        assertEquals(ReviewValidity.SOURCE_CHANGED, service.validate(review.reviewId))

        val fresh = service.review(reelId)
        assertEquals(ReviewValidity.VALID, service.validate(fresh.reviewId))
        assertTrue(local.addNote(uid, "add-note-2", note("note-new", "a new note")) is WriteResult.Applied)
        assertEquals("a note inserted after review changes the source", ReviewValidity.SOURCE_CHANGED, service.validate(fresh.reviewId))
        assertEquals(ReviewValidity.UNKNOWN_REVIEW, service.validate("missing-review"))
    }

    @Test
    fun orphanConflictIsVisibleButCannotFabricateContent() = runBlocking {
        db.libraryDao().insertRecoveryConflict(conflict(reelId, revision = 7, reason = "REMOTE_TOMBSTONE_BLOCKS_PUBLISH"))
        val service = KnowledgeConflictRecovery(db, store)

        val page = service.list(null)
        val item = page.items.single()
        assertTrue(item.reasons.contains("ORPHAN_SOURCE_MISSING"))
        assertFalse(item.sourcePresent)
        assertNull("no title may be fabricated for a missing source", item.title)
        assertEquals(RecoveryReviewStatuses.BLOCKED, item.status)

        val review = service.review(reelId)
        assertEquals(RecoveryReviewStatuses.BLOCKED, review.status)
        assertTrue(review.notes.isEmpty())
        assertNull(review.title)
        val stored = requireNotNull(db.recoveryDao().review(uid, review.reviewId))
        val content = Json.parseToJsonElement(String(stored.contentBlob, Charsets.UTF_8)).jsonObject
        assertEquals(JsonNull, content["reel"])
        assertEquals(0, content.getValue("notes").jsonArray.size)
        assertTrue(content.getValue("availability").jsonObject.getValue("orphanSource").jsonPrimitive.content.toBoolean())
    }

    // ------------------------------------------------------------------ T06: atomic Save-as-New

    @Test
    fun saveAsNewOfflinePreservesLiveAndDeletedNotes() = runBlocking {
        val local = LocalWriteStore(db)
        assertEquals(true, local.saveReel(uid, "save", reel()) is WriteResult.Applied)
        assertEquals(true, local.addNote(uid, "n1", note("note-live", "live body")) is WriteResult.Applied)
        assertEquals(true, local.addNote(uid, "n2", note("note-deleted", "deleted body")) is WriteResult.Applied)
        assertEquals(true, local.deleteNote(uid, "n3", "note-deleted") is WriteResult.Applied)
        db.firebaseSyncDao().localNote(FirebaseLocalNote(uid, "device-1", reelId, "device body", "2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z"))
        val reserved = reviewedAction()

        val result = recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)

        val saved = result as RecoveryResult.Saved
        val target = requireNotNull(db.libraryDao().reel(uid, saved.targetReelId))
        assertEquals(1L, target.revision)
        assertEquals(0L, target.remoteVersion)
        assertEquals(0L, target.baseRemoteVersion)
        assertEquals(SyncStates.PENDING, target.syncState)
        assertTrue(saved.awaitingSync)
        val notes = db.libraryDao().notesIncludingDeleted(uid, target.id)
        assertEquals(3, notes.size)
        val live = notes.single { it.text == "live body" }
        assertNull(live.deletedAtMs)
        assertEquals(true, live.id != "note-live")
        val deleted = notes.single { it.text == "deleted body" }
        assertNotNull("the deleted note body and deletion state are retained", deleted.deletedAtMs)
        assertEquals(true, deleted.id != "note-deleted")
        assertTrue(notes.any { it.text == "device body" })
        // Source history stays untouched and no original generation is acknowledged.
        assertNotNull(db.libraryDao().note(uid, "note-deleted")?.deletedAtMs)
        assertNotNull(db.libraryDao().note(uid, "note-live"))
        assertNull(db.libraryDao().recoveryComponent(uid, "REEL", reelId)?.ackedGeneration)
        assertEquals(1L, db.libraryDao().recoveryComponent(uid, "REEL", target.id)?.localGeneration)
        assertNull(db.libraryDao().recoveryComponent(uid, "REEL", target.id)?.ackedGeneration)
        assertEquals("no legacy pending_mutation may be manufactured", 0L, db.syncDao().pendingCountFor(uid, "REEL", target.id).toLong())
    }

    @Test
    fun twoCallsAndTwoActionIdsForOneReviewProduceOneCopy() = runBlocking {
        seedSimpleSource()
        val review = recovery().review(reelId)
        val actionOne = UUID.randomUUID().toString()
        val actionTwo = UUID.randomUUID().toString()
        val first = recovery().reserve(review.reviewId, actionOne, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as ReservationResult.Reserved
        val second = recovery().reserve(review.reviewId, actionTwo, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as ReservationResult.Reserved
        assertEquals("a second action id converges on the first reservation", first.reservation.actionId, second.reservation.actionId)
        prepare(review.reviewId, first.reservation.actionId)

        val savedOne = recovery().saveAsNew(review.reviewId, review.digest, actionOne, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as RecoveryResult.Saved
        val savedTwo = recovery().saveAsNew(review.reviewId, review.digest, actionTwo, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as RecoveryResult.Saved

        assertEquals(savedOne.targetReelId, savedTwo.targetReelId)
        assertEquals(2, db.libraryDao().reelsIncludingDeleted(uid, 50).size) // source + exactly one copy
        assertEquals(1, db.recoveryDao().actionCount(uid))
    }

    @Test
    fun crashAfterCommitBeforeUiResponseReturnsSameTarget() = runBlocking {
        seedSimpleSource()
        val reserved = reviewedAction()
        val saved = recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as RecoveryResult.Saved
        // The UI never learned the result and the copy was edited; a replay is still the same identity.
        assertEquals(true, LocalWriteStore(db).updateReel(uid, "edit-copy", saved.targetReelId) { it.copy(metadataJson = """{"title":"edited copy"}""") } is WriteResult.Applied)

        val replay = recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)

        assertEquals(saved.targetReelId, (replay as RecoveryResult.Saved).targetReelId)
        assertEquals(2, db.libraryDao().reelsIncludingDeleted(uid, 50).size)
        assertEquals(1, db.libraryDao().notesIncludingDeleted(uid, saved.targetReelId).size)
    }

    @Test
    fun aliasCollisionBlocksOrExplicitlyKeepsOwner() = runBlocking {
        seedSimpleSource()
        val otherId = "6f1c1f7e-0000-4000-8000-0000000002ff"
        val local = LocalWriteStore(db)
        assertEquals(true, local.saveReel(uid, "save-other", reel().copy(
            id = otherId, platformContentId = "OTHER1", canonicalIdentity = "instagram:OTHER1",
            originalUrl = "https://www.instagram.com/reel/OTHER1", canonicalUrl = "https://www.instagram.com/reel/OTHER1"
        ), listOf(AliasInput(com.boz.reeliov1.data.local.AliasKinds.PLATFORM_ID, "INSTAGRAM:ABC123"))) is WriteResult.Applied)

        val blockedReview = recovery().review(reelId)
        val blockedAction = recovery().reserve(blockedReview.reviewId, UUID.randomUUID().toString(), RecoveryAliasPolicy.REQUIRE_AVAILABLE) as ReservationResult.Reserved
        prepare(blockedReview.reviewId, blockedAction.reservation.actionId)
        val blocked = recovery().saveAsNew(blockedReview.reviewId, blockedReview.digest, blockedAction.reservation.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
        assertEquals(RecoveryResult.Blocked("ALIAS_OCCUPIED"), blocked)
        assertNull(db.libraryDao().reel(uid, blockedAction.reservation.targetReelId))
        assertEquals(otherId, db.libraryDao().aliasesByHash(uid, listOf(com.boz.reeliov1.data.local.AliasHasher.hash(
            com.boz.reeliov1.data.local.AliasKinds.PLATFORM_ID, "INSTAGRAM:ABC123"
        ))).single().reelId)

        val separateReview = recovery().review(reelId)
        val separateAction = recovery().reserve(separateReview.reviewId, UUID.randomUUID().toString(), RecoveryAliasPolicy.SEPARATE_COPY_KEEP_ALIASES) as ReservationResult.Reserved
        prepare(separateReview.reviewId, separateAction.reservation.actionId)
        val saved = recovery().saveAsNew(separateReview.reviewId, separateReview.digest, separateAction.reservation.actionId, RecoveryAliasPolicy.SEPARATE_COPY_KEEP_ALIASES)
        val targetId = (saved as RecoveryResult.Saved).targetReelId
        // The occupied alias never moves; the copy is not indexed under it and the exclusion is durable.
        assertEquals(otherId, db.libraryDao().aliasesByHash(uid, listOf(com.boz.reeliov1.data.local.AliasHasher.hash(
            com.boz.reeliov1.data.local.AliasKinds.PLATFORM_ID, "INSTAGRAM:ABC123"
        ))).single().reelId)
        assertFalse(db.libraryDao().aliasesOf(uid, targetId, 10).any { it.reelId == targetId && it.kind == com.boz.reeliov1.data.local.AliasKinds.PLATFORM_ID })
        val manifest = requireNotNull(db.recoveryDao().action(uid, separateAction.reservation.actionId)).preparationManifestJson
        assertTrue(manifest!!.contains("aliasExcluded"))
    }

    @Test
    fun sourceOwnedAliasIsRecordedAsExcludedProvenance() = runBlocking {
        val local = LocalWriteStore(db)
        val alias = AliasInput(AliasKinds.PLATFORM_ID, "INSTAGRAM:ABC123")
        assertTrue(local.saveReel(uid, "save", reel(), listOf(alias)) is WriteResult.Applied)
        assertTrue(local.addNote(uid, "add-note", note(sourceNoteId, "live body")) is WriteResult.Applied)
        val hash = AliasHasher.hash(AliasKinds.PLATFORM_ID, "INSTAGRAM:ABC123")
        assertEquals("the source owns its own platform alias", reelId,
            db.libraryDao().aliasesByHash(uid, listOf(hash)).single().reelId)

        val review = recovery().review(reelId)
        val actionId = UUID.randomUUID().toString()
        recovery().reserve(review.reviewId, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
        prepare(review.reviewId, actionId)

        val saved = recovery().saveAsNew(review.reviewId, review.digest, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)

        val target = (saved as RecoveryResult.Saved).targetReelId
        assertEquals("the source keeps its own alias", reelId,
            db.libraryDao().aliasesByHash(uid, listOf(hash)).single().reelId)
        assertFalse("the copy never claims the source's alias",
            db.libraryDao().aliasesOf(uid, target, 10).any { it.aliasHash == hash })
        val manifest = requireNotNull(db.recoveryDao().action(uid, actionId)).preparationManifestJson
        assertTrue("the omitted self-claimed alias must be durable provenance: $manifest",
            manifest != null && manifest.contains(hash))
    }

    @Test
    fun duplicateRepairDoesNotIndexExcludedCopy() = runBlocking {
        val local = LocalWriteStore(db)
        val copyId = "6f1c1f7e-0000-4000-8000-0000000002aa"
        assertEquals(true, local.saveReel(uid, "save-copy", reel().copy(
            id = copyId, platformContentId = "XYZ123", canonicalIdentity = "INSTAGRAM:XYZ123",
            originalUrl = "https://www.instagram.com/reel/XYZ123", canonicalUrl = "https://www.instagram.com/reel/XYZ123"
        )) is WriteResult.Applied)
        val actionId = UUID.randomUUID().toString()
        db.recoveryDao().insertAction(com.boz.reeliov1.data.local.RecoveryActionEntity(
            userId = uid, actionId = actionId, reviewId = "review-excluded", sourceReelId = reelId,
            targetReelId = copyId, noteIdMapJson = "{}", aliasPolicy = "SEPARATE_COPY_KEEP_ALIASES",
            preparationManifestJson = "{}", state = "LOCAL_COMMITTED", errorCode = null,
            createdAtMs = 1, updatedAtMs = 1
        ))

        val matches = local.findDuplicates(uid, listOf(AliasInput(com.boz.reeliov1.data.local.AliasKinds.PLATFORM_ID, "INSTAGRAM:XYZ123")))

        assertTrue("repair must not index an intentionally excluded copy", matches.isEmpty())
        assertTrue(db.libraryDao().aliasesOf(uid, copyId, 10).isEmpty())
    }

    @Test
    fun editAfterReviewChangesNothing() = runBlocking {
        seedSimpleSource()
        val review = recovery().review(reelId)
        val actionId = UUID.randomUUID().toString()
        val reservation = recovery().reserve(review.reviewId, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as ReservationResult.Reserved
        prepare(review.reviewId, actionId)
        assertEquals(true, LocalWriteStore(db).editNote(uid, "edit-source", sourceNoteId, "changed after review") is WriteResult.Applied)

        val result = recovery().saveAsNew(review.reviewId, review.digest, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)

        assertEquals(RecoveryResult.NeedsReview("SOURCE_CHANGED"), result)
        assertNull(db.libraryDao().reel(uid, reservation.reservation.targetReelId))
        assertEquals(RecoveryActionStates.PREPARED, requireNotNull(db.recoveryDao().action(uid, actionId)).state)
    }

    @Test
    fun injectedNoteInsertFailureRollsBackClone() = runBlocking {
        seedSimpleSource()
        val reserved = reviewedAction()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER inject_note_failure BEFORE INSERT ON note BEGIN SELECT RAISE(ABORT, 'INJECTED_NOTE_FAILURE'); END"
        )
        try {
            val failure = runCatching {
                recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
            }.exceptionOrNull()
            assertNotNull("a storage failure must propagate, never be swallowed", failure)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS inject_note_failure")
        }
        assertNull("no partial clone may survive", db.libraryDao().reel(uid, reserved.targetReelId))
        assertEquals(RecoveryActionStates.PREPARED, requireNotNull(db.recoveryDao().action(uid, reserved.actionId)).state)
        assertEquals("the copy can be retried with the same identity",
            reserved.targetReelId,
            (recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as RecoveryResult.Saved).targetReelId)
    }

    @Test
    fun archivedSourceCannotBeEditedOrRequeued() = runBlocking {
        seedSimpleSource()
        val reserved = reviewedAction()
        recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
        val local = LocalWriteStore(db)

        assertEquals(WriteResult.Rejected(com.boz.reeliov1.data.local.RejectReason.RECOVERY_SOURCE_ARCHIVED),
            local.updateReel(uid, "edit-source", reelId) { it.copy(metadataJson = """{"title":"rewrite"}""") })
        assertEquals(WriteResult.Rejected(com.boz.reeliov1.data.local.RejectReason.RECOVERY_SOURCE_ARCHIVED),
            local.deleteReel(uid, "delete-source", reelId))
        assertEquals(WriteResult.Rejected(com.boz.reeliov1.data.local.RejectReason.RECOVERY_SOURCE_ARCHIVED),
            local.editNote(uid, "edit-source-note", sourceNoteId, "rewrite"))
        assertEquals(WriteResult.Rejected(com.boz.reeliov1.data.local.RejectReason.RECOVERY_SOURCE_ARCHIVED),
            local.deleteNote(uid, "delete-source-note", sourceNoteId))
        assertEquals(WriteResult.Rejected(com.boz.reeliov1.data.local.RejectReason.RECOVERY_SOURCE_ARCHIVED),
            local.addNote(uid, "add-source-note", note("note-extra", "extra body")))
    }

    @Test
    fun newCopyUsesCreateAndExactManifest() = runBlocking {
        seedSimpleSource()
        val reserved = reviewedAction()
        val saved = recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as RecoveryResult.Saved

        KnowledgeRuntime(db, store, transferring()).cycle()

        val operation = db.firebaseSyncDao().operations(uid).singleOrNull { it.id == saved.targetReelId }
        assertNotNull("the normal pump must schedule the new copy", operation)
        val envelope = Json.parseToJsonElement(requireNotNull(operation).envelope).jsonObject
        assertEquals("CREATE", envelope.getValue("kind").jsonPrimitive.content)
        assertEquals(0L, envelope.getValue("baseRevision").jsonPrimitive.long)
        assertTrue(envelope.toString().contains("live body"))
        val manifest = requireNotNull(db.libraryDao().recoveryManifest(uid, operation.operationId))
        assertEquals("KNOWN", manifest.mappingState)
        assertEquals(1L, manifest.capturedReelGeneration)
    }

    // ------------------------------------------------------------------ T07: reviewed retirement and copy ACK

    @Test
    fun reviewedDraftRetiresWithoutPromotingOldId() = runBlocking {
        seedSimpleSource()
        val representedDraft = buildJsonObject {
            put("schemaVersion", 3)
            put("title", "Recover me")
            put("originalUrl", "https://www.instagram.com/reel/ABC123")
            put("notes", buildJsonArray { add(buildJsonObject { put("id", sourceNoteId); put("text", "live body") }) })
        }.toString()
        db.firebaseSyncDao().draft(FirebaseDraft(uid, SyncWirePolicy.KNOWLEDGE, reelId, version = 7, deleted = false, payload = representedDraft, basis = 0, reason = "REVIEW_REQUIRED"))
        val reserved = reviewedAction()

        val saved = recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)

        assertTrue(saved is RecoveryResult.Saved)
        assertNull("only the exact represented draft version retires", db.firebaseSyncDao().draft(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertTrue("no same-ID promotion may be manufactured", db.firebaseSyncDao().operations(uid).none { it.id == reelId })
    }

    @Test
    fun newerDraftAfterReviewInvalidatesCopy() = runBlocking {
        seedSimpleSource()
        val review = recovery().review(reelId)
        val actionId = UUID.randomUUID().toString()
        recovery().reserve(review.reviewId, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as ReservationResult.Reserved
        prepare(review.reviewId, actionId)
        db.firebaseSyncDao().draft(FirebaseDraft(uid, SyncWirePolicy.KNOWLEDGE, reelId, version = 9, deleted = false, payload = "{}", basis = 0, reason = "REVIEW_REQUIRED"))

        val result = recovery().saveAsNew(review.reviewId, review.digest, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)

        assertEquals(RecoveryResult.NeedsReview("SOURCE_CHANGED"), result)
        assertEquals(9L, db.firebaseSyncDao().draft(uid, SyncWirePolicy.KNOWLEDGE, reelId)?.version)
        val action = requireNotNull(recovery().action(actionId))
        assertNull(db.libraryDao().reel(uid, action.targetReelId))
    }

    @Test
    fun oldTransientRejectionReplaysBeforeRecovery() = runBlocking {
        val envelope = buildJsonObject {
            put("operationId", "old-op"); put("schemaVersion", 1); put("entityType", SyncWirePolicy.KNOWLEDGE)
            put("entityId", reelId); put("kind", "UPDATE"); put("baseRevision", 1)
            put("payload", buildJsonObject { put("schemaVersion", 3) })
        }.toString()
        db.firebaseSyncDao().insert(FirebaseOperation(uid, "old-op", SyncWirePolicy.KNOWLEDGE, reelId, envelope, 1, "REJECTED", error = "SQLiteException"))
        val digest = sha256HexOf(envelope.toByteArray(Charsets.UTF_8))

        assertEquals(RecoveryResult.NeedsReview("STALE_REVIEW"), recovery().retryReviewedOperation("old-op", "wrong", "SQLiteException"))
        assertEquals(
            "an ambiguous old rejection is restored to the normal claim path",
            RecoveryResult.Retried("old-op"),
            recovery().retryReviewedOperation("old-op", digest, "SQLiteException")
        )
        val retried = requireNotNull(db.firebaseSyncDao().operation(uid, "old-op"))
        assertEquals("READY", retried.state)
        assertEquals("the immutable request is never rewritten", envelope, retried.envelope)

        val badEnvelope = buildJsonObject {
            put("operationId", "bad-op"); put("schemaVersion", 1); put("entityType", SyncWirePolicy.KNOWLEDGE)
            put("entityId", reelId); put("kind", "UPDATE"); put("baseRevision", 1)
            put("payload", buildJsonObject { put("schemaVersion", 3) })
        }.toString()
        db.firebaseSyncDao().insert(FirebaseOperation(uid, "bad-op", SyncWirePolicy.KNOWLEDGE, reelId, badEnvelope, 1, "REJECTED", error = "RECEIPT_REQUEST_MISMATCH"))
        assertEquals(
            RecoveryResult.Blocked("CONFIRMED_INTEGRITY_FAILURE"),
            recovery().retryReviewedOperation("bad-op", sha256HexOf(badEnvelope.toByteArray(Charsets.UTF_8)), "RECEIPT_REQUEST_MISMATCH")
        )
        assertEquals("REJECTED", db.firebaseSyncDao().operation(uid, "bad-op")?.state)
    }

    @Test
    fun inFlightOperationCannotBeDiscardedByCopy() = runBlocking {
        seedSimpleSource()
        val runtime = KnowledgeRuntime(db, store, transferring())
        val published = runtime.bridge.publish(uid, reelId)
        assertTrue("publish=$published", published is KnowledgeSyncBridge.Publish.Enqueued)
        val sourceOperation = db.firebaseSyncDao().operations(uid).single()
        val reserved = reviewedAction()

        recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)

        val after = requireNotNull(db.firebaseSyncDao().operation(uid, sourceOperation.operationId))
        assertEquals("in-flight work is never cancelled by copying", "READY", after.state)
        assertEquals(sourceOperation.envelope, after.envelope)
    }

    @Test
    fun copyAcceptanceAndResolutionRollbackTogether() = runBlocking {
        db.libraryDao().insertRecoveryConflict(conflict(reelId, revision = 9, reason = "REMOTE_TOMBSTONE_BLOCKS_PUBLISH"))
        seedSimpleSource()
        val reserved = reviewedAction()
        val saved = recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as RecoveryResult.Saved
        assertEquals("COPY_PENDING_SYNC", conflictStatus(9))
        val claimed = publishAndClaim(saved.targetReelId)

        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER inject_settle_failure BEFORE UPDATE ON recovery_action BEGIN SELECT RAISE(ABORT, 'INJECTED_SETTLE'); END"
        )
        try {
            assertTrue(runCatching { store.receipt(claimed, acceptedReceipt(claimed)) }.isFailure)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS inject_settle_failure")
        }
        assertEquals("CLAIMED", requireNotNull(db.firebaseSyncDao().operation(uid, claimed.operationId)).state)
        assertNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, saved.targetReelId))
        assertEquals(RecoveryActionStates.LOCAL_COMMITTED, requireNotNull(db.recoveryDao().action(uid, reserved.actionId)).state)
        assertEquals("COPY_PENDING_SYNC", conflictStatus(9))

        // The whole settlement is one transaction: retrying the exact receipt settles everything.
        store.receipt(claimed, acceptedReceipt(claimed))
        assertEquals(RecoveryActionStates.ACKED, requireNotNull(db.recoveryDao().action(uid, reserved.actionId)).state)
        assertEquals("RESOLVED", conflictStatus(9))
        assertEquals("RESOLVED", requireNotNull(db.recoveryDao().review(uid, reserved.reviewId)).status)
    }

    @Test
    fun unknownCopyManifestCannotCloseRecovery() = runBlocking {
        db.libraryDao().insertRecoveryConflict(conflict(reelId, revision = 9, reason = "REMOTE_TOMBSTONE_BLOCKS_PUBLISH"))
        seedSimpleSource()
        val reserved = reviewedAction()
        val saved = recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as RecoveryResult.Saved
        val claimed = publishAndClaim(saved.targetReelId)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE recovery_manifest SET mappingState='UNKNOWN', capturedReelGeneration=NULL, componentsJson=NULL, payloadDigest=NULL WHERE userId=? AND operationId=?",
            arrayOf<Any>(uid, claimed.operationId)
        )

        store.receipt(claimed, acceptedReceipt(claimed))

        assertEquals("an UNKNOWN manifest cannot prove the copy", RecoveryActionStates.LOCAL_COMMITTED,
            requireNotNull(db.recoveryDao().action(uid, reserved.actionId)).state)
        assertEquals("COPY_PENDING_SYNC", conflictStatus(9))
        assertEquals(1L, db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, saved.targetReelId)?.revision)
        assertEquals("PENDING", db.libraryDao().reel(uid, saved.targetReelId)?.syncState)
    }

    @Test
    fun targetEditedInFlightRemainsDirtyAfterCreateAck() = runBlocking {
        seedSimpleSource()
        val reserved = reviewedAction()
        val saved = recovery().saveAsNew(reserved.reviewId, reserved.digest, reserved.actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE) as RecoveryResult.Saved
        val claimed = publishAndClaim(saved.targetReelId)
        val extra = NoteEntity(
            "6f1c1f7e-0000-4000-8000-0000000003aa", saved.targetReelId, uid, "edited while receipt in flight",
            1_700_000_000_000L, 1_700_000_000_000L, null, SyncStates.PENDING, 0, 1
        )
        assertTrue(LocalWriteStore(db).addNote(uid, "add-extra", extra) is WriteResult.Applied)

        store.receipt(claimed, acceptedReceipt(claimed))

        assertEquals("the accepted CREATE settles the reviewed copy", RecoveryActionStates.ACKED,
            requireNotNull(db.recoveryDao().action(uid, reserved.actionId)).state)
        assertEquals("a post-snapshot edit remains dirty for a successor", SyncStates.PENDING,
            db.libraryDao().note(uid, extra.id)?.syncState)
        assertNull(db.libraryDao().recoveryComponent(uid, "NOTE", extra.id)?.ackedGeneration)
    }

    @Test
    fun terminalHistoryDoesNotUseQueueCapacity() = runBlocking {
        val terminalReel = "6f1c1f7e-0000-4000-8000-0000000003bb"
        for (i in 0 until 100) {
            db.firebaseSyncDao().insert(FirebaseOperation(uid, "terminal-$i", SyncWirePolicy.KNOWLEDGE, terminalReel, "{}", 1, "REJECTED", error = "TERMINAL"))
        }
        assertEquals(0, db.firebaseSyncDao().pendingCount(uid))

        seedSimpleSource()
        val published = KnowledgeRuntime(db, store, transferring()).bridge.publish(uid, reelId)

        assertTrue("terminal history must not exhaust the queue", published is KnowledgeSyncBridge.Publish.Enqueued)
    }

    private suspend fun publishAndClaim(targetId: String): FirebaseOperation {
        val bridge = KnowledgeRuntime(db, store, transferring()).bridge
        assertTrue(bridge.publish(uid, targetId) is KnowledgeSyncBridge.Publish.Enqueued)
        return requireNotNull(store.claim(1_000L))
    }

    private fun acceptedReceipt(op: FirebaseOperation): JsonObject {
        val request = Json.parseToJsonElement(op.envelope).jsonObject
        val base = request.getValue("baseRevision").jsonPrimitive.long
        return buildJsonObject {
            put("schemaVersion", 1)
            put("request", request)
            put("status", "ACCEPTED")
            put("result", buildJsonObject {
                put("id", op.id); put("uid", uid); put("schemaVersion", 1)
                put("revision", base + 1)
                put("deleted", false)
                put("payload", request.getValue("payload"))
            })
        }
    }

    private fun conflictStatus(revision: Long): String? = db.openHelper.readableDatabase.query(
        "SELECT status FROM recovery_conflict WHERE userId=? AND reelId=? AND remoteRevision=? AND remoteDeleted=0",
        arrayOf<Any>(uid, reelId, revision)
    ).use { cursor -> if (!cursor.moveToFirst()) null else cursor.getString(0) }

    private data class ReservedAction(val reviewId: String, val actionId: String, val digest: String, val targetReelId: String)

    private fun recovery() = KnowledgeConflictRecovery(db, store)

    private suspend fun prepare(reviewId: String, actionId: String) {
        val prepared = RecoveryContentPreparation(db, store, channels = null, transfer = null).prepare(reviewId, actionId)
        assertTrue("expected prepared, got $prepared", prepared is RecoveryContentPreparation.PreparationResult.Prepared)
    }

    private suspend fun reviewedAction(aliasPolicy: RecoveryAliasPolicy = RecoveryAliasPolicy.REQUIRE_AVAILABLE): ReservedAction {
        val review = recovery().review(reelId)
        val actionId = UUID.randomUUID().toString()
        val reservation = recovery().reserve(review.reviewId, actionId, aliasPolicy) as ReservationResult.Reserved
        prepare(review.reviewId, reservation.reservation.actionId)
        return ReservedAction(review.reviewId, reservation.reservation.actionId, review.digest, reservation.reservation.targetReelId)
    }

    private suspend fun seedSimpleSource() {
        val local = LocalWriteStore(db)
        assertTrue(local.saveReel(uid, "save", reel()) is WriteResult.Applied)
        assertTrue(local.addNote(uid, "add-note", note(sourceNoteId, "live body")) is WriteResult.Applied)
    }

    private fun transferring() = R2Transfer(
        "https://worker.test",
        R2Transfer.TokenSource { "id-token" },
        R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }
    )

    // ------------------------------------------------------------------ fixture

    private fun conflict(reelId: String, revision: Long, reason: String) = RecoveryConflictEntity(
        userId = uid, reelId = reelId, remoteRevision = revision, remoteDeleted = false,
        reason = reason, status = "OPEN", remoteEvidence = """{"remoteRevision":$revision}""",
        localSnapshot = """{"reelId":"$reelId"}"""
    )

    private fun note(id: String, text: String, deletedAtMs: Long? = null) = NoteEntity(
        id = id, reelId = reelId, userId = uid, text = text, createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L, deletedAtMs = deletedAtMs,
        syncState = SyncStates.PENDING, remoteVersion = 0, revision = 1
    )

    private fun reel() = ReelEntity(
        id = reelId, userId = uid, platform = "INSTAGRAM", platformContentId = "ABC123",
        canonicalIdentity = "INSTAGRAM:ABC123", contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/ABC123", canonicalUrl = "https://www.instagram.com/reel/ABC123",
        metadataJson = """{"title":"Recover me"}""", mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"a transcript","segments":[]}""",
        processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"summary","explanation":"why","key_points":["point"]},"en":{"summary":"summary","explanation":"why","key_points":["point"]}}""",
        schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null, syncState = SyncStates.PENDING, remoteVersion = 0, baseRemoteVersion = 0
    )
}

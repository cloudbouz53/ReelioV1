package com.boz.reeliov1.data.sync

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.FirebaseBase
import com.boz.reeliov1.data.local.FirebaseOperation
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.SyncWirePolicy
import com.boz.reeliov1.data.local.WriteResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * M4 — exact receipt acknowledgement and successor scheduling.
 *
 * Every case drives the production store and bridge against real Room: an operation is enqueued by
 * [KnowledgeSyncBridge.publish], claimed by [FirebaseSyncStore.claim] (the "in flight" state), local
 * rows are mutated through [LocalWriteStore] while that immutable request is outstanding, and the
 * accepted receipt is then applied. No sleeps and no mocked store: the controlled interleaving is
 * "claim, mutate, deliver receipt", which is deterministic because Room serialises the transactions.
 *
 * The manifest written by M3 is the only source of truth for what a receipt may acknowledge:
 * generation equality per component, checked inside the same guarded receipt transaction.
 */
@RunWith(AndroidJUnit4::class)
class IssueAAcknowledgementTest {

    private lateinit var db: ReelioDatabase
    private lateinit var store: FirebaseSyncStore
    private lateinit var local: LocalWriteStore
    private val transactionThread = Executors.newSingleThreadExecutor()

    private val uid = "ack-owner"
    private val reelId = "6f1c1f7e-0000-4000-8000-000000000101"
    private val noteOne = "6f1c1f7e-0000-4000-8000-000000000111"
    private val noteTwo = "6f1c1f7e-0000-4000-8000-000000000112"
    private val noteThree = "6f1c1f7e-0000-4000-8000-000000000113"

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ReelioDatabase::class.java)
            .allowMainThreadQueries()
            .setTransactionExecutor(transactionThread)
            .build()
        store = FirebaseSyncStore(db, uid, "session-1")
        store.activate()
        local = LocalWriteStore(db)
    }

    @After
    fun tearDown() {
        db.close()
        transactionThread.shutdownNow()
    }

    // ------------------------------------------------------------------ core acknowledgement

    @Test
    fun changedComponentsStayDirtyWhileUnchangedSiblingSettlesAndSuccessorUsesAcceptedBase() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()

        // Edit the reel and note one while the request is immutable and in flight.
        assertApplied(local.updateReel(uid, "edit-reel", reelId) { it.copy(metadataJson = """{"title":"edited during flight"}""") })
        assertApplied(local.editNote(uid, "edit-note-one", noteOne, "note one edited during flight"))

        // No successor may be scheduled while the predecessor is unresolved.
        assertEquals(KnowledgeSyncBridge.Publish.Held, bridge().publish(uid, reelId))
        assertEquals(1, operations().size)

        accepted(first).let { store.receipt(first, it) }

        // Note two was captured and never changed: it is settled by generation equality.
        assertEquals(1L, localGeneration("NOTE", noteTwo))
        assertEquals(1L, ackedGeneration("NOTE", noteTwo))
        assertEquals(SyncStates.SYNCED, requireNotNull(db.libraryDao().note(uid, noteTwo)).syncState)

        // The reel and note one changed after capture: their newer generations cannot be acknowledged
        // by the older receipt, and the remote revision is still recorded as remote state.
        assertEquals(2L, localGeneration("REEL", reelId))
        assertNull(ackedGeneration("REEL", reelId))
        assertEquals(SyncStates.PENDING, requireNotNull(db.libraryDao().reel(uid, reelId)).syncState)
        // The accepted knowledge revision is knowledge-domain state (T02) — never the metadata counter.
        assertEquals(0L, requireNotNull(db.libraryDao().reel(uid, reelId)).remoteVersion)
        assertEquals(1L, knowledgeRevision())
        assertEquals(2L, localGeneration("NOTE", noteOne))
        assertNull(ackedGeneration("NOTE", noteOne))
        assertEquals(SyncStates.PENDING, requireNotNull(db.libraryDao().note(uid, noteOne)).syncState)

        assertEquals("ACKED", operation(first.operationId).state)
        assertEquals(1L, baseRevision())

        // A successor is now scheduled with a new operation id, the accepted remote base, and the
        // newer local values. It is not a replay of the old bytes.
        val successor = nextPublish()
        assertNotEquals(first.operationId, successor.operationId)
        val envelope = envelope(successor)
        assertEquals(1L, envelope.getValue("baseRevision").jsonPrimitive.long)
        assertEquals("UPDATE", envelope.getValue("kind").jsonPrimitive.content)
        assertTrue(envelope.toString().contains("edited during flight"))
        assertTrue(envelope.toString().contains("note one edited during flight"))
        assertTrue(!envelope.toString().contains("note one original text"))

        val manifest = manifest(successor.operationId)
        assertEquals("KNOWN", manifest.mappingState)
        assertEquals(2L, manifest.capturedReelGeneration)
        assertEquals(setOf(noteOne to 2L, noteTwo to 1L), manifest.notes())

        // A second publish cannot duplicate the successor while it is unresolved.
        assertEquals(KnowledgeSyncBridge.Publish.Held, bridge().publish(uid, reelId))
        assertEquals(2, operations().size)
    }

    @Test
    fun noteDeletedDuringFlightIsNeverAcknowledgedByTheOldReceiptAndIsSentAsADeletion() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        assertApplied(local.deleteNote(uid, "delete-note-one", noteOne))
        accepted(first).let { store.receipt(first, it) }

        // The deletion is a new local generation. The old receipt described the note as present, so
        // it cannot acknowledge the deletion just because the row is now absent from the live set.
        assertEquals(2L, localGeneration("NOTE", noteOne))
        assertNull(ackedGeneration("NOTE", noteOne))
        val deleted = requireNotNull(db.libraryDao().note(uid, noteOne))
        assertNotNull(deleted.deletedAtMs)
        assertEquals(SyncStates.PENDING, deleted.syncState)
        assertEquals(1L, ackedGeneration("NOTE", noteTwo))

        val successor = nextPublish()
        val manifest = manifest(successor.operationId)
        assertEquals(setOf(noteOne to 2L, noteTwo to 1L), manifest.notes())
        assertTrue(manifest.deletedNoteIds().contains(noteOne))
        assertTrue(!envelope(successor).toString().contains("note one original text"))

        // Acknowledge the deletion with the successor: only then may its exact generation settle.
        accepted(successor).let { store.receipt(requireNotNull(store.claim(61_001)), it) }
        assertEquals(2L, ackedGeneration("NOTE", noteOne))
        assertEquals(SyncStates.SYNCED, requireNotNull(db.libraryDao().note(uid, noteOne)).syncState)
        assertNotNull(requireNotNull(db.libraryDao().note(uid, noteOne)).deletedAtMs)
    }

    @Test
    fun acceptedDeleteReceiptSettlesTheDeletedReelAndEveryRepresentedNote() = runBlocking {
        seedReelAndTwoNotes()
        // A delete needs a remote document to delete; model a previously accepted CREATE. The applied
        // revision is recorded in the knowledge observation (T02), not in the metadata counter.
        db.firebaseSyncDao().base(FirebaseBase(uid, SyncWirePolicy.KNOWLEDGE, reelId, 1, false, "{}"))
        db.recoveryDao().insertKnowledgeStateIfAbsent(uid, reelId, 1, deleted = false)
        assertApplied(local.deleteReel(uid, "delete-reel", reelId))

        val deletion = publishAndClaim()
        assertEquals("DELETE", envelope(deletion).getValue("kind").jsonPrimitive.content)
        val manifest = manifest(deletion.operationId)
        assertEquals(2L, manifest.capturedReelGeneration)
        assertEquals(setOf(noteOne to 2L, noteTwo to 2L), manifest.notes())
        assertEquals(setOf(noteOne, noteTwo), manifest.deletedNoteIds())

        accepted(deletion).let { store.receipt(deletion, it) }

        assertEquals(2L, ackedGeneration("REEL", reelId))
        val reel = requireNotNull(db.libraryDao().reel(uid, reelId))
        assertEquals(SyncStates.SYNCED, reel.syncState)
        assertNotNull(reel.deletedAtMs)
        listOf(noteOne, noteTwo).forEach { noteId ->
            assertEquals(2L, ackedGeneration("NOTE", noteId))
            val note = requireNotNull(db.libraryDao().note(uid, noteId))
            assertEquals(SyncStates.SYNCED, note.syncState)
            assertNotNull(note.deletedAtMs)
        }
        assertTrue(requireNotNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId)).deleted)

        // Acknowledged deletion is final: no successor re-publishes the same ID.
        assertEquals(KnowledgeSyncBridge.Publish.Unchanged, bridge().publish(uid, reelId))
        assertEquals(1, operations().size)
    }

    @Test
    fun noteInsertedDuringFlightIsScheduledInTheSuccessorWithoutBeingAcknowledgedByTheOldReceipt() = runBlocking {
        assertApplied(local.saveReel(uid, "save-reel", reel()))
        val first = publishAndClaim()

        assertApplied(local.addNote(uid, "add-note", note(noteThree, "inserted during flight")))
        accepted(first).let { store.receipt(first, it) }

        assertEquals(1L, localGeneration("NOTE", noteThree))
        assertNull(ackedGeneration("NOTE", noteThree))
        assertEquals(SyncStates.PENDING, requireNotNull(db.libraryDao().note(uid, noteThree)).syncState)
        assertEquals(SyncStates.SYNCED, requireNotNull(db.libraryDao().reel(uid, reelId)).syncState)

        val successor = nextPublish()
        assertTrue(envelope(successor).toString().contains("inserted during flight"))
        assertEquals(setOf(noteThree to 1L), manifest(successor.operationId).notes())
        assertNotEquals(first.operationId, successor.operationId)
    }

    // ------------------------------------------------------------------ replay and immutability

    @Test
    fun replayedReceiptCannotAcknowledgeANewerLocalMutation() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        val receipt = accepted(first)
        store.receipt(first, receipt)
        assertEquals(1L, ackedGeneration("NOTE", noteTwo))

        // A newer local mutation after the acknowledgement must not be settled by the old receipt.
        assertApplied(local.editNote(uid, "edit-after-ack", noteTwo, "newer than the acknowledged bytes"))
        assertEquals(2L, localGeneration("NOTE", noteTwo))
        store.receipt(first, receipt) // exact replay

        assertEquals(1L, ackedGeneration("NOTE", noteTwo))
        assertEquals(SyncStates.PENDING, requireNotNull(db.libraryDao().note(uid, noteTwo)).syncState)
        assertEquals(2L, localGeneration("NOTE", noteTwo))
        assertEquals(1, operations().size)
    }

    @Test
    fun duplicateAcceptedReceiptIsIdempotentAndChangedEvidenceIsRefused() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        val receipt = accepted(first)
        store.receipt(first, receipt)
        val ackedBefore = ackedGeneration("NOTE", noteTwo)
        val operationBefore = operation(first.operationId)

        store.receipt(first, receipt)
        store.receipt(first, receipt)

        assertEquals(ackedBefore, ackedGeneration("NOTE", noteTwo))
        assertEquals(1L, ackedGeneration("NOTE", noteTwo))
        assertEquals(operationBefore, operation(first.operationId))
        assertEquals(1, operations().size)

        // Immutable evidence: a different receipt for the same operation is a protocol failure.
        val different = accepted(first, revision = requireNotNull(baseRevision()) + 1)
        assertTrue(runCatching { store.receipt(first, different) }.isFailure)
        assertEquals(operationBefore.receipt, operation(first.operationId).receipt)
    }

    @Test
    fun staleClaimCannotAcknowledgeAndTheReclaimedRequestReplaysExactlyOnce() = runBlocking {
        seedReelAndTwoNotes()
        val original = publishAndClaim()

        // A delayed receipt for the superseded claim is refused; the reclaimed request is the only
        // one that may settle the captured generations.
        val reclaimed = requireNotNull(store.claim(61_001L))
        assertNotEquals(original.claim, reclaimed.claim)
        assertEquals(original.operationId, reclaimed.operationId)
        assertEquals(original.envelope, reclaimed.envelope)

        val stale = runCatching { store.receipt(original, accepted(original)) }.exceptionOrNull()
        assertEquals("STALE_CLAIM", stale?.message)
        assertNull(ackedGeneration("NOTE", noteTwo))
        assertEquals("CLAIMED", operation(original.operationId).state)

        store.receipt(reclaimed, accepted(reclaimed))
        assertEquals(1L, ackedGeneration("NOTE", noteTwo))
        assertEquals(1L, ackedGeneration("REEL", reelId))
        assertEquals("ACKED", operation(original.operationId).state)
    }

    @Test
    fun aForgedOperationHandleCannotRedirectOrSkipComponentAcknowledgement() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        val receipt = accepted(first)

        // The persisted row is the evidence; the caller's handle may only identify it. A changed
        // kind would otherwise write a base under another wire collection and skip the component
        // acknowledgement while still marking the knowledge operation ACKED.
        val forged = first.copy(kind = "reels")
        val failure = runCatching { store.receipt(forged, receipt) }.exceptionOrNull()
        assertEquals("STALE_OPERATION", failure?.message)

        assertNull(db.firebaseSyncDao().base(uid, "reels", reelId))
        assertNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertNull(ackedGeneration("NOTE", noteTwo))
        assertEquals("CLAIMED", operation(first.operationId).state)
    }

    @Test
    fun receiptReplayAfterDatabaseReopenSettlesExactlyOnce() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "ack-reopen-" + UUID.randomUUID()
        var disk = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
        try {
            val firstStore = FirebaseSyncStore(disk, uid, "disk-session-1")
            firstStore.activate()
            val diskLocal = LocalWriteStore(disk)
            assertApplied(diskLocal.saveReel(uid, "disk-save", reel()))
            assertApplied(diskLocal.addNote(uid, "disk-note-one", note(noteOne, "survives restart")))
            assertApplied(diskLocal.addNote(uid, "disk-note-two", note(noteTwo, "captured before restart")))
            val diskRuntime = KnowledgeRuntime(disk, firstStore, transfer())
            assertTrue(diskRuntime.bridge.publish(uid, reelId) is KnowledgeSyncBridge.Publish.Enqueued)
            val claimed = requireNotNull(firstStore.claim(1_000L))
            // A newer edit exists only in Room when the process dies; its generation is 2.
            assertApplied(diskLocal.editNote(uid, "disk-edit", noteTwo, "edited before process death"))
            val receipt = accepted(claimed)
            val persisted = requireNotNull(disk.firebaseSyncDao().operation(uid, claimed.operationId))

            // Process death before the receipt is delivered: only durable rows survive.
            disk.close()
            disk = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
            val resumedStore = FirebaseSyncStore(disk, uid, "disk-session-2")
            resumedStore.activate()
            val reclaimed = requireNotNull(resumedStore.claim(61_001L))
            assertEquals(persisted.operationId, reclaimed.operationId)
            assertEquals(persisted.envelope, reclaimed.envelope)
            resumedStore.receipt(reclaimed, receipt)

            assertEquals(1L, ackedGenerationOn(disk, "REEL", reelId))
            assertEquals(1L, ackedGenerationOn(disk, "NOTE", noteOne))
            assertNull("the post-snapshot edit must survive the restart unacknowledged", ackedGenerationOn(disk, "NOTE", noteTwo))
            assertEquals(1, disk.firebaseSyncDao().operations(uid).size)

            // The first successor is scheduled after the restart from the accepted base, carrying
            // the edit that existed only in Room when the previous process died.
            val resumedRuntime = KnowledgeRuntime(disk, resumedStore, transfer())
            assertTrue(resumedRuntime.bridge.publish(uid, reelId) is KnowledgeSyncBridge.Publish.Enqueued)
            val successor = disk.firebaseSyncDao().operations(uid).single { it.state == "READY" }
            assertEquals(1L, envelope(successor).getValue("baseRevision").jsonPrimitive.long)
            assertTrue(successor.envelope.contains("edited before process death"))
            assertEquals(2, disk.firebaseSyncDao().operations(uid).size)
            val successorId = successor.operationId

            // Another restart replays the exact receipt: still exactly one acknowledgement, and the
            // already scheduled successor is not duplicated.
            disk.close()
            disk = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
            val replayStore = FirebaseSyncStore(disk, uid, "disk-session-3")
            replayStore.activate()
            replayStore.receipt(reclaimed, receipt)
            assertEquals(1L, ackedGenerationOn(disk, "REEL", reelId))
            assertEquals(1L, ackedGenerationOn(disk, "NOTE", noteOne))
            assertNull(ackedGenerationOn(disk, "NOTE", noteTwo))
            val operations = disk.firebaseSyncDao().operations(uid)
            assertEquals(2, operations.size)
            assertEquals(successorId, operations.single { it.state == "READY" }.operationId)
        } finally {
            disk.close()
            context.deleteDatabase(name)
        }
    }

    // ------------------------------------------------------------------ successor failure / liveness

    @Test
    fun successorEnqueueFailureLeavesDirtyWorkAndRetrySucceeds() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        assertApplied(local.updateReel(uid, "edit-reel", reelId) { it.copy(metadataJson = """{"title":"successor needed"}""") })
        accepted(first).let { store.receipt(first, it) }
        assertNull(ackedGeneration("REEL", reelId))

        val full = FirebaseSyncStore(db, uid, "session-1", queueCap = 0)
        val fullRuntime = KnowledgeRuntime(db, full, transfer())
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("QUEUE_FULL"), fullRuntime.bridge.publish(uid, reelId))
        assertEquals(1, operations().size)
        assertEquals(SyncStates.PENDING, requireNotNull(db.libraryDao().reel(uid, reelId)).syncState)
        assertEquals(1, localBlockCount("QUEUE_FULL"))

        // The durable retry uses the accepted base and a fresh operation id; the refusal marker is
        // cleared only by the publication that disproves it.
        val successor = nextPublish()
        assertEquals(1L, envelope(successor).getValue("baseRevision").jsonPrimitive.long)
        assertTrue(envelope(successor).toString().contains("successor needed"))
        assertEquals(0, localBlockCount("QUEUE_FULL"))
    }

    @Test
    fun terminalRejectedOperationsDoNotConsumeQueueCapacity() = runBlocking {
        val capTwo = FirebaseSyncStore(db, uid, "session-1", queueCap = 2)
        val payload = buildJsonObject { put("name", "Synthetic") }
        val one = capTwo.edit("categories", "cat-1", payload)
        capTwo.fail(requireNotNull(capTwo.claim(1_000L)), 1_000L, "INVALID_SCHEMA", terminal = true)
        val two = capTwo.edit("categories", "cat-2", payload)
        capTwo.fail(requireNotNull(capTwo.claim(2_000L)), 2_000L, "INVALID_SCHEMA", terminal = true)

        assertEquals("REJECTED", operation(one).state)
        assertEquals("REJECTED", operation(two).state)
        assertEquals(0, db.firebaseSyncDao().pendingCount(uid))

        // Two terminal rows must not occupy the bounded queue forever.
        val three = capTwo.edit("categories", "cat-3", payload)
        assertEquals(1, db.firebaseSyncDao().pendingCount(uid))
        val claimed = requireNotNull(capTwo.claim(3_000L))
        assertEquals(three, claimed.operationId)
        assertEquals("cat-3", claimed.id)
        assertEquals(3, operations().size)
        assertEquals(2, operations().count { it.state == "REJECTED" })
    }

    // ------------------------------------------------------------------ unknown legacy evidence

    @Test
    fun unknownLegacyManifestReceiptUpdatesBaseButNeverAcknowledgesComponents() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()

        // Reproduce the migration-6→7 shape: the operation exists, its manifest mapping is UNKNOWN.
        db.openHelper.writableDatabase.execSQL(
            "UPDATE recovery_manifest SET mappingState='UNKNOWN', reelId=NULL, capturedReelGeneration=NULL, componentsJson=NULL, payloadDigest=NULL WHERE userId=? AND operationId=?",
            arrayOf(uid, first.operationId)
        )
        accepted(first).let { store.receipt(first, it) }

        // The base is remote state and may advance; no local component may be declared settled from
        // an unknown mapping, and no acknowledgement evidence may be fabricated.
        assertEquals(1L, baseRevision())
        assertEquals("ACKED", operation(first.operationId).state)
        assertNull(ackedGeneration("REEL", reelId))
        assertEquals(SyncStates.PENDING, requireNotNull(db.libraryDao().reel(uid, reelId)).syncState)
        assertNull(ackedGeneration("NOTE", noteOne))
        assertNull(ackedGeneration("NOTE", noteTwo))
        assertEquals(0L, requireNotNull(db.libraryDao().reel(uid, reelId)).remoteVersion)
        assertEquals("an UNKNOWN mapping still advances the remote knowledge base", 1L, knowledgeRevision())
        assertEquals("UNKNOWN", manifest(first.operationId).mappingState)

        // Reconciliation is a fresh snapshot bound to the accepted base — not a reuse of old bytes.
        val successor = nextPublish()
        assertNotEquals(first.operationId, successor.operationId)
        assertEquals(1L, envelope(successor).getValue("baseRevision").jsonPrimitive.long)
        assertEquals("KNOWN", manifest(successor.operationId).mappingState)
        assertEquals(1L, manifest(successor.operationId).capturedReelGeneration)
        assertEquals(setOf(noteOne to 1L, noteTwo to 1L), manifest(successor.operationId).notes())
    }

    // ------------------------------------------------------------------ owner/session fencing

    @Test
    fun sameUidSessionReplacementCannotSettleUnderTheOldSession() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        val receipt = accepted(first)

        val replacement = FirebaseSyncStore(db, uid, "session-2")
        replacement.activate()
        val stale = runCatching { store.receipt(first, receipt) }.exceptionOrNull()
        assertEquals("STALE_SESSION", stale?.message)
        assertNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertEquals("CLAIMED", operation(first.operationId).state)
        assertNull(ackedGeneration("NOTE", noteTwo))

        // The replacement reclaims the identical immutable request and settles it exactly once.
        val reclaimed = requireNotNull(replacement.claim(61_001L))
        assertEquals(first.operationId, reclaimed.operationId)
        assertEquals(first.envelope, reclaimed.envelope)
        replacement.receipt(reclaimed, receipt)
        assertEquals(1L, ackedGeneration("NOTE", noteTwo))
        assertEquals("ACKED", operation(first.operationId).state)
    }

    @Test
    fun ownerSwitchFencesTheOldOwnerWithoutTouchingTheNewOwner() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        val receipt = accepted(first)

        store.fence()
        val bob = FirebaseSyncStore(db, "bob-owner", "bob-session")
        bob.activate()
        val stale = runCatching { store.receipt(first, receipt) }.exceptionOrNull()
        assertEquals("STALE_SESSION", stale?.message)
        assertNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertEquals("CLAIMED", operation(first.operationId).state)
        assertTrue(db.firebaseSyncDao().operations("bob-owner").isEmpty())
        assertNull(db.firebaseSyncDao().base("bob-owner", SyncWirePolicy.KNOWLEDGE, reelId))

        // The same owner may recover in a fresh session; the other owner's namespace stays empty.
        val resumed = FirebaseSyncStore(db, uid, "session-3")
        resumed.activate()
        resumed.receipt(requireNotNull(resumed.claim(61_001L)), receipt)
        assertEquals(1L, ackedGeneration("NOTE", noteTwo))
        assertTrue(db.firebaseSyncDao().operations("bob-owner").isEmpty())
    }

    // ------------------------------------------------------------------ atomicity

    @Test
    fun failureInsideAcknowledgementRollsBackReceiptBaseAndEveryComponent() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()

        // Fail the note acknowledgement *after* the reel component has already been updated in the
        // same transaction. Room must roll the whole receipt back, including the base write.
        db.openHelper.writableDatabase.execSQL(
            """CREATE TRIGGER forced_ack_failure BEFORE UPDATE OF ackedGeneration ON recovery_component
               WHEN NEW.componentType = 'NOTE' AND NEW.componentId = '$noteTwo'
               BEGIN SELECT RAISE(ABORT, 'forced-ack-failure'); END"""
        )

        val failure = runCatching { store.receipt(first, accepted(first)) }.exceptionOrNull()
        assertNotNull("the receipt must fail, not silently acknowledge", failure)
        assertTrue("expected the forced failure, got $failure", failure.toString().contains("forced-ack-failure"))

        assertNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertEquals("CLAIMED", operation(first.operationId).state)
        assertNull(ackedGeneration("REEL", reelId))
        assertNull(ackedGeneration("NOTE", noteTwo))
        assertEquals(SyncStates.PENDING, requireNotNull(db.libraryDao().reel(uid, reelId)).syncState)
        assertEquals(SyncStates.PENDING, requireNotNull(db.libraryDao().note(uid, noteTwo)).syncState)
        assertNotNull(db.firebaseSyncDao().draft(uid, SyncWirePolicy.KNOWLEDGE, reelId))

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER forced_ack_failure")
        store.receipt(first, accepted(first))
        assertEquals(1L, ackedGeneration("NOTE", noteTwo))
        assertNotNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
    }

    @Test
    fun cancellingAQueuedReceiptLeavesNoPartialAcknowledgement() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        val receipt = accepted(first)

        // Hold the single Room transaction thread so the receipt is deterministically queued, then
        // cancel it. Whether cancellation lands before the transaction starts or while it waits,
        // nothing may be committed and the CancellationException must propagate.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocker = async(Dispatchers.IO) {
            db.withTransaction {
                entered.countDown()
                release.await()
            }
        }
        entered.await()
        val job = launch(Dispatchers.Default) { store.receipt(first, receipt) }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        release.countDown()
        blocker.await()

        assertNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertEquals("CLAIMED", operation(first.operationId).state)
        assertNull(ackedGeneration("NOTE", noteTwo))
    }

    // ------------------------------------------------------------------ conflict review / promotion

    @Test
    fun resolveConflictReplayIsIdempotentAndPromotionSchedulesANewOperation() = runBlocking {
        val payload = buildJsonObject { put("name", "Local") }
        val id = store.edit("categories", "reviewed", payload)
        val claimed = requireNotNull(store.claim(1_000L))
        val evidence = conflictReceipt(claimed, revision = 2)
        store.receipt(claimed, evidence)
        assertEquals("CONFLICT", operation(id).state)

        store.resolveConflict(id, evidence.toString())
        store.resolveConflict(id, evidence.toString()) // replay must be a no-op, not an error
        // Evidence equality is structural, not textual: a round-tripped document is the same review.
        val pretty = Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), evidence)
        store.resolveConflict(id, pretty)
        // The exact replayed conflict receipt is also idempotent once the review is durable.
        store.receipt(claimed, evidence)
        assertEquals("RESOLVED", operation(id).state)
        assertEquals(evidence.toString(), operation(id).receipt)

        val draft = requireNotNull(db.firebaseSyncDao().draft(uid, "categories", "reviewed"))
        assertEquals("REVIEW_REQUIRED", draft.reason)
        val successor = store.promote("categories", "reviewed", draft.version, 2)
        assertNotEquals(id, successor)
        assertEquals(2L, envelope(operation(successor)).getValue("baseRevision").jsonPrimitive.long)

        // A replayed promotion returns the already scheduled operation instead of creating a copy.
        assertEquals(successor, store.promote("categories", "reviewed", draft.version, 2))
        assertEquals(2, operations().size)
    }

    @Test
    fun pullOfThePredecessorsOwnAcceptedWriteDoesNotBlockTheSuccessor() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        val committedPayload = envelope(first).getValue("payload")

        // The server committed the request at revision 1 but the response was lost. A pull stores
        // that document in the base table while the operation is still in flight; the knowledge
        // pump then observes it and records protected evidence at exactly the accepted identity.
        store.inbound(
            SyncWirePolicy.KNOWLEDGE,
            listOf(buildJsonObject {
                put("id", reelId); put("uid", uid); put("schemaVersion", 1)
                put("revision", 1); put("deleted", false); put("payload", committedPayload)
            })
        )
        assertApplied(local.updateReel(uid, "edit-after-lost-ack", reelId) { it.copy(metadataJson = """{"title":"newer local edit"}""") })
        KnowledgeRuntime(db, store, transfer()).cycle(limit = 10)
        assertEquals("OPEN", conflictStatus(1, deleted = false))

        // The reclaimed request replays and is accepted. The observation at exactly this revision is
        // provably the predecessor's own write (one write per revision), so it cannot block the
        // successor forever; the evidence is retained but retired.
        store.receipt(first, accepted(first))
        assertEquals("RESOLVED", conflictStatus(1, deleted = false))
        assertNull(ackedGeneration("REEL", reelId))

        val successor = nextPublish()
        assertEquals(1L, envelope(successor).getValue("baseRevision").jsonPrimitive.long)
        assertTrue(envelope(successor).toString().contains("newer local edit"))
        assertEquals(1, conflictCountAt(1, deleted = false))
    }

    @Test
    fun newerRemoteBaseAfterAcknowledgementBlocksTheSuccessorInsteadOfRebasing() = runBlocking {
        seedReelAndTwoNotes()
        val first = publishAndClaim()
        assertApplied(local.updateReel(uid, "edit-reel", reelId) { it.copy(metadataJson = """{"title":"local newer"}""") })
        accepted(first).let { store.receipt(first, it) }

        store.inbound(
            SyncWirePolicy.KNOWLEDGE,
            listOf(buildJsonObject {
                put("id", reelId); put("uid", uid); put("schemaVersion", 1)
                put("revision", 2); put("deleted", false); put("payload", buildJsonObject { })
            })
        )

        assertEquals(KnowledgeSyncBridge.Publish.Held, bridge().publish(uid, reelId))
        assertEquals(1, operations().size)
        assertEquals(1, conflictCount(reason = "UNPROCESSED_REMOTE_BASE", revision = 2))
    }

    // ------------------------------------------------------------------ fixture

    private fun bridge() = KnowledgeRuntime(db, store, transfer()).bridge

    private suspend fun seedReelAndTwoNotes() {
        assertApplied(local.saveReel(uid, "save-reel", reel()))
        assertApplied(local.addNote(uid, "add-note-one", note(noteOne, "note one original text")))
        assertApplied(local.addNote(uid, "add-note-two", note(noteTwo, "note two original text")))
    }

    private suspend fun publishAndClaim(): FirebaseOperation {
        assertTrue(bridge().publish(uid, reelId) is KnowledgeSyncBridge.Publish.Enqueued)
        return requireNotNull(store.claim(1_000L))
    }

    private suspend fun nextPublish(): FirebaseOperation {
        val publish = bridge().publish(uid, reelId)
        assertTrue("expected successor enqueue, got $publish", publish is KnowledgeSyncBridge.Publish.Enqueued)
        return operations().single { it.state == "READY" }
    }

    private fun accepted(op: FirebaseOperation, revision: Long? = null): JsonObject {
        val request = envelope(op)
        val base = request.getValue("baseRevision").jsonPrimitive.long
        return buildJsonObject {
            put("schemaVersion", 1)
            put("request", request)
            put("status", "ACCEPTED")
            put("result", buildJsonObject {
                put("id", op.id)
                put("uid", uid)
                put("schemaVersion", 1)
                put("revision", revision ?: (base + 1))
                put("deleted", request.getValue("kind").jsonPrimitive.content == "DELETE")
                put("payload", request.getValue("payload"))
            })
        }
    }

    private fun conflictReceipt(op: FirebaseOperation, revision: Long): JsonObject {
        val request = envelope(op)
        return buildJsonObject {
            put("schemaVersion", 1)
            put("request", request)
            put("status", "CONFLICT")
            put("result", buildJsonObject {
                put("id", op.id)
                put("uid", uid)
                put("schemaVersion", 1)
                put("revision", revision)
                put("deleted", false)
                put("payload", buildJsonObject { put("name", "Remote") })
            })
        }
    }

    private fun envelope(op: FirebaseOperation): JsonObject = Json.parseToJsonElement(op.envelope).jsonObject

    private suspend fun operation(operationId: String): FirebaseOperation = requireNotNull(db.firebaseSyncDao().operation(uid, operationId))

    private suspend fun operations(): List<FirebaseOperation> = db.firebaseSyncDao().operations(uid)

    private suspend fun baseRevision(): Long? = db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId)?.revision

    private fun localGeneration(type: String, id: String): Long? = component(type, id)?.first

    private fun ackedGeneration(type: String, id: String): Long? = component(type, id)?.second

    private fun component(type: String, id: String): Pair<Long, Long?>? =
        db.openHelper.readableDatabase.query(
            "SELECT localGeneration, ackedGeneration FROM recovery_component WHERE userId = ? AND componentType = ? AND componentId = ?",
            arrayOf(uid, type, id)
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.getLong(0) to if (cursor.isNull(1)) null else cursor.getLong(1)
        }

    private fun ackedGenerationOn(target: ReelioDatabase, type: String, id: String): Long? =
        target.openHelper.readableDatabase.query(
            "SELECT ackedGeneration FROM recovery_component WHERE userId = ? AND componentType = ? AND componentId = ?",
            arrayOf(uid, type, id)
        ).use { cursor ->
            check(cursor.moveToFirst())
            if (cursor.isNull(0)) null else cursor.getLong(0)
        }

    private data class ManifestRow(
        val mappingState: String,
        val capturedReelGeneration: Long?,
        val componentsJson: String?,
        val deletedIds: Set<String>,
        val generationById: Map<String, Long>
    ) {
        fun notes(): Set<Pair<String, Long>> = generationById.entries.map { it.key to it.value }.toSet()
        fun deletedNoteIds(): Set<String> = deletedIds
    }

    private fun manifest(operationId: String): ManifestRow = db.openHelper.readableDatabase.query(
        "SELECT mappingState, capturedReelGeneration, componentsJson FROM recovery_manifest WHERE userId = ? AND operationId = ?",
        arrayOf(uid, operationId)
    ).use { cursor ->
        check(cursor.moveToFirst())
        val state = cursor.getString(0)
        val captured = if (cursor.isNull(1)) null else cursor.getLong(1)
        val json = cursor.getString(2)
        val notes = if (json == null) org.json.JSONArray() else org.json.JSONObject(json).optJSONArray("notes") ?: org.json.JSONArray()
        val deleted = mutableSetOf<String>()
        val generations = mutableMapOf<String, Long>()
        for (index in 0 until notes.length()) {
            val note = notes.getJSONObject(index)
            generations[note.getString("id")] = note.getLong("generation")
            if (note.optBoolean("deleted")) deleted += note.getString("id")
        }
        ManifestRow(state, captured, json, deleted, generations)
    }

    private fun localBlockCount(reason: String): Int = db.openHelper.readableDatabase.query(
        "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason=? AND remoteRevision <= 0",
        arrayOf(uid, reelId, reason)
    ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }

    /** The knowledge tier's own remote observation; absent means nothing was applied. */
    private fun knowledgeRevision(): Long? = db.openHelper.readableDatabase.query(
        "SELECT appliedRevision FROM knowledge_remote_state WHERE userId=? AND reelId=?",
        arrayOf(uid, reelId)
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    private fun conflictCount(reason: String, revision: Long): Int = db.openHelper.readableDatabase.query(
        "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason=? AND remoteRevision=?",
        arrayOf<Any>(uid, reelId, reason, revision)
    ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }

    private fun conflictCountAt(revision: Long, deleted: Boolean): Int = db.openHelper.readableDatabase.query(
        "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND remoteRevision=? AND remoteDeleted=?",
        arrayOf<Any>(uid, reelId, revision, if (deleted) 1 else 0)
    ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }

    private fun conflictStatus(revision: Long, deleted: Boolean): String? = db.openHelper.readableDatabase.query(
        "SELECT status FROM recovery_conflict WHERE userId=? AND reelId=? AND remoteRevision=? AND remoteDeleted=?",
        arrayOf<Any>(uid, reelId, revision, if (deleted) 1 else 0)
    ).use { cursor -> if (!cursor.moveToFirst()) null else cursor.getString(0) }

    private fun assertApplied(result: WriteResult) {
        assertTrue("expected Applied, got $result", result is WriteResult.Applied)
    }

    private fun transfer() = R2Transfer(
        "https://worker.test",
        R2Transfer.TokenSource { "id-token" },
        R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }
    )

    private fun note(id: String, text: String) =
        NoteEntity(id, reelId, uid, text, 1_700_000_000_000L, 1_700_000_000_000L, null, SyncStates.PENDING, 0, 1)

    private fun reel() = ReelEntity(
        id = reelId, userId = uid, platform = "INSTAGRAM", platformContentId = "ABC123",
        canonicalIdentity = "instagram:ABC123", contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/ABC123", canonicalUrl = "https://www.instagram.com/reel/ABC123",
        metadataJson = """{"title":"original title"}""", mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"a transcript","segments":[]}""",
        processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"summary","explanation":"why","key_points":["point"]},"en":{"summary":"summary","explanation":"why","key_points":["point"]}}""",
        schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null, syncState = SyncStates.PENDING, remoteVersion = 0, baseRemoteVersion = 0
    )
}

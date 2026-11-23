package com.boz.reeliov1.data.sync

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncWirePolicy
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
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
 * Acceptance for the P2 requirement: knowledge must traverse the *real* runtime — real Room, the real
 * durable outbox, the real bridge and the real pump — not a test double of any of them.
 *
 * Only the network edges are faked (an R2 transport that answers in-process and a base row written the
 * way a pull writes it), because those are exactly the two things that need a live emulator to be real.
 * Everything between them is production code.
 */
@RunWith(AndroidJUnit4::class)
class KnowledgeRuntimeAcceptanceTest {

    private lateinit var db: ReelioDatabase
    private lateinit var store: FirebaseSyncStore
    private val uid = "uid-acceptance"
    private val reelId = "6f1c1f7e-0000-4000-8000-000000000001"
    private val pulledId = "6f1c1f7e-0000-4000-8000-000000000002"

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
    fun localKnowledgeReachesTheDurableOutboxThroughTheRuntime() = runBlocking {
        db.libraryDao().insertReel(localReel())
        val runtime = KnowledgeRuntime(db, store, transferring())

        val cycle = runtime.cycle()

        val shape = runCatching {
            com.boz.reeliov1.data.local.RoomReelMapper.toReel(db.libraryDao().reel(uid, reelId)!!, emptyList())
        }.exceptionOrNull()
        assertEquals("cycle=$cycle shape=$shape", 1, cycle.pushed.published)
        assertEquals(0, cycle.pushed.rejected)
        val operations = db.firebaseSyncDao().operations(uid)
        assertEquals(1, operations.size)
        assertEquals(SyncWirePolicy.KNOWLEDGE, operations.single().kind)
        assertEquals(reelId, operations.single().id)
        // The envelope is what a Worker will receive; it must carry the AI output, not a stub.
        val envelope = Json.parseToJsonElement(operations.single().envelope).jsonObject
        assertTrue(envelope.toString().contains("key insight from the model"))
    }

    @Test
    fun aSecondCycleDoesNotReEnqueueARecordWithOutstandingWireWork() = runBlocking {
        db.libraryDao().insertReel(localReel())
        val runtime = KnowledgeRuntime(db, store, transferring())

        runtime.cycle()
        val second = runtime.cycle()

        // The no-infinite-loop property, strengthened by M2 fairness: a record whose knowledge
        // operation has not reached a terminal state is no longer offered at all (it is not a batch
        // slot competing for re-publication — the outbox owns its retry), so the second cycle
        // reports nothing and the operation count stays at exactly one.
        assertEquals(0, second.pushed.published)
        assertEquals(0, second.pushed.held)
        assertEquals(1, db.firebaseSyncDao().operations(uid).size)
    }

    @Test
    fun aPulledDocumentIsAppliedToRoomAndDoesNotBounceBack() = runBlocking {
        val runtime = KnowledgeRuntime(db, store, transferring())
        store.inbound(
            SyncWirePolicy.KNOWLEDGE,
            listOf(pulledRow(id = pulledId, revision = 4, deleted = false))
        )

        val cycle = runtime.cycle()

        assertEquals("cycle=$cycle", 1, cycle.pulled.applied)
        val applied = db.libraryDao().reel(uid, pulledId)
        assertNotNull("a pulled document must exist in Room", applied)
        assertEquals(4L, applied!!.baseRemoteVersion)
        assertEquals(4L, applied.remoteVersion)
        // Applied rows are acknowledged, so the same cycle must not enqueue them back to the cloud.
        assertEquals(0, cycle.pushed.published)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test
    fun pulledReelIsFoundByEquivalentVideoIdentity() = runBlocking {
        val runtime = KnowledgeRuntime(db, store, transferring())
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(pulledId, 4, false)))
        assertEquals(1, runtime.cycle().pulled.applied)
        val identity = requireNotNull(com.boz.reeliov1.data.processing.VideoIdentity.of("https://m.instagram.com/reel/PULLED1"))
        val matches = com.boz.reeliov1.data.local.LocalWriteStore(db).findDuplicates(
            uid, identity.aliases.map { com.boz.reeliov1.data.local.AliasInput(it.first, it.second) }
        )
        assertTrue("pulled reel must be indexed for duplicate lookup", matches.any { it.existingReelId == pulledId })
    }

    @Test
    fun previouslyPulledRowsWithoutAliasesAreStillFound() = runBlocking {
        val runtime = KnowledgeRuntime(db, store, transferring())
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(pulledId, 4, false)))
        assertEquals(1, runtime.cycle().pulled.applied)
        db.libraryDao().deleteAliasesOf(uid, pulledId) // Simulate a row synced by the older client.
        val identity = requireNotNull(com.boz.reeliov1.data.processing.VideoIdentity.of("https://m.instagram.com/reel/PULLED1"))
        val matches = com.boz.reeliov1.data.local.LocalWriteStore(db).findDuplicates(
            uid, identity.aliases.map { com.boz.reeliov1.data.local.AliasInput(it.first, it.second) }
        )
        assertTrue("previously pulled reel must still be found", matches.any { it.existingReelId == pulledId })
    }

    @Test
    fun legacyWatchUrlWithMisparsedContentIdRepairsOnlyForItsOwner() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(
            platform = "YOUTUBE", platformContentId = "wrong", canonicalIdentity = "youtube:wrong",
            originalUrl = "https://www.youtube.com/watch?foo=v=wrong&v=dQw4w9WgXcQ"
        ))
        val identity = requireNotNull(com.boz.reeliov1.data.processing.VideoIdentity.of("https://youtu.be/dQw4w9WgXcQ"))
        val aliases = identity.aliases.map { com.boz.reeliov1.data.local.AliasInput(it.first, it.second) }
        val local = com.boz.reeliov1.data.local.LocalWriteStore(db)
        assertTrue(local.findDuplicates("other-owner", aliases).isEmpty())
        assertTrue(local.findDuplicates(uid, aliases).any { it.existingReelId == reelId })
        assertEquals("youtube:wrong", db.libraryDao().reel(uid, reelId)!!.canonicalIdentity)
    }

    @Test
    fun changedRemoteVideoDoesNotKeepTheOldDerivedAlias() = runBlocking {
        val runtime = KnowledgeRuntime(db, store, transferring())
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(pulledId, 4, false)))
        assertEquals(1, runtime.cycle().pulled.applied)
        val row = pulledRow(pulledId, 5, false)
        val payload = JsonObject(row.getValue("payload").jsonObject +
            ("originalUrl" to kotlinx.serialization.json.JsonPrimitive("https://www.instagram.com/reel/NEWCODE")))
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(JsonObject(row + ("payload" to payload))))
        assertEquals(1, runtime.cycle().pulled.applied)
        val local = com.boz.reeliov1.data.local.LocalWriteStore(db)
        fun aliases(url: String) = requireNotNull(com.boz.reeliov1.data.processing.VideoIdentity.of(url)).aliases
            .map { com.boz.reeliov1.data.local.AliasInput(it.first, it.second) }
        assertTrue(local.findDuplicates(uid, aliases("https://www.instagram.com/reel/PULLED1")).isEmpty())
        assertTrue(local.findDuplicates(uid, aliases("https://www.instagram.com/reel/NEWCODE")).any { it.existingReelId == pulledId })
    }

    @Test
    fun youtubePullRemainsDiscoverableAfterDatabaseReopen() = runBlocking {
        db.close()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "knowledge-duplicate-${java.util.UUID.randomUUID()}.db"
        db = Room.databaseBuilder(context, ReelioDatabase::class.java, name).allowMainThreadQueries().build()
        try {
            store = FirebaseSyncStore(db, uid, "generation-restart")
            store.activate()
            val row = pulledRow(pulledId, 4, false)
            val payload = JsonObject(row.getValue("payload").jsonObject + mapOf(
                "platform" to kotlinx.serialization.json.JsonPrimitive("youtube"),
                "originalUrl" to kotlinx.serialization.json.JsonPrimitive("https://youtu.be/dQw4w9WgXcQ")
            ))
            store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(JsonObject(row + ("payload" to payload))))
            assertEquals(1, KnowledgeRuntime(db, store, transferring()).cycle().pulled.applied)
            db.close()
            db = Room.databaseBuilder(context, ReelioDatabase::class.java, name).allowMainThreadQueries().build()
            val identity = requireNotNull(com.boz.reeliov1.data.processing.VideoIdentity.of("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
            val matches = com.boz.reeliov1.data.local.LocalWriteStore(db).findDuplicates(
                uid, identity.aliases.map { com.boz.reeliov1.data.local.AliasInput(it.first, it.second) }
            )
            assertTrue(matches.any { it.existingReelId == pulledId })
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun staleSessionCannotApplyInboundDeletion() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
        val runtime = KnowledgeRuntime(db, store, transferring())
        FirebaseSyncStore(db, uid, "new-generation").activate()

        val failure = runCatching { runtime.bridge.applyRemoteDelete(uid, reelId, 9, 100) }.exceptionOrNull()

        assertNotNull(failure)
        assertNull(db.libraryDao().tombstone(uid, "REEL", reelId))
        assertNull(db.libraryDao().reel(uid, reelId)?.deletedAtMs)
    }

    @Test
    fun newerRemoteUpsertDoesNotOverwritePendingLocalRestore() = runBlocking {
        db.libraryDao().insertReel(localReel())
        db.libraryDao().putTombstone(com.boz.reeliov1.data.local.TombstoneEntity(uid, "REEL", reelId, 2, 1))
        val runtime = KnowledgeRuntime(db, store, transferring())

        val result = runtime.bridge.applyRemote(uid, reelId, pulledRow(reelId, 9, false).getValue("payload").jsonObject, 9, 100)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, result)
        assertEquals(localReel(), db.libraryDao().reel(uid, reelId))
    }

    @Test
    fun aPulledTombstoneDeletesTheLocalRowAndDoesNotResurrectIt() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
        val runtime = KnowledgeRuntime(db, store, transferring())

        store.inbound(
            SyncWirePolicy.KNOWLEDGE,
            listOf(pulledRow(id = reelId, revision = 9, deleted = true))
        )
        val first = runtime.cycle()
        assertEquals(1, first.pulled.deleted)
        assertNotNull(db.libraryDao().reel(uid, reelId)?.deletedAtMs)
        assertEquals(9L, db.libraryDao().tombstone(uid, "REEL", reelId)?.revision)

        // A repeat pull of the same tombstone is stale, and no resurrection operation is enqueued.
        val second = runtime.cycle()
        assertEquals(0, second.pulled.deleted)
        assertEquals(0, second.pushed.published)
    }

    @Test
    fun aPulledTombstoneKeepsAnUnacknowledgedReelEdit() = runBlocking {
        val pending = localReel()
        db.libraryDao().insertReel(pending)
        val runtime = KnowledgeRuntime(db, store, transferring())
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(id = reelId, revision = 9, deleted = true)))

        val cycle = runtime.cycle()

        assertEquals(0, cycle.pulled.deleted)
        assertNull(db.libraryDao().reel(uid, reelId)?.deletedAtMs)
        assertNull(db.libraryDao().tombstone(uid, "REEL", reelId))
        assertEquals(pending.metadataJson, db.libraryDao().reel(uid, reelId)?.metadataJson)
    }

    @Test
    fun remoteTombstoneKeepsSettledReelWithPendingNote() = runBlocking {
        val reel = localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1)
        val note = com.boz.reeliov1.data.local.NoteEntity(
            "note-pending", reelId, uid, "unsynced note", 1, 2, null, "PENDING", 1, 2
        )
        db.libraryDao().insertReel(reel)
        db.libraryDao().insertNote(note)
        val runtime = KnowledgeRuntime(db, store, transferring())

        val result = runtime.bridge.applyRemoteDelete(uid, reelId, 9, 100)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, result)
        assertEquals(reel, db.libraryDao().reel(uid, reelId))
        assertEquals(note, db.libraryDao().note(uid, note.id))
        assertNull(db.libraryDao().tombstone(uid, "REEL", reelId))
        // M2: the retained deletion is also durable *as evidence*, not just as untouched rows.
        assertEquals(1, conflictCount(uid))
    }

    @Test
    fun remoteTombstoneKeepsPendingNoteDeletion() = runBlocking {
        val reel = localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1)
        val note = com.boz.reeliov1.data.local.NoteEntity(
            "note-deleted", reelId, uid, "deleted locally", 1, 2, 2, "PENDING", 1, 2
        )
        db.libraryDao().insertReel(reel)
        db.libraryDao().insertNote(note)
        val runtime = KnowledgeRuntime(db, store, transferring())

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, runtime.bridge.applyRemoteDelete(uid, reelId, 9, 100))
        assertEquals(reel, db.libraryDao().reel(uid, reelId))
        assertEquals(note, db.libraryDao().note(uid, note.id))
        // A pending note *deletion* is pending work too, and M2 makes the retained delete durable.
        assertEquals(1, conflictCount(uid))
    }

    @Test
    fun repeatedRemoteTombstonePreservesPendingReelAndNote() = runBlocking {
        val reel = localReel()
        val note = com.boz.reeliov1.data.local.NoteEntity(
            "note-both", reelId, uid, "keep both", 1, 2, null, "PENDING", 1, 2
        )
        db.libraryDao().insertReel(reel)
        db.libraryDao().insertNote(note)
        val runtime = KnowledgeRuntime(db, store, transferring())

        // First delivery: protected and recorded. Repeat of the same remote revision: answered from
        // the persisted observation — the evidence was written exactly once, never overwritten.
        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, runtime.bridge.applyRemoteDelete(uid, reelId, 9, 100))
        assertEquals(KnowledgeSyncBridge.Apply.IgnoredStale, runtime.bridge.applyRemoteDelete(uid, reelId, 9, 101))
        assertEquals(reel, db.libraryDao().reel(uid, reelId))
        assertEquals(note, db.libraryDao().note(uid, note.id))
        assertNull(db.libraryDao().tombstone(uid, "REEL", reelId))
        assertEquals(1, conflictCount(uid))
    }

    @Test
    fun remoteDeletionForAnotherOwnerCannotChangePendingNote() = runBlocking {
        val reel = localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1)
        val note = com.boz.reeliov1.data.local.NoteEntity(
            "note-owner", reelId, uid, "owner data", 1, 2, null, "PENDING", 1, 2
        )
        db.libraryDao().insertReel(reel)
        db.libraryDao().insertNote(note)
        val runtime = KnowledgeRuntime(db, store, transferring())

        assertNotNull(runCatching { runtime.bridge.applyRemoteDelete("other-owner", reelId, 9, 100) }.exceptionOrNull())
        assertEquals(reel, db.libraryDao().reel(uid, reelId))
        assertEquals(note, db.libraryDao().note(uid, note.id))
        // Owner isolation covers the new durable state: a foreign delivery writes no evidence for
        // anybody — neither the intruder nor the victim gets a conflict row.
        assertEquals(0, conflictCount("other-owner"))
        assertEquals(0, conflictCount(uid))
    }

    @Test
    fun remoteDeletionRollsBackReelAndTombstoneTogether() = runBlocking {
        val reel = localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1)
        db.libraryDao().insertReel(reel)
        val runtime = KnowledgeRuntime(db, store, transferring())

        val failure = runCatching {
            db.withTransaction {
                assertEquals(KnowledgeSyncBridge.Apply.Applied(9), runtime.bridge.applyRemoteDelete(uid, reelId, 9, 100))
                error("abort transaction")
            }
        }.exceptionOrNull()

        assertEquals("abort transaction", failure?.message)
        assertEquals(reel, db.libraryDao().reel(uid, reelId))
        assertNull(db.libraryDao().tombstone(uid, "REEL", reelId))
    }

    @Test
    fun pendingReelAgainstTombstonedBaseBecomesDurableBlockNotCrashLoop() = runBlocking {
        val reel = localReel()
        db.libraryDao().insertReel(reel)
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(id = reelId, revision = 9, deleted = true)))
        val runtime = KnowledgeRuntime(db, store, transferring())

        // M2: the store's `TOMBSTONED` exception is no longer the only answer to this state. The
        // bridge refuses visibly, records why, and never touches the same ID on the wire again.
        val published = runtime.bridge.publish(uid, reelId)
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("REMOTE_TOMBSTONED"), published)
        val secondAttempt = runtime.bridge.publish(uid, reelId)
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("REMOTE_TOMBSTONED"), secondAttempt)

        assertEquals(reel, db.libraryDao().reel(uid, reelId))
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
        assertEquals("the block is recorded exactly once", 1, conflictCount(uid))
    }

    @Test
    fun anUnconfiguredWorkerLeavesTheMutationQueuedInsteadOfDroppingIt() = runBlocking {
        db.libraryDao().insertReel(localReel())
        // No Worker in this build: the runtime must still enqueue, so the transfer can happen later.
        val runtime = KnowledgeRuntime(db, store, transfer = null)

        val cycle = runtime.cycle()

        assertEquals(1, cycle.pushed.published)
        assertEquals(1, db.firebaseSyncDao().operations(uid).size)
    }

    @Test
    fun publishingUnderAnotherOwnerIsRefusedBeforeAnyWrite() = runBlocking {
        db.libraryDao().insertReel(localReel())
        val runtime = KnowledgeRuntime(db, store, transferring())

        val failure = runCatching { runtime.bridge.publish("uid-intruder", reelId) }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    /**
     * A membership cloud document is keyed by the *reel id* (`FirebaseLibraryRouter.setCategory`).
     * Detaching a reel and then deleting it must not let the membership tombstone masquerade as the
     * knowledge tombstone: only an acknowledged *knowledge* deletion settles the reel's deletion work.
     * Otherwise deleted content persists in the cloud forever after an explicit user deletion.
     */
    @Test
    fun aMembershipTombstoneNeverSuppressesTheReelsOwnDeletion() = runBlocking {
        db.libraryDao().insertReel(localReel())
        // The user detaches the reel: its membership document is acknowledged as deleted, keyed by
        // the reel id, while the knowledge document has never existed at all.
        db.firebaseSyncDao().base(
            com.boz.reeliov1.data.local.FirebaseBase(
                uid = uid, kind = "memberships", id = reelId, revision = 2L, deleted = true,
                payload = """{"id":"$reelId","uid":"$uid","payload":{"reelId":"$reelId","categoryId":null},"deleted":true,"revision":2}"""
            )
        )
        // Then the user deletes the reel itself.
        db.libraryDao().updateReel(
            db.libraryDao().reel(uid, reelId)!!.copy(
                deletedAtMs = 1_700_000_001_000L, updatedAtMs = 1_700_000_001_000L,
                revision = 2, syncState = "PENDING"
            )
        )
        val selected = db.libraryDao().unsyncedReels(uid, 10)
        assertTrue(
            "the deleted reel must still owe its knowledge deletion; selected=${selected.map { it.id }}",
            selected.any { it.id == reelId }
        )
        // And the suppression still works against the kind it actually acknowledges.
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(id = reelId, revision = 3, deleted = true)))
        assertTrue(db.libraryDao().unsyncedReels(uid, 10).none { it.id == reelId })
    }

    // ---------------------------------------------------------------------------------------------
    // M2 — complete, fair parent selection and protected inbound with durable evidence.
    // Each test failed before the correction against the real runtime: same Room, same outbox,
    // same bridge, same pump. Only the network edges are faked, exactly as the class contract says.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun noteOnlyPendingWorkSelectsItsParentForPublication() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
        db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
            "note-select-1", reelId, uid, "unsent edit", 1, 2, null, "PENDING", 1, 2
        ))
        val selected = db.libraryDao().unsyncedReels(uid, 10)
        assertTrue("a settled reel owning a pending note must be offered, selected=${selected.map { it.id }}",
            selected.any { it.id == reelId })
    }

    @Test
    fun anAcknowledgedNoteRowIsNotHeldUnsettledByACrossCounterComparison() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
        // A note the ledger acknowledged: local revision 5, server revision 2. The counters are
        // independent numbers, and the old clause `revision > remoteVersion` read their difference as
        // "still unsettled" — permanently. M2 requirement 5: the ledger state decides, nothing else.
        db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
            "note-acked", reelId, uid, "acked edit", 1, 2, null, "SYNCED", 2, 5
        ))
        org.junit.Assert.assertFalse(
            "an acknowledged note must not block reconciliation by counter drift",
            db.libraryDao().hasUnsettledNotes(uid, reelId)
        )
    }

    @Test
    fun deletedPendingNoteSelectsItsParentForPublication() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
        db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
            "note-select-del", reelId, uid, "deleted locally, unacknowledged", 1, 2, 2, "PENDING", 1, 2
        ))
        val selected = db.libraryDao().unsyncedReels(uid, 10)
        assertTrue("a locally deleted note is pending work for its parent, selected=${selected.map { it.id }}",
            selected.any { it.id == reelId })
    }

    @Test
    fun beyondTheBatchLimitEveryDirtyReelIsEventuallyOffered() = runBlocking {
        // Distinct, ordered timestamps with the fixture's scale: the selection is deterministic by
        // (updatedAtMs, id), so the first batch is exactly the four lowest at limit 4. Identity
        // columns are paired (platformContentId must equal what the URL parses), one URL per reel.
        // UUID-shaped: the local model validates reel identity ids (`validId`).
        val fairIds = (1..6).map { "6f1c1f7e-0000-4000-8000-%012x".format(it) }
        for ((i, id) in fairIds.withIndex()) {
            val code = "FAIR%02d".format(i + 1)
            db.libraryDao().insertReel(localReel().copy(
                id = id, platformContentId = code, canonicalIdentity = "instagram:$code",
                originalUrl = "https://www.instagram.com/reel/$code",
                canonicalUrl = "https://www.instagram.com/reel/$code",
                updatedAtMs = 1_700_000_000_500L + i
            ))
        }
        val runtime = KnowledgeRuntime(db, store, transferring())

        repeat(2) { runtime.cycle(limit = 4) }

        // Deterministic rotation: reels whose knowledge operation is still outstanding are not
        // re-offered, so a small batch limit cannot freeze the first four ids forever.
        val operationIds = db.firebaseSyncDao().operations(uid).map { it.id }.toSet()
        assertEquals("every dirty reel must reach the outbox, got $operationIds", fairIds.toSet(), operationIds)
    }

    @Test
    fun conflictingHeadRowsDoNotStarveFreshPulledDocuments() = runBlocking {
        // Four settled-but-conflicting head documents (pending notes behind them), then a fresh
        // document that sorts last. A bounded scan that re-offers the retained head rows forever
        // never reaches it.
        val headIds = (1..4).map { "6f1c1f7e-0000-4000-8000-0000000000a%01x".format(it) }
        val freshId = "6f1c1f7e-0000-4000-8000-0000000000b1"
        for ((i, id) in headIds.withIndex()) {
            db.libraryDao().insertReel(localReel().copy(id = id, syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
            db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
                "a-head-note-${i + 1}", id, uid, "unsent", 1, 2, null, "PENDING", 1, 2
            ))
            store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(id, 9, deleted = true)))
        }
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(freshId, 4, deleted = false)))
        val runtime = KnowledgeRuntime(db, store, transferring())

        runtime.cycle(limit = 4) // window holds only the four head rows: each retained with evidence
        val second = runtime.cycle(limit = 4) // fixed scan: the observed head rows drop out entirely

        assertEquals("fresh document must be reachable after the head rows were observed: $second",
            1, second.pulled.applied)
        assertNotNull(db.libraryDao().reel(uid, freshId))
    }

    @Test
    fun protectedConflictSurvivesReopenAndIsRecordedExactlyOnce() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "m2-conflict-restart-${java.util.UUID.randomUUID()}.db"
        db.close()
        db = Room.databaseBuilder(context, ReelioDatabase::class.java, name).allowMainThreadQueries().build()
        try {
            store = FirebaseSyncStore(db, uid, "generation-m2-restart")
            store.activate()
            db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
            val note = com.boz.reeliov1.data.local.NoteEntity("note-restart", reelId, uid, "unsent across restart", 1, 2, null, "PENDING", 1, 2)
            db.libraryDao().insertNote(note)
            store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(reelId, 9, deleted = true)))
            val runtime = KnowledgeRuntime(db, store, transferring())

            runtime.cycle()
            runtime.cycle() // repeat delivery must not add a second record
            assertEquals(1, conflictCount(uid))

            db.close()
            db = Room.databaseBuilder(context, ReelioDatabase::class.java, name).allowMainThreadQueries().build()
            store = FirebaseSyncStore(db, uid, "generation-m2-restart-2")
            store.activate()
            assertEquals("the durable evidence must survive a full restart", 1, conflictCount(uid))
            val keptNote = db.libraryDao().note(uid, "note-restart")
            assertEquals(note, keptNote)
            assertNull(db.libraryDao().reel(uid, reelId)?.deletedAtMs)
            // Same-ID publication stays blocked after restart: nothing reached the outbox.
            assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(name)
            db = Room.inMemoryDatabaseBuilder(context, ReelioDatabase::class.java).allowMainThreadQueries().build()
            store = FirebaseSyncStore(db, uid, "generation-1")
            store.activate()
        }
    }

    @Test
    fun abortedInboundDeliveryRollsBackItsConflictEvidence() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
        val note = com.boz.reeliov1.data.local.NoteEntity("note-atomic", reelId, uid, "protected", 1, 2, null, "PENDING", 1, 2)
        db.libraryDao().insertNote(note)
        val runtime = KnowledgeRuntime(db, store, transferring())

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, runtime.bridge.applyRemoteDelete(uid, reelId, 9, 100))
        assertEquals(1, conflictCount(uid))

        // A decision and its evidence commit together or not at all.
        val failure = runCatching {
            db.withTransaction {
                assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, runtime.bridge.applyRemoteDelete(uid, reelId, 10, 101))
                error("abort transaction")
            }
        }.exceptionOrNull()
        assertEquals("abort transaction", failure?.message)

        assertEquals(1, conflictCount(uid))
        assertNull(db.libraryDao().tombstone(uid, "REEL", reelId))
        assertEquals(note, db.libraryDao().note(uid, "note-atomic"))
    }

    @Test
    fun remoteUpsertCarryingNoteTextNeverOverwritesUnsentLocalNote() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
        val note = com.boz.reeliov1.data.local.NoteEntity("note-upsert-1", reelId, uid, "local unsaved note text", 1, 2, null, "PENDING", 1, 2)
        db.libraryDao().insertNote(note)
        val runtime = KnowledgeRuntime(db, store, transferring())

        val result = runtime.bridge.applyRemote(
            uid, reelId,
            pulledRowWithNotes(reelId, 7, listOf("note-upsert-1" to "remote replacement")),
            revision = 7, nowMs = 100
        )

        assertEquals("a note-only pending edit must survive the upsert too: $result",
            KnowledgeSyncBridge.Apply.KeptLocal, result)
        assertEquals("local unsaved note text", db.libraryDao().note(uid, "note-upsert-1")?.text)
        assertEquals(1, conflictCount(uid))
    }

    @Test
    fun aNoteSetBeyondTheMapperCapIsRefusedVisiblyAndNeverTruncatedIntoTheOutbox() = runBlocking {
        db.libraryDao().insertReel(localReel()) // PENDING
        for (i in 1..201) {
            db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
                "note-cap-%03d".format(i), reelId, uid, "n$i", 1, 1, null, "SYNCED", 1, 1
            ))
        }
        val runtime = KnowledgeRuntime(db, store, transferring())

        val cycle = runtime.cycle()

        // This rejection was already visible through the mapper; pinned as a regression guarantee:
        // more notes than the wire allows never produces a partial document.
        assertEquals(0, cycle.pushed.published)
        assertEquals("TOO_MANY_NOTES", cycle.pushed.lastRejection)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test
    fun completeNoteSetBeyondOldPageLimitIsNeverPublishedPartially() = runBlocking {
        db.libraryDao().insertReel(localReel()) // PENDING
        // The full set is now captured rather than a 500-row page. The mapper's 200-note wire
        // limit must reject the complete oversized set rather than publish any prefix.
        for (i in 1..501) {
            db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
                "note-page-%03d".format(i), reelId, uid, "n$i", 1, 1, null, "SYNCED", 1, 1
            ))
        }
        val runtime = KnowledgeRuntime(db, store, transferring())

        val cycle = runtime.cycle()

        assertEquals(0, cycle.pushed.published)
        assertEquals("TOO_MANY_NOTES", cycle.pushed.lastRejection)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
        val blocked = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason='TOO_MANY_NOTES'",
            arrayOf(uid, reelId)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(1, blocked)
    }

    @Test
    fun acknowledgedThenReeditedHeadRowsDoNotOccupyPullWindows() = runBlocking {
        // A row acknowledged at knowledge rev 5 then edited again: PENDING with remoteVersion 5.
        // The staleness gate already answers such deliveries from remoteVersion alone — the scan
        // must agree with the gate, or the row occupies the bounded window forever with no evidence.
        db.libraryDao().insertReel(localReel().copy(syncState = "PENDING", revision = 6, remoteVersion = 5, baseRemoteVersion = 5))
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(reelId, 5, deleted = false)))
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(pulledId, 4, deleted = false)))
        val runtime = KnowledgeRuntime(db, store, transferring())

        runtime.cycle(limit = 1)
        runtime.cycle(limit = 1)
        val third = runtime.cycle(limit = 1)

        assertNotNull("the converged head row must retire from the window, not re-arrive forever: $third",
            db.libraryDao().reel(uid, pulledId))
    }

    @Test
    fun locallyRefusedRecordsYieldTheirHeadSlotsToPublishableOnes() = runBlocking {
        // The oldest row is permanently unmappable (201 live notes > the wire cap); a younger,
        // publishable record must not queue behind it cycle after cycle.
        val refusedId = "6f1c1f7e-0000-4000-8000-0000000000d1"
        val movableId = "6f1c1f7e-0000-4000-8000-0000000000d2"
        db.libraryDao().insertReel(localReel().copy(id = refusedId, updatedAtMs = 1_700_000_000_000L))
        for (i in 1..201) {
            db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
                "note-refuse-%03d".format(i), refusedId, uid, "n$i", 1, 1, null, "SYNCED", 1, 1
            ))
        }
        db.libraryDao().insertReel(localReel().copy(id = movableId, updatedAtMs = 1_700_000_001_000L))
        val runtime = KnowledgeRuntime(db, store, transferring())

        runtime.cycle(limit = 1) // the refused record takes the head slot on its first, oldest pass
        val second = runtime.cycle(limit = 1)

        assertEquals("the movable record must not queue behind a permanently refused head row: $second",
            1, second.pushed.published)
        assertEquals("the refusal must stay visible, not go silent", 1, blockCount(uid))
        val operationIds = db.firebaseSyncDao().operations(uid).map { it.id }
        assertEquals(listOf(movableId), operationIds)
    }

    @Test
    fun importedNotesDoNotBlockRemoteReconciliation() = runBlocking {
        // An IMPORTED note is local-only history, never offered for publication — symmetrically it
        // must not block the record's reconciliation either, or the device conflicts with its own
        // import forever. (Pending *user* note work still protects: see remoteTombstoneKeepsSettledReelWithPendingNote.)
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 1, baseRemoteVersion = 1))
        val imported = com.boz.reeliov1.data.local.NoteEntity(
            "note-imported-1", reelId, uid, "legacy copy", 1, 1, null, "IMPORTED", 0, 1
        )
        db.libraryDao().insertNote(imported)
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(reelId, 4, deleted = false)))
        val runtime = KnowledgeRuntime(db, store, transferring())

        val cycle = runtime.cycle()

        assertEquals("an IMPORTED note is not pending work; the pull must reconcile: $cycle", 1, cycle.pulled.applied)
        assertEquals(
            "Pulled title",
            org.json.JSONObject(db.libraryDao().reel(uid, reelId)!!.metadataJson).optString("title")
        )
        assertEquals(imported, db.libraryDao().note(uid, "note-imported-1"))
        assertEquals(0, conflictCount(uid))
    }

    @Test
    fun aTerminallyRejectedRecordIsReofferedHeldAndVisible() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(updatedAtMs = 1_700_000_000_000L))
        val runtime = KnowledgeRuntime(db, store, transferring())
        runtime.cycle(limit = 2) // enqueue the one operation
        val op = db.firebaseSyncDao().operations(uid).single()
        db.firebaseSyncDao().update(op.copy(state = "REJECTED"))

        // A terminal REJECTED is final history, not outstanding work: the record must be offered
        // again, reported as held (never silently skipped), and its state must be durable — while
        // never masquerading as an enqueued publish.
        val second = runtime.cycle(limit = 2)
        assertEquals(0, second.pushed.published)
        assertEquals("the rejected record must surface as held, not vanish: $second", 1, second.pushed.held)
        assertEquals(1, blockCount(uid))

        // and it must not block a younger movable record from ever reaching the outbox.
        val movableId = "6f1c1f7e-0000-4000-8000-0000000000e1"
        db.libraryDao().insertReel(localReel().copy(id = movableId, updatedAtMs = 1_700_000_001_000L))
        val third = runtime.cycle(limit = 2)
        assertEquals("movable work must still publish: $third", 1, third.pushed.published)
        assertTrue(db.firebaseSyncDao().operations(uid).any { it.id == movableId })
    }

    @Test
    fun noteWorkOnImportedParentNeverOptsItIntoPublication() = runBlocking {
        // The zero-cloud-backfill import contract, pinned at the data layer: only an explicit REEL
        // edit opts an IMPORTED record into sync. A user note mutation on such a record saves and
        // syncs locally, but must never make the imported record's local bodies publishable — the
        // two-installation wire assertion ("no envelope contains Local body/transcript") and
        // roomProcessingJourney...NeverPublishesPrivateContent own the wire end of this.
        val store2 = com.boz.reeliov1.data.local.LocalWriteStore(db)
        db.libraryDao().insertReel(localReel().copy(syncState = "IMPORTED", remoteVersion = 0, baseRemoteVersion = 0))
        val result = store2.addNote(uid, "cmd-note-import", com.boz.reeliov1.data.local.NoteEntity(
            "note-on-imported", reelId, uid, "user wrote this after import", 1, 1, null, "PENDING", 0, 1
        ))
        org.junit.Assert.assertTrue("addNote: $result", result is com.boz.reeliov1.data.local.WriteResult.Applied)
        org.junit.Assert.assertEquals(
            "a note mutation never flips its import-only parent",
            "IMPORTED", db.libraryDao().reel(uid, reelId)!!.syncState
        )
        org.junit.Assert.assertTrue(
            "and selection never offers it for publication",
            db.libraryDao().unsyncedReels(uid, 10).none { it.id == reelId }
        )

        val runtime = KnowledgeRuntime(db, store, transferring())
        val cycle = runtime.cycle()
        org.junit.Assert.assertEquals("the knowledge pass publishes nothing for an import-only parent: $cycle", 0, cycle.pushed.published)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())

        // editNote and deleteNote keep the parent out of publication too.
        val editParentId = "6f1c1f7e-0000-4000-8000-0000000000f1"
        db.libraryDao().insertReel(localReel().copy(id = editParentId, syncState = "IMPORTED", remoteVersion = 0, baseRemoteVersion = 0))
        db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
            "note-import-edit", editParentId, uid, "seeded", 1, 1, null, "IMPORTED", 0, 1
        ))
        org.junit.Assert.assertTrue(
            "editNote must succeed on a live import-only parent",
            store2.editNote(uid, "cmd-note-import-edit", "note-import-edit", "edited") is com.boz.reeliov1.data.local.WriteResult.Applied
        )
        org.junit.Assert.assertEquals("IMPORTED", db.libraryDao().reel(uid, editParentId)!!.syncState)

        val deleteParentId = "6f1c1f7e-0000-4000-8000-0000000000f2"
        db.libraryDao().insertReel(localReel().copy(id = deleteParentId, syncState = "IMPORTED", remoteVersion = 0, baseRemoteVersion = 0))
        db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
            "note-import-del", deleteParentId, uid, "seeded", 1, 1, null, "IMPORTED", 0, 1
        ))
        org.junit.Assert.assertTrue(
            "deleteNote must succeed on a live import-only parent",
            store2.deleteNote(uid, "cmd-note-import-del", "note-import-del") is com.boz.reeliov1.data.local.WriteResult.Applied
        )
        org.junit.Assert.assertEquals("IMPORTED", db.libraryDao().reel(uid, deleteParentId)!!.syncState)
    }

    // ------------------------------------------------------------------ Phase I T02: independent revisions

    @Test
    fun metadataRevision100CannotSuppressKnowledgeRevision2() = runBlocking {
        // A metadata acknowledgement at revision 100 says nothing about which knowledge document this
        // device applied. The old scan compared them, so a lower knowledge revision was invisible.
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED", remoteVersion = 100, baseRemoteVersion = 100))
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(pulledRow(reelId, 2, deleted = false)))
        val runtime = KnowledgeRuntime(db, store, transferring())

        val cycle = runtime.cycle()

        assertEquals("knowledge revision 2 must still be decided: $cycle", 1, cycle.pulled.applied)
        assertTrue(
            "the pulled knowledge document must reach the library",
            db.libraryDao().reel(uid, reelId)?.metadataJson?.contains("Pulled title") == true
        )
        assertEquals(2L, knowledgeRevision(reelId))
    }

    @Test
    fun knowledgeReceiptCannotAdvanceMetadataRevision() = runBlocking {
        db.libraryDao().insertReel(localReel()) // PENDING, metadata revision 0
        val runtime = KnowledgeRuntime(db, store, transferring())
        runtime.cycle()
        val claimed = requireNotNull(store.claim(1_000L))
        assertEquals(SyncWirePolicy.KNOWLEDGE, claimed.kind)

        store.receipt(claimed, acceptedReceipt(claimed))

        assertEquals(
            "a knowledge ACK must never write the metadata revision counter",
            0L, db.libraryDao().reel(uid, reelId)?.remoteVersion
        )
        assertEquals(1L, knowledgeRevision(reelId))
        // Cleanliness still comes from the exact component acknowledgement.
        assertEquals("SYNCED", db.libraryDao().reel(uid, reelId)?.syncState)
    }

    @Test
    fun metadataAckCannotSettleKnowledgeGeneration() = runBlocking {
        db.libraryDao().insertReel(localReel())
        val runtime = KnowledgeRuntime(db, store, transferring())
        runtime.cycle()
        val captured = requireNotNull(db.libraryDao().recoveryComponent(uid, "REEL", reelId)).localGeneration

        // A metadata receipt for the same id is a different document kind. It must not pretend the
        // captured knowledge generation was accepted, and it must not seed a knowledge base.
        db.syncDao().markReelAcked(uid, reelId, 77, clean = true)
        assertNull(db.libraryDao().recoveryComponent(uid, "REEL", reelId)?.ackedGeneration)
        assertNull(knowledgeRevision(reelId))

        // Only the exact knowledge receipt settles the captured generation.
        val claimed = requireNotNull(store.claim(1_000L))
        store.receipt(claimed, acceptedReceipt(claimed))
        assertEquals(captured, db.libraryDao().recoveryComponent(uid, "REEL", reelId)?.ackedGeneration)
    }

    @Test
    fun unknownManifestAdvancesOnlyKnowledgeBase() = runBlocking {
        db.libraryDao().insertReel(localReel())
        val runtime = KnowledgeRuntime(db, store, transferring())
        runtime.cycle()
        val operation = db.firebaseSyncDao().operations(uid).single()
        // Legacy history: the operation predates trustworthy component evidence.
        db.openHelper.writableDatabase.execSQL(
            "UPDATE recovery_manifest SET mappingState='UNKNOWN', capturedReelGeneration=NULL, componentsJson=NULL, payloadDigest=NULL WHERE userId=? AND operationId=?",
            arrayOf<Any>(uid, operation.operationId)
        )
        val claimed = requireNotNull(store.claim(1_000L))

        store.receipt(claimed, acceptedReceipt(claimed))

        assertEquals("an accepted receipt proves the remote knowledge base", 1L, knowledgeRevision(reelId))
        assertNull("UNKNOWN mapping must acknowledge zero local components",
            db.libraryDao().recoveryComponent(uid, "REEL", reelId)?.ackedGeneration)
        assertEquals("the local row stays dirty for explicit reconciliation",
            "PENDING", db.libraryDao().reel(uid, reelId)?.syncState)
        assertEquals(0L, db.libraryDao().reel(uid, reelId)?.remoteVersion)
    }

    /**
     * Security review MEDIUM: an inbound knowledge document may name any object key string (rules do
     * not iterate list elements). A key outside this owner's scope must be refused at the mapper
     * boundary so no future resolver ever trusts a stored reference this account cannot read.
     */
    @Test
    fun inboundForeignMediaKeyIsRejectedAndNeverStored() = runBlocking {
        val foreignKey = R2ObjectKey.allocate("another-owner", R2ObjectKey.Kind.VIDEO, "b".repeat(64), "video/mp4").value
        val payload = buildJsonObject {
            put("schemaVersion", KnowledgeSyncPolicy.SCHEMA_VERSION)
            put("title", "Pulled title")
            put("originalUrl", "https://www.instagram.com/reel/PULLED1")
            put("platform", "instagram")
            put("createdAtMs", 1_700_000_000_000L)
            put("media", buildJsonArray {
                add(buildJsonObject {
                    put("kind", "video")
                    put("objectKey", foreignKey)
                    put("mime", "video/mp4")
                    put("sizeBytes", 10L)
                    put("sha256", "b".repeat(64))
                })
            })
        }
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(buildJsonObject {
            put("id", pulledId); put("uid", uid); put("schemaVersion", 1)
            put("revision", 7); put("deleted", false); put("payload", payload)
        }))

        val cycle = KnowledgeRuntime(db, store, transferring()).cycle()

        assertEquals("a foreign reference is not an application: $cycle", 0, cycle.pulled.applied)
        assertEquals(1, cycle.pulled.rejected)
        assertEquals("CROSS_OWNER_OBJECT_REFERENCE", cycle.pulled.lastRejection)
        assertNull("a foreign media reference must never reach local storage", db.libraryDao().reel(uid, pulledId))
        val evidence = db.openHelper.readableDatabase.query(
            "SELECT reason FROM recovery_conflict WHERE userId=? AND reelId=? AND remoteRevision=7",
            arrayOf(uid, pulledId)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }
        assertEquals("REMOTE_REJECTED_CROSS_OWNER_OBJECT_REFERENCE", evidence)
        assertEquals("the full remote base is retained", 7L,
            db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, pulledId)?.revision)
    }

    /**
     * T08: an inbound document whose note body lives in R2 is not a complete application. The full
     * remote base stays durable, the local library is not written from a lossy projection, and the
     * missing slot is visible instead of being silently substituted.
     */
    @Test
    fun inboundMissingOverflowIsVisibleAndCannotRepublishPartialRows() = runBlocking {
        val noteId = "6f1c1f7e-0000-4000-8000-000000000031"
        val digest = "a".repeat(64)
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, digest, "text/plain").value
        val payload = buildJsonObject {
            put("schemaVersion", KnowledgeSyncPolicy.SCHEMA_VERSION)
            put("title", "Pulled title")
            put("originalUrl", "https://www.instagram.com/reel/PULLED1")
            put("platform", "instagram")
            put("createdAtMs", 1_700_000_000_000L)
            put("notes", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject {
                    put("id", noteId)
                    put("text", buildJsonObject {
                        put("objectKey", key)
                        put("sha256", digest)
                        put("mime", "text/plain")
                        put("sizeBytes", 10L)
                    })
                })
            })
        }
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(buildJsonObject {
            put("id", pulledId); put("uid", uid); put("schemaVersion", 1)
            put("revision", 5); put("deleted", false); put("payload", payload)
        }))

        val cycle = KnowledgeRuntime(db, store, transferring()).cycle()

        assertEquals("a partial projection is not an application: $cycle", 0, cycle.pulled.applied)
        assertEquals(1, cycle.pulled.rejected)
        assertEquals("REMOTE_CONTENT_NOT_MATERIALIZED", cycle.pulled.lastRejection)
        assertNull("no partial local row may be created", db.libraryDao().reel(uid, pulledId))
        val evidence = db.openHelper.readableDatabase.query(
            "SELECT reason, remoteEvidence FROM recovery_conflict WHERE userId=? AND reelId=? AND remoteRevision=5",
            arrayOf(uid, pulledId)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) to cursor.getString(1) }
        assertEquals("REMOTE_CONTENT_NOT_MATERIALIZED", evidence.first)
        assertTrue("slot inventory must be visible: ${evidence.second}", evidence.second.contains("note:$noteId"))
        assertEquals("the full remote base is retained", 5L,
            db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, pulledId)?.revision)
        // Fair inbound selection: the held document yields its batch slot instead of spinning.
        val second = KnowledgeRuntime(db, store, transferring()).cycle()
        assertEquals(0, second.pulled.rejected)
        // Nothing lossy is ever republished for the held record.
        assertTrue(db.firebaseSyncDao().operations(uid).none { it.id == pulledId })
    }

    /**
     * T08: fields this build cannot represent keep both the remote base and every local byte. The
     * local row is not overwritten with the representable subset of the remote document.
     */
    @Test
    fun unrepresentablePayloadKeepsFullBaseAndLocalBytes() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED"))
        val payload = buildJsonObject {
            put("schemaVersion", KnowledgeSyncPolicy.SCHEMA_VERSION)
            put("title", "Remote title that must not overwrite")
            put("originalUrl", "https://www.instagram.com/reel/PULLED1")
            put("platform", "instagram")
            put("createdAtMs", 1_700_000_000_000L)
            put("processing", buildJsonObject {
                put("status", "completed")
                put("completedAt", "2026-01-01T00:00:00Z")
            })
            put("transcript", """{"text":"local transcript","segments":[]}""")
            put("actionItems", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject { put("text", "unsupported bilingual action item") })
            })
        }
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(buildJsonObject {
            put("id", reelId); put("uid", uid); put("schemaVersion", 1)
            put("revision", 6); put("deleted", false); put("payload", payload)
        }))

        val cycle = KnowledgeRuntime(db, store, transferring()).cycle()

        assertEquals("an incomplete projection is not an application: $cycle", 0, cycle.pulled.applied)
        assertEquals(1, cycle.pulled.rejected)
        assertEquals("REMOTE_UNREPRESENTABLE", cycle.pulled.lastRejection)
        val local = requireNotNull(db.libraryDao().reel(uid, reelId))
        assertEquals("""{"title":"A reel worth keeping"}""", local.metadataJson)
        assertTrue(local.processingJson.contains("key insight from the model"))
        val evidence = db.openHelper.readableDatabase.query(
            "SELECT reason, remoteEvidence FROM recovery_conflict WHERE userId=? AND reelId=? AND remoteRevision=6",
            arrayOf(uid, reelId)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) to cursor.getString(1) }
        assertEquals("REMOTE_UNREPRESENTABLE", evidence.first)
        assertTrue("unrepresentable slot must be named: ${evidence.second}", evidence.second.contains("actionItems"))
        val base = requireNotNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertEquals(6L, base.revision)
        assertTrue("the complete remote base is retained", base.payload.contains("actionItems"))
        assertNull("the complete-application watermark does not advance", knowledgeRevision(reelId))
    }

    // ---------------------------------------------------------------------------------------------
    // T09 — remote note absence is evidence only inside a complete supported document.
    // ---------------------------------------------------------------------------------------------

    /**
     * T09: a clean managed note absent from a complete whole-document write is soft-deleted with its
     * text retained, and a later parent edit publishes the document without reviving it.
     */
    @Test
    fun remoteCompleteDocumentAbsenceDoesNotReappearOnNextPublish() = runBlocking {
        val noteA = "6f1c1f7e-0000-4000-8000-000000000041"
        val noteB = "6f1c1f7e-0000-4000-8000-000000000042"
        seedSyncedReel(noteA to "deleted remotely", noteB to "still remote")
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(completeDocument(reelId, 7, listOf(noteB to "still remote"))))

        val cycle = KnowledgeRuntime(db, store, transferring()).cycle()

        assertEquals("cycle=$cycle", 1, cycle.pulled.applied)
        val gone = requireNotNull(db.libraryDao().note(uid, noteA))
        assertNotNull("remote absence soft-deletes the clean managed note", gone.deletedAtMs)
        assertEquals("the body is retained as history", "deleted remotely", gone.text)
        val kept = requireNotNull(db.libraryDao().note(uid, noteB))
        assertNull(kept.deletedAtMs)
        assertEquals(7L, knowledgeRevision(reelId))

        // A later local edit on the parent must not republish the absent note.
        db.withTransaction {
            val reel = requireNotNull(db.libraryDao().reel(uid, reelId))
            db.libraryDao().updateReel(reel.copy(metadataJson = """{"title":"edited later"}""", syncState = "PENDING"))
            db.libraryDao().advanceRecoveryGeneration(uid, "REEL", reelId)
        }
        val publish = KnowledgeRuntime(db, store, transferring()).bridge.publish(uid, reelId)
        assertTrue("expected enqueue, got $publish", publish is KnowledgeSyncBridge.Publish.Enqueued)
        val envelope = db.firebaseSyncDao().operations(uid).single().envelope
        assertTrue("the absent note never reappears: $envelope", !envelope.contains(noteA))
        assertTrue("the still-remote note is republished: $envelope", envelope.contains(noteB))
    }

    /** T09: an absent `notes` field in a complete document means the empty live set. */
    @Test
    fun emptyNoteSetDeletesOnlyCleanManagedNotes() = runBlocking {
        val managed = "6f1c1f7e-0000-4000-8000-000000000043"
        val imported = "6f1c1f7e-0000-4000-8000-000000000044"
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED"))
        db.libraryDao().insertNote(note(managed, "managed body", syncState = "SYNCED"))
        db.libraryDao().insertNote(note(imported, "imported history", syncState = "IMPORTED"))
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(completeDocument(reelId, 8, includeNotes = false)))

        val cycle = KnowledgeRuntime(db, store, transferring()).cycle()

        assertEquals("cycle=$cycle", 1, cycle.pulled.applied)
        assertNotNull(requireNotNull(db.libraryDao().note(uid, managed)).deletedAtMs)
        assertEquals("managed body retained", "managed body", db.libraryDao().note(uid, managed)?.text)
        val deviceOnly = requireNotNull(db.libraryDao().note(uid, imported))
        assertNull("a device-only note is not managed by the wire", deviceOnly.deletedAtMs)
        assertEquals("imported history", deviceOnly.text)
    }

    /** T09: pending local note work keeps the existing protection path, never inferred deletion. */
    @Test
    fun pendingLocalEditAndDeletedNoteRemainProtected() = runBlocking {
        val pendingEdit = "6f1c1f7e-0000-4000-8000-000000000045"
        val pendingDelete = "6f1c1f7e-0000-4000-8000-000000000046"
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED"))
        db.libraryDao().insertNote(note(pendingEdit, "unsent edit", syncState = "PENDING"))
        db.libraryDao().insertNote(note(pendingDelete, "unsent deletion", syncState = "PENDING", deletedAtMs = 1_700_000_000_500L))
        val row = completeDocument(reelId, 9, emptyList())
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(row))

        val cycle = KnowledgeRuntime(db, store, transferring()).cycle()
        assertEquals("a complete document cannot override pending local work: $cycle", 0, cycle.pulled.applied)

        val edit = requireNotNull(db.libraryDao().note(uid, pendingEdit))
        assertNull(edit.deletedAtMs)
        assertEquals("unsent edit", edit.text)
        val deleted = requireNotNull(db.libraryDao().note(uid, pendingDelete))
        assertNotNull("the local deletion remains terminal until resolved", deleted.deletedAtMs)
        assertEquals("unsent deletion", deleted.text)
        val evidence = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason='PENDING_LOCAL_VS_REMOTE_UPSERT'",
            arrayOf(uid, reelId)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(1, evidence)
        // A repeat delivery is answered from the same durable evidence.
        KnowledgeRuntime(db, store, transferring()).cycle()
        val repeated = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason='PENDING_LOCAL_VS_REMOTE_UPSERT'",
            arrayOf(uid, reelId)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(1, repeated)
    }

    /** T09: a missing document, page or unsupported schema is never evidence of note deletion. */
    @Test
    fun missingDocumentOrPageDoesNotDeleteNotes() = runBlocking {
        val noteId = "6f1c1f7e-0000-4000-8000-000000000047"
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED"))
        db.libraryDao().insertNote(note(noteId, "must survive", syncState = "SYNCED"))

        val runtime = KnowledgeRuntime(db, store, transferring())
        store.inbound(SyncWirePolicy.KNOWLEDGE, emptyList())
        runtime.cycle()
        val future = buildJsonObject {
            put("schemaVersion", KnowledgeSyncPolicy.MAX_SCHEMA_VERSION + 1)
            put("title", "from the future")
            put("originalUrl", "https://www.instagram.com/reel/PULLED1")
            put("platform", "instagram")
            put("createdAtMs", 1_700_000_000_000L)
        }
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(buildJsonObject {
            put("id", reelId); put("uid", uid); put("schemaVersion", 1)
            put("revision", 10); put("deleted", false); put("payload", future)
        }))
        runtime.cycle()

        val survivor = requireNotNull(db.libraryDao().note(uid, noteId))
        assertNull("absence of a document or page proves nothing", survivor.deletedAtMs)
        assertEquals("must survive", survivor.text)
    }

    /** T09: an unresolved note reference makes the document incomplete, so absence proves nothing. */
    @Test
    fun unresolvedReferenceCannotBeMistakenForAbsentNote() = runBlocking {
        val localNote = "6f1c1f7e-0000-4000-8000-000000000048"
        val unresolved = "6f1c1f7e-0000-4000-8000-000000000049"
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED"))
        db.libraryDao().insertNote(note(localNote, "local keeper", syncState = "SYNCED"))
        val digest = "b".repeat(64)
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, digest, "text/plain").value
        val payload = buildJsonObject {
            put("schemaVersion", KnowledgeSyncPolicy.SCHEMA_VERSION)
            put("title", "Remote title")
            put("originalUrl", "https://www.instagram.com/reel/PULLED1")
            put("platform", "instagram")
            put("createdAtMs", 1_700_000_000_000L)
            put("processing", buildJsonObject {
                put("status", "completed")
                put("completedAt", "2026-01-01T00:00:00Z")
            })
            put("transcript", """{"text":"remote transcript","segments":[]}""")
            put("notes", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject {
                    put("id", unresolved)
                    put("text", buildJsonObject {
                        put("objectKey", key); put("sha256", digest); put("mime", "text/plain"); put("sizeBytes", 4L)
                    })
                })
            })
        }
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(buildJsonObject {
            put("id", reelId); put("uid", uid); put("schemaVersion", 1)
            put("revision", 11); put("deleted", false); put("payload", payload)
        }))

        val cycle = KnowledgeRuntime(db, store, transferring()).cycle()

        assertEquals("incomplete projection applies nothing: $cycle", 0, cycle.pulled.applied)
        assertEquals("REMOTE_CONTENT_NOT_MATERIALIZED", cycle.pulled.lastRejection)
        val keeper = requireNotNull(db.libraryDao().note(uid, localNote))
        assertNull("an incomplete wire set cannot prove the note was deleted", keeper.deletedAtMs)
        assertEquals("local keeper", keeper.text)
    }

    /** T09: a device-only body blocks inferred deletion and is never silently discarded. */
    @Test
    fun deviceOnlyBodyCannotBeSilentlyDiscarded() = runBlocking {
        val noteId = "6f1c1f7e-0000-4000-8000-00000000004a"
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED"))
        db.libraryDao().insertNote(note(noteId, "room body", syncState = "SYNCED"))
        db.firebaseSyncDao().localNote(com.boz.reeliov1.data.local.FirebaseLocalNote(
            uid, noteId, reelId, "device-only body", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z"
        ))
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(completeDocument(reelId, 12, emptyList())))

        val cycle = KnowledgeRuntime(db, store, transferring()).cycle()

        assertEquals("the ambiguous absence must hold: $cycle", 0, cycle.pulled.applied)
        val room = requireNotNull(db.libraryDao().note(uid, noteId))
        assertNull(room.deletedAtMs)
        assertEquals("room body", room.text)
        assertEquals("device-only body", db.firebaseSyncDao().localNote(uid, noteId)?.text)
        val reason = db.openHelper.readableDatabase.query(
            "SELECT reason FROM recovery_conflict WHERE userId=? AND reelId=? AND remoteRevision=12",
            arrayOf(uid, reelId)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }
        assertEquals("NOTE_DELETION_OVERLAY_CONFLICT", reason)
    }

    /**
     * Review finding (HIGH): a committed Save-as-New archives its source. Later inbound documents
     * must not change the archived bytes; they stay remote evidence in the base table.
     */
    @Test
    fun archivedSourceIgnoresLaterInboundUpsertAndDelete() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED"))
        val noteId = "6f1c1f7e-0000-4000-8000-000000000061"
        db.libraryDao().insertNote(com.boz.reeliov1.data.local.NoteEntity(
            noteId, reelId, uid, "archived local body", 1_700_000_000_000L, 1_700_000_000_000L,
            null, "SYNCED", 0, 1
        ))
        db.recoveryDao().insertAction(com.boz.reeliov1.data.local.RecoveryActionEntity(
            uid, "archived-action", "archived-review", reelId,
            "6f1c1f7e-0000-4000-8000-000000000062", "{}",
            com.boz.reeliov1.data.local.RecoveryAliasPolicies.REQUIRE_AVAILABLE, null,
            com.boz.reeliov1.data.local.RecoveryActionStates.LOCAL_COMMITTED, null, 1, 1
        ))
        val runtime = KnowledgeRuntime(db, store, transferring())
        val payload = buildJsonObject {
            put("schemaVersion", KnowledgeSyncPolicy.SCHEMA_VERSION)
            put("title", "Remote overwrite that must not apply")
            put("originalUrl", "https://www.instagram.com/reel/PULLED1")
            put("platform", "instagram")
            put("createdAtMs", 1_700_000_000_000L)
            put("processing", buildJsonObject {
                put("status", "completed"); put("completedAt", "2026-01-01T00:00:00Z")
            })
            put("transcript", """{"text":"remote transcript","segments":[]}""")
        }
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(buildJsonObject {
            put("id", reelId); put("uid", uid); put("schemaVersion", 1)
            put("revision", 5); put("deleted", false); put("payload", payload)
        }))
        runtime.cycle()
        val local = requireNotNull(db.libraryDao().reel(uid, reelId))
        assertEquals("""{"title":"A reel worth keeping"}""", local.metadataJson)
        assertEquals("archived local body", db.libraryDao().note(uid, noteId)?.text)
        assertEquals(
            1,
            db.recoveryDao().conflictsForReel(uid, reelId).count { it.reason == "RECOVERY_SOURCE_ARCHIVED" }
        )

        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(buildJsonObject {
            put("id", reelId); put("uid", uid); put("schemaVersion", 1)
            put("revision", 6); put("deleted", true); put("payload", buildJsonObject { })
        }))
        runtime.cycle()
        assertNull("a later tombstone cannot delete archived history", db.libraryDao().reel(uid, reelId)?.deletedAtMs)
        assertEquals(
            2,
            db.recoveryDao().conflictsForReel(uid, reelId).count { it.reason == "RECOVERY_SOURCE_ARCHIVED" }
        )
    }

    /** T14: an unknown schema holds the full base and never replaces local bytes. */
    @Test
    fun unknownSchemaHoldsWithoutReplacingLocalBytes() = runBlocking {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED"))
        val payload = buildJsonObject {
            put("schemaVersion", KnowledgeSyncPolicy.MAX_SCHEMA_VERSION + 1)
            put("title", "Future writer title that must not replace")
            put("originalUrl", "https://www.instagram.com/reel/PULLED1")
            put("platform", "instagram")
            put("createdAtMs", 1_700_000_000_000L)
            put("futureField", buildJsonObject { put("nested", true) })
        }
        store.inbound(SyncWirePolicy.KNOWLEDGE, listOf(buildJsonObject {
            put("id", reelId); put("uid", uid); put("schemaVersion", 1)
            put("revision", 13); put("deleted", false); put("payload", payload)
        }))

        val cycle = KnowledgeRuntime(db, store, transferring()).cycle()

        assertEquals("unknown schema is not applied: $cycle", 0, cycle.pulled.applied)
        assertEquals("UNSUPPORTED_SCHEMA_${KnowledgeSyncPolicy.MAX_SCHEMA_VERSION + 1}", cycle.pulled.lastRejection)
        val local = requireNotNull(db.libraryDao().reel(uid, reelId))
        assertEquals("""{"title":"A reel worth keeping"}""", local.metadataJson)
        assertTrue(local.processingJson.contains("key insight from the model"))
        val base = requireNotNull(db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, reelId))
        assertEquals(13L, base.revision)
        assertTrue("the whole future document is retained", base.payload.contains("futureField"))
        assertNull("no complete-application watermark may be inferred", knowledgeRevision(reelId))
    }

    private suspend fun seedSyncedReel(vararg notes: Pair<String, String>) {
        db.libraryDao().insertReel(localReel().copy(syncState = "SYNCED"))
        notes.forEach { (id, text) -> db.libraryDao().insertNote(note(id, text, syncState = "SYNCED")) }
    }

    private fun note(id: String, text: String, syncState: String, deletedAtMs: Long? = null) =
        com.boz.reeliov1.data.local.NoteEntity(
            id, reelId, uid, text, 1_700_000_000_000L, 1_700_000_000_000L,
            deletedAtMs, syncState, 0, 1
        )

    private fun completeDocument(
        id: String,
        revision: Long,
        notes: List<Pair<String, String>> = emptyList(),
        includeNotes: Boolean = true
    ): JsonObject {
        val payload = buildJsonObject {
            put("schemaVersion", KnowledgeSyncPolicy.SCHEMA_VERSION)
            put("title", "Remote title")
            put("originalUrl", "https://www.instagram.com/reel/PULLED1")
            put("platform", "instagram")
            put("createdAtMs", 1_700_000_000_000L)
            put("processing", buildJsonObject {
                put("status", "completed")
                put("completedAt", "2026-01-01T00:00:00Z")
            })
            put("transcript", """{"text":"remote transcript","segments":[]}""")
            if (includeNotes) {
                put("notes", kotlinx.serialization.json.buildJsonArray {
                    notes.forEach { (noteId, text) ->
                        add(buildJsonObject { put("id", noteId); put("text", text) })
                    }
                })
            }
        }
        return buildJsonObject {
            put("id", id); put("uid", uid); put("schemaVersion", 1)
            put("revision", revision); put("deleted", false); put("payload", payload)
        }
    }

    private fun knowledgeRevision(reelId: String): Long? = db.openHelper.readableDatabase.query(
        "SELECT appliedRevision FROM knowledge_remote_state WHERE userId=? AND reelId=?",
        arrayOf(uid, reelId)
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    private fun acceptedReceipt(op: com.boz.reeliov1.data.local.FirebaseOperation): JsonObject {
        val request = Json.parseToJsonElement(op.envelope).jsonObject
        val base = request.getValue("baseRevision").jsonPrimitive.long
        return buildJsonObject {
            put("schemaVersion", 1)
            put("request", request)
            put("status", "ACCEPTED")
            put("result", buildJsonObject {
                put("id", op.id)
                put("uid", uid)
                put("schemaVersion", 1)
                put("revision", base + 1)
                put("deleted", request.getValue("kind").jsonPrimitive.content == "DELETE")
                put("payload", request.getValue("payload"))
            })
        }
    }

    // ---------------------------------------------------------------------------------------------

    private fun blockCount(owner: String): Int =
        db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId = ? AND remoteRevision = 0", arrayOf(owner)
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else -1 }

    private fun conflictCount(owner: String): Int =
        db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId = ?", arrayOf(owner)
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else -1 }

    private fun pulledRowWithNotes(id: String, revision: Long, notes: List<Pair<String, String>>): JsonObject = buildJsonObject {
        put("id", id)
        put("uid", uid)
        put("schemaVersion", 1)
        put("revision", revision)
        put("deleted", false)
        put(
            "payload",
            buildJsonObject {
                put("schemaVersion", KnowledgeSyncPolicy.SCHEMA_VERSION)
                put("title", "Pulled title")
                put("originalUrl", "https://www.instagram.com/reel/PULLED1")
                put("platform", "instagram")
                put("createdAtMs", 1_700_000_000_000L)
                put(
                    "notes",
                    kotlinx.serialization.json.buildJsonArray {
                        notes.forEach { (noteId, text) ->
                            add(buildJsonObject { put("id", noteId); put("text", text) })
                        }
                    }
                )
            }
        )
    }

    private fun transferring() = R2Transfer(
        "https://worker.test",
        R2Transfer.TokenSource { "id-token" },
        R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }
    )

    private fun localReel() = ReelEntity(
        id = reelId,
        userId = uid,
        platform = "INSTAGRAM",
        platformContentId = "ABC123",
        canonicalIdentity = "instagram:ABC123",
        contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/ABC123",
        canonicalUrl = "https://www.instagram.com/reel/ABC123",
        metadataJson = """{"title":"A reel worth keeping"}""",
        mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"a transcript","segments":[]}""",
        processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"key insight from the model","explanation":"why","key_points":["keep this insight"]},"en":{"summary":"key insight from the model","explanation":"why","key_points":["keep this insight"]}}""",
        schemaVersion = 1,
        revision = 1,
        createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null,
        syncState = "PENDING",
        remoteVersion = 0,
        baseRemoteVersion = 0
    )

    private fun pulledRow(id: String, revision: Long, deleted: Boolean): JsonObject = buildJsonObject {
        put("id", id)
        put("uid", uid)
        put("schemaVersion", 1)
        put("revision", revision)
        put("deleted", deleted)
        put(
            "payload",
            buildJsonObject {
                put("schemaVersion", KnowledgeSyncPolicy.SCHEMA_VERSION)
                put("title", "Pulled title")
                put("originalUrl", "https://www.instagram.com/reel/PULLED1")
                put("platform", "instagram")
                put("createdAtMs", 1_700_000_000_000L)
                put("processing", buildJsonObject { put("status", "pending") })
            }
        )
    }
}

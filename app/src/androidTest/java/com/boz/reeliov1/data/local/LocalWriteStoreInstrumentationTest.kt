package com.boz.reeliov1.data.local

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalWriteStoreInstrumentationTest : RoomTestBase() {

    // 1. CRUD
    @Test fun crudReelNoteCategory() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        assertTrue(s.saveReel(U1, "c1", reel("r1")) is WriteResult.Applied)
        assertEquals(SyncStates.PENDING, lib.reel(U1, "r1")!!.syncState)
        assertEquals(1L, lib.reel(U1, "r1")!!.revision)
        assertTrue(s.updateReel(U1, "c2", "r1") { it.copy(metadataJson = "{\"t\":1}") } is WriteResult.Applied)
        assertEquals("{\"t\":1}", lib.reel(U1, "r1")!!.metadataJson)
        assertEquals(2L, lib.reel(U1, "r1")!!.revision)
        s.createCategory(U1, "c3", "cat1", "Cooking"); s.renameCategory(U1, "c4", "cat1", "Food")
        assertEquals("Food", lib.category(U1, "cat1")!!.name)
        s.addNote(U1, "c5", note("n1", "r1")); s.editNote(U1, "c6", "n1", "edited")
        assertEquals("edited", lib.note(U1, "n1")!!.text)
        s.setCategory(U1, "c7", "r1", "cat1")
        assertEquals("cat1", lib.membership(U1, "r1")!!.categoryId)
        assertEquals(7, db.syncDao().pendingCount(U1))
        assertEquals(WriteResult.Rejected(RejectReason.NOT_FOUND), s.updateReel(U1, "x", "nope") { it })
    }

    // 2. Flow observation
    @Test fun flowEmitsOnWritesAndExcludesSoftDeleted() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.saveReel(U1, "c1", reel("r1", created = 1)); s.saveReel(U1, "c2", reel("r2", created = 2))
        assertEquals(listOf("r2", "r1"), lib.observeReels(U1, 50).first().map { it.id })
        s.deleteReel(U1, "c3", "r2")
        assertEquals(listOf("r1"), lib.observeReels(U1, 50).first().map { it.id })
        assertEquals(1, lib.observeReels(U1, 1).first().size) // bounded
        assertEquals(3, db.syncDao().observePendingCount(U1).first())
        assertTrue(lib.observeReels(U2, 50).first().isEmpty())
    }

    // 3. Atomic data + queue
    @Test fun dataAndQueueCommitTogetherWithDeterministicId() = runBlocking {
        val db = memoryDb(); val s = store(db)
        val r = s.saveReel(U1, "cmd", reel("r1")) as WriteResult.Applied
        assertEquals(MutationIds.derive(U1, "cmd", EntityTypes.REEL, "r1", MutationOps.CREATE), r.mutationId)
        val m = db.syncDao().mutation(U1, r.mutationId)!!
        assertEquals("r1", m.entityId); assertEquals(MutationOps.CREATE, m.op); assertEquals(0, m.attempts)
        assertFalse(m.payloadJson.contains("text-")) // payload carries no bulk content
    }

    // 4. Rollback when queue insert fails
    @Test fun failedQueueInsertRollsBackDataMutation() = runBlocking {
        val db = memoryDb(); val s = store(db)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_queue BEFORE INSERT ON pending_mutation BEGIN SELECT RAISE(ABORT, 'injected'); END"
        )
        val thrown = runCatching { s.saveReel(U1, "c1", reel("r1"), listOf(AliasInput(AliasKinds.CANONICAL_URL, "https://example.com/r1"))) }.exceptionOrNull()
        assertTrue(thrown is SQLiteException)
        assertNull(db.libraryDao().reel(U1, "r1"))
        assertTrue(db.libraryDao().aliasesByHash(U1, listOf(AliasHasher.hash(AliasKinds.CANONICAL_URL, "https://example.com/r1"))).isEmpty())
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_queue")
        assertTrue(s.saveReel(U1, "c1", reel("r1")) is WriteResult.Applied) // recovers
    }

    @Test fun rollbackAlsoCoversMultiRowDelete() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.saveReel(U1, "c1", reel("r1")); s.addNote(U1, "c2", note("n1", "r1"))
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_q BEFORE INSERT ON pending_mutation BEGIN SELECT RAISE(ABORT, 'x'); END")
        assertTrue(runCatching { s.deleteReel(U1, "c3", "r1") }.isFailure)
        assertNull(lib.reel(U1, "r1")!!.deletedAtMs); assertNull(lib.note(U1, "n1")!!.deletedAtMs)
        assertNull(lib.tombstone(U1, EntityTypes.REEL, "r1")); assertNull(lib.tombstone(U1, EntityTypes.NOTE, "n1"))
    }

    @Test fun largeNoteCascadeRollsBackAndReplaysAtomically() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.saveReel(U1, "create", reel("r1"))
        s.saveReel(U1, "other", reel("r2"))
        repeat(1001) { lib.insertNote(note("n$it", "r1")) }
        lib.insertNote(note("other-note", "r2"))
        val before = db.syncDao().pendingCount(U1)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_large_queue BEFORE INSERT ON pending_mutation BEGIN SELECT RAISE(ABORT, 'injected'); END")
        assertTrue(runCatching { s.deleteReel(U1, "delete", "r1") }.isFailure)
        assertNull(lib.reel(U1, "r1")!!.deletedAtMs)
        assertEquals(1001, lib.liveNotesOf(U1, "r1", 1100).size)
        repeat(1001) { assertNull(lib.tombstone(U1, EntityTypes.NOTE, "n$it")) }
        assertNull(lib.tombstone(U1, EntityTypes.REEL, "r1"))
        assertEquals(before, db.syncDao().pendingCount(U1))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_large_queue")
        val applied = s.deleteReel(U1, "delete", "r1") as WriteResult.Applied
        assertTrue(lib.liveNotesOf(U1, "r1", 1100).isEmpty())
        repeat(1001) {
            assertNotNull(lib.note(U1, "n$it")!!.deletedAtMs)
            assertNotNull(lib.tombstone(U1, EntityTypes.NOTE, "n$it"))
        }
        assertNull(lib.note(U1, "other-note")!!.deletedAtMs)
        assertEquals(WriteResult.AlreadyApplied(applied.mutationId), s.deleteReel(U1, "delete", "r1"))
        assertEquals(WriteResult.Rejected(RejectReason.ALREADY_DELETED), s.deleteReel(U1, "again", "r1"))
        assertEquals(before + 1, db.syncDao().pendingCount(U1))
    }

    // 5. Duplicate aliases
    @Test fun duplicateAliasesAreDetectedNeverMergedAndScopedPerUser() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        val aliases = listOf(AliasInput(AliasKinds.CANONICAL_URL, "https://x.com/a"), AliasInput(AliasKinds.PLATFORM_ID, "yt:a"), AliasInput(AliasKinds.KNOWN_ALIAS, "https://short/a"))
        assertTrue((s.saveReel(U1, "c1", reel("r1"), aliases) as WriteResult.Applied).duplicates.isEmpty())
        assertEquals(3, s.findDuplicates(U1, aliases).size)
        // Repeated import of the same reel id with a new command: rejected (exists), not duplicated.
        assertEquals(WriteResult.Rejected(RejectReason.ALREADY_EXISTS), s.saveReel(U1, "c1b", reel("r1"), aliases))
        // Different reel id, same identity -> both kept, conflict recorded, no merge.
        val second = s.saveReel(U1, "c2", reel("r2"), aliases.take(2)) as WriteResult.Applied
        assertEquals(2, second.duplicates.size); assertTrue(second.duplicates.all { it.existingReelId == "r1" })
        assertEquals(2, lib.liveReelCount(U1)); assertEquals(2, lib.openConflictCount(U1))
        assertEquals(3, lib.aliasesOf(U1, "r1", 10).size); assertEquals(0, lib.aliasesOf(U1, "r2", 10).size)
        // Duplicate submission (same command) is idempotent and records no extra conflict.
        assertTrue(s.saveReel(U1, "c2", reel("r2"), aliases.take(2)) is WriteResult.AlreadyApplied)
        assertEquals(2, lib.openConflictCount(U1))
        // Another user's dataset: same alias is not a duplicate there.
        assertTrue(s.findDuplicates(U2, aliases).isEmpty())
        assertTrue((s.saveReel(U2, "c9", reel("r9"), aliases) as WriteResult.Applied).duplicates.isEmpty())
    }

    // 6/7. Referential integrity & FK deletion behaviour
    @Test fun foreignKeysEnforcedAndCascadeOrRestrictAsDesigned() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        assertTrue(runCatching { lib.insertNote(note("orphan", "missing")) }.exceptionOrNull() is SQLiteConstraintException)
        assertTrue(runCatching { lib.insertAlias(ReelAliasEntity(U1, "h", "missing", AliasKinds.KNOWN_ALIAS, 1)) }.exceptionOrNull() is SQLiteConstraintException)
        s.saveReel(U1, "c1", reel("r1"), listOf(AliasInput(AliasKinds.CANONICAL_URL, "u")))
        s.addNote(U1, "c2", note("n1", "r1")); s.createCategory(U1, "c3", "cat", "C"); s.setCategory(U1, "c4", "r1", "cat")
        // RESTRICT: hard-deleting a category that still has members is refused.
        assertTrue(runCatching { lib.purgeCategory("cat") }.exceptionOrNull() is SQLiteConstraintException)
        assertNotNull(lib.category(U1, "cat"))
        // CASCADE: hard-deleting a reel removes notes, membership, aliases.
        assertEquals(1, lib.purgeReel("r1"))
        assertNull(lib.note(U1, "n1")); assertNull(lib.membership(U1, "r1")); assertTrue(lib.aliasesOf(U1, "r1", 5).isEmpty())
        assertEquals(1, lib.purgeCategory("cat")) // now unreferenced
    }

    @Test fun deleteCategoryDetachesMembershipsAndKeepsReels() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.saveReel(U1, "c1", reel("r1")); s.createCategory(U1, "c2", "cat", "C"); s.setCategory(U1, "c3", "r1", "cat")
        assertEquals(1, lib.observeReelsInCategory(U1, "cat", 10).first().size)
        assertTrue(s.deleteCategory(U1, "c4", "cat") is WriteResult.Applied)
        assertNull(lib.membership(U1, "r1")!!.categoryId)
        assertEquals(1, lib.liveReelCount(U1)); assertNotNull(lib.tombstone(U1, EntityTypes.CATEGORY, "cat"))
        assertEquals(WriteResult.Rejected(RejectReason.NOT_FOUND), s.setCategory(U1, "c5", "r1", "cat"))
    }

    // 8. Tombstones
    @Test fun deleteWritesTombstonesAndBlocksRecreation() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.saveReel(U1, "c1", reel("r1")); s.addNote(U1, "c2", note("n1", "r1"))
        s.deleteReel(U1, "c3", "r1")
        assertNotNull(lib.reel(U1, "r1")!!.deletedAtMs)
        assertNotNull(lib.tombstone(U1, EntityTypes.REEL, "r1")); assertNotNull(lib.tombstone(U1, EntityTypes.NOTE, "n1"))
        assertEquals(WriteResult.Rejected(RejectReason.TOMBSTONED), s.saveReel(U1, "c9", reel("r1")))
        assertEquals(WriteResult.Rejected(RejectReason.ALREADY_DELETED), s.deleteReel(U1, "c10", "r1"))
        assertTrue(lib.observeNotes(U1, "r1", 10).first().isEmpty())
        // Tombstone outlives a hard purge of the row, so a delayed remote create still cannot resurrect it.
        lib.purgeReel("r1")
        assertEquals(ConflictPolicy.RemoteUpsert.REJECT_TOMBSTONED, s.applyRemoteReel(U1, reel("r1").copy(revision = 1)))
        assertNull(lib.reel(U1, "r1"))
    }

    // 9. Idempotency
    @Test fun replayedCommandChangesNothingAndEnqueuesOnce() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.saveReel(U1, "c1", reel("r1"))
        val first = s.updateReel(U1, "same", "r1") { it.copy(metadataJson = "A") } as WriteResult.Applied
        val replay = s.updateReel(U1, "same", "r1") { it.copy(metadataJson = "B") }
        assertEquals(WriteResult.AlreadyApplied(first.mutationId), replay)
        assertEquals("A", lib.reel(U1, "r1")!!.metadataJson); assertEquals(2L, lib.reel(U1, "r1")!!.revision)
        assertEquals(2, db.syncDao().pendingCount(U1))
        // Different user, same command id: different mutation id (account-scoped).
        assertNotEquals(first.mutationId, MutationIds.derive(U2, "same", EntityTypes.REEL, "r1", MutationOps.UPDATE))
    }

    @Test fun queueIsBoundedAndRejectionLeavesNoData() = runBlocking {
        val db = memoryDb(); val s = store(db, cap = 2)
        s.saveReel(U1, "c1", reel("r1")); s.saveReel(U1, "c2", reel("r2"))
        assertEquals(WriteResult.Rejected(RejectReason.QUEUE_FULL), s.saveReel(U1, "c3", reel("r3")))
        assertNull(db.libraryDao().reel(U1, "r3"))
        assertTrue(s.saveReel(U2, "c4", reel("r4")) is WriteResult.Applied) // per-user cap
    }

    // Offline mutations / interrupted sync
    @Test fun offlineMutationsQueueInOrderAndAckRemovesOnlyMatchingOperation() = runBlocking {
        val db = memoryDb(); val s = store(db); val sync = db.syncDao(); val lib = db.libraryDao()
        val a = s.saveReel(U1, "c1", reel("r1")) as WriteResult.Applied
        val b = s.updateReel(U1, "c2", "r1") { it.copy(metadataJson = "x") } as WriteResult.Applied
        assertEquals(listOf(a.mutationId, b.mutationId), sync.nextBatch(U1, Long.MAX_VALUE, 10).map { it.mutationId })
        assertTrue(s.acknowledge(U1, a.mutationId, 1))
        assertFalse(s.acknowledge(U1, a.mutationId, 1)) // replayed ack is a no-op
        assertEquals(listOf(b.mutationId), sync.nextBatch(U1, Long.MAX_VALUE, 10).map { it.mutationId })
        assertEquals(SyncStates.PENDING, lib.reel(U1, "r1")!!.syncState) // another op still pending
        s.acknowledge(U1, b.mutationId, 2)
        assertEquals(SyncStates.SYNCED, lib.reel(U1, "r1")!!.syncState); assertEquals(2L, lib.reel(U1, "r1")!!.remoteVersion)
    }

    @Test fun failureKeepsQueueRowAndLocalDataAndBacksOff() = runBlocking {
        val db = memoryDb(); val s = store(db); val sync = db.syncDao()
        val a = s.saveReel(U1, "c1", reel("r1")) as WriteResult.Applied
        s.recordFailure(U1, a.mutationId, "HTTP_503", retryAtMs = 50_000)
        val m = sync.mutation(U1, a.mutationId)!!
        assertEquals(1, m.attempts); assertEquals("HTTP_503", m.lastError)
        assertTrue(sync.nextBatch(U1, 49_999, 10).isEmpty()); assertEquals(1, sync.nextBatch(U1, 50_000, 10).size)
        assertNotNull(db.libraryDao().reel(U1, "r1"))
    }

    // 10. Close / reopen
    @Test fun dataQueueTombstonesAndConflictsSurviveCloseAndReopen() = runBlocking {
        context.deleteDatabase("stage2-restart.db")
        val first = fileDb("stage2-restart.db"); val s = store(first)
        s.saveReel(U1, "c1", reel("r1"), listOf(AliasInput(AliasKinds.CANONICAL_URL, "u"))); s.saveReel(U1, "c2", reel("r2"), listOf(AliasInput(AliasKinds.CANONICAL_URL, "u")))
        s.deleteReel(U1, "c3", "r2")
        first.close()
        val second = fileDb("stage2-restart.db"); val lib = second.libraryDao()
        assertEquals(listOf("r1"), lib.observeReels(U1, 10).first().map { it.id })
        assertEquals(3, second.syncDao().pendingCount(U1)); assertNotNull(lib.tombstone(U1, EntityTypes.REEL, "r2"))
        assertEquals(1, lib.openConflictCount(U1))
        assertTrue(store(second).saveReel(U1, "c2", reel("r2"), emptyList()) is WriteResult.AlreadyApplied) // replay after restart
    }

    // 12. Conflict / out-of-order / clock skew (no Firestore needed)
    @Test fun remoteApplyRules() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        assertEquals(ConflictPolicy.RemoteUpsert.APPLY, s.applyRemoteReel(U1, reel("r1").copy(revision = 3)))
        assertEquals(SyncStates.SYNCED, lib.reel(U1, "r1")!!.syncState)
        // out-of-order / replay
        assertEquals(ConflictPolicy.RemoteUpsert.IGNORE_STALE, s.applyRemoteReel(U1, reel("r1").copy(revision = 2, metadataJson = "old")))
        assertEquals(ConflictPolicy.RemoteUpsert.IGNORE_STALE, s.applyRemoteReel(U1, reel("r1").copy(revision = 3, metadataJson = "dup")))
        assertEquals("{}", lib.reel(U1, "r1")!!.metadataJson)
        // concurrent edit: local pending overlay survives, remote rev recorded, conflict recorded
        s.updateReel(U1, "c1", "r1") { it.copy(metadataJson = "mine") }
        assertEquals(ConflictPolicy.RemoteUpsert.KEEP_LOCAL_PENDING, s.applyRemoteReel(U1, reel("r1").copy(revision = 4, metadataJson = "theirs")))
        val local = lib.reel(U1, "r1")!!
        assertEquals("mine", local.metadataJson); assertEquals(4L, local.remoteVersion); assertEquals(SyncStates.PENDING, local.syncState)
        assertEquals(4L, local.revision) // local edit was revision 4 (base 3 + 1); never regressed by remote
        assertEquals(1, lib.openConflictCount(U1))
        // replay of the same remote revision is now stale
        assertEquals(ConflictPolicy.RemoteUpsert.IGNORE_STALE, s.applyRemoteReel(U1, reel("r1").copy(revision = 4, metadataJson = "theirs")))
        assertEquals(1, lib.openConflictCount(U1))
    }

    @Test fun clockSkewNeverChangesOutcome() = runBlocking {
        for (skew in listOf(-10_000_000_000L, 0L, 10_000_000_000L)) {
            val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
            s.applyRemoteReel(U1, reel("r1").copy(revision = 3, updatedAtMs = 100 + skew))
            val newer = s.applyRemoteReel(U1, reel("r1").copy(revision = 4, updatedAtMs = 5 + skew)) // "older" clock, newer rev
            val older = s.applyRemoteReel(U1, reel("r1").copy(revision = 2, updatedAtMs = 9_999_999_999L + skew)) // "newer" clock, older rev
            assertEquals(ConflictPolicy.RemoteUpsert.APPLY, newer); assertEquals(ConflictPolicy.RemoteUpsert.IGNORE_STALE, older)
            assertEquals(4L, lib.reel(U1, "r1")!!.revision)
            db.close()
        }
    }

    @Test fun deleteVsEditAndDelayedSyncAfterDelete() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.applyRemoteReel(U1, reel("r1").copy(revision = 3))
        s.deleteReel(U1, "d1", "r1") // local delete -> revision 4, tombstone 4
        assertEquals(4L, lib.tombstone(U1, EntityTypes.REEL, "r1")!!.revision)
        // delayed/edit at same-or-older revision cannot resurrect
        assertEquals(ConflictPolicy.RemoteUpsert.REJECT_TOMBSTONED, s.applyRemoteReel(U1, reel("r1").copy(revision = 4)))
        assertNotNull(lib.reel(U1, "r1")!!.deletedAtMs)
        // strictly newer remote edit wins (D2, provisional): restored, pending DELETE removed, conflict recorded
        assertEquals(ConflictPolicy.RemoteUpsert.RESTORE_EDIT_WINS, s.applyRemoteReel(U1, reel("r1").copy(revision = 5)))
        assertNull(lib.reel(U1, "r1")!!.deletedAtMs); assertNull(lib.tombstone(U1, EntityTypes.REEL, "r1"))
        assertEquals(0, db.syncDao().pendingCountFor(U1, EntityTypes.REEL, "r1"))
        assertEquals(1, lib.openConflictCount(U1))
    }

    @Test fun remoteDeleteHandling() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        // delete for an unknown reel still tombstones, preventing later delayed create
        assertEquals(ConflictPolicy.RemoteDelete.APPLY_DELETE, s.applyRemoteReelDelete(U1, "ghost", 7))
        assertEquals(ConflictPolicy.RemoteUpsert.REJECT_TOMBSTONED, s.applyRemoteReel(U1, reel("ghost").copy(revision = 6)))
        // newer local pending edit survives an older remote delete
        s.applyRemoteReel(U1, reel("r1").copy(revision = 1)); s.updateReel(U1, "e1", "r1") { it.copy(metadataJson = "keep") }
        s.updateReel(U1, "e2", "r1") { it }
        val applied = s.applyRemoteReelDelete(U1, "r1", 2)
        assertEquals(ConflictPolicy.RemoteDelete.KEEP_LOCAL_EDIT, applied)
        assertNull(lib.reel(U1, "r1")!!.deletedAtMs); assertNull(lib.tombstone(U1, EntityTypes.REEL, "r1"))
        assertTrue(lib.openConflictCount(U1) >= 1)
    }

    @Test fun accountIsolation() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.saveReel(U1, "c1", reel("r1")); s.createCategory(U1, "c2", "cat", "C")
        assertNull(lib.reel(U2, "r1")); assertNull(lib.category(U2, "cat"))
        assertTrue(lib.observeCategories(U2, 10).first().isEmpty())
        assertEquals(0, db.syncDao().pendingCount(U2))
    }

    @Test fun syncStateRoundTrips() = runBlocking {
        val db = memoryDb()
        db.syncDao().putSyncState(SyncStateEntity(U1, "tok", 5L, "NOT_STARTED", null))
        assertEquals("tok", db.syncDao().syncState(U1)!!.lastPullToken); assertNull(db.syncDao().syncState(U2))
    }
}

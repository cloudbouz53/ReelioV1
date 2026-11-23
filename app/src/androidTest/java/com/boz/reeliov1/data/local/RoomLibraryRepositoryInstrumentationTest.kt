package com.boz.reeliov1.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.data.local.importer.ImportBackup
import com.boz.reeliov1.data.local.importer.ImportOutcome
import com.boz.reeliov1.data.local.importer.LegacyFixtures
import com.boz.reeliov1.data.local.importer.LegacyFixtures.uuid
import com.boz.reeliov1.data.local.importer.LegacyImporter
import com.boz.reeliov1.data.local.importer.LegacySource
import com.boz.reeliov1.data.local.importer.LegacyParser
import com.boz.reeliov1.data.local.importer.ParsedLegacy
import com.boz.reeliov1.data.local.importer.SourceLoad
import java.io.File
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomLibraryRepositoryInstrumentationTest : RoomTestBase() {
    private val work = File(context.cacheDir, "repo-${System.nanoTime()}").apply { mkdirs() }
    @After fun cleanup() { work.deleteRecursively(); context.deleteDatabase("stage4-restart.db") }

    private fun repo(db: ReelioDatabase, media: suspend (String, MediaKind) -> DataResult<ResolvedMedia> = { _, _ -> DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE) }) =
        RoomLibraryRepository(db, store(db), U1, now = { clock++ }, mediaResolver = media)

    private suspend fun importSample(db: ReelioDatabase, s: LocalLibrarySnapshot = LegacyFixtures.sample()) {
        val src = object : LegacySource { override val label = "mem"
            override suspend fun load() = SourceLoad.Loaded(ParsedLegacy(s, LegacyParser.validate(s))) }
        val out = LegacyImporter(db, LocalWriteStore(db, now = { 99L }), ImportBackup(File(work, "bk")), batchSize = 2, now = { 99L }).import(U1, src)
        assertTrue("import: $out", out is ImportOutcome.Completed)
    }
    private fun <T> DataResult<T>.ok(): T = (this as? DataResult.Success ?: fail("expected success but was $this")).value
    private fun DataResult<*>.failed(): DataFailure = (this as? DataResult.Failure ?: fail("expected failure but was $this")).reason
    private fun fail(m: String): Nothing = throw AssertionError(m)
    private fun newReel(n: Int, canonical: String = "https://example.com/c/$n") =
        LegacyFixtures.reel(n, canonical = canonical, identity = "youtube:$n").copy(createdAt = null, updatedAt = null, revision = 0)
    private fun pending(db: ReelioDatabase) = runBlocking { db.syncDao().pendingCount(U1) }

    @Test fun recoveryGenerationsFollowCommittedRealWrites() = runBlocking {
        val db = memoryDb(); val r = repo(db)
        fun generation(owner: String, type: String, id: String): Long? =
            db.openHelper.readableDatabase.query(
                "SELECT localGeneration FROM recovery_component WHERE userId=? AND componentType=? AND componentId=?",
                arrayOf(owner, type, id)
            ).use { if (it.moveToFirst()) it.getLong(0) else null }
        val reelId = uuid(1); val noteId = UUID.randomUUID().toString()
        r.saveReel(newReel(1)).ok()
        assertEquals(1L, generation(U1, "REEL", reelId))
        r.saveNote(reelId, noteId, "first").ok()
        assertEquals(1L, generation(U1, "NOTE", noteId))
        r.saveNote(reelId, noteId, "second").ok()
        assertEquals(2L, generation(U1, "NOTE", noteId))
        assertNull(generation("other-owner", "NOTE", noteId))
        r.deleteNote(reelId, noteId).ok()
        assertEquals(3L, generation(U1, "NOTE", noteId))
        r.deleteReel(reelId).ok()
        assertEquals(2L, generation(U1, "REEL", reelId))
    }

    @Test fun committedChangesReachApplicationViewModel() = runBlocking {
        val db = memoryDb(); val r = repo(db)
        val owner = androidx.lifecycle.ViewModelStore()
        lateinit var vm: LibraryViewModel
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                vm = LibraryViewModel(r)
                owner.put("library", vm)
                vm.openLibrary()
            }
            withTimeout(5_000) { vm.uiState.first { !it.isLoading } }
            val id = UUID.randomUUID().toString()
            r.createCategory(id, "Observed").ok()
            withTimeout(5_000) { vm.uiState.first { it.categories.any { c -> c.id == id && c.name == "Observed" } } }
            r.renameCategory(id, "Updated").ok()
            withTimeout(5_000) { vm.uiState.first { it.categories.any { c -> c.id == id && c.name == "Updated" } } }
            r.deleteCategory(id).ok()
            withTimeout(5_000) { vm.uiState.first { !it.isLoading && it.categories.none { c -> c.id == id } } }
            r.saveReel(newReel(1)).ok()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.loadReelDetails(uuid(1)) }
            withTimeout(5_000) { vm.reelDetails.first { it.reel != null && !it.isLoading } }
            r.saveNote(uuid(1), UUID.randomUUID().toString(), "Local body").ok()
            withTimeout(5_000) { vm.reelDetails.first { it.reel?.notes?.any { n -> n.text == "Local body" } == true } }
            r.deleteReel(uuid(1)).ok()
            withTimeout(5_000) { vm.reelDetails.first { it.reel == null && it.failure == DataFailure.NOT_FOUND } }
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { owner.clear() }
        }
        Unit
    }

    @Test fun delayedObservationSubscriptionStillRefreshesCommittedData(): Unit = runBlocking {
        val r = repo(memoryDb())
        val subscribe = kotlinx.coroutines.CompletableDeferred<Unit>()
        val repository = object : LibraryDetailsRepository by r {
            override val changes = kotlinx.coroutines.flow.flow {
                subscribe.await()
                r.changes.collect { emit(it) }
            }
        }
        val owner = androidx.lifecycle.ViewModelStore()
        lateinit var vm: LibraryViewModel
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                vm = LibraryViewModel(repository); owner.put("late", vm); vm.openLibrary()
            }
            withTimeout(5_000) { vm.uiState.first { !it.isLoading && !it.rootRefreshing } }
            val id = UUID.randomUUID().toString()
            r.createCategory(id, "Before subscription").ok()
            subscribe.complete(Unit)
            withTimeout(5_000) { vm.uiState.first { it.categories.any { c -> c.id == id } } }
        } finally { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { owner.clear() } }
    }

    // ---- import compatibility + legacy contract parity
    @Test fun importedDataReadsBackIdenticallyToLegacyLocalLogic() = runBlocking {
        val db = memoryDb(); val s = LegacyFixtures.sample(); importSample(db); val r = repo(db)
        for (recent in listOf(true, false)) assertEquals(s.categoryPage("", recent), r.libraryCategories("", recent, null).ok())
        assertEquals(s.categoryPage("cat 2", true), r.libraryCategories("cat 2", true, null).ok())
        for (cat in s.categories.map { it.id } + UNFILED) for (newest in listOf(true, false))
            assertEquals("$cat $newest", s.reelPage(cat, "", newest), r.libraryReels(cat, "", newest, null).ok())
        assertEquals(s.reelPage(UNFILED, "title 5", true), r.libraryReels(UNFILED, "title 5", true, null).ok())
        assertEquals(s.search("title"), r.searchLibrary("title").ok())
        assertEquals(s.search("zzz"), r.searchLibrary("zzz").ok())
        assertEquals(DataFailure.NOT_FOUND, r.libraryReels(uuid(1999), "", true, null).failed())
        assertEquals(0, pending(db)) // reading imported data never creates mutations
    }

    @Test fun importedReelDetailsEqualTheLegacyReelAndStayImported() = runBlocking {
        val db = memoryDb(); val s = LegacyFixtures.sample(); importSample(db); val r = repo(db)
        val loaded = r.loadReel(uuid(1)).ok()
        assertEquals(s.reels.first { it.id == uuid(1) }.copy(notes = emptyList()), loaded.copy(notes = emptyList()))
        assertEquals(listOf("note 1", "note 2"), loaded.notes.map { it.text })
        assertEquals(uuid(1001), r.loadMembership(uuid(1)).ok()); assertNull(r.loadMembership(uuid(5)).ok())
        assertEquals(SyncStates.IMPORTED, db.libraryDao().reel(U1, uuid(1))!!.syncState)
        assertEquals(DataFailure.NOT_FOUND, r.loadReel(uuid(999)).failed())
    }

    // ---- categories / memberships / tombstones
    @Test fun categoryCrudMembershipAndTombstone() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        val c = UUID.randomUUID().toString()
        assertEquals("Ideas", r.createCategory(c, "Ideas").ok().name)
        assertEquals(DataFailure.CONFLICT, r.createCategory(c, "Dup").failed())
        assertEquals(DataFailure.VALIDATION, r.createCategory(UUID.randomUUID().toString(), "   ").failed())
        assertEquals("Better", r.renameCategory(c, "Better").ok().name)
        assertEquals(DataFailure.NOT_FOUND, r.renameCategory(UUID.randomUUID().toString(), "x").failed())
        assertEquals(c, r.setCategory(uuid(1), c).ok()); assertEquals(c, r.loadMembership(uuid(1)).ok())
        assertEquals(1, r.libraryCategories("", true, null).ok().items.single().count)
        r.deleteCategory(c).ok()
        assertEquals(DataFailure.NOT_FOUND, r.loadCategory(c).failed())
        assertNull(r.loadMembership(uuid(1)).ok()) // reel survives, unfiled
        assertEquals(1, r.libraryCategories("", true, null).ok().unfiledCount)
        r.deleteCategory(c).ok() // repeated delete = already in intended state
        assertEquals(DataFailure.CONFLICT, r.createCategory(c, "Resurrect").failed()) // tombstone: no resurrection
        assertEquals(DataFailure.NOT_FOUND, r.setCategory(uuid(1), c).failed())
        assertNotNull(db.libraryDao().tombstone(U1, EntityTypes.CATEGORY, c))
    }

    @Test fun batchOperationsMatchBackendSemantics() = runBlocking {
        val db = memoryDb(); importSample(db); val r = repo(db); val a = uuid(1001); val b = uuid(1002)
        // move with compare-and-set on source
        val moved = r.libraryBatch("move_reels", setOf(uuid(1), uuid(3)), a, b).ok()
        assertEquals(setOf(uuid(1)), moved.succeeded); assertEquals(DataFailure.CONFLICT, moved.failed[uuid(3)])
        assertEquals(b, r.loadMembership(uuid(1)).ok())
        assertEquals(DataFailure.NOT_FOUND, r.libraryBatch("move_reels", setOf(uuid(998)), null, b).ok().failed[uuid(998)])
        // unfiled -> category, and back to unfiled (null destination)
        assertEquals(setOf(uuid(5)), r.libraryBatch("move_reels", setOf(uuid(5)), null, a).ok().succeeded)
        assertEquals(setOf(uuid(5)), r.libraryBatch("move_reels", setOf(uuid(5)), a, null).ok().succeeded)
        // deletes are idempotent
        assertEquals(setOf(uuid(4), uuid(997)), r.libraryBatch("delete_reels", setOf(uuid(4), uuid(997)), null, null).ok().succeeded)
        assertEquals(setOf(a), r.libraryBatch("delete_categories", setOf(a), null, null).ok().succeeded)
        assertEquals(setOf(a), r.libraryBatch("delete_categories", setOf(a), null, null).ok().succeeded)
        assertNull(r.loadMembership(uuid(2)).ok())
        assertEquals(DataFailure.VALIDATION, r.libraryBatch("bogus", setOf(a), null, null).failed())
        assertEquals(0, db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { it.count })
    }

    // ---- reels, duplicates, tombstones
    @Test fun reelCrudDuplicateDetectionAndTombstone() = runBlocking {
        val db = memoryDb(); val r = repo(db)
        val saved = r.saveReel(newReel(1)).ok()
        assertEquals(1, saved.revision); assertNotNull(saved.createdAt)
        assertEquals(DataFailure.CONFLICT, r.saveReel(newReel(1)).failed())                       // same id
        assertEquals(DataFailure.CONFLICT, r.saveReel(newReel(2, canonical = "https://example.com/c/1")).failed()) // same identity URL
        assertEquals(1, db.libraryDao().liveReelCount(U1))                                       // rejected atomically: nothing left behind
        assertEquals(listOf(uuid(1)), r.lookupAliases(listOf("https://example.com/c/1")).ok())
        assertTrue(r.lookupAliases(listOf("https://example.com/other")).ok().isEmpty())
        // update: optimistic concurrency + revision bump
        val edited = r.updateMetadata(uuid(1), 1, ReelMetadata(title = "Edited")).ok()
        assertEquals("Edited", edited.metadata.title); assertEquals(2, edited.revision)
        assertEquals(DataFailure.CONFLICT, r.updateReel(saved.copy(revision = 1)).failed()) // stale
        // delete: gone from every read, aliases released, id tombstoned
        r.deleteReel(uuid(1)).ok(); r.deleteReel(uuid(1)).ok()
        assertEquals(DataFailure.NOT_FOUND, r.loadReel(uuid(1)).failed())
        assertTrue(r.libraryReels(UNFILED, "", true, null).ok().items.isEmpty())
        assertTrue(r.lookupAliases(listOf("https://example.com/c/1")).ok().isEmpty())
        assertEquals(DataFailure.CONFLICT, r.saveReel(newReel(1)).failed())                      // tombstone blocks resurrection
        assertEquals(uuid(3), r.saveReel(newReel(3, canonical = "https://example.com/c/1")).ok().id) // same URL as a NEW reel is fine
    }

    @Test fun importNeverResurrectsAUserDeletedReel() = runBlocking {
        val db = memoryDb(); importSample(db); val r = repo(db)
        r.deleteReel(uuid(3)).ok()
        importSample(db) // full re-import of the same legacy snapshot
        assertEquals(DataFailure.NOT_FOUND, r.loadReel(uuid(3)).failed())
        assertEquals(4, r.libraryCategories("", true, null).ok().reelCount)
    }

    // ---- notes
    @Test fun notesCreateEditDeletePersistAndFollowTheirReel() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        val n1 = UUID.randomUUID().toString(); val n2 = UUID.randomUUID().toString()
        assertEquals(listOf("one"), r.saveNote(uuid(1), n1, "one").ok().map { it.text })
        assertEquals(listOf("one", "two"), r.saveNote(uuid(1), n2, "two").ok().map { it.text })
        assertEquals(listOf("ONE", "two"), r.saveNote(uuid(1), n1, "ONE").ok().map { it.text })   // same id = edit
        assertEquals(DataFailure.NOT_FOUND, r.saveNote(uuid(77), UUID.randomUUID().toString(), "x").failed())
        assertEquals(DataFailure.VALIDATION, r.saveNote(uuid(1), UUID.randomUUID().toString(), "  ").failed())
        assertEquals(listOf("two"), r.deleteNote(uuid(1), n1).ok().map { it.text })
        assertEquals(listOf("two"), r.deleteNote(uuid(1), n1).ok().map { it.text })               // idempotent
        assertEquals(listOf("two"), r.loadReel(uuid(1)).ok().notes.map { it.text })
        assertEquals(DataFailure.CONFLICT, r.saveNote(uuid(1), n1, "resurrect").failed())         // deleted note id is tombstoned
    }

    // ---- offline-first + restart
    @Test fun writesPersistLocallyWithoutAnyNetworkAndSurviveRestart() = runBlocking {
        val first = fileDb("stage4-restart.db"); val r = repo(first)   // media resolver would fail: no network dependency exists
        r.saveReel(newReel(1)).ok(); val c = UUID.randomUUID().toString(); r.createCategory(c, "Persist").ok()
        r.setCategory(uuid(1), c).ok(); val n = UUID.randomUUID().toString(); r.saveNote(uuid(1), n, "kept").ok()
        assertEquals(4, pending(first)) // each write left its durable queue row for a future sync (no remote call made)
        first.close()
        val second = fileDb("stage4-restart.db"); val r2 = repo(second)
        assertEquals(c, r2.loadMembership(uuid(1)).ok())
        assertEquals(listOf("kept"), r2.loadReel(uuid(1)).ok().notes.map { it.text })
        assertEquals("Persist", r2.libraryCategories("", true, null).ok().items.single().name)
        assertEquals(4, pending(second))
    }

    // ---- observable state
    @Test fun observeLibraryReEmitsAfterWrites() = runBlocking {
        val db = memoryDb(); val r = repo(db)
        assertTrue(withTimeout(5_000) { r.observeLibrary().first() }.reels.isEmpty())
        r.saveReel(newReel(1)).ok()
        assertEquals(1, withTimeout(5_000) { r.observeLibrary().first { it.reels.isNotEmpty() } }.reels.size)
        val n = UUID.randomUUID().toString(); r.saveNote(uuid(1), n, "live").ok()
        assertEquals("live", withTimeout(5_000) { r.observeReel(uuid(1)).first { it?.notes?.isNotEmpty() == true } }!!.notes.single().text)
    }

    // ---- data safety
    @Test fun clearLocalAndSyncNeverWipeRoomData() = runBlocking {
        val db = memoryDb(); importSample(db); val r = repo(db)
        r.clearLocal(); r.synchronizeLocal()
        assertEquals(5, r.libraryCategories("", true, null).ok().reelCount)
        assertNull(r.localSnapshot()); assertFalse(r.mirrorsRemote)
    }

    @Test fun corruptStoredRowIsSurfacedNotHidden() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        db.openHelper.writableDatabase.execSQL("UPDATE reel SET processingJson = 'not json'")
        assertEquals(DataFailure.MALFORMED_RESPONSE, r.libraryCategories("", true, null).failed())
        assertEquals(1, db.libraryDao().liveReelCount(U1)) // data untouched
    }

    @Test fun otherUsersRowsAreNeverVisible() = runBlocking {
        val db = memoryDb(); val r = repo(db); r.saveReel(newReel(1)).ok()
        val other = RoomLibraryRepository(db, store(db), U2, now = { clock++ })
        assertEquals(0, other.libraryCategories("", true, null).ok().reelCount)
        assertEquals(DataFailure.NOT_FOUND, other.loadReel(uuid(1)).failed())
    }

    @Test fun mediaResolutionIsDelegatedNotInventedByRoom() = runBlocking {
        val db = memoryDb(); val seen = mutableListOf<String>()
        val r = repo(db) { id, _ -> seen += id; DataResult.Success(ResolvedMedia("https://m/x", false, null, null, null)) }
        assertEquals("https://m/x", r.resolveMedia(uuid(1), MediaKind.VIDEO).ok().url); assertEquals(listOf(uuid(1)), seen)
        assertEquals(DataFailure.MEDIA_UNAVAILABLE, repo(db).resolveMedia(uuid(1), MediaKind.VIDEO).failed())
    }

    @Test fun queueFailureRollsBackRepositoryWrite() = runBlocking {
        val db = memoryDb(); val r = repo(db)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_queue BEFORE INSERT ON pending_mutation BEGIN SELECT RAISE(ABORT, 'injected'); END")
        assertEquals(DataFailure.PERSISTENCE, r.saveReel(newReel(1)).failed())
        assertEquals(0, db.libraryDao().liveReelCount(U1))
        assertEquals(0, pending(db))
        assertTrue(db.libraryDao().aliasesOf(U1, uuid(1), 10).isEmpty())
    }

    @Test fun simultaneousMovesFromSameSourceOnlyOneCanWin() = runBlocking {
        val db = memoryDb(); importSample(db); val r = repo(db)
        val results = kotlinx.coroutines.coroutineScope {
            val a = asyncMove(r, uuid(1002)); val b = asyncMove(r, uuid(1003))
            listOf(a.await(), b.await())
        }
        assertEquals(1, results.count { uuid(1) in it.succeeded })
        assertEquals(1, results.count { it.failed[uuid(1)] == DataFailure.CONFLICT })
        assertEquals(1, pending(db))
    }

    private fun kotlinx.coroutines.CoroutineScope.asyncMove(r: RoomLibraryRepository, destination: String) =
        async(kotlinx.coroutines.Dispatchers.Default) { r.libraryBatch("move_reels", setOf(uuid(1)), uuid(1001), destination).ok() }

    // ---- ViewModel against the real Room repository
    @Test fun libraryViewModelWorksOnRoomWithoutRemote() = runBlocking {
        val db = memoryDb(); importSample(db); val r = repo(db)
        val vm = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().let { inst ->
            var created: LibraryViewModel? = null
            inst.runOnMainSync { created = LibraryViewModel(r) }; created!!
        }
        val main = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        main.runOnMainSync { vm.openLibrary() }
        val state = withTimeout(10_000) { vm.uiState.first { !it.isLoading && !it.rootRefreshing && it.categories.isNotEmpty() } }
        assertEquals(3, state.categories.size); assertEquals(5, state.reelCount); assertEquals(1, state.unfiledCount)
        main.runOnMainSync { vm.openCategory(uuid(1001)) }
        assertEquals(2, withTimeout(10_000) { vm.uiState.first { it.activeCategoryId == uuid(1001) && !it.categoryLoading && !it.categoryRefreshing && it.categoryReels.isNotEmpty() } }.categoryReels.size)
        main.runOnMainSync { vm.loadReelDetails(uuid(1)) }
        assertEquals(2, withTimeout(10_000) { vm.reelDetails.first { it.reel != null } }.reel!!.notes.size)
        main.runOnMainSync { vm.saveNote(uuid(1), null, "  added  ") }
        assertEquals(3, withTimeout(10_000) { vm.reelDetails.first { (it.reel?.notes?.size ?: 0) == 3 && !it.isSavingNote } }.reel!!.notes.size)
        assertTrue(db.libraryDao().notesOf(U1, uuid(1), 10).any { it.text == "added" })
        assertEquals(1, pending(db)) // only the user's note write is queued; import queued nothing
    }
}

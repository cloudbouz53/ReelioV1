package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.UNFILED
import com.boz.reeliov1.data.sync.SyncRuntime
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The reported category/reel defects, reproduced through the **production router** (not a fake or
 * `RoomLibraryRepository`) against an isolated Room database (DI-01/03/04/05).
 *
 * The fake runtime enters `session.store.guarded()` exactly like `AndroidCloudStartup`, so every
 * assertion below is about one identity-fenced transaction — the guarantee the production path has.
 * No Firebase emulator, no network, disposable cache-directory databases only.
 */
@RunWith(AndroidJUnit4::class)
class RouterDataIntegrityInstrumentationTest {
    private val app
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private class GuardedRuntime(private val active: LocalSessionAdmission.Session) : SyncRuntime {
        override val session: StateFlow<LocalSessionAdmission.Session?> = MutableStateFlow(active)
        override suspend fun <T> access(s: LocalSessionAdmission.Session, block: suspend () -> T): T =
            s.store.guarded { block() }
        override fun schedule(s: LocalSessionAdmission.Session, periodic: Boolean) = Unit
        override suspend fun start(): LocalSessionAdmission.Session = active
        override suspend fun foreground(started: Boolean) = Unit
        override suspend fun deactivate() = Unit
    }

    private class Fixture(
        val db: ReelioDatabase,
        val uid: String,
        val router: FirebaseLibraryRouter,
        val store: FirebaseSyncStore
    )

    private suspend fun fixture(): Fixture {
        val db = ReelioDatabase.createCloud(app, File(app.cacheDir, "router-integrity-${UUID.randomUUID()}.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"
        val generation = UUID.randomUUID().toString()
        val store = FirebaseSyncStore(db, uid, generation)
        store.activate()
        val session = LocalSessionAdmission.Session(uid, generation, store, db)
        return Fixture(db, uid, FirebaseLibraryRouter(GuardedRuntime(session)), store)
    }

    private fun category(id: String, uid: String, name: String, deleted: Long? = null) =
        CategoryEntity(id, uid, name, 1_000, 1_000, deleted, SyncStates.SYNCED, 0, 1)

    private fun reel(id: String, uid: String, deleted: Long? = null, syncState: String = SyncStates.SYNCED) = ReelEntity(
        id, uid, "YOUTUBE", id, null, "video", "https://example.com/$id", null,
        """{"title":"Saved $id","creator":"Creator"}""", """{"thumbnail":null,"video":null}""", "null",
        """{"status":"completed","version":1}""", 1, 1, 1_000, 1_000, deleted, syncState, 0, 0
    )

    private fun membership(reelId: String, uid: String, categoryId: String?, deleted: Long? = null) =
        MembershipEntity(reelId, uid, categoryId, 1_000, deleted, SyncStates.SYNCED)

    private fun categoryBase(id: String, uid: String, name: String, deleted: Boolean = false) =
        FirebaseBase(uid, "categories", id, if (deleted) 2 else 1, deleted, """{"name":"$name"}""")

    private fun reelBase(id: String, uid: String, deleted: Boolean = false) = FirebaseBase(
        uid, "reels", id, if (deleted) 2 else 1, deleted,
        """{"title":"Saved $id","originalUrl":"https://example.com/$id","platform":"youtube"}"""
    )

    private fun membershipBase(reelId: String, uid: String, categoryId: String?, deleted: Boolean = false) = FirebaseBase(
        uid, "memberships", reelId, if (deleted) 2 else 1, deleted,
        """{"reelId":"$reelId","categoryId":${categoryId?.let { "\"$it\"" } ?: "null"}}"""
    )

    private suspend fun Fixture.seedCategory(id: String, name: String, deleted: Long? = null) {
        db.libraryDao().insertCategory(category(id, uid, name, deleted))
        if (deleted != null) db.libraryDao().putTombstone(TombstoneEntity(uid, EntityTypes.CATEGORY, id, 2, deleted))
    }

    private suspend fun Fixture.seedReel(id: String, categoryId: String?, syncState: String = SyncStates.SYNCED) {
        db.libraryDao().insertReel(reel(id, uid, syncState = syncState))
        if (categoryId != null) db.libraryDao().upsertMembership(membership(id, uid, categoryId))
    }

    private suspend fun Fixture.acknowledge(op: FirebaseOperation) {
        store.guarded {
            assertEquals(1, db.firebaseSyncDao().claim(uid, op.operationId, System.currentTimeMillis(), "router-test",
                "claim-${op.operationId}", System.currentTimeMillis() + 60_000))
        }
        val claimed = requireNotNull(db.firebaseSyncDao().operation(uid, op.operationId))
        val request = Json.parseToJsonElement(claimed.envelope).jsonObject
        val deleted = request.getValue("kind").toString().trim('"') == "DELETE"
        store.receipt(claimed, buildJsonObject {
            put("schemaVersion", 1)
            put("request", request)
            put("status", "ACCEPTED")
            put("result", buildJsonObject {
                put("id", claimed.id); put("uid", uid); put("schemaVersion", 1)
                put("revision", request.getValue("baseRevision").toString().toLong() + 1)
                put("deleted", deleted)
                put("payload", request.getValue("payload"))
            })
        })
    }

    private suspend fun Fixture.reopen(): Fixture {
        val path = requireNotNull(db.openHelper.databaseName)
        db.close()
        val reopened = ReelioDatabase.createCloud(app, path)
        val restoredStore = FirebaseSyncStore(reopened, uid, store.generation)
        restoredStore.activate()
        val session = LocalSessionAdmission.Session(uid, store.generation, restoredStore, reopened)
        return Fixture(reopened, uid, FirebaseLibraryRouter(GuardedRuntime(session)), restoredStore)
    }

    // ------------------------------------------------------------------ C01/C02: category identity

    @Test fun canonicalOnlyCategoryIsVisibleAndDeletable() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha")
        val page = (f.router.libraryCategories("", true, null) as DataResult.Success).value
        assertTrue("a canonical-only category must be listed", page.items.any { it.id == "A" })

        // C01: this used to fail with NOT_FOUND because the delete path demanded a metadata record.
        val result = f.router.libraryBatch("delete_categories", setOf("A"))
        val settled = (result as DataResult.Success).value
        assertEquals(setOf("A"), settled.succeeded)

        val lib = f.db.libraryDao()
        assertNotNull("canonical row must be tombstoned", lib.category(f.uid, "A")?.deletedAtMs)
        assertNotNull("local identity tombstone must exist", lib.tombstone(f.uid, EntityTypes.CATEGORY, "A"))
        // No cloud publication is manufactured for a category the cloud never held.
        assertTrue(f.db.firebaseSyncDao().operations(f.uid).isEmpty())
        assertNull(f.db.firebaseSyncDao().base(f.uid, "categories", "A"))
        assertFalse((f.router.libraryCategories("", true, null) as DataResult.Success).value.items.any { it.id == "A" })
        assertTrue(f.router.loadCategory("A") is DataResult.Failure)
    }

    @Test fun aCanonicalTombstoneHidesALiveMetadataCategory() = runBlocking {
        val f = fixture()
        // C2: dual representation, canonical half deleted (the exact state that left an empty ghost).
        f.db.libraryDao().insertCategory(category("A", f.uid, "Alpha", deleted = 5_000))
        f.db.libraryDao().putTombstone(TombstoneEntity(f.uid, EntityTypes.CATEGORY, "A", 2, 5_000))
        f.db.firebaseSyncDao().base(categoryBase("A", f.uid, "Alpha"))

        val page = (f.router.libraryCategories("", true, null) as DataResult.Success).value
        assertFalse("a tombstoned category must not be re-merged from a live metadata base", page.items.any { it.id == "A" })
        assertTrue(f.router.loadCategory("A") is DataResult.Failure)
        assertTrue(f.router.libraryReels("A", "", true, null) is DataResult.Failure)
    }

    // ------------------------------------------------------------------ C03: keep-Reels policy

    @Test fun keepDeleteDetachesReelsAndRetrySettles() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha")
        f.seedReel("R1", "A")
        f.db.libraryDao().upsertMembership(membership("R1", f.uid, "A"))
        // Reel content that the keep policy must not touch.
        val before = requireNotNull(f.db.libraryDao().reel(f.uid, "R1"))

        val first = (f.router.deleteLibraryCategories(setOf("A"), deleteContents = false) as DataResult.Success).value
        assertEquals(setOf("A"), first.succeeded)
        val lib = f.db.libraryDao()
        assertNotNull(lib.category(f.uid, "A")?.deletedAtMs)
        val after = requireNotNull(lib.reel(f.uid, "R1"))
        assertNull("keep-Reels must retain the Reel", after.deletedAtMs)
        assertEquals("content must be byte-identical", before.metadataJson, after.metadataJson)
        assertEquals(before.mediaJson, after.mediaJson)
        assertNull("the assignment must become Uncategorized", lib.membership(f.uid, "R1")?.categoryId)

        val unfiled = (f.router.libraryReels(UNFILED, "", true, null) as DataResult.Success).value
        assertTrue("the retained Reel is visible in Uncategorized", unfiled.items.any { it.id == "R1" })
        // C10: a repeated deletion of an already-gone category settles instead of NOT_FOUND.
        val again = (f.router.deleteLibraryCategories(setOf("A"), deleteContents = false) as DataResult.Success).value
        assertEquals(setOf("A"), again.succeeded)
    }

    @Test fun aMetadataOnlyCategoryIsDeletedAsATombstoneAtItsOwnBase() = runBlocking {
        val f = fixture()
        // The cloud holds it; this device has no canonical row (pulled projection only).
        f.db.firebaseSyncDao().base(categoryBase("A", f.uid, "Alpha"))
        assertTrue((f.router.libraryCategories("", true, null) as DataResult.Success).value.items.any { it.id == "A" })

        val result = (f.router.deleteLibraryCategories(setOf("A"), deleteContents = false) as DataResult.Success).value
        assertEquals(setOf("A"), result.succeeded)
        val sync = f.db.firebaseSyncDao()
        assertTrue("the deletion is a durable request", sync.draft(f.uid, "categories", "A")?.deleted == true)
        val operation = sync.operations(f.uid).single { it.kind == "categories" }
        assertTrue(operation.envelope.contains("\"kind\":\"DELETE\""))
        assertTrue("a metadata-only identity is deleted at its positive base", operation.envelope.contains("\"baseRevision\":1"))
        assertTrue(f.router.loadCategory("A") is DataResult.Failure)
    }

    @Test fun aMultiCategoryKeepDeleteDetachesEveryAssignmentAndSettlesBoth() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha"); f.seedCategory("B", "Beta")
        f.seedReel("R1", "A"); f.seedReel("R2", "B")
        val result = (f.router.deleteLibraryCategories(setOf("A", "B"), deleteContents = false) as DataResult.Success).value
        assertEquals(setOf("A", "B"), result.succeeded)
        val lib = f.db.libraryDao()
        assertNotNull(lib.category(f.uid, "A")?.deletedAtMs)
        assertNotNull(lib.category(f.uid, "B")?.deletedAtMs)
        assertNull(lib.membership(f.uid, "R1")?.categoryId)
        assertNull(lib.membership(f.uid, "R2")?.categoryId)
        val unfiled = (f.router.libraryReels(UNFILED, "", true, null) as DataResult.Success).value
        assertEquals(setOf("R1", "R2"), unfiled.items.map { it.id }.toSet())
    }

    // ------------------------------------------------------------------ C08: contents policy

    @Test fun deleteContentsIsOneCommandAndLeavesUnselectedContentUntouched() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha"); f.seedCategory("B", "Beta")
        f.seedReel("R1", "A"); f.seedReel("R2", "B")
        val untouched = requireNotNull(f.db.libraryDao().reel(f.uid, "R2"))

        val result = (f.router.deleteLibraryCategories(setOf("A"), deleteContents = true) as DataResult.Success).value
        assertEquals(setOf("A"), result.succeeded)
        val lib = f.db.libraryDao()
        assertNotNull("the selected Reel must be tombstoned", lib.reel(f.uid, "R1")?.deletedAtMs)
        assertNotNull(lib.tombstone(f.uid, EntityTypes.REEL, "R1"))
        assertNotNull("the selected category must be tombstoned", lib.category(f.uid, "A")?.deletedAtMs)
        assertNull("an unselected category stays live", lib.category(f.uid, "B")?.deletedAtMs)
        assertEquals("an unselected Reel is byte-identical", untouched.metadataJson, lib.reel(f.uid, "R2")?.metadataJson)
        val beta = (f.router.libraryReels("B", "", true, null) as DataResult.Success).value
        assertEquals(listOf("R2"), beta.items.map { it.id })
    }

    @Test fun deletingTheUncategorizedBucketNeverWritesACategoryIdentity() = runBlocking {
        val f = fixture()
        f.seedReel("R1", null)
        val result = (f.router.deleteLibraryCategories(setOf(UNFILED), deleteContents = false) as DataResult.Success).value
        assertEquals(setOf(UNFILED), result.succeeded)
        assertNotNull(f.db.libraryDao().reel(f.uid, "R1")?.deletedAtMs)
        val sync = f.db.firebaseSyncDao()
        assertNull("the virtual bucket must never become a category", sync.base(f.uid, "categories", UNFILED))
        assertTrue(sync.readDrafts(f.uid).none { it.kind == "categories" })
    }

    @Test fun aMixedSelectionSettlesGoneIdsAndDeletesOnlyTheLiveContents() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha")
        f.seedReel("R1", "A")
        val result = (f.router.deleteLibraryCategories(setOf("A", "missing-category"), deleteContents = true)
            as DataResult.Success).value
        // C13: an absent ID is a settled outcome, not a stale NOT_FOUND, and it grants no authority
        // over anything else.
        assertEquals(setOf("A", "missing-category"), result.succeeded)
        assertNotNull(f.db.libraryDao().reel(f.uid, "R1")?.deletedAtMs)
        assertNotNull(f.db.libraryDao().category(f.uid, "A")?.deletedAtMs)
    }

    // ------------------------------------------------------------------ M14: canonical-only movement

    @Test fun batchMoveAcceptsACanonicalOnlySourceAndDestination() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha")
        f.seedCategory("B", "Beta")
        f.seedReel("R1", "A")
        f.db.libraryDao().upsertMembership(membership("R1", f.uid, "A"))

        assertEquals("A", (f.router.loadMembership("R1") as DataResult.Success).value)
        // C7: this used to answer MEMBERSHIP_CHANGED because no *projected* membership existed.
        val result = (f.router.libraryBatch("move_reels", setOf("R1"), "A", "B") as DataResult.Success).value
        assertEquals(setOf("R1"), result.succeeded)
        assertEquals("B", f.db.libraryDao().membership(f.uid, "R1")?.categoryId)
        assertEquals("B", (f.router.loadMembership("R1") as DataResult.Success).value)
        assertNull("a canonical-only move must not create a Reel body", f.db.libraryDao().reel(f.uid, "R1")?.deletedAtMs)
        assertEquals("R1", (f.router.libraryReels("B", "", true, null) as DataResult.Success).value.items.single().id)
    }

    @Test fun moveIntoADeletedCategoryIsRefusedWithoutMutation() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha")
        f.seedCategory("B", "Beta", deleted = 5_000)
        f.seedReel("R1", "A")
        f.db.libraryDao().upsertMembership(membership("R1", f.uid, "A"))

        assertTrue(f.router.setCategory("R1", "B") is DataResult.Failure)
        assertEquals("A", f.db.libraryDao().membership(f.uid, "R1")?.categoryId)
    }

    // ------------------------------------------------------------------ R09/R13: permanent Reel deletion

    @Test fun permanentReelDeletionTerminatesEveryRepresentation() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha")
        f.seedReel("R1", "A")
        f.db.libraryDao().upsertMembership(membership("R1", f.uid, "A"))
        f.db.libraryDao().insertAlias(ReelAliasEntity(f.uid, "hash-1", "R1", AliasKinds.CANONICAL_URL, 1_000))
        // Live cloud representations of the same Reel, including its membership and a metadata note.
        f.db.firebaseSyncDao().base(reelBase("R1", f.uid))
        f.db.firebaseSyncDao().base(membershipBase("R1", f.uid, "A"))
        f.db.firebaseSyncDao().base(FirebaseBase(f.uid, "notes", "N1", 1, false, """{"reelId":"R1"}"""))

        val first = (f.router.libraryBatch("delete_reels", setOf("R1")) as DataResult.Success).value
        assertEquals(setOf("R1"), first.succeeded)
        val lib = f.db.libraryDao()
        assertNotNull(lib.reel(f.uid, "R1")?.deletedAtMs)
        assertNotNull(lib.tombstone(f.uid, EntityTypes.REEL, "R1"))
        assertTrue("aliases must not outlive the Reel", lib.aliasesOf(f.uid, "R1", 10).isEmpty())
        assertNotNull("the canonical assignment must be tombstoned", lib.membership(f.uid, "R1")?.deletedAtMs)

        // The parent and every protocol child got a durable DELETE at a positive acknowledged base.
        val operations = f.db.firebaseSyncDao().operations(f.uid)
        fun operation(kind: String, id: String) = operations.single { it.kind == kind && it.id == id }
        listOf("reels" to "R1", "memberships" to "R1", "notes" to "N1").forEach { (kind, id) ->
            val op = operation(kind, id)
            assertTrue("$kind/$id must be a DELETE", op.envelope.contains("\"kind\":\"DELETE\""))
            assertTrue("a DELETE must never use base revision 0", op.envelope.contains("\"baseRevision\":1"))
            assertEquals("the immutable request stays READY for the transport", "READY", op.state)
        }

        // Every representation now reads as gone, and a repeated delete is a settled no-op.
        val page = (f.router.libraryCategories("", true, null) as DataResult.Success).value
        assertEquals(0, page.reelCount)
        assertTrue(f.router.loadReel("R1") is DataResult.Failure)
        val before = operations.size
        val again = (f.router.libraryBatch("delete_reels", setOf("R1")) as DataResult.Success).value
        assertEquals(setOf("R1"), again.succeeded)
        assertEquals("a repeat must not enqueue a second deletion", before, f.db.firebaseSyncDao().operations(f.uid).size)
    }

    @Test fun privateReelMoveThenKeepDeleteCategoryThenMoveAgainSucceedsWithZeroCloudOperations() = runBlocking {
        // D4: private Reel move -> keep-delete category -> move again
        val f = fixture()
        f.seedCategory("A", "Alpha")
        f.seedCategory("B", "Beta")
        f.seedReel("R_priv", null, syncState = SyncStates.IMPORTED)

        // Move 1: into A
        val move1 = f.router.setCategory("R_priv", "A")
        assertTrue("first move succeeds", move1 is DataResult.Success)
        assertTrue("device-only move creates zero cloud operations", f.db.firebaseSyncDao().operations(f.uid).isEmpty())

        // Keep-delete category A
        val deleteA = f.router.deleteLibraryCategories(setOf("A"), deleteContents = false)
        assertTrue("keep-delete category A succeeds", deleteA is DataResult.Success)

        // Move 2: into B
        val move2 = f.router.setCategory("R_priv", "B")
        assertTrue("second move into B must succeed, not throw EXISTING_CONTENT_REQUIRES_REVIEW", move2 is DataResult.Success)
        assertTrue("subsequent move creates zero cloud operations", f.db.firebaseSyncDao().operations(f.uid).isEmpty())
    }

    @Test fun cloudReelMovedIntoCanonicalOnlyCategoryPersistsDeviceOnlyDraftWithoutEnqueuingRemoteOperation() = runBlocking {
        // D5: Moving into a canonical-only category must stay device-only (no cloud operation with missing parent)
        val f = fixture()
        f.seedCategory("PrivCat", "Private")
        f.seedReel("R_cloud", null, syncState = SyncStates.SYNCED)
        f.db.firebaseSyncDao().base(reelBase("R_cloud", f.uid))

        val move = f.router.setCategory("R_cloud", "PrivCat")
        assertTrue("move into canonical-only category succeeds", move is DataResult.Success)
        assertTrue("zero cloud operations enqueued for private destination",
            f.db.firebaseSyncDao().operations(f.uid).none { it.kind == "memberships" })

        val draft = f.db.firebaseSyncDao().draft(f.uid, "memberships", "R_cloud")
        assertNotNull("device-only draft persisted", draft)
        assertEquals("LOCAL_ONLY_COMPLETION", draft?.reason)

        // Moving back to null succeeds
        val moveOut = f.router.setCategory("R_cloud", null)
        assertTrue("move out of private category succeeds", moveOut is DataResult.Success)
    }

    @Test fun deleteContentsFailureDuringLaterStageRollsBackAllModifications() = runBlocking {
        // C11: Injected failure during category stage rolls back the entire deleteContents command
        val f = fixture()
        val lib = f.db.libraryDao()
        val sync = f.db.firebaseSyncDao()

        f.seedCategory("CatRollback", "RollbackCategory")
        f.seedReel("R_rb", "CatRollback")
        lib.insertAlias(ReelAliasEntity(f.uid, "hash-rb", "R_rb", AliasKinds.CANONICAL_URL, 1_000))
        lib.insertNote(NoteEntity("N_rb", "R_rb", f.uid, "Note body", 1_000, 1_000, null, SyncStates.SYNCED, 1))

        // Remote representations
        sync.base(categoryBase("CatRollback", f.uid, "RollbackCategory"))
        sync.base(reelBase("R_rb", f.uid))
        sync.base(membershipBase("R_rb", f.uid, "CatRollback"))
        sync.base(FirebaseBase(f.uid, "notes", "N_rb", 1, false, """{"reelId":"R_rb"}"""))

        // Snapshot initial state
        val initialReel = lib.reel(f.uid, "R_rb")
        val initialNote = lib.note(f.uid, "N_rb")
        val initialCategory = lib.category(f.uid, "CatRollback")
        val initialMembership = lib.membership(f.uid, "R_rb")
        val initialAliases = lib.aliasesOf(f.uid, "R_rb", 10)
        val initialTombstones = lib.tombstone(f.uid, EntityTypes.REEL, "R_rb")

        // Injected trigger: abort transaction when category tombstone is inserted
        f.db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_category_tombstone BEFORE INSERT ON tombstone " +
                "WHEN NEW.entityType = 'CATEGORY' BEGIN " +
                "SELECT RAISE(ABORT, 'INJECTED_ROLLBACK_FAILURE'); END;"
        )

        try {
            val result = f.router.deleteLibraryCategories(setOf("CatRollback"), deleteContents = true)
            assertTrue("the atomic command must return failure", result is DataResult.Failure)

            // Verify complete rollback across all tables with deep entity equality
            assertEquals("reel must not be deleted", initialReel, lib.reel(f.uid, "R_rb"))
            assertEquals("note must not be deleted", initialNote, lib.note(f.uid, "N_rb"))
            assertEquals("category must not be deleted", initialCategory, lib.category(f.uid, "CatRollback"))
            assertEquals("membership must remain identical", initialMembership, lib.membership(f.uid, "R_rb"))
            assertEquals("aliases must remain identical", initialAliases, lib.aliasesOf(f.uid, "R_rb", 10))
            assertNull("no note tombstone should exist", lib.tombstone(f.uid, EntityTypes.NOTE, "N_rb"))
            assertNull("no reel tombstone should exist", lib.tombstone(f.uid, EntityTypes.REEL, "R_rb"))
            assertNull("no category tombstone should exist", lib.tombstone(f.uid, EntityTypes.CATEGORY, "CatRollback"))
            assertTrue("no new cloud operations should be enqueued", sync.operations(f.uid).isEmpty())
        } finally {
            f.db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_category_tombstone")
        }
    }

    @Test fun privateReelDeleteDoesNotLeaveUndrainedMutationRow() = runBlocking {
        // D8: Deleting a private reel with no remote presence must drain its local pending_mutation row
        val f = fixture()
        f.seedReel("R_priv2", null, syncState = SyncStates.IMPORTED)
        val result = f.router.libraryBatch("delete_reels", setOf("R_priv2"))
        assertTrue(result is DataResult.Success)
        val pendingMutations = f.db.syncDao().pendingCountFor(f.uid, EntityTypes.REEL, "R_priv2")
        assertEquals("private reel delete must not leak undrained pending_mutation row", 0, pendingMutations)
    }

    @Test fun keepDeleteCategoryWithCloudSyncedCompletionEmitsCloudMembershipDetach() = runBlocking {
        val f = fixture()
        f.seedCategory("CatCloud", "CloudCategory")
        f.seedReel("R_comp", "CatCloud", syncState = SyncStates.SYNCED)
        f.db.completionDao().insert(CompletionRow(f.uid, "R_comp", "gen1", "https://example.com/r_comp", "COMMITTED", null, null, "R_comp"))
        f.db.firebaseSyncDao().base(FirebaseBase(f.uid, SyncWirePolicy.KNOWLEDGE, "R_comp", 1, false, "{}"))
        f.db.firebaseSyncDao().base(membershipBase("R_comp", f.uid, "CatCloud"))
        f.db.firebaseSyncDao().base(categoryBase("CatCloud", f.uid, "CloudCategory"))
        val contentBefore = f.db.libraryDao().reel(f.uid, "R_comp")

        assertTrue(f.router.deleteLibraryCategories(setOf("CatCloud"), deleteContents = false) is DataResult.Success)
        val detachOp = requireNotNull(f.db.firebaseSyncDao().operations(f.uid)
            .singleOrNull { it.kind == "memberships" && it.id == "R_comp" })
        val detachEnvelope = detachOp.envelope
        assertTrue(detachEnvelope.contains("\"categoryId\":null"))
        f.acknowledge(detachOp)
        assertEquals("one detach must not manufacture a duplicate", 1,
            f.db.firebaseSyncDao().operations(f.uid).count { it.kind == "memberships" && it.id == "R_comp" })
        assertEquals(detachEnvelope, f.db.firebaseSyncDao().operation(f.uid, detachOp.operationId)?.envelope)

        assertEquals("the settled detach must release the category", 1, f.store.reconcileMetadataDeletes())
        val categoryDelete = f.db.firebaseSyncDao().operations(f.uid).single { it.kind == "categories" }
        f.acknowledge(categoryDelete)
        assertTrue(requireNotNull(f.db.firebaseSyncDao().base(f.uid, "categories", "CatCloud")).deleted)
        assertNotNull(f.db.libraryDao().category(f.uid, "CatCloud")?.deletedAtMs)
        assertNull(f.db.libraryDao().membership(f.uid, "R_comp")?.categoryId)
        assertEquals("keep-Reels must not modify content", contentBefore, f.db.libraryDao().reel(f.uid, "R_comp"))
        assertNull(f.db.firebaseSyncDao().draft(f.uid, "categories", "CatCloud"))
        assertNull(f.db.firebaseSyncDao().unresolved(f.uid, "categories", "CatCloud"))
        assertEquals(0, f.store.reconcileMetadataDeletes())
        assertEquals(0, f.store.reconcileMemberships())
        assertEquals(0, f.db.firebaseSyncDao().pendingCount(f.uid))
    }

    @Test fun cloudReelWithPendingMoveMovedToPrivateCategorySucceedsWithoutConflict() = runBlocking {
        val f = fixture()
        f.seedCategory("PubA", "PublicA")
        f.seedCategory("PubB", "PublicB")
        f.seedCategory("PrivCat", "Private")
        f.seedReel("R_mv", "PubA", syncState = SyncStates.SYNCED)
        f.db.firebaseSyncDao().base(categoryBase("PubA", f.uid, "PublicA"))
        f.db.firebaseSyncDao().base(categoryBase("PubB", f.uid, "PublicB"))
        f.db.firebaseSyncDao().base(reelBase("R_mv", f.uid))
        f.db.firebaseSyncDao().base(membershipBase("R_mv", f.uid, "PubA"))

        assertTrue(f.router.setCategory("R_mv", "PubB") is DataResult.Success)
        val first = f.db.firebaseSyncDao().operations(f.uid).single()
        val firstEnvelope = first.envelope
        assertTrue(f.router.setCategory("R_mv", "PrivCat") is DataResult.Success)
        f.acknowledge(first)
        assertEquals(firstEnvelope, f.db.firebaseSyncDao().operation(f.uid, first.operationId)?.envelope)
        assertEquals("private intent must survive its public predecessor", "LOCAL_ONLY_COMPLETION",
            f.db.firebaseSyncDao().draft(f.uid, "memberships", "R_mv")?.reason)
        assertEquals("PrivCat", f.db.libraryDao().membership(f.uid, "R_mv")?.categoryId)
        assertEquals("private movement must not publish a category", 1, f.db.firebaseSyncDao().operations(f.uid).size)

        assertTrue(f.router.setCategory("R_mv", "PubA") is DataResult.Success)
        assertEquals(1, f.store.reconcileMemberships())
        val second = f.db.firebaseSyncDao().operations(f.uid).single { it.state == "READY" }
        val secondEnvelope = second.envelope
        assertTrue(secondEnvelope.contains("\"categoryId\":\"PubA\""))
        assertTrue(f.router.setCategory("R_mv", null) is DataResult.Success)
        f.acknowledge(second)
        assertEquals(secondEnvelope, f.db.firebaseSyncDao().operation(f.uid, second.operationId)?.envelope)
        assertEquals(1, f.store.reconcileMemberships())
        val third = f.db.firebaseSyncDao().operations(f.uid).single { it.state == "READY" }
        assertTrue(third.envelope.contains("\"categoryId\":null"))
        f.acknowledge(third)

        assertEquals(listOf(firstEnvelope, secondEnvelope, third.envelope), listOf(first, second, third).map {
            f.db.firebaseSyncDao().operation(f.uid, it.operationId)?.envelope
        })
        assertNull(f.db.libraryDao().membership(f.uid, "R_mv")?.categoryId)
        assertNull(f.db.firebaseSyncDao().draft(f.uid, "memberships", "R_mv"))
        assertNull(f.db.firebaseSyncDao().unresolved(f.uid, "memberships", "R_mv"))
        assertTrue(f.db.firebaseSyncDao().operations(f.uid).none { it.state == "CONFLICT" || it.state == "REVIEW_REQUIRED" })
        assertEquals(0, f.store.reconcileMetadataDeletes())
        assertEquals(0, f.store.reconcileMemberships())
        assertEquals(0, f.db.firebaseSyncDao().pendingCount(f.uid))
    }

    @Test fun categoryRenameAckDrainsPendingMutationAndUpdatesCanonicalRow() = runBlocking {
        val f = fixture()
        f.seedCategory("CatRename", "OldName")
        f.db.firebaseSyncDao().base(categoryBase("CatRename", f.uid, "OldName"))
        assertTrue(LocalWriteStore(f.db).renameCategory(f.uid, "rename-private", "CatRename", "PrivateName") is WriteResult.Applied)
        assertEquals(1, f.db.syncDao().pendingCountFor(f.uid, EntityTypes.CATEGORY, "CatRename"))

        f.store.edit("categories", "CatRename", buildJsonObject { put("name", "PrivateName") })
        val renameOp = requireNotNull(f.store.claim(System.currentTimeMillis()))
        val receiptJson = buildJsonObject {
            put("schemaVersion", 1)
            put("request", kotlinx.serialization.json.Json.parseToJsonElement(renameOp.envelope))
            put("status", "ACCEPTED")
            put("result", buildJsonObject {
                put("id", "CatRename"); put("uid", f.uid); put("schemaVersion", 1)
                put("revision", 2L); put("deleted", false)
                put("payload", buildJsonObject { put("name", "PrivateName") })
            })
        }
        f.store.receipt(renameOp, receiptJson)

        assertEquals("the matching local rename is acknowledged", 0,
            f.db.syncDao().pendingCountFor(f.uid, EntityTypes.CATEGORY, "CatRename"))
        assertEquals("PrivateName", f.db.libraryDao().category(f.uid, "CatRename")?.name)
        assertEquals(SyncStates.SYNCED, f.db.libraryDao().category(f.uid, "CatRename")?.syncState)
    }

    @Test fun olderCategoryRenameAckPreservesNewerPrivateRenameAndItsLedgerEntry() = runBlocking {
        val f = fixture()
        f.seedCategory("CatRename", "OldName")
        f.db.firebaseSyncDao().base(categoryBase("CatRename", f.uid, "OldName"))
        f.store.edit("categories", "CatRename", buildJsonObject { put("name", "CloudName") })
        val renameOp = requireNotNull(f.store.claim(System.currentTimeMillis()))
        assertTrue(LocalWriteStore(f.db).renameCategory(f.uid, "newer-private-rename", "CatRename", "PrivateName") is WriteResult.Applied)

        f.store.receipt(renameOp, buildJsonObject {
            put("schemaVersion", 1)
            put("request", kotlinx.serialization.json.Json.parseToJsonElement(renameOp.envelope))
            put("status", "ACCEPTED")
            put("result", buildJsonObject {
                put("id", "CatRename"); put("uid", f.uid); put("schemaVersion", 1)
                put("revision", 2L); put("deleted", false)
                put("payload", buildJsonObject { put("name", "CloudName") })
            })
        })

        val row = f.db.libraryDao().category(f.uid, "CatRename")
        assertEquals("an older cloud ACK must not replace the newer local name", "PrivateName", row?.name)
        assertEquals(SyncStates.PENDING, row?.syncState)
        assertEquals("the newer private rename must remain durable", 1,
            f.db.syncDao().pendingCountFor(f.uid, EntityTypes.CATEGORY, "CatRename"))
    }

    @Test fun privateReelMovedThenDeletedDoesNotLeaveUndrainedMutationRow() = runBlocking {
        // D8: Moving a private reel creates a membership draft; subsequently deleting the reel
        // must still drain the local pending_mutation row.
        val f = fixture()
        f.seedCategory("PrivCat", "Private")
        f.seedReel("R_priv_mv", null, syncState = SyncStates.IMPORTED)

        // Move private reel into private category (creates membership draft)
        val moveResult = f.router.setCategory("R_priv_mv", "PrivCat")
        assertTrue(moveResult is DataResult.Success)
        assertNotNull(f.db.firebaseSyncDao().draft(f.uid, "memberships", "R_priv_mv"))

        // Now delete the private reel
        val deleteResult = f.router.libraryBatch("delete_reels", setOf("R_priv_mv"))
        assertTrue(deleteResult is DataResult.Success)

        val pendingMutations = f.db.syncDao().pendingCountFor(f.uid, EntityTypes.REEL, "R_priv_mv")
        assertEquals("private reel moved then deleted must not leak undrained pending_mutation row", 0, pendingMutations)
    }

    // ------------------------------------------------------------------ X03: moved-out survivor

    @Test fun movedOutReelSurvivesSourceContentsDeletion() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha"); f.seedCategory("B", "Beta")
        f.seedReel("R1", "A")
        val contentBefore = requireNotNull(f.db.libraryDao().reel(f.uid, "R1"))
        assertTrue(f.router.setCategory("R1", "B") is DataResult.Success)
        assertEquals("B", (f.router.loadMembership("R1") as DataResult.Success).value)

        val result = (f.router.deleteLibraryCategories(setOf("A"), deleteContents = true)
            as DataResult.Success).value
        assertEquals(setOf("A"), result.succeeded)
        val lib = f.db.libraryDao()
        val after = requireNotNull(lib.reel(f.uid, "R1"))
        assertNull("a moved-out Reel must survive source contents deletion", after.deletedAtMs)
        assertEquals("its content must be byte-identical", contentBefore.metadataJson, after.metadataJson)
        assertEquals("its effective assignment stays at the destination", "B", lib.membership(f.uid, "R1")?.categoryId)
        assertNull("no Reel tombstone may be written", lib.tombstone(f.uid, EntityTypes.REEL, "R1"))
        assertTrue((f.router.libraryReels("B", "", true, null) as DataResult.Success).value.items.any { it.id == "R1" })
        assertNotNull(lib.category(f.uid, "A")?.deletedAtMs)
    }

    // ------------------------------------------------------------------ R14/X04: ordering + dead parent

    @Test fun reelDeleteAndSourceContentsDeleteInEitherOrderPreserveUnrelatedReels() = runBlocking {
        val first = fixture()
        first.seedCategory("A", "Alpha"); first.seedCategory("B", "Beta")
        first.seedReel("R1", "A"); first.seedReel("R2", "B")
        assertTrue(first.router.libraryBatch("delete_reels", setOf("R1")) is DataResult.Success)
        assertTrue(first.router.deleteLibraryCategories(setOf("A"), deleteContents = true) is DataResult.Success)
        val fl = first.db.libraryDao()
        assertNotNull("the deleted Reel settles as gone", fl.reel(first.uid, "R1")?.deletedAtMs)
        assertNull("an unrelated Reel outside the category is untouched", fl.reel(first.uid, "R2")?.deletedAtMs)
        assertEquals("B", fl.membership(first.uid, "R2")?.categoryId)

        val second = fixture()
        second.seedCategory("A", "Alpha"); second.seedCategory("B", "Beta")
        second.seedReel("R1", "A"); second.seedReel("R2", "B")
        assertTrue(second.router.deleteLibraryCategories(setOf("A"), deleteContents = true) is DataResult.Success)
        assertTrue(second.router.libraryBatch("delete_reels", setOf("R1")) is DataResult.Success)
        val sl = second.db.libraryDao()
        assertNotNull(sl.reel(second.uid, "R1")?.deletedAtMs)
        assertNull(sl.reel(second.uid, "R2")?.deletedAtMs)
        assertEquals("B", sl.membership(second.uid, "R2")?.categoryId)
    }

    @Test fun pendingMoveOutThenSourceContentsDeleteKeepsTheDestinationAssignment() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha"); f.seedCategory("B", "Beta")
        f.seedReel("R1", "A")
        f.db.firebaseSyncDao().base(categoryBase("A", f.uid, "Alpha"))
        f.db.firebaseSyncDao().base(categoryBase("B", f.uid, "Beta"))
        f.db.firebaseSyncDao().base(reelBase("R1", f.uid))
        f.db.firebaseSyncDao().base(membershipBase("R1", f.uid, "A"))
        assertTrue(f.router.setCategory("R1", "B") is DataResult.Success)
        assertTrue("the move is still pending", f.db.firebaseSyncDao().operations(f.uid).any { it.state == "READY" })

        assertTrue(f.router.deleteLibraryCategories(setOf("A"), deleteContents = true) is DataResult.Success)
        val lib = f.db.libraryDao()
        assertNull("R1 must remain live", lib.reel(f.uid, "R1")?.deletedAtMs)
        assertEquals("B", lib.membership(f.uid, "R1")?.categoryId)
        val move = f.db.firebaseSyncDao().operations(f.uid).first { it.kind == "memberships" && it.id == "R1" }
        assertTrue("the pending request must name the destination",
            move.envelope.contains("\"categoryId\":\"B\""))
        assertFalse("a pending request must never keep the deleted source",
            move.envelope.contains("\"categoryId\":\"A\""))
    }

    @Test fun moveIntoCategoryThenContentsDeleteTerminatesReelAndRefusesLaterMove() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha"); f.seedCategory("B", "Beta")
        f.seedReel("R1", "B")
        assertTrue(f.router.setCategory("R1", "A") is DataResult.Success)
        assertTrue(f.router.deleteLibraryCategories(setOf("A"), deleteContents = true) is DataResult.Success)
        val lib = f.db.libraryDao()
        assertNotNull("the Reel moved into the deleted category is terminated", lib.reel(f.uid, "R1")?.deletedAtMs)
        assertNotNull(lib.membership(f.uid, "R1")?.deletedAtMs)
        assertTrue("a later move must not resurrect it", f.router.setCategory("R1", "B") is DataResult.Failure)
        assertTrue(f.router.libraryReels("A", "", true, null) is DataResult.Failure)
    }

    // ------------------------------------------------------------------ C06: empty multi keep-delete

    @Test fun keepDeleteTwoGenuinelyEmptyCanonicalCategoriesSettlesBoth() = runBlocking {
        val f = fixture()
        f.seedCategory("A", "Alpha"); f.seedCategory("B", "Beta")
        val result = (f.router.deleteLibraryCategories(setOf("A", "B"), deleteContents = false)
            as DataResult.Success).value
        assertEquals(setOf("A", "B"), result.succeeded)
        val lib = f.db.libraryDao()
        listOf("A", "B").forEach { id ->
            assertNotNull(lib.category(f.uid, id)?.deletedAtMs)
            assertNotNull(lib.tombstone(f.uid, EntityTypes.CATEGORY, id))
        }
        assertTrue("nothing may be enqueued for a cloud-never-held category",
            f.db.firebaseSyncDao().operations(f.uid).isEmpty())
        assertEquals(0, (f.router.libraryCategories("", true, null) as DataResult.Success).value.items.count { it.id == "A" || it.id == "B" })
    }

    // ------------------------------------------------------------------ C08/C15: atomic multi-category rollback

    @Test fun multiCategoryContentsDeleteRollsBackEveryCategoryWhenIdentityStageFails() = runBlocking {
        val f = fixture()
        val lib = f.db.libraryDao()
        f.seedCategory("A", "Alpha"); f.seedCategory("B", "Beta")
        f.seedReel("R1", "A"); f.seedReel("R2", "B")
        lib.insertNote(NoteEntity("N1", "R1", f.uid, "One", 1_000, 1_000, null, SyncStates.SYNCED, 1))
        lib.insertNote(NoteEntity("N2", "R2", f.uid, "Two", 1_000, 1_000, null, SyncStates.SYNCED, 1))
        lib.insertAlias(ReelAliasEntity(f.uid, "hash-1", "R1", AliasKinds.CANONICAL_URL, 1_000))
        suspend fun snapshot() = listOf(
            lib.reel(f.uid, "R1"), lib.reel(f.uid, "R2"), lib.note(f.uid, "N1"), lib.note(f.uid, "N2"),
            lib.category(f.uid, "A"), lib.category(f.uid, "B"),
            lib.membership(f.uid, "R1"), lib.membership(f.uid, "R2"), lib.aliasesOf(f.uid, "R1", 10)
        )
        val before = snapshot()

        // Identity stage fails only after the content stage has tombstoned both categories' Reels.
        f.db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_multi_category BEFORE INSERT ON tombstone " +
                "WHEN NEW.entityType = 'CATEGORY' BEGIN " +
                "SELECT RAISE(ABORT, 'INJECTED_ROLLBACK_FAILURE'); END;"
        )
        try {
            val result = f.router.deleteLibraryCategories(setOf("A", "B"), deleteContents = true)
            assertTrue("a multi-category contents delete must be atomic", result is DataResult.Failure)
            assertEquals("every record must be restored", before, snapshot())
            assertNull(lib.tombstone(f.uid, EntityTypes.REEL, "R1"))
            assertNull(lib.tombstone(f.uid, EntityTypes.REEL, "R2"))
            assertNull(lib.tombstone(f.uid, EntityTypes.NOTE, "N1"))
            assertNull(lib.tombstone(f.uid, EntityTypes.NOTE, "N2"))
            assertNull(lib.tombstone(f.uid, EntityTypes.CATEGORY, "A"))
            assertNull(lib.tombstone(f.uid, EntityTypes.CATEGORY, "B"))
            assertTrue("no new cloud work may survive the rollback", f.db.firebaseSyncDao().operations(f.uid).isEmpty())
        } finally {
            f.db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_multi_category")
        }
    }

    @Test fun contentsDeleteRollsBackWhenALaterReelFailsAtItsTombstone() = runBlocking {
        val f = fixture()
        val lib = f.db.libraryDao()
        f.seedCategory("A", "Alpha")
        f.seedReel("R1", "A"); f.seedReel("R2", "A")
        val before = listOf(lib.reel(f.uid, "R1"), lib.reel(f.uid, "R2"),
            lib.membership(f.uid, "R1"), lib.membership(f.uid, "R2"))

        // `liveReels` is ordered (createdAtMs, id): R1 is tombstoned first, then R2 fails.
        f.db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_second_reel BEFORE INSERT ON tombstone " +
                "WHEN NEW.entityType = 'REEL' AND NEW.entityId = 'R2' BEGIN " +
                "SELECT RAISE(ABORT, 'INJECTED_ROLLBACK_FAILURE'); END;"
        )
        try {
            val result = f.router.deleteLibraryCategories(setOf("A"), deleteContents = true)
            assertTrue("a protected/conflicted member must roll the whole command back", result is DataResult.Failure)
            assertEquals(before, listOf(lib.reel(f.uid, "R1"), lib.reel(f.uid, "R2"),
                lib.membership(f.uid, "R1"), lib.membership(f.uid, "R2")))
            assertNull(lib.category(f.uid, "A")?.deletedAtMs)
            assertTrue(f.db.firebaseSyncDao().operations(f.uid).isEmpty())
        } finally {
            f.db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_second_reel")
        }
    }

    // ------------------------------------------------------------------ C11: complete rollback oracle

    @Test fun contentsDeleteRollbackPreservesPreexistingWorkLedgerBasesAndGenerations() = runBlocking {
        val f = fixture()
        val lib = f.db.libraryDao()
        val sync = f.db.firebaseSyncDao()

        f.seedCategory("CatRollback", "RollbackCategory")
        f.seedReel("R_rb", "CatRollback")
        sync.base(categoryBase("CatRollback", f.uid, "RollbackCategory"))
        sync.base(reelBase("R_rb", f.uid))
        sync.base(membershipBase("R_rb", f.uid, "CatRollback"))

        // Preexisting outbound work on an unrelated identity.
        f.seedCategory("CatPre", "Preexisting"); sync.base(categoryBase("CatPre", f.uid, "Preexisting"))
        f.store.edit("categories", "CatPre", buildJsonObject { put("name", "QueuedName") })
        val ledger = LocalWriteStore(f.db).renameCategory(f.uid, "pre-ledger", "CatPre", "PrivateName")
        assertTrue(ledger is WriteResult.Applied)
        val ledgerId = (ledger as WriteResult.Applied).mutationId

        val initialBases = sync.readBases(f.uid)
        val initialDrafts = sync.readDrafts(f.uid)
        val initialOperations = sync.operations(f.uid)
        val initialMutation = f.db.syncDao().mutation(f.uid, ledgerId)
        val initialSession = sync.session(f.uid)
        val initialPreRow = lib.category(f.uid, "CatPre")
        assertTrue(initialOperations.isNotEmpty())
        assertNotNull(initialMutation)

        f.db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_oracle BEFORE INSERT ON tombstone " +
                "WHEN NEW.entityType = 'CATEGORY' AND NEW.entityId = 'CatRollback' BEGIN " +
                "SELECT RAISE(ABORT, 'INJECTED_ROLLBACK_FAILURE'); END;"
        )
        try {
            assertTrue(f.router.deleteLibraryCategories(setOf("CatRollback"), deleteContents = true) is DataResult.Failure)
            assertEquals("bases/drafts must be byte-identical", initialBases, sync.readBases(f.uid))
            assertEquals(initialBases, sync.readBases(f.uid))
            assertEquals("draft generations must be unchanged", initialDrafts, sync.readDrafts(f.uid))
            assertEquals("preexisting outbound operations must survive", initialOperations, sync.operations(f.uid))
            assertEquals("the pending ledger row must survive", initialMutation, f.db.syncDao().mutation(f.uid, ledgerId))
            assertEquals("the owner generation row must be unchanged", initialSession, sync.session(f.uid))
            assertEquals("preexisting canonical work must be unchanged", initialPreRow, lib.category(f.uid, "CatPre"))
            assertEquals(1, f.db.syncDao().pendingCountFor(f.uid, EntityTypes.CATEGORY, "CatPre"))
            assertEquals(1, f.db.syncDao().pendingCount(f.uid))
            assertNull(lib.category(f.uid, "CatRollback")?.deletedAtMs)
            assertNull(lib.reel(f.uid, "R_rb")?.deletedAtMs)
            assertNull(lib.tombstone(f.uid, EntityTypes.CATEGORY, "CatRollback"))
        } finally {
            f.db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_oracle")
        }
    }

    // ------------------------------------------------------------------ D6-E: canonical-only rename ledger fence

    @Test fun canonicalOnlyCategoryRenameAckSettlesTheMatchingLedgerWithoutFabricatingARow() = runBlocking {
        val f = fixture()
        // The cloud holds the identity; this device has no canonical category row, only a ledger.
        f.db.firebaseSyncDao().base(categoryBase("Dual", f.uid, "CloudName"))
        f.db.syncDao().insertMutation(PendingMutationEntity(
            mutationId = "pre-old", userId = f.uid, entityType = EntityTypes.CATEGORY, entityId = "Dual",
            op = MutationOps.UPDATE, payloadJson = """{"rev":2,"name":"CloudName"}""", baseVersion = 1,
            createdAtMs = 1_000
        ))
        f.db.syncDao().insertMutation(PendingMutationEntity(
            mutationId = "pre-new", userId = f.uid, entityType = EntityTypes.CATEGORY, entityId = "Dual",
            op = MutationOps.UPDATE, payloadJson = """{"rev":3,"name":"PrivateName"}""", baseVersion = 1,
            createdAtMs = 2_000
        ))

        val op = f.store.edit("categories", "Dual", buildJsonObject { put("name", "CloudName") })
        val claimed = requireNotNull(f.db.firebaseSyncDao().operation(f.uid, op))
        f.acknowledge(claimed)

        assertNull("the acknowledged intent must settle its own ledger row", f.db.syncDao().mutation(f.uid, "pre-old"))
        assertNotNull("a newer private intent must survive", f.db.syncDao().mutation(f.uid, "pre-new"))
        assertEquals(1, f.db.syncDao().pendingCountFor(f.uid, EntityTypes.CATEGORY, "Dual"))
        assertNull("no canonical identity may be fabricated", f.db.libraryDao().category(f.uid, "Dual"))
    }
}
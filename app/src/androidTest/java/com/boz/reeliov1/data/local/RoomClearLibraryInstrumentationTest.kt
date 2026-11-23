package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.sync.SyncRuntime
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Clear data through the production router against an isolated Room database (spec: "Clear deletes the library on every device"). */
@RunWith(AndroidJUnit4::class)
class RoomClearLibraryInstrumentationTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private class GuardedRuntime(private val active: LocalSessionAdmission.Session) : SyncRuntime {
        override val session: StateFlow<LocalSessionAdmission.Session?> = MutableStateFlow(active)
        override suspend fun <T> access(s: LocalSessionAdmission.Session, block: suspend () -> T): T = s.store.guarded { block() }
        override fun schedule(s: LocalSessionAdmission.Session, periodic: Boolean) = Unit
        override suspend fun start(): LocalSessionAdmission.Session = active
        override suspend fun foreground(started: Boolean) = Unit
        override suspend fun deactivate() = Unit
    }

    private class Fixture(val db: ReelioDatabase, val uid: String, val router: FirebaseLibraryRouter)

    private suspend fun fixture(): Fixture {
        val db = ReelioDatabase.createCloud(app, File(app.cacheDir, "clear-${UUID.randomUUID()}.db").absolutePath)
        val uid = "owner-${UUID.randomUUID()}"
        val generation = UUID.randomUUID().toString()
        val store = FirebaseSyncStore(db, uid, generation)
        store.activate()
        return Fixture(db, uid, FirebaseLibraryRouter(GuardedRuntime(LocalSessionAdmission.Session(uid, generation, store, db))))
    }

    private fun reel(id: String, uid: String) = ReelEntity(
        id, uid, "YOUTUBE", id, null, "video", "https://example.com/$id", null,
        """{"title":"Saved $id","creator":"Creator"}""", """{"thumbnail":null,"video":null}""", "null",
        """{"status":"completed","version":1}""", 1, 1, 1_000, 1_000, null, SyncStates.SYNCED, 0, 0)

    private suspend fun Fixture.seed(reels: Int, categories: Int) {
        val lib = db.libraryDao()
        repeat(categories) { lib.insertCategory(CategoryEntity("C$it", uid, "Cat $it", 1_000, 1_000, null, SyncStates.SYNCED, 0, 1)) }
        repeat(reels) { i ->
            lib.insertReel(reel("R$i", uid))
            lib.upsertMembership(MembershipEntity("R$i", uid, "C${i % categories}", 1_000, null, SyncStates.SYNCED))
            lib.insertNote(NoteEntity("N$i", "R$i", uid, "note $i", 1_000, 1_000, null, SyncStates.SYNCED, 0, 1))
        }
    }

    @Test fun clearTombstonesEverythingInBatchesAndASecondRunIsANoOp() = runBlocking {
        val f = fixture()
        f.seed(reels = 250, categories = 3)

        val first = (f.router.clearLibrary() as DataResult.Success).value
        assertEquals(250, first.deletedReels)
        assertEquals(3, first.deletedCategories)
        assertEquals(0, first.remaining)

        val lib = f.db.libraryDao()
        assertTrue("no live reel may remain", lib.liveReels(f.uid, 501).isEmpty())
        assertTrue("no live category may remain", lib.liveCategories(f.uid, 501).isEmpty())
        repeat(250) { i ->
            assertNotNull("reel R$i needs a tombstone", lib.tombstone(f.uid, EntityTypes.REEL, "R$i"))
            assertNotNull("note N$i needs a tombstone", lib.tombstone(f.uid, EntityTypes.NOTE, "N$i"))
        }
        repeat(3) { assertNotNull(lib.tombstone(f.uid, EntityTypes.CATEGORY, "C$it")) }
        assertTrue("categories load as gone", f.router.loadCategory("C0") is DataResult.Failure)

        val second = (f.router.clearLibrary() as DataResult.Success).value
        assertEquals(0, second.deletedReels)
        assertEquals(0, second.deletedCategories)
        assertEquals(0, second.remaining)
    }

    @Test fun clearingAnEmptyLibrarySucceeds() = runBlocking {
        val f = fixture()
        val outcome = (f.router.clearLibrary() as DataResult.Success).value
        assertEquals(FirebaseLibraryRouter.ClearOutcome(0, 0, 0), outcome)
    }
}

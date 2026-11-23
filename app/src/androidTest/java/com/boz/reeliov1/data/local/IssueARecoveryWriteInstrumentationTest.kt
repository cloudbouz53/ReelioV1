package com.boz.reeliov1.data.local

import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IssueARecoveryWriteInstrumentationTest : RoomTestBase() {
    private fun generation(db: ReelioDatabase, owner: String, id: String): Long? =
        db.openHelper.readableDatabase.query("SELECT localGeneration FROM recovery_component WHERE userId=? AND componentType='NOTE' AND componentId=?", arrayOf(owner, id)).use {
            if (it.moveToFirst()) it.getLong(0) else null
        }

    @Test fun queueRejectionAndReplayDoNotChangeContentOrGeneration() = runBlocking {
        val db = memoryDb(); val s = store(db, cap = 2); val lib = db.libraryDao()
        assertTrue(s.saveReel(U1, "reel", reel("r")) is WriteResult.Applied)
        assertTrue(s.addNote(U1, "note", note("n", "r")) is WriteResult.Applied)
        val before = lib.note(U1, "n")!!; val gen = generation(db, U1, "n")
        assertNotNull(gen)
        assertTrue(s.addNote(U1, "note", note("n", "r")) is WriteResult.AlreadyApplied)
        assertEquals(WriteResult.Rejected(RejectReason.QUEUE_FULL), s.editNote(U1, "edit", "n", "changed"))
        assertEquals(before, lib.note(U1, "n")); assertEquals(gen, generation(db, U1, "n"))
        assertEquals(2, db.syncDao().pendingCount(U1))
    }

    @Test fun generationFailureRollsBackRealContentAndOutboxForOwner() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        assertTrue(s.saveReel(U1, "r1", reel("r1")) is WriteResult.Applied)
        assertTrue(s.addNote(U1, "n1", note("shared", "r1")) is WriteResult.Applied)
        assertTrue(s.saveReel(U2, "r2", reel("r2")) is WriteResult.Applied)
        assertTrue(s.addNote(U2, "n2", note("other", "r2")) is WriteResult.Applied)
        val before1 = lib.note(U1, "shared")!!; val before2 = lib.note(U2, "other")!!
        val gen1 = generation(db, U1, "shared"); val gen2 = generation(db, U2, "other")
        val count = db.syncDao().pendingCount(U1)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_generation BEFORE UPDATE ON recovery_component WHEN NEW.userId='user-1' AND NEW.componentType='NOTE' BEGIN SELECT RAISE(ABORT, 'injected generation failure'); END")
        try {
            s.editNote(U1, "failed-edit", "shared", "changed")
            fail("generation trigger must abort the write")
        } catch (expected: SQLiteException) {
            assertTrue(expected.message.orEmpty().contains("injected generation failure"))
        }
        assertEquals(before1, lib.note(U1, "shared")); assertEquals(gen1, generation(db, U1, "shared"))
        assertEquals(count, db.syncDao().pendingCount(U1))
        assertEquals(before2, lib.note(U2, "other")); assertEquals(gen2, generation(db, U2, "other"))
        assertTrue(s.editNote(U2, "edit-other", "other", "other changed") is WriteResult.Applied)
        assertEquals(gen2!! + 1, generation(db, U2, "other"))
        assertEquals(before1, lib.note(U1, "shared")); assertEquals(gen1, generation(db, U1, "shared"))
    }
}

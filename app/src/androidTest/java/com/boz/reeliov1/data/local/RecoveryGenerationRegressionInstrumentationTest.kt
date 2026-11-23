package com.boz.reeliov1.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecoveryGenerationRegressionInstrumentationTest : RoomTestBase() {
    @Test fun unchangedContentStillAdvancesGenerationWhenRevisionChanges() = runBlocking {
        val db = memoryDb(); val store = store(db)
        fun generation(type: String, id: String): Long = db.openHelper.readableDatabase.query(
            "SELECT localGeneration FROM recovery_component WHERE userId=? AND componentType=? AND componentId=?",
            arrayOf(U1, type, id)
        ).use { check(it.moveToFirst()); it.getLong(0) }
        store.saveReel(U1, "create-reel", reel("r"))
        store.addNote(U1, "create-note", note("n", "r"))
        store.updateReel(U1, "same-reel", "r") { it }
        store.editNote(U1, "same-note", "n", db.libraryDao().note(U1, "n")!!.text)
        assertEquals(2L, generation(EntityTypes.REEL, "r"))
        assertEquals(2L, generation(EntityTypes.NOTE, "n"))
        store.updateReel(U1, "same-reel", "r") { it }
        store.editNote(U1, "same-note", "n", db.libraryDao().note(U1, "n")!!.text)
        assertEquals(2L, generation(EntityTypes.REEL, "r"))
        assertEquals(2L, generation(EntityTypes.NOTE, "n"))
    }
}

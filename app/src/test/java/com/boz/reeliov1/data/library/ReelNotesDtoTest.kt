package com.boz.reeliov1.data.library

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Legacy reel files still reach Room through the importer, so the DTO round trip must keep working. */
class ReelNotesDtoTest {
    private val fixture: String get() = javaClass.classLoader!!.getResource("reel-response.json")!!.readText()
    private val noteId = "11111111-1111-4111-8111-111111111111"

    @Test fun reelWithoutNotesParsesAsEmptyAndNotesRoundTripThroughDto() {
        val legacy = ReelDto(JSONObject(fixture)).toModel()
        assertEquals(emptyList<ReelNote>(), legacy.notes)
        val withNotes = legacy.copy(notes = listOf(ReelNote(noteId, "ملاحظة\nline", "a", "b")))
        val json = ReelDto.fromModel(withNotes).put("revision", 1).put("created_at", "x").put("updated_at", "y")
        assertEquals(withNotes.notes[0].copy(createdAt = "a"), ReelDto(json).toModel().notes[0])
    }
}

package com.boz.reeliov1.data.local

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MetadataLibraryProjectionTest {
    private fun base(kind: String = "reels", id: String = "r", payload: String = """{"title":"User title","originalUrl":"https://example.com/reel","platform":"youtube"}""", uid: String = "a", deleted: Boolean = false) =
        FirebaseBase(uid, kind, id, if (deleted) 2 else 1, deleted, payload)

    private fun reel(uid: String = "a") = ReelEntity("r", uid, "YOUTUBE", "r", null, "video",
        "https://example.com/reel", null, """{"ai":"private output"}""", """{"local":"private reference"}""",
        """{"text":"private transcript"}""", """{"private":"processing"}""", 1, 1, 1, 1, null, SyncStates.IMPORTED, 0, 0)

    @Test fun secondDeviceHasMetadataAndExplicitMissingContent() {
        val rows = listOf(base(), base("categories", "c", """{"name":"User category"}"""),
            base("notes", "n", """{"reelId":"r"}"""), base("memberships", "r", """{"reelId":"r","categoryId":"c"}"""))
        val result = MetadataLibraryProjection.project("a", rows, emptyList())
        assertEquals(setOf("categories", "reels", "notes", "memberships"), result.map { it.kind }.toSet())
        val r = result.single { it.kind == "reels" }
        assertEquals("r", r.id)
        assertEquals(JsonPrimitive("User title"), r.payload["title"])
        assertEquals(DeviceContent.UnavailableOnThisDevice, r.local!!.transcript)
        assertEquals(DeviceContent.UnavailableOnThisDevice, r.local.metadata)
        assertEquals(DeviceContent.UnavailableOnThisDevice, r.local.processing)
        assertEquals(DeviceContent.UnavailableOnThisDevice, r.local.media)
        assertEquals(DeviceContent.UnavailableOnThisDevice, result.single { it.kind == "notes" }.noteBody)
        assertEquals(JsonPrimitive("c"), result.single { it.kind == "memberships" }.payload["categoryId"])
    }

    @Test fun remoteUpdatePreservesLocalOnlyColumnsAndAliasesWithoutWriting() {
        val local = reel()
        val alias = ReelAliasEntity("a", "hash", "r", AliasKinds.KNOWN_ALIAS, 1)
        val result = MetadataLibraryProjection.project("a", listOf(base().copy(revision = 7)), emptyList(), listOf(local),
            aliases = listOf(alias)).single()
        assertEquals(7L, result.revision)
        assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement(local.transcriptJson)), result.local!!.transcript)
        assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement(local.metadataJson)), result.local.metadata)
        assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement(local.processingJson)), result.local.processing)
        assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement(local.mediaJson)), result.local.media)
        assertEquals(listOf(alias), result.local.aliases)
        assertEquals(SyncStates.IMPORTED, local.syncState)
        assertFalse(result.payload.toString().contains("private"))
    }

    @Test fun foreignUidCannotSupplyMetadataBodiesOrAliasesEvenForSameIds() {
        val note = NoteEntity("n", "r", "b", "secret", 1, 1, null, SyncStates.SYNCED, 1)
        val result = MetadataLibraryProjection.project("a", listOf(base(), base(uid = "b"),
            base("notes", "n", """{"reelId":"r"}""")), emptyList(), listOf(reel("b")), listOf(note),
            listOf(ReelAliasEntity("b", "hash", "r", AliasKinds.KNOWN_ALIAS, 1)))
        assertEquals(2, result.size)
        assertEquals(DeviceContent.UnavailableOnThisDevice, result.single { it.kind == "notes" }.noteBody)
        assertEquals(DeviceContent.UnavailableOnThisDevice, result.single { it.kind == "reels" }.local!!.transcript)
        assertTrue(result.single { it.kind == "reels" }.local!!.aliases.isEmpty())
    }

    @Test fun pendingOverlayAndDeleteRemainVisibleInsteadOfRemoteBase() {
        val draft = FirebaseDraft("a", "categories", "c", 2, false, """{"name":"Local edit"}""", 1, "REVIEW_REQUIRED")
        val remote = base("categories", "c", """{"name":"Remote"}""")
        val result = MetadataLibraryProjection.project("a", listOf(remote), listOf(draft)).single()
        assertEquals(JsonPrimitive("Local edit"), result.payload["name"])
        assertEquals("REVIEW_REQUIRED", result.pendingReason)
        assertTrue(MetadataLibraryProjection.project("a", listOf(remote), listOf(draft.copy(deleted = true, payload = "{}"))).isEmpty())
        assertTrue(MetadataLibraryProjection.project("a", listOf(remote.copy(deleted = true, payload = "{}")), emptyList()).isEmpty())
    }

    @Test fun confirmedTombstoneHidesLiveDraftOverlay() {
        // D1: A confirmed metadata tombstone dominates a live draft overlay
        val remote = base("categories", "c", payload = "{}", deleted = true)
        val draft = FirebaseDraft("a", "categories", "c", 2, false, """{"name":"Local edit"}""", 1, "REVIEW_REQUIRED")
        val result = MetadataLibraryProjection.project("a", listOf(remote), listOf(draft))
        assertTrue(result.isEmpty())
    }

    @Test fun localOnlyImportsNeverBecomeMetadataAndWrongParentDoesNotSupplyNoteBody() {
        assertTrue(MetadataLibraryProjection.project("a", emptyList(), emptyList(), listOf(reel())).isEmpty())
        val note = NoteEntity("n", "other", "a", "private", 1, 1, null, SyncStates.IMPORTED, 0)
        val row = base("notes", "n", """{"reelId":"r"}""")
        assertEquals(DeviceContent.UnavailableOnThisDevice,
            MetadataLibraryProjection.project("a", listOf(row), emptyList(), notes = listOf(note)).single().noteBody)
        assertEquals(DeviceContent.StoredLocally("private"),
            MetadataLibraryProjection.project("a", listOf(row), emptyList(), notes = listOf(note.copy(reelId = "r"))).single().noteBody)
    }

    @Test fun nullAndMalformedLocalContentAreNotFabricated() {
        val local = reel().copy(transcriptJson = "null")
        assertEquals(DeviceContent.UnavailableOnThisDevice,
            MetadataLibraryProjection.project("a", listOf(base()), emptyList(), listOf(local)).single().local!!.transcript)
        assertThrows(IllegalArgumentException::class.java) {
            MetadataLibraryProjection.project("a", listOf(base()), emptyList(), listOf(local.copy(mediaJson = "invalid")))
        }
    }
}

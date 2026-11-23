package com.boz.reeliov1.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One identity definition for reads, guards, mutations and counts (DI-01).
 *
 * The reported category defect started with two different answers to "does this category exist?":
 * the list merged canonical Room rows, while `record(...)` only accepted protocol projections. These
 * tests pin the single answer, including which representation wins when they disagree.
 */
class FirebaseLibraryStateTest {
    private val owner = "owner-1"
    private val other = "owner-2"

    private fun base(kind: String, id: String, deleted: Boolean = false, payload: String = "{}", uid: String = owner) =
        FirebaseBase(uid, kind, id, if (deleted) 2 else 1, deleted, payload)

    private fun draft(kind: String, id: String, deleted: Boolean = false, payload: String = "{}", uid: String = owner) =
        FirebaseDraft(uid, kind, id, 1, deleted, payload, 0, FirebaseSyncStore.QUEUED)

    private fun category(id: String, name: String, uid: String = owner, deleted: Boolean = false) =
        CategoryEntity(id, uid, name, 1, 1, if (deleted) 1L else null, SyncStates.SYNCED, 0, 1)

    private fun reel(id: String, uid: String = owner, deleted: Boolean = false) = ReelEntity(
        id, uid, "YOUTUBE", id, null, "video", "https://example.com/$id", null,
        """{"title":"Saved"}""", """{"thumbnail":null,"video":null}""", "null",
        """{"status":"completed","version":1}""", 1, 1, 1L, 1L, if (deleted) 1L else null,
        SyncStates.SYNCED, 0, 0
    )

    private fun membership(reelId: String, categoryId: String?, uid: String = owner, deleted: Boolean = false) =
        MembershipEntity(reelId, uid, categoryId, 1, if (deleted) 1L else null, SyncStates.SYNCED)

    // ------------------------------------------------------------------ categories

    @Test fun `a canonical-only category is a live identity`() {
        val state = FirebaseLibraryState.category(
            "A", owner, emptyList(), emptyList(), category("A", "Alpha"), tombstoned = false
        )
        assertEquals(FirebaseLibraryState.State.LIVE, state.state)
        assertEquals("Alpha", state.name)
    }

    @Test fun `a projected live category is live`() {
        val state = FirebaseLibraryState.category(
            "A", owner, listOf(base("categories", "A", payload = """{"name":"Alpha"}""")), emptyList(), null, false
        )
        assertEquals(FirebaseLibraryState.State.LIVE, state.state)
        assertEquals("Alpha", state.name)
    }

    @Test fun `a canonical tombstone dominates a live projection`() {
        // C2: the metadata projection disappeared on delete while the canonical row kept the merged
        // list showing an empty category; the tombstone is the durable fact.
        val state = FirebaseLibraryState.category(
            "A", owner,
            listOf(base("categories", "A", payload = """{"name":"Alpha"}""")), emptyList(),
            category("A", "Alpha", deleted = true), tombstoned = true
        )
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
    }

    @Test fun `a projected tombstone dominates a live canonical row`() {
        val state = FirebaseLibraryState.category(
            "A", owner,
            listOf(base("categories", "A")), listOf(draft("categories", "A", deleted = true)),
            category("A", "Alpha"), tombstoned = false
        )
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
    }

    @Test fun `a missing category is not a live identity`() {
        val state = FirebaseLibraryState.category("A", owner, emptyList(), emptyList(), null, tombstoned = false)
        assertEquals(FirebaseLibraryState.State.MISSING, state.state)
    }

    @Test fun `a foreign owner canonical category does not make this owner's category live`() {
        val state = FirebaseLibraryState.category(
            "A", owner, emptyList(), emptyList(), category("A", "Alpha", uid = other), tombstoned = false
        )
        assertEquals(FirebaseLibraryState.State.MISSING, state.state)
    }

    @Test fun `a foreign owner projection does not make this owner's category live`() {
        val state = FirebaseLibraryState.category(
            "A", owner, listOf(base("categories", "A", payload = """{"name":"Alpha"}""", uid = other)),
            emptyList(), null, tombstoned = false
        )
        assertEquals(FirebaseLibraryState.State.MISSING, state.state)
    }

    @Test fun `a pending live draft wins the name over the acknowledged base`() {
        val state = FirebaseLibraryState.category(
            "A", owner,
            listOf(base("categories", "A", payload = """{"name":"Alpha"}""")),
            listOf(draft("categories", "A", payload = """{"name":"Renamed"}""")),
            null, tombstoned = false
        )
        assertEquals(FirebaseLibraryState.State.LIVE, state.state)
        assertEquals("Renamed", state.name)
    }

    @Test fun `a confirmed metadata category tombstone dominates a live review or successor draft`() {
        // D1: a deleted base + live draft must resolve to DELETED, not LIVE
        val state = FirebaseLibraryState.category(
            "A", owner,
            listOf(base("categories", "A", deleted = true)),
            listOf(draft("categories", "A", deleted = false, payload = """{"name":"RenamedLocally"}""")),
            null, tombstoned = false
        )
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
    }

    @Test fun `a projected name wins over an older canonical category name`() {
        // D6: canonical category name must not mask projected name
        val state = FirebaseLibraryState.category(
            "A", owner,
            listOf(base("categories", "A", payload = """{"name":"RenamedInCloud"}""")),
            emptyList(),
            category("A", "OldCanonicalName"),
            tombstoned = false
        )
        assertEquals(FirebaseLibraryState.State.LIVE, state.state)
        assertEquals("RenamedInCloud", state.name)
    }

    // ------------------------------------------------------------------ memberships

    @Test fun `an explicit null projection wins over a canonical assignment`() {
        val state = FirebaseLibraryState.membership(
            "R1", owner,
            listOf(base("memberships", "R1", payload = """{"reelId":"R1","categoryId":null}""")),
            emptyList(), membership("R1", "A")
        )
        assertEquals(FirebaseLibraryState.State.LIVE, state.state)
        assertNull(state.categoryId)
        assertTrue(state.projected)
    }

    @Test fun `a projected membership tombstone prevents canonical fallback`() {
        val state = FirebaseLibraryState.membership(
            "R1", owner,
            listOf(base("memberships", "R1", payload = """{"reelId":"R1","categoryId":"A"}""")),
            listOf(draft("memberships", "R1", deleted = true)),
            membership("R1", "A")
        )
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
        assertNull(state.categoryId)
    }

    @Test fun `a confirmed metadata membership tombstone dominates a live review or successor draft`() {
        // D1: deleted base membership + live review/successor draft must resolve to DELETED
        val state = FirebaseLibraryState.membership(
            "R1", owner,
            listOf(base("memberships", "R1", deleted = true)),
            listOf(draft("memberships", "R1", deleted = false, payload = """{"reelId":"R1","categoryId":"A"}""")),
            membership("R1", "A")
        )
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
        assertNull(state.categoryId)
    }

    @Test fun `a missing projection falls back to the canonical membership`() {
        val state = FirebaseLibraryState.membership("R1", owner, emptyList(), emptyList(), membership("R1", "A"))
        assertEquals(FirebaseLibraryState.State.LIVE, state.state)
        assertEquals("A", state.categoryId)
    }

    @Test fun `a deleted canonical membership is deleted, not missing`() {
        val state = FirebaseLibraryState.membership("R1", owner, emptyList(), emptyList(), membership("R1", "A", deleted = true))
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
    }

    @Test fun `a foreign owner membership is not this owner's membership`() {
        val state = FirebaseLibraryState.membership("R1", owner, emptyList(), emptyList(), membership("R1", "A", uid = other))
        assertEquals(FirebaseLibraryState.State.MISSING, state.state)
    }

    @Test fun `only an effectively live category normalizes a membership`() {
        assertEquals("A", FirebaseLibraryState.liveCategory("A", setOf("A", "B")))
        assertNull("a deleted destination is Uncategorized, not a live assignment", FirebaseLibraryState.liveCategory("A", setOf("B")))
        assertNull(FirebaseLibraryState.liveCategory(null, setOf("A")))
    }

    // ------------------------------------------------------------------ reels

    @Test fun `a canonical-only reel is live`() {
        val state = FirebaseLibraryState.reel("R1", owner, emptyList(), emptyList(), reel("R1"), false, false)
        assertEquals(FirebaseLibraryState.State.LIVE, state.state)
    }

    @Test fun `an archived canonical reel is not live`() {
        val state = FirebaseLibraryState.reel("R1", owner, emptyList(), emptyList(), reel("R1"), false, true)
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
    }

    @Test fun `a canonical reel tombstone hides a live metadata projection`() {
        val state = FirebaseLibraryState.reel(
            "R1", owner,
            listOf(base("reels", "R1", payload = """{"title":"Saved","originalUrl":"u","platform":"youtube"}""")),
            emptyList(), reel("R1", deleted = true), tombstoned = true, sourceArchived = false
        )
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
    }

    @Test fun `a projected reel tombstone hides a live canonical row`() {
        val state = FirebaseLibraryState.reel(
            "R1", owner, listOf(base("reels", "R1")), listOf(draft("reels", "R1", deleted = true)),
            reel("R1"), tombstoned = false, sourceArchived = false
        )
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
    }

    @Test fun `a confirmed metadata reel tombstone dominates a live review or successor draft`() {
        // D1: deleted base reel + live review/successor draft must resolve to DELETED
        val state = FirebaseLibraryState.reel(
            "R1", owner,
            listOf(base("reels", "R1", deleted = true)),
            listOf(draft("reels", "R1", deleted = false, payload = """{"title":"DraftTitle"}""")),
            reel("R1"), tombstoned = false, sourceArchived = false
        )
        assertEquals(FirebaseLibraryState.State.DELETED, state.state)
    }

    @Test fun `a foreign owner canonical reel does not make the reel live`() {
        val state = FirebaseLibraryState.reel("R1", owner, emptyList(), emptyList(), reel("R1", uid = other), false, false)
        assertEquals(FirebaseLibraryState.State.MISSING, state.state)
    }

    @Test fun `a missing reel is neither live nor deleted`() {
        val state = FirebaseLibraryState.reel("R1", owner, emptyList(), emptyList(), null, false, false)
        assertEquals(FirebaseLibraryState.State.MISSING, state.state)
        assertFalse(state.state == FirebaseLibraryState.State.LIVE)
    }

    @Test fun `pending local rename takes precedence over older metadata base`() {
        val canonical = CategoryEntity("A", owner, "DeliberatePrivateName", 1, 2, null, SyncStates.PENDING, 0, 1)
        val state = FirebaseLibraryState.category(
            "A", owner, listOf(base("categories", "A", payload = """{"name":"OldCloudName"}""")), emptyList(), canonical, false
        )
        assertEquals(FirebaseLibraryState.State.LIVE, state.state)
        assertEquals("DeliberatePrivateName", state.name)
    }
}
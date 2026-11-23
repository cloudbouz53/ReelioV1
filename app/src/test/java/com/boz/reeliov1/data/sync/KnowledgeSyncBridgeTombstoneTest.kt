package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * A tombstone is the one inbound message that can destroy data, so it is decided by
 * [com.boz.reeliov1.data.local.ConflictPolicy] and never by arrival order.
 *
 * Before this existed the bridge had no delete path at all: a remote deletion pulled into the base
 * table could only be applied as an upsert, which resurrects the record the user deleted. These tests
 * pin both halves — the delete that is honoured, and the delete that must lose to a newer local edit.
 */
class KnowledgeSyncBridgeTombstoneTest {

    private val uid = "uid-alpha"
    private val reelId = "reel-1"

    private class FakeOutbox(override val uid: String) : KnowledgeSyncBridge.Outbox {
        val tombstones = mutableListOf<String>()
        val published = mutableListOf<String>()
        var acknowledged = emptySet<String>()
        var remoteDeletedRevision: Long? = null
        var unresolvedIds = emptySet<String>()
        /** Default true: existing tests describe a record the cloud has received. */
        var baseKnown = true
        override suspend fun publish(id: String, payload: JsonObject): String {
            published += id
            return "op-p"
        }
        override suspend fun tombstone(id: String): String {
            tombstones += id
            return "op-t"
        }
        override suspend fun tombstoneAcknowledged(id: String): Boolean = id in acknowledged
        override suspend fun remoteTombstoneRevision(id: String): Long? = if (id in acknowledged) remoteDeletedRevision else null
        override suspend fun remoteBaseKnown(id: String): Boolean = baseKnown
        override suspend fun hasUnresolvedOperation(id: String): Boolean = id in unresolvedIds
        var rejectedIds = emptySet<String>()
        override suspend fun hasTerminalRejectedOperation(id: String): Boolean = id in rejectedIds
    }

    @Test
    fun `a deleted reel whose tombstone the cloud already holds is not enqueued again`() = kotlinx.coroutines.runBlocking {
        val outbox = FakeOutbox(uid)
        val reel = reel(syncState = "PENDING", revision = 4, deletedAtMs = 1_700_000_000_000L)
        outbox.acknowledged = setOf(reelId)
        val bridge = KnowledgeSyncBridge(
            outbox,
            FakeLocal(reel),
            R2Transfer("https://r2.reelio.test", { "t" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }),
            { _, _ -> null },
            object : KnowledgeSyncBridge.ObjectRegistry {
                override fun find(sha256: String) = null
                override suspend fun remember(sha256: String, stored: RoomKnowledgeMapper.StoredObject) = Unit
            }
        )

        assertEquals(KnowledgeSyncBridge.Publish.Unchanged, bridge.publish(uid, reelId))
        assertTrue("re-enqueuing would grow the outbox on every sync run", outbox.tombstones.isEmpty())
    }

    @Test
    fun `a deleted reel whose tombstone is not yet acknowledged is published once`() = kotlinx.coroutines.runBlocking {
        val outbox = FakeOutbox(uid)
        val reel = reel(syncState = "PENDING", revision = 4, deletedAtMs = 1_700_000_000_000L)
        val bridge = KnowledgeSyncBridge(
            outbox,
            FakeLocal(reel),
            R2Transfer("https://r2.reelio.test", { "t" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }),
            { _, _ -> null },
            object : KnowledgeSyncBridge.ObjectRegistry {
                override fun find(sha256: String) = null
                override suspend fun remember(sha256: String, stored: RoomKnowledgeMapper.StoredObject) = Unit
            }
        )

        assertEquals(KnowledgeSyncBridge.Publish.Enqueued("op-t"), bridge.publish(uid, reelId))
        assertEquals(listOf(reelId), outbox.tombstones)
    }

    /** One persisted protected-conflict row, mirroring the `recovery_conflict` primary key. */
    private class RecordedConflict(
        val reelId: String,
        val remoteRevision: Long,
        val remoteDeleted: Boolean,
        val reason: String,
        val remoteEvidence: String,
        val localSnapshot: String
    )

    private class FakeLocal(var reel: ReelEntity?, var notes: List<NoteEntity> = emptyList()) : KnowledgeSyncBridge.LocalStore {
        val applied = mutableListOf<RoomKnowledgeMapper.Inbound.Applied>()
        val tombstones = mutableMapOf<String, Long>()
        val conflicts = mutableListOf<RecordedConflict>()
        /** reelId -> code: mirrors the remote-revision-0 marker rows of `recovery_conflict`. */
        val localBlocks = mutableMapOf<String, String>()
        var unsettledNotes = false
        /** When set, answers for live-note totals independently of the page — a page is not a set. */
        var liveNoteTotal: Int? = null
        override suspend fun recordLocalBlock(uid: String, reelId: String, code: String) {
            localBlocks.putIfAbsent(reelId, code)
        }
        override suspend fun clearLocalBlock(uid: String, reelId: String) {
            localBlocks.remove(reelId)
        }
        override suspend fun reel(uid: String, id: String): ReelEntity? = reel?.takeIf { it.userId == uid && it.id == id }
        /** The fake models the knowledge observation with the fixture's applied revision. */
        override suspend fun knowledgeRevision(uid: String, id: String): Long =
            reel?.takeIf { it.userId == uid && it.id == id }?.remoteVersion ?: 0L
        override suspend fun notes(uid: String, reelId: String): List<NoteEntity> =
            notes.filter { it.userId == uid && it.reelId == reelId && it.deletedAtMs == null }
        override suspend fun hasUnsettledNotes(uid: String, reelId: String) =
            unsettledNotes || notes.any {
                it.userId == uid && it.reelId == reelId && it.syncState !in setOf("SYNCED", "IMPORTED", "LOCAL_ONLY")
            }
        override suspend fun apply(applied: RoomKnowledgeMapper.Inbound.Applied) {
            this.applied += applied
            reel = applied.reel
        }
        override suspend fun tombstone(uid: String, id: String, revision: Long, nowMs: Long) {
            tombstones[id] = maxOf(tombstones[id] ?: 0L, revision)
        }
        override suspend fun tombstoneRevision(uid: String, id: String): Long? = tombstones[id]
        override suspend fun recordProtectedConflict(
            uid: String, reelId: String, remoteRevision: Long, remoteDeleted: Boolean,
            reason: String, remoteEvidence: String, localSnapshot: String
        ): Boolean {
            // Mirrors the DAO's INSERT-OR-IGNORE on (userId, reelId, remoteRevision, remoteDeleted):
            // repeated delivery of one remote state can never overwrite the earliest evidence.
            if (conflicts.any { it.reelId == reelId && it.remoteRevision == remoteRevision && it.remoteDeleted == remoteDeleted }) return false
            conflicts += RecordedConflict(reelId, remoteRevision, remoteDeleted, reason, remoteEvidence, localSnapshot)
            return true
        }
        override suspend fun lastObservedRemoteRevision(uid: String, reelId: String): Long? =
            conflicts.filter { it.reelId == reelId }.maxOfOrNull { it.remoteRevision }
        override suspend fun liveNoteCount(uid: String, reelId: String): Int =
            liveNoteTotal ?: notes.count { it.userId == uid && it.reelId == reelId && it.deletedAtMs == null }
    }

    private fun reel(
        syncState: String = "SYNCED",
        revision: Long = 2,
        remoteVersion: Long = 2,
        baseRemoteVersion: Long = 2,
        deletedAtMs: Long? = null
    ) = ReelEntity(
        id = reelId, userId = uid, platform = "INSTAGRAM", platformContentId = "ABC123",
        canonicalIdentity = "instagram:ABC123", contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/ABC123", canonicalUrl = "https://www.instagram.com/reel/ABC123",
        metadataJson = """{"title":"A reel"}""",
        mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"","segments":[]}""",
        processingJson = """{"status":"completed","version":1}""",
        schemaVersion = 1, revision = revision, createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L, deletedAtMs = deletedAtMs,
        syncState = syncState, remoteVersion = remoteVersion, baseRemoteVersion = baseRemoteVersion
    )

    private fun bridge(local: FakeLocal, outbox: FakeOutbox = FakeOutbox(uid)) = KnowledgeSyncBridge(
        outbox, local, R2Transfer("https://r2.reelio.test", { "id-token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }),
        { _, _ -> null }, object : KnowledgeSyncBridge.ObjectRegistry {
            override fun find(sha256: String) = null
            override suspend fun remember(sha256: String, stored: RoomKnowledgeMapper.StoredObject) = Unit
        }
    )

    @Test
    fun `a newer remote tombstone deletes the settled local row`() = runBlocking {
        val local = FakeLocal(reel())
        val applied = bridge(local).applyRemoteDelete(uid, reelId, revision = 5, nowMs = 9_000L)

        assertEquals(KnowledgeSyncBridge.Apply.Applied(5), applied)
        val row = local.applied.single().reel
        assertEquals(9_000L, row.deletedAtMs)
        // M2 requirement 5: the server revision describes the remote document, never the local
        // revision counter. Copying `maxOf(local, remote)` into a local field made an independent
        // counter pair look like settlement evidence. Remote state belongs to remote fields only.
        assertEquals(2L, row.revision)
        assertEquals(5L, row.baseRemoteVersion)
        assertEquals(5L, row.remoteVersion)
        // A row that is deleted and acknowledged is settled: re-publishing it would resurrect it.
        assertEquals("SYNCED", row.syncState)
    }

    @Test
    fun `a tombstone never overwrites a newer local edit`() = runBlocking {
        val local = FakeLocal(reel(syncState = "PENDING", revision = 9, remoteVersion = 2, baseRemoteVersion = 2))
        val applied = bridge(local).applyRemoteDelete(uid, reelId, revision = 4, nowMs = 9_000L)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, applied)
        assertTrue(local.applied.isEmpty())
        assertNull(local.reel!!.deletedAtMs)
    }

    @Test
    fun `a higher remote tombstone revision cannot discard an unacknowledged local edit`() = runBlocking {
        val original = reel(syncState = "PENDING", revision = 3, remoteVersion = 2, baseRemoteVersion = 2)
        val local = FakeLocal(original)
        val bridge = bridge(local)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, bridge.applyRemoteDelete(uid, reelId, 9, 9_000L))
        assertEquals(original, local.reel)
        assertTrue(local.applied.isEmpty())
        assertTrue(local.tombstones.isEmpty())
    }

    @Test
    fun `a tombstone for an unknown row is recorded so a later stale pull cannot resurrect it`() = runBlocking {
        val local = FakeLocal(null)
        val bridge = bridge(local)
        val applied = bridge.applyRemoteDelete(uid, reelId, revision = 3, nowMs = 9_000L)

        assertEquals(KnowledgeSyncBridge.Apply.Applied(3), applied)
        assertEquals(3L, local.tombstones[reelId])
        // No row is fabricated: the bridge has no title, url or platform to store, and inventing one
        // would put an unreadable record in the library.
        assertTrue(local.applied.isEmpty())

        // The stale payload that would have brought it back is refused by the recorded tombstone.
        val stale = bridge.applyRemote(uid, reelId, payload = JsonObject(emptyMap()), revision = 2, nowMs = 9_500L)
        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, stale)
        assertTrue(local.applied.isEmpty())
    }

    @Test
    fun `re-applying the same tombstone is stale, not a second delete`() = runBlocking {
        val already = reel(revision = 5, remoteVersion = 5, baseRemoteVersion = 5, deletedAtMs = 8_000L)
        val local = FakeLocal(already)
        local.tombstones[reelId] = 5
        val applied = bridge(local).applyRemoteDelete(uid, reelId, revision = 5, nowMs = 9_000L)

        assertEquals(KnowledgeSyncBridge.Apply.IgnoredStale, applied)
        assertTrue(local.applied.isEmpty())
    }

    @Test
    fun `a tombstone addressed to another account is refused`() = runBlocking {
        val local = FakeLocal(reel())
        val failure = runCatching { bridge(local).applyRemoteDelete("uid-other", reelId, 5, 9_000L) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(local.applied.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // M2 — protected inbound decisions persist durable owner-scoped conflict evidence (§6 M2).
    // Every test here failed before the correction: the row was protected, but the observation that
    // forced the protection was remembered only until the next return — a restart, or a repeat pull,
    // could not see that the cloud had already tried to delete or overwrite unacknowledged local work.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a pending reel edit persists one durable conflict against the remote tombstone it survived`() = runBlocking {
        val original = reel(syncState = "PENDING", revision = 9, remoteVersion = 2, baseRemoteVersion = 2)
        val local = FakeLocal(original)
        val applied = bridge(local).applyRemoteDelete(uid, reelId, revision = 9, nowMs = 9_000L)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, applied)
        assertEquals(1, local.conflicts.size)
        val conflict = local.conflicts.single()
        assertEquals(reelId, conflict.reelId)
        assertEquals(9L, conflict.remoteRevision)
        assertTrue(conflict.remoteDeleted)
        assertEquals("PENDING_LOCAL_VS_REMOTE_DELETE", conflict.reason)
        assertTrue(conflict.remoteEvidence, conflict.remoteEvidence.contains("\"remoteRevision\":9"))
        assertEquals(original, local.reel)
        assertTrue(local.tombstones.isEmpty())
    }

    @Test
    fun `a note-only local edit is never overwritten by a remote upsert and is recorded`() = runBlocking {
        val settled = reel(syncState = "SYNCED")
        val local = FakeLocal(settled).apply { unsettledNotes = true }

        val applied = bridge(local).applyRemote(uid, reelId, payload = JsonObject(emptyMap()), revision = 7, nowMs = 9_000L)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, applied)
        val conflict = local.conflicts.single()
        assertEquals(7L, conflict.remoteRevision)
        assertTrue(!conflict.remoteDeleted)
        assertEquals("PENDING_LOCAL_VS_REMOTE_UPSERT", conflict.reason)
        assertTrue(local.applied.isEmpty())
        assertEquals(settled, local.reel)
    }

    @Test
    fun `a locally deleted pending note protects the parent against a remote tombstone and persists evidence`() = runBlocking {
        val settled = reel(syncState = "SYNCED")
        val deletedNote = NoteEntity(
            id = "note-deleted", reelId = reelId, userId = uid, text = "kept by protection",
            createdAtMs = 1, updatedAtMs = 2, deletedAtMs = 3, syncState = "PENDING", remoteVersion = 1, revision = 2
        )
        val local = FakeLocal(settled, listOf(deletedNote))

        val applied = bridge(local).applyRemoteDelete(uid, reelId, revision = 9, nowMs = 9_000L)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, applied)
        assertEquals(1, local.conflicts.size)
        assertTrue(local.tombstones.isEmpty())
        assertEquals(settled, local.reel)
        assertEquals(deletedNote, local.notes.single())
    }

    @Test
    fun `repeated delivery of one remote tombstone keeps exactly one conflict and nothing else changes`() = runBlocking {
        val original = reel(syncState = "PENDING", revision = 9, remoteVersion = 2, baseRemoteVersion = 2)
        val local = FakeLocal(original)
        val sut = bridge(local)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, sut.applyRemoteDelete(uid, reelId, revision = 9, nowMs = 9_000L))
        // The second delivery of the same remote revision is answered from the persisted evidence.
        assertEquals(KnowledgeSyncBridge.Apply.IgnoredStale, sut.applyRemoteDelete(uid, reelId, revision = 9, nowMs = 9_001L))

        assertEquals(1, local.conflicts.size)
        assertEquals(original, local.reel)
        assertTrue(local.tombstones.isEmpty())
        assertTrue(local.applied.isEmpty())
    }

    @Test
    fun `an in-flight operation protects the settled record from a remote upsert and persists evidence`() = runBlocking {
        val local = FakeLocal(reel(syncState = "SYNCED"))
        val outbox = FakeOutbox(uid).apply { unresolvedIds = setOf(reelId) }

        val applied = bridge(local, outbox).applyRemote(uid, reelId, payload = JsonObject(emptyMap()), revision = 7, nowMs = 9_000L)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, applied)
        val conflict = local.conflicts.single()
        assertEquals("IN_FLIGHT_VS_REMOTE_UPSERT", conflict.reason)
        assertTrue(local.applied.isEmpty())
    }

    @Test
    fun `a dirty reel with a known remote tombstone is refused on publish not thrown and the block is durable`() = runBlocking {
        val original = reel(syncState = "PENDING", revision = 9, remoteVersion = 2, baseRemoteVersion = 2)
        val local = FakeLocal(original)
        val outbox = FakeOutbox(uid).apply { acknowledged = setOf(reelId); remoteDeletedRevision = 11 }

        val published = bridge(local, outbox).publish(uid, reelId)

        // No exception: a throw is what turned every retry pass into a crash loop around `TOMBSTONED`.
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("REMOTE_TOMBSTONED"), published)
        assertTrue(outbox.published.isEmpty())
        assertTrue(outbox.tombstones.isEmpty())
        val conflict = local.conflicts.single()
        assertEquals("REMOTE_TOMBSTONE_BLOCKS_PUBLISH", conflict.reason)
        assertEquals(11L, conflict.remoteRevision)
        assertTrue(conflict.remoteDeleted)
        assertEquals(original, local.reel)
    }

    @Test
    fun `a newer remote live document never resurrects a locally tombstoned record and is recorded`() = runBlocking {
        val local = FakeLocal(null)
        local.tombstones[reelId] = 3

        val applied = bridge(local).applyRemote(uid, reelId, payload = JsonObject(emptyMap()), revision = 9, nowMs = 9_000L)

        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, applied)
        assertEquals("LOCAL_TOMBSTONE_VS_REMOTE_UPSERT", local.conflicts.single().reason)
        assertTrue("no row may be written over a permanent same-ID delete", local.applied.isEmpty())
    }

    @Test
    fun `publish refuses to map a note page that is not a complete set`() = runBlocking {
        val local = FakeLocal(
            reel(syncState = "PENDING"),
            listOf(NoteEntity(
                id = "note-page", reelId = reelId, userId = uid, text = "one of many",
                createdAtMs = 1, updatedAtMs = 1, deletedAtMs = null, syncState = "SYNCED", remoteVersion = 1, revision = 1
            ))
        )
        // The page held one note, but the owner's set is larger: publishing the page would publish a
        // record the cloud could never return whole.
        local.liveNoteTotal = 501
        val outbox = FakeOutbox(uid)

        val published = bridge(local, outbox).publish(uid, reelId)

        assertEquals(KnowledgeSyncBridge.Publish.Rejected("NOTE_SET_INCOMPLETE"), published)
        assertTrue(outbox.published.isEmpty())
        assertEquals("the refusal must be durable, not just a return value", "NOTE_SET_INCOMPLETE", local.localBlocks[reelId])
    }

    @Test
    fun `a delete the cloud has never seen is refused with durable evidence not a doomed tombstone`() = runBlocking {
        val original = reel(syncState = "PENDING", revision = 4, deletedAtMs = 1_700_000_000_000L)
        val local = FakeLocal(original)
        val outbox = FakeOutbox(uid).apply { baseKnown = false }

        val published = bridge(local, outbox).publish(uid, reelId)

        // Currently the bridge enqueues the tombstone anyway and the durable store answers
        // `NO_CONFIRMED_BASE` — every retry pass, remembered nowhere, forever re-offered at the head.
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("NO_REMOTE_TOMBSTONE_TARGET"), published)
        assertTrue("a DELETE with no remote document must never reach the wire", outbox.tombstones.isEmpty())
        assertEquals("NO_REMOTE_TOMBSTONE_TARGET", local.localBlocks[reelId])
        assertEquals(original, local.reel)
    }

    @Test
    fun `a mapping refusal persists a durable local block too`() = runBlocking {
        val local = FakeLocal(reel(syncState = "PENDING"))
        local.notes = (1..201).map {
            NoteEntity("note-many-%03d".format(it), reelId, uid, "n", 1, 1, null, "SYNCED", 1, 1)
        }
        val outbox = FakeOutbox(uid)

        val published = bridge(local, outbox).publish(uid, reelId)

        assertEquals(KnowledgeSyncBridge.Publish.Rejected("TOO_MANY_NOTES"), published)
        assertEquals("TOO_MANY_NOTES", local.localBlocks[reelId])
        assertTrue(outbox.published.isEmpty())
    }

    @Test
    fun `a terminally rejected operation refuses publication visibly instead of freezing the record`() = runBlocking {
        // Mappable row (wire-id, pending processing, no transcript) so the only possible refusal is
        // the rejected-operation one under test.
        val wireId = "7f000000-0000-4000-8000-00000000000b"
        val local = FakeLocal(
            reel(syncState = "PENDING").copy(
                id = wireId,
                processingJson = """{"status":"pending","version":1}""",
                transcriptJson = "null"
            )
        )
        val outbox = FakeOutbox(uid).apply { rejectedIds = setOf(wireId) }

        val published = bridge(local, outbox).publish(uid, wireId)

        // A REJECTED operation is terminal history, not outstanding wire work: the record must come
        // back into the offered set (the selection excludes only real outstanding states), the pass
        // must be reported as held rather than silently skipped, and the reason must be durable.
        assertEquals(KnowledgeSyncBridge.Publish.Held, published)
        assertEquals("TERMINAL_OPERATION_AWAITING_REVIEW", local.localBlocks[wireId])
        assertTrue(outbox.published.isEmpty())
    }

    @Test
    fun `a re-enqueued tombstone clears the stale no-target marker`() = runBlocking {
        val local = FakeLocal(reel(syncState = "PENDING", revision = 4, deletedAtMs = 1_700_000_000_000L))
        local.localBlocks[reelId] = "NO_REMOTE_TOMBSTONE_TARGET"
        val outbox = FakeOutbox(uid) // baseKnown defaults true: the CREATE landed since the refusal

        val published = bridge(local, outbox).publish(uid, reelId)

        assertTrue(published is KnowledgeSyncBridge.Publish.Enqueued)
        assertTrue("the refusal marker must not outlive the enqueued deletion", local.localBlocks.isEmpty())
    }

    @Test
    fun `a tombstone held by the store is reported as Held, not Enqueued`() = runBlocking {
        val local = FakeLocal(reel(syncState = "PENDING", revision = 4, deletedAtMs = 1_700_000_000_000L))
        val outbox = object : KnowledgeSyncBridge.Outbox by FakeOutbox(uid) {
            override suspend fun publishSnapshot(snapshot: KnowledgeSnapshot, payload: JsonObject, delete: Boolean): String {
                assertTrue(delete)
                return "HELD"
            }
        }

        val published = KnowledgeSyncBridge(
            outbox, local, R2Transfer("https://r2.reelio.test", { "t" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }),
            { _, _ -> null }, object : KnowledgeSyncBridge.ObjectRegistry {
                override fun find(sha256: String) = null
                override suspend fun remember(sha256: String, stored: RoomKnowledgeMapper.StoredObject) = Unit
            }
        ).publish(uid, reelId)

        assertEquals("a held draft must never masquerade as an enqueued operation",
            KnowledgeSyncBridge.Publish.Held, published)
    }

    @Test
    fun `a local-counter tombstone marker never swallows a knowledge deletion delivery`() = runBlocking {
        // Legacy ledger writers record the tombstone marker from the LOCAL revision counter, whose
        // numbers are unrelated to knowledge revisions. A settled row marked 12 by that path must
        // not make a genuine rev-5 knowledge deletion vanish as "already seen".
        val settled = reel(syncState = "SYNCED", revision = 1, remoteVersion = 1, baseRemoteVersion = 1)
        val local = FakeLocal(settled)
        local.tombstones[reelId] = 12

        val applied = bridge(local).applyRemoteDelete(uid, reelId, revision = 5, nowMs = 9_000L)

        // The row carries no pending work and nothing was ever observed at rev >= 5: the delete is
        // new information and must be processed — applied, or protected with recorded evidence.
        assertTrue("marker-domain drift must not swallow the delivery, got $applied", applied is KnowledgeSyncBridge.Apply.Applied)
        assertEquals(9_000L, local.reel!!.deletedAtMs)
    }

    @Test
    fun `a successful enqueue clears any stale local block`() = runBlocking {
        // The row that reaches the wire must survive the same model validation the UI applies:
        // UUID-shaped id, `pending` processing (the shared fixture's completed stub would demand the
        // bilingual payload ReelDto checks), and no transcript (an empty transcript object is refused).
        val wireId = "7f000000-0000-4000-8000-00000000000a"
        val local = FakeLocal(
            reel(syncState = "PENDING").copy(
                id = wireId,
                processingJson = """{"status":"pending","version":1}""",
                transcriptJson = "null"
            )
        )
        local.localBlocks[wireId] = "NOTE_SET_INCOMPLETE"
        val outbox = FakeOutbox(uid)

        val published = bridge(local, outbox).publish(uid, wireId)

        assertTrue("the row must actually reach the wire for this to test clearing, got $published",
            published is KnowledgeSyncBridge.Publish.Enqueued)
        assertTrue("the marker must not outlive the evidence that refuted it", local.localBlocks.isEmpty())
    }
}

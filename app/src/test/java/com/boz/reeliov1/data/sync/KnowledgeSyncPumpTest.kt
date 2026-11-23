package com.boz.reeliov1.data.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pump is the only code that decides *when* knowledge travels. It is a pure scheduler over two
 * read ports and the bridge, which is why it is testable without Room, Firebase or a Worker.
 *
 * The properties pinned here are the ones that make an offline-first loop safe:
 *  - one direction never grows without bound (every run is capped);
 *  - one bad document does not abort the batch, so a single malformed payload cannot wedge sync;
 *  - a refusal is counted, not swallowed, so the caller can show it.
 */
class KnowledgeSyncPumpTest {

    private val uid = "uid-alpha"

    private class FakeBridge(
        val failOn: Set<String> = emptySet(),
        val rejectPublish: Set<String> = emptySet()
    ) : KnowledgeSyncPump.Channel {
        val published = mutableListOf<String>()
        val deletes = mutableListOf<String>()
        val upserts = mutableListOf<String>()
        override suspend fun publish(uid: String, id: String): KnowledgeSyncBridge.Publish {
            if (id in failOn) error("BOOM")
            published += id
            return if (id in rejectPublish) KnowledgeSyncBridge.Publish.Rejected("TOO_LARGE")
            else KnowledgeSyncBridge.Publish.Enqueued("op-$id")
        }
        override suspend fun applyRemote(uid: String, id: String, payload: JsonObject, revision: Long, nowMs: Long): KnowledgeSyncBridge.Apply {
            if (payload["bad"] != null) return KnowledgeSyncBridge.Apply.Rejected("MALFORMED")
            upserts += "$id@$revision"
            return KnowledgeSyncBridge.Apply.Applied(revision)
        }
        override suspend fun applyRemoteDelete(uid: String, id: String, revision: Long, nowMs: Long): KnowledgeSyncBridge.Apply {
            deletes += "$id@$revision"
            return KnowledgeSyncBridge.Apply.Applied(revision)
        }
    }

    /** Binds the pumping schedule to the real bridge so the mismatch guard is exercised for real. */
    private fun bridgeOf(real: KnowledgeSyncBridge, inbound: List<KnowledgeSyncPump.Row> = emptyList()) = KnowledgeSyncPump.of(
        real,
        KnowledgeSyncPump.PendingKnowledge { _, _ -> emptyList() },
        KnowledgeSyncPump.InboundKnowledge { _, limit -> inbound.take(limit) }
    )

    private fun pump(
        bridge: KnowledgeSyncPump.Channel,
        pending: List<String> = emptyList(),
        inbound: List<KnowledgeSyncPump.Row> = emptyList(),
        nowMs: Long = 5_000L
    ) = KnowledgeSyncPump(
        bridge = bridge,
        pending = KnowledgeSyncPump.PendingKnowledge { _, limit -> pending.take(limit) },
        inbound = KnowledgeSyncPump.InboundKnowledge { _, limit -> inbound.take(limit) },
        now = { nowMs }
    )

    @Test
    fun `push publishes every pending reel once and reports the count`() = runBlocking {
        val bridge = FakeBridge()
        val result = pump(bridge, pending = listOf("a", "b", "c")).push(uid)

        assertEquals(KnowledgeSyncPump.Push(published = 3, rejected = 0, failed = 0), result)
        assertEquals(listOf("a", "b", "c"), bridge.published)
    }

    @Test
    fun `push is bounded so one run cannot walk an entire library`() = runBlocking {
        val bridge = FakeBridge()
        val result = pump(bridge, pending = (1..50).map { "r$it" }).push(uid, limit = 4)

        assertEquals(4, result.published)
        assertEquals(4, bridge.published.size)
    }

    @Test
    fun `a rejected publish is counted and the batch continues`() = runBlocking {
        val bridge = FakeBridge(rejectPublish = setOf("b"))
        val result = pump(bridge, pending = listOf("a", "b", "c")).push(uid)

        // The reason is reported, not just the count: "rejected: 1" alone cannot be acted on.
        assertEquals(KnowledgeSyncPump.Push(published = 2, rejected = 1, failed = 0, lastRejection = "TOO_LARGE"), result)
        assertEquals(listOf("a", "b", "c"), bridge.published)
    }

    @Test
    fun `a failure on one reel does not strand the rest of the queue`() = runBlocking {
        val bridge = FakeBridge(failOn = setOf("b"))
        val result = pump(bridge, pending = listOf("a", "b", "c")).push(uid)

        assertEquals(KnowledgeSyncPump.Push(published = 2, rejected = 0, failed = 1), result)
        // The point is that the reel *after* the failure still drained.
        assertEquals(listOf("a", "c"), bridge.published)
    }

    @Test
    fun `an escaped illegal argument on one reel does not abort the batch`() = runBlocking {
        val bridge = object : KnowledgeSyncPump.Channel {
            val published = mutableListOf<String>()
            override suspend fun publish(uid: String, id: String): KnowledgeSyncBridge.Publish {
                // A per-record wire-size refusal must never kill the whole cloud pass.
                if (id == "b") throw IllegalArgumentException("PAYLOAD_TOO_LARGE")
                published += id
                return KnowledgeSyncBridge.Publish.Enqueued("op-$id")
            }
            override suspend fun applyRemote(uid: String, id: String, payload: JsonObject, revision: Long, nowMs: Long) =
                KnowledgeSyncBridge.Apply.Applied(revision)
            override suspend fun applyRemoteDelete(uid: String, id: String, revision: Long, nowMs: Long) =
                KnowledgeSyncBridge.Apply.Applied(revision)
        }
        val result = pump(bridge, pending = listOf("a", "b", "c")).push(uid)

        assertEquals(2, result.published)
        assertEquals(1, result.failed)
        assertEquals("PAYLOAD_TOO_LARGE", result.lastRejection)
        assertEquals(listOf("a", "c"), bridge.published)
    }

    @Test
    fun `pull applies live rows and deletes tombstoned rows`() = runBlocking {
        val bridge = FakeBridge()
        val rows = listOf(
            KnowledgeSyncPump.Row("live", revision = 4, deleted = false, payload = buildJsonObject { put("schemaVersion", 1) }),
            KnowledgeSyncPump.Row("gone", revision = 9, deleted = true, payload = buildJsonObject { put("schemaVersion", 1) })
        )
        val result = pump(bridge, inbound = rows).pull(uid)

        assertEquals(KnowledgeSyncPump.Pull(applied = 1, deleted = 1, rejected = 0, failed = 0), result)
        assertEquals(listOf("live@4"), bridge.upserts)
        assertEquals(listOf("gone@9"), bridge.deletes)
    }

    @Test
    fun `one rejected document does not stop the rest of the pull`() = runBlocking {
        val bridge = FakeBridge()
        val rows = listOf(
            KnowledgeSyncPump.Row("bad", revision = 1, deleted = false, payload = buildJsonObject { put("bad", true) }),
            KnowledgeSyncPump.Row("good", revision = 2, deleted = false, payload = buildJsonObject { put("schemaVersion", 1) })
        )
        val result = pump(bridge, inbound = rows).pull(uid)

        assertEquals(
            KnowledgeSyncPump.Pull(applied = 1, deleted = 0, rejected = 1, failed = 0, lastRejection = "MALFORMED"),
            result
        )
        assertEquals(listOf("good@2"), bridge.upserts)
    }

    @Test
    fun `pull is bounded by the page size`() = runBlocking {
        val bridge = FakeBridge()
        val rows = (1..30).map {
            KnowledgeSyncPump.Row("r$it", revision = 1, deleted = false, payload = buildJsonObject { put("schemaVersion", 1) })
        }
        val result = pump(bridge, inbound = rows).pull(uid, limit = 7)

        assertEquals(7, result.applied)
    }

    @Test
    fun `an account mismatch is a programming error and is never swallowed`() = runBlocking {
        val bridge = bridgeOf(realBridge(), inbound = listOf(row("x")))
        val failure = runCatching { bridge.pull("uid-other") }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    private fun row(id: String) = KnowledgeSyncPump.Row(id, 1, false, buildJsonObject { put("schemaVersion", 1) })

    @Test
    fun `a cancelled pass propagates cancellation instead of counting it as failures`() = runBlocking {
        val attempted = mutableListOf<String>()
        val channel = object : KnowledgeSyncPump.Channel {
            override suspend fun publish(uid: String, id: String): KnowledgeSyncBridge.Publish {
                if (attempted.size == 1) throw kotlinx.coroutines.CancellationException("worker replaced")
                attempted += id
                return KnowledgeSyncBridge.Publish.Enqueued("op")
            }
            override suspend fun applyRemote(uid: String, id: String, payload: JsonObject, revision: Long, nowMs: Long) =
                KnowledgeSyncBridge.Apply.Applied(revision)
            override suspend fun applyRemoteDelete(uid: String, id: String, revision: Long, nowMs: Long) =
                KnowledgeSyncBridge.Apply.Applied(revision)
        }
        val pump = KnowledgeSyncPump(
            channel,
            KnowledgeSyncPump.PendingKnowledge { _, _ -> listOf("one", "two", "three") },
            KnowledgeSyncPump.InboundKnowledge { _, _ -> emptyList() }
        )

        val failure = runCatching { pump.push("uid-alpha", limit = 3) }.exceptionOrNull()
        assertTrue(
            "cancellation must abort the pass, not be absorbed as one more failure",
            failure is kotlinx.coroutines.CancellationException
        )
        assertTrue("ids after the cancellation must not be attempted: $attempted", !attempted.contains("three"))
    }

    private fun realBridge(): KnowledgeSyncBridge = KnowledgeSyncBridge(
        object : KnowledgeSyncBridge.Outbox {
            override val uid = "uid-alpha"
            override suspend fun publish(id: String, payload: JsonObject) = "op"
            override suspend fun tombstone(id: String) = "op"
            override suspend fun tombstoneAcknowledged(id: String) = false
            override suspend fun remoteTombstoneRevision(id: String): Long? = null
            override suspend fun remoteBaseKnown(id: String) = true
            override suspend fun hasUnresolvedOperation(id: String) = false
            override suspend fun hasTerminalRejectedOperation(id: String) = false
        },
        object : KnowledgeSyncBridge.LocalStore {
            override suspend fun reel(uid: String, id: String) = null
            override suspend fun notes(uid: String, reelId: String) = emptyList<com.boz.reeliov1.data.local.NoteEntity>()
            override suspend fun hasUnsettledNotes(uid: String, reelId: String) = false
            override suspend fun apply(applied: RoomKnowledgeMapper.Inbound.Applied) = Unit
            override suspend fun tombstone(uid: String, id: String, revision: Long, nowMs: Long) = Unit
            override suspend fun tombstoneRevision(uid: String, id: String): Long? = null
            override suspend fun recordProtectedConflict(
                uid: String, reelId: String, remoteRevision: Long, remoteDeleted: Boolean,
                reason: String, remoteEvidence: String, localSnapshot: String
            ) = false
            override suspend fun lastObservedRemoteRevision(uid: String, reelId: String): Long? = null
            override suspend fun liveNoteCount(uid: String, reelId: String) = 0
            override suspend fun recordLocalBlock(uid: String, reelId: String, code: String) = Unit
            override suspend fun clearLocalBlock(uid: String, reelId: String) = Unit
        },
        R2Transfer("https://r2.reelio.test", { "t" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }),
        { _, _ -> null },
        object : KnowledgeSyncBridge.ObjectRegistry {
            override fun find(sha256: String) = null
            override suspend fun remember(sha256: String, stored: RoomKnowledgeMapper.StoredObject) = Unit
        }
    )
}

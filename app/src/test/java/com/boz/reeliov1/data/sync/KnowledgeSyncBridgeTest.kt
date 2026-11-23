package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.sha256Hex
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural tests for the Room <-> outbox <-> R2 seam.
 *
 * These use narrow fakes rather than Room or Firestore so the assertions are about *decisions* — when a
 * row is published, when it is deliberately not published, and what happens when the network says no.
 * Those decisions are where library data is actually lost or duplicated.
 */
class KnowledgeSyncBridgeTest {

    private val uid = "uid-alpha"
    private val reelId = UUID.randomUUID().toString()
    private val noteId = UUID.randomUUID().toString()

    // ---------------------------------------------------------------------------------------------
    // fakes
    // ---------------------------------------------------------------------------------------------

    private class FakeOutbox(override val uid: String) : KnowledgeSyncBridge.Outbox {
        val published = mutableListOf<Pair<String, JsonObject>>()
        val tombstoned = mutableListOf<String>()
        var acknowledged = emptySet<String>()
        var unresolvedIds = emptySet<String>()
        var forceStale = false
        var snapshotFailure: Exception? = null
        var snapshotAttempts = 0

        override suspend fun publishSnapshot(snapshot: KnowledgeSnapshot, payload: JsonObject, delete: Boolean): String {
            snapshotAttempts++
            snapshotFailure?.let { throw it }
            return if (forceStale) "STALE_SNAPSHOT" else super.publishSnapshot(snapshot, payload, delete)
        }

        override suspend fun publish(id: String, payload: JsonObject): String {
            published += id to payload
            return "op-${published.size}"
        }

        override suspend fun tombstone(id: String): String {
            tombstoned += id
            return "op-t${tombstoned.size}"
        }

        override suspend fun tombstoneAcknowledged(id: String): Boolean = id in acknowledged
        override suspend fun remoteTombstoneRevision(id: String): Long? = if (id in acknowledged) remoteDeletedRevision else null
        override suspend fun remoteBaseKnown(id: String): Boolean = id in acknowledged || baseKnown
        override suspend fun hasUnresolvedOperation(id: String): Boolean = id in unresolvedIds
        override suspend fun hasTerminalRejectedOperation(id: String): Boolean = false

        var remoteDeletedRevision: Long? = null
        var baseKnown = true
    }

    private class FakeLocal(var reel: ReelEntity?, var notes: List<NoteEntity> = emptyList()) : KnowledgeSyncBridge.LocalStore {
        val applied = mutableListOf<RoomKnowledgeMapper.Inbound.Applied>()
        val conflicts = mutableListOf<Triple<Long, Boolean, String>>()
        val localBlocks = mutableMapOf<String, String>()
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
        override suspend fun hasUnsettledNotes(uid: String, reelId: String): Boolean =
            notes.any {
                it.userId == uid && it.reelId == reelId && it.syncState !in setOf("SYNCED", "IMPORTED", "LOCAL_ONLY")
            }

        override suspend fun apply(applied: RoomKnowledgeMapper.Inbound.Applied) {
            this.applied += applied
            reel = applied.reel
            notes = applied.notes
        }

        override suspend fun tombstone(uid: String, id: String, revision: Long, nowMs: Long) =
            Unit

        override suspend fun tombstoneRevision(uid: String, id: String): Long? = null

        override suspend fun recordProtectedConflict(
            uid: String, reelId: String, remoteRevision: Long, remoteDeleted: Boolean,
            reason: String, remoteEvidence: String, localSnapshot: String
        ): Boolean {
            // Dedup on the conflict primary key components this fake records.
            if (conflicts.any { it.first == remoteRevision && it.second == remoteDeleted }) return false
            conflicts += Triple(remoteRevision, remoteDeleted, reason)
            return true
        }
        override suspend fun lastObservedRemoteRevision(uid: String, reelId: String): Long? =
            conflicts.maxOfOrNull { it.first }
        override suspend fun liveNoteCount(uid: String, reelId: String): Int =
            notes.count { it.userId == uid && it.reelId == reelId && it.deletedAtMs == null }
    }

    private class FakeRegistry : KnowledgeSyncBridge.ObjectRegistry {
        val objects = mutableMapOf<String, RoomKnowledgeMapper.StoredObject>()
        override fun find(sha256: String) = objects[sha256]
        override suspend fun remember(sha256: String, stored: RoomKnowledgeMapper.StoredObject) {
            objects[sha256] = stored
        }
    }

    private fun transfer(reply: (R2Transfer.HttpRequest) -> R2Transfer.HttpResponse) =
        R2Transfer("https://r2.reelio.test", { "id-token" }, R2Transfer.HttpTransport { reply(it) })

    private fun reel(
        deletedAtMs: Long? = null,
        syncState: String = "PENDING",
        revision: Long = 2,
        baseRemoteVersion: Long = 1,
        summary: String = "Summary"
    ): ReelEntity {
        val processing = JSONObject()
            .put("status", "pending").put("version", 1)
            .put("ar", JSONObject().put("explanation", "شرح").put("summary", "ملخص")
                .put("key_points", JSONArray().put("نقطة")).put("tags", JSONArray().put("عربي")))
            .put("en", JSONObject().put("explanation", "Explanation").put("summary", summary)
                .put("key_points", JSONArray().put("point")).put("tags", JSONArray().put("english")))
            .toString()
        return ReelEntity(
            id = reelId, userId = uid, platform = "INSTAGRAM", platformContentId = "ABC123",
            canonicalIdentity = "instagram:ABC123", contentType = "VIDEO",
            originalUrl = "https://www.instagram.com/reel/ABC123", canonicalUrl = "https://www.instagram.com/reel/ABC123",
            metadataJson = JSONObject().put("title", "A reel").put("duration_ms", 42000).toString(),
            mediaJson = """{"thumbnail":null,"video":null}""",
            transcriptJson = """{"text":"spoken words","segments":[]}""",
            processingJson = processing, schemaVersion = 1,
            revision = revision, createdAtMs = 1_700_000_000_000, updatedAtMs = 1_700_000_500_000,
            deletedAtMs = deletedAtMs, syncState = syncState, remoteVersion = baseRemoteVersion,
            baseRemoteVersion = baseRemoteVersion
        )
    }

    private fun note() = NoteEntity(
        id = noteId, reelId = reelId, userId = uid, text = "a note",
        createdAtMs = 1_700_000_100_000, updatedAtMs = 1_700_000_100_000,
        deletedAtMs = null, syncState = "PENDING", remoteVersion = 1, revision = 2
    )

    private fun bridge(
        local: FakeLocal,
        outbox: FakeOutbox = FakeOutbox(uid),
        registry: FakeRegistry = FakeRegistry(),
        bytes: (String) -> ByteArray? = { null },
        reply: (R2Transfer.HttpRequest) -> R2Transfer.HttpResponse = { R2Transfer.HttpResponse(200) }
    ) = KnowledgeSyncBridge(outbox, local, transfer(reply), { reelId, slot -> bytes(slot) }, registry)

    // ---------------------------------------------------------------------------------------------
    // outbound
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aSettledRowIsNotRepublished() = runBlocking {
        val local = FakeLocal(reel(syncState = "SYNCED", revision = 1, baseRemoteVersion = 1))
        val outbox = FakeOutbox(uid)
        assertEquals(KnowledgeSyncBridge.Publish.Unchanged, bridge(local, outbox).publish(uid, reelId))
        assertTrue(outbox.published.isEmpty())
    }

    @Test
    fun aPendingNoteOnASettledReelIsPublished() = runBlocking {
        val local = FakeLocal(reel(syncState = "SYNCED"), listOf(note()))
        val outbox = FakeOutbox(uid)
        val result = bridge(local, outbox).publish(uid, reelId)
        assertTrue(result is KnowledgeSyncBridge.Publish.Enqueued)
        assertEquals(1, outbox.published.size)
    }

    @Test
    fun aStoreRefusalIsRecordedAsADurableBlockAndReported() = runBlocking {
        val local = FakeLocal(reel())
        val outbox = FakeOutbox(uid).apply {
            snapshotFailure = IllegalArgumentException("PAYLOAD_TOO_LARGE")
        }
        val result = bridge(local, outbox).publish(uid, reelId)

        assertEquals(KnowledgeSyncBridge.Publish.Rejected("PAYLOAD_TOO_LARGE"), result)
        assertEquals("PAYLOAD_TOO_LARGE", local.localBlocks[reelId])
        assertTrue(outbox.published.isEmpty())
    }

    @Test
    fun contendedSnapshotsBackOffBetweenBoundedAttempts() = runBlocking {
        val local = FakeLocal(reel())
        val outbox = FakeOutbox(uid).apply { forceStale = true }
        val backoffs = mutableListOf<Int>()
        val sut = KnowledgeSyncBridge(outbox, local, transfer { R2Transfer.HttpResponse(200) },
            { _, _ -> null }, FakeRegistry(), { attempt -> backoffs.add(attempt) })
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("SNAPSHOT_CHANGED"), sut.publish(uid, reelId))
        assertEquals(3, outbox.snapshotAttempts)
        assertEquals(listOf(0, 1), backoffs)
        assertTrue(outbox.published.isEmpty())
    }

    @Test
    fun aDirtyRowIsEnqueuedOnce() = runBlocking {
        val local = FakeLocal(reel(), listOf(note()))
        val outbox = FakeOutbox(uid)
        val result = bridge(local, outbox).publish(uid, reelId)
        assertTrue(result is KnowledgeSyncBridge.Publish.Enqueued)
        assertEquals(1, outbox.published.size)
        val (id, payload) = outbox.published.single()
        assertEquals(reelId, id)
        assertEquals("A reel", payload.getValue("title").toString().trim('"'))
        assertTrue(payload.containsKey("notes"))
    }

    @Test
    fun youtubeWatchUrlIsEnqueuedWithoutItsQuery() = runBlocking {
        val watch = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&token=secret"
        val local = FakeLocal(reel().copy(
            platform = "YOUTUBE", platformContentId = "dQw4w9WgXcQ",
            canonicalIdentity = "youtube:dQw4w9WgXcQ", originalUrl = watch, canonicalUrl = watch
        ))
        val outbox = FakeOutbox(uid)
        assertTrue(bridge(local, outbox).publish(uid, reelId) is KnowledgeSyncBridge.Publish.Enqueued)
        val payload = outbox.published.single().second
        assertEquals("https://youtu.be/dQw4w9WgXcQ", payload.getValue("originalUrl").toString().trim('"'))
        assertTrue(!payload.toString().contains("secret"))
    }

    @Test
    fun aDeletedRowPublishesATombstoneAndNoPayload() = runBlocking {
        val local = FakeLocal(reel(deletedAtMs = 1_700_000_900_000))
        val outbox = FakeOutbox(uid)
        bridge(local, outbox).publish(uid, reelId)
        assertEquals(listOf(reelId), outbox.tombstoned)
        assertTrue(outbox.published.isEmpty())
    }

    @Test
    fun anUnknownRowIsRejectedRatherThanInvented() = runBlocking {
        val outbox = FakeOutbox(uid)
        assertEquals(
            KnowledgeSyncBridge.Publish.Rejected("UNKNOWN_REEL"),
            bridge(FakeLocal(null), outbox).publish(uid, reelId)
        )
        assertTrue(outbox.published.isEmpty())
    }

    @Test
    fun publishingForAnotherAccountIsRefused() = runBlocking {
        val failure = runCatching { bridge(FakeLocal(reel())).publish("uid-mallory", reelId) }
        assertEquals("ACCOUNT_MISMATCH", failure.exceptionOrNull()?.message)
    }

    @Test
    fun oversizeContentIsUploadedUnderAnOwnerScopedContentAddressThenPublished() = runBlocking {
        val big = "y".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1)
        val local = FakeLocal(reel(summary = big))
        val outbox = FakeOutbox(uid)
        val registry = FakeRegistry()
        val sent = mutableListOf<R2Transfer.HttpRequest>()

        val result = bridge(local, outbox, registry, bytes = { slot -> if (slot == "summary:en") big.toByteArray() else null }) { request ->
            sent += request
            R2Transfer.HttpResponse(200)
        }.publish(uid, reelId)

        assertTrue("expected publish after upload, got $result", result is KnowledgeSyncBridge.Publish.Enqueued)
        val request = sent.single()
        assertEquals("PUT", request.method)
        // Content addressed: the object id is the digest, so a retry cannot create a second copy.
        assertTrue(request.url.endsWith("/content/${sha256Hex(big)}.txt"))
        assertTrue(request.url.contains("/u/${R2ObjectKey.ownerScopeOf(uid)}/"))
        assertEquals(sha256Hex(big), request.headers["x-reelio-sha256"])
        assertEquals(big.toByteArray().size.toLong(), registry.objects.getValue(sha256Hex(big)).sizeBytes)
        assertEquals(1, outbox.published.size)
    }

    @Test
    fun reelEditDuringOverflowUploadNeverQueuesTheCapturedOldPayload() = runBlocking {
        val big = "r".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1)
        val local = FakeLocal(reel(summary = big))
        val outbox = FakeOutbox(uid)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transport = R2Transfer("https://r2.reelio.test", { "id-token" }, R2Transfer.HttpTransport {
            entered.complete(Unit)
            release.await()
            R2Transfer.HttpResponse(200)
        })
        val sut = KnowledgeSyncBridge(outbox, local, transport, { _, _ -> big.toByteArray() }, FakeRegistry())
        val result = async { sut.publish(uid, reelId) }
        entered.await()
        local.reel = requireNotNull(local.reel).copy(metadataJson = """{"title":"Edited during upload"}""")
        release.complete(Unit)
        result.await()
        assertTrue("stale title must never reach the outbox", outbox.published.none {
            it.second.getValue("title").toString().contains("A reel")
        })
    }

    @Test
    fun anOfflineUploadLeavesTheWorkPendingAndEnqueuesNothing() = runBlocking {
        val big = "z".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1)
        val local = FakeLocal(reel(summary = big))
        val outbox = FakeOutbox(uid)
        val result = bridge(local, outbox, bytes = { big.toByteArray() }) { R2Transfer.HttpResponse(503) }
            .publish(uid, reelId)
        assertTrue(result is KnowledgeSyncBridge.Publish.Pending)
        assertEquals(listOf("summary:en"), (result as KnowledgeSyncBridge.Publish.Pending).objects.map { it.slot })
        assertTrue("nothing may be queued while bytes are missing", outbox.published.isEmpty())
    }

    @Test
    fun aRejectedUploadIsTerminalSoTheOutboxCannotSpin() = runBlocking {
        val big = "w".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1)
        val local = FakeLocal(reel(summary = big))
        val outbox = FakeOutbox(uid)
        val result = bridge(local, outbox, bytes = { null }).publish(uid, reelId)
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("CONTENT_NOT_ON_DEVICE"), result)
        assertTrue(outbox.published.isEmpty())
    }

    @Test
    fun bytesThatDoNotMatchTheDigestAreNeverUploaded() = runBlocking {
        val big = "q".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1)
        val sent = mutableListOf<R2Transfer.HttpRequest>()
        val result = bridge(FakeLocal(reel(summary = big)), bytes = { "different".toByteArray() }) { request ->
            sent += request
            R2Transfer.HttpResponse(200)
        }.publish(uid, reelId)
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("CONTENT_DIGEST_MISMATCH"), result)
        assertTrue(sent.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // inbound
    // ---------------------------------------------------------------------------------------------

    private suspend fun payloadFor(): Pair<JsonObject, Long> {
        val outbox = FakeOutbox(uid)
        bridge(FakeLocal(reel()), outbox).publish(uid, reelId)
        return outbox.published.single().second to 7L
    }

    @Test
    fun aPullIsAppliedAndItsNotesWritten() = runBlocking {
        val (payload, revision) = payloadFor()
        val local = FakeLocal(null)
        assertEquals(
            KnowledgeSyncBridge.Apply.Applied(revision),
            bridge(local).applyRemote(uid, reelId, payload, revision, NOW)
        )
        assertEquals(1, local.applied.size)
        assertEquals(reelId, local.applied.single().reel.id)
        assertEquals("A reel", JSONObject(local.applied.single().reel.metadataJson).getString("title"))
    }

    @Test
    fun aPullAtOrBelowTheKnownRevisionIsIgnored() = runBlocking {
        val (payload, revision) = payloadFor()
        val existing = reel(syncState = "SYNCED", revision = revision, baseRemoteVersion = revision)
            .copy(remoteVersion = revision)
        val local = FakeLocal(existing)
        assertEquals(
            KnowledgeSyncBridge.Apply.IgnoredStale,
            bridge(local).applyRemote(uid, reelId, payload, revision, NOW)
        )
        assertTrue(local.applied.isEmpty())
    }

    @Test
    fun aPullNeverOverwritesUnpushedLocalWork() = runBlocking {
        val (payload, revision) = payloadFor()
        val local = FakeLocal(reel(syncState = "PENDING", revision = 1, baseRemoteVersion = 0))
        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, bridge(local).applyRemote(uid, reelId, payload, revision, NOW))
        assertTrue(local.applied.isEmpty())
    }

    @Test
    fun aLocalTombstoneIsNeverResurrectedByAPull() = runBlocking {
        val (payload, revision) = payloadFor()
        val local = FakeLocal(reel(deletedAtMs = 1_700_000_900_000))
        assertEquals(KnowledgeSyncBridge.Apply.KeptLocal, bridge(local).applyRemote(uid, reelId, payload, revision, NOW))
        assertTrue(local.applied.isEmpty())
        assertEquals(1_700_000_900_000L, local.reel!!.deletedAtMs)
    }

    @Test
    fun aPullFromAFutureSchemaIsRefusedWithoutWriting() = runBlocking {
        val (payload, _) = payloadFor()
        val future = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(payload.toString()).put("schemaVersion", 99).toString()
        ) as JsonObject
        val local = FakeLocal(null)
        assertEquals(KnowledgeSyncBridge.Apply.UnsupportedSchema(99), bridge(local).applyRemote(uid, reelId, future, 3, NOW))
        assertTrue(local.applied.isEmpty())
    }

    @Test
    fun anInvalidPullIsRejectedWithoutWriting() = runBlocking {
        val (payload, _) = payloadFor()
        val broken = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(payload.toString()).put("title", "").toString()
        ) as JsonObject
        val local = FakeLocal(null)
        val result = bridge(local).applyRemote(uid, reelId, broken, 3, NOW)
        assertTrue(result is KnowledgeSyncBridge.Apply.Rejected)
        assertTrue(local.applied.isEmpty())
    }

    /** The convergence guard: a row that arrived from the cloud must not immediately bounce back out. */
    @Test
    fun anAppliedPullIsImmediatelySettledAndDoesNotBounceBack() = runBlocking {
        val (payload, revision) = payloadFor()
        val local = FakeLocal(null)
        val sut = bridge(local)
        sut.applyRemote(uid, reelId, payload, revision, NOW)
        val outbox = FakeOutbox(uid)
        assertEquals(KnowledgeSyncBridge.Publish.Unchanged, bridge(local, outbox).publish(uid, reelId))
        assertTrue(outbox.published.isEmpty())
    }

    private companion object {
        const val NOW = 1_700_002_000_000L
    }
}

package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.library.ReelDto
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The media tier's two halves that do not need a database: the durable local copy and the wire shape.
 *
 * The point of both suites is the same — a media reference is the only thing this app ever writes into
 * the cloud that it cannot re-derive from text, so the failure modes worth pinning are the ones that
 * would produce a *reference* that does not match the *bytes*: a truncated copy, a manifest that lies
 * about a digest, a JSON shape `ReelDto` cannot parse, or a reference overwritten from another device.
 */
class MediaChannelsTest {

    private val root: File = Files.createTempDirectory("media-channels").toFile()
    private val channels = MediaChannels(root)
    private val uid = "uid-owner"
    private val reelId = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"

    @After fun clean() = root.deleteRecursively().let { }

    @Test fun `adopt copies both slots and records their digests`() {
        val video = file("video.mp4", ByteArray(2048) { (it % 251).toByte() })
        val thumb = file("thumb.jpg", ByteArray(512) { (it % 97).toByte() })

        val adopted = channels.adopt(
            uid, reelId,
            listOf(
                MediaSlot.VIDEO to LocalMediaFile(video, "video/mp4"),
                MediaSlot.THUMBNAIL to LocalMediaFile(thumb, "image/jpeg")
            )
        )

        assertTrue(adopted is MediaAdoption.Stored)
        assertEquals(2, (adopted as MediaAdoption.Stored).slots)
        assertEquals(listOf(MediaSlot.THUMBNAIL, MediaSlot.VIDEO), channels.pending(R2ObjectKey.ownerScopeOf(uid)).single().slots().sortedBy { it.wire })

        val held = requireNotNull(channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO))
        assertEquals("video/mp4", held.mime)
        assertEquals(sha256(video.readBytes()), sha256(held.file.readBytes()))
        assertTrue("adopted bytes must be byte-identical", video.readBytes().contentEquals(held.file.readBytes()))
    }

    @Test fun `the work queue is fenced to one owner so another account cannot starve it`() {
        // A device accumulates one durable directory per account that ever signed in. A bounded cycle that
        // walked all of them and then took its limit could be saturated by other accounts entirely: this
        // owner's upload then never happened, silently, on every pass.
        val other = "uid-other"
        val video = file("video.mp4", ByteArray(256) { 3 })
        val sources = listOf(MediaSlot.VIDEO to LocalMediaFile(video, "video/mp4"))
        val mine = "ffffffff-4f89-11d3-9a0c-0305e82c3301"
        val theirs = "00000000-4f89-11d3-9a0c-0305e82c3301"
        assertTrue(channels.adopt(uid, mine, sources) is MediaAdoption.Stored)
        assertTrue(channels.adopt(other, theirs, sources) is MediaAdoption.Stored)

        assertEquals(listOf(mine), channels.pending(R2ObjectKey.ownerScopeOf(uid)).map { it.reelId })
        assertEquals(listOf(theirs), channels.pending(R2ObjectKey.ownerScopeOf(other)).map { it.reelId })
        assertEquals(
            "the sweep still sees every scope",
            listOf(theirs, mine).sorted(),
            channels.pendingAllScopes().map { it.reelId }.sorted(),
        )
        assertEquals("an unknown scope has no work", emptyList<String>(), channels.pending("nobody").map { it.reelId })
    }

    @Test fun `adopt is idempotent and keeps the original bytes`() {
        val video = file("video.mp4", ByteArray(1024) { 7 })
        channels.adopt(uid, reelId, listOf(MediaSlot.VIDEO to LocalMediaFile(video, "video/mp4")))
        val first = requireNotNull(channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO)).file

        val adopted = channels.adopt(uid, reelId, listOf(MediaSlot.VIDEO to LocalMediaFile(video, "video/mp4")))

        assertEquals(1, (adopted as MediaAdoption.Stored).slots)
        assertTrue(first.readBytes().contentEquals(requireNotNull(channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO)).file.readBytes()))
    }

    @Test fun `an oversize slot is reported, not silently stored`() {
        val huge = file("huge.mp4", ByteArray((MediaSlot.VIDEO.maxBytes + 1).toInt()) { 1 })

        val adopted = channels.adopt(uid, reelId, listOf(MediaSlot.VIDEO to LocalMediaFile(huge, "video/mp4")))

        assertEquals(listOf("video"), (adopted as MediaAdoption.Stored).skipped)
        assertNull(channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO))
    }

    @Test fun `a mime the Worker would refuse is never adopted`() {
        val pdf = file("doc.pdf", ByteArray(64) { 3 })

        val adopted = channels.adopt(uid, reelId, listOf(MediaSlot.VIDEO to LocalMediaFile(pdf, "application/pdf")))

        assertTrue((adopted as MediaAdoption.Stored).skipped.contains("video"))
        assertNull(channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO))
    }

    @Test fun `a non-uuid reel id is refused rather than used as a path`() {
        val video = file("v.mp4", ByteArray(16) { 1 })

        val adopted = channels.adopt(uid, "../../etc/passwd", listOf(MediaSlot.VIDEO to LocalMediaFile(video, "video/mp4")))

        assertEquals(MediaAdoption.Failed("INVALID_REEL_ID"), adopted)
        assertFalse(File(root, "../../etc/passwd").exists())
    }

    @Test fun `an empty file is not adopted`() {
        val empty = file("empty.mp4", ByteArray(0))

        val adopted = channels.adopt(uid, reelId, listOf(MediaSlot.VIDEO to LocalMediaFile(empty, "video/mp4")))

        assertTrue((adopted as MediaAdoption.Stored).skipped.contains("video"))
        assertNull(channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO))
    }

    @Test fun `two accounts never share a directory tree`() {
        val video = file("v.mp4", ByteArray(32) { 9 })
        channels.adopt(uid, reelId, listOf(MediaSlot.VIDEO to LocalMediaFile(video, "video/mp4")))

        assertNotNull(channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO))
        assertNull(channels.read(R2ObjectKey.ownerScopeOf("uid-other"), reelId, MediaSlot.VIDEO))
    }

    @Test fun `forget drops one slot and leaves the other`() {
        val video = file("v.mp4", ByteArray(32) { 4 })
        val thumb = file("t.jpg", ByteArray(32) { 5 })
        channels.adopt(
            uid, reelId,
            listOf(
                MediaSlot.VIDEO to LocalMediaFile(video, "video/mp4"),
                MediaSlot.THUMBNAIL to LocalMediaFile(thumb, "image/jpeg")
            )
        )
        val scope = R2ObjectKey.ownerScopeOf(uid)

        channels.forget(scope, reelId, MediaSlot.VIDEO)

        assertNull(channels.read(scope, reelId, MediaSlot.VIDEO))
        assertNotNull(channels.read(scope, reelId, MediaSlot.THUMBNAIL))
    }

    @Test fun `a corrupt manifest entry does not resurrect bytes the device does not hold`() {
        val video = file("v.mp4", ByteArray(32) { 6 })
        channels.adopt(uid, reelId, listOf(MediaSlot.VIDEO to LocalMediaFile(video, "video/mp4")))
        val scope = R2ObjectKey.ownerScopeOf(uid)
        File(File(File(root, scope), reelId), "video.bin").delete()

        assertNull(channels.read(scope, reelId, MediaSlot.VIDEO))
    }

    private fun file(name: String, bytes: ByteArray): File =
        File(root, name).also { it.writeBytes(bytes) }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/**
 * The `media` column's shape.
 *
 * Every assertion here goes through `ReelDto`, which is the only reader of that document. A writer that
 * satisfies itself but not `ReelDto` would make the reel unopenable, and that is exactly the class of
 * bug a hand-built JSON document invites.
 */
class MediaWireTest {

    private val digest = "a".repeat(64)
    private val reelId = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
    private val uid = "uid-owner"

    @Test fun `a written reference round-trips through the reel reader`() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, digest, "video/mp4")

        val media = MediaWire.withPersistent("{}", MediaSlot.VIDEO, key, "video/mp4", 2048, digest, "2026-01-01T00:00:00Z")
        val reel = ReelDto(reelJson(media)).toModel()

        val video = requireNotNull(reel.media.video)
        assertEquals("persisted", video.state.name.lowercase())
        assertNull("a signed source url must never be persisted", video.sourceUrl)
        assertEquals(key.value, video.persistent?.objectKey)
        assertEquals("video/mp4", video.persistent?.mimeType)
        assertEquals(2048L, video.persistent?.sizeBytes)
        assertEquals(digest, video.persistent?.sha256)
        assertEquals("primary", video.persistent?.bucket)
    }

    @Test fun `the object key the writer emits is canonical and owner scoped`() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.IMAGE, digest, "image/jpeg")
        val media = MediaWire.withPersistent("{}", MediaSlot.THUMBNAIL, key, "image/jpeg", 12, digest, "2026-01-01T00:00:00Z")

        val stored = JSONObject(media).getJSONObject("thumbnail").getJSONObject("persistent").getString("object_key")
        val parsed = R2ObjectKey.parse(stored)

        assertTrue(parsed.sameOwnerAs(uid))
        assertEquals("u/${R2ObjectKey.ownerScopeOf(uid)}/image/$digest.jpg", stored)
        assertTrue(MediaWire.isPersisted(media, MediaSlot.THUMBNAIL))
    }

    @Test fun `an existing reference is never overwritten`() {
        val first = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, digest, "video/mp4")
        val once = MediaWire.withPersistent("{}", MediaSlot.VIDEO, first, "video/mp4", 1, digest, "2026-01-01T00:00:00Z")

        val twice = MediaWire.withPersistent(once, MediaSlot.VIDEO, first, "video/mp4", 999, "b".repeat(64), "2027-01-01T00:00:00Z")

        val persistent = JSONObject(twice).getJSONObject("video").getJSONObject("persistent")
        assertEquals(1L, persistent.getLong("size_bytes"))
        assertEquals(digest, persistent.getString("sha256"))
    }

    @Test fun `unrelated media keys survive a write`() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, digest, "video/mp4")
        val before = JSONObject().put("legacy_bucket", "reelio-media").toString()

        val after = JSONObject(MediaWire.withPersistent(before, MediaSlot.VIDEO, key, "video/mp4", 5, digest, "2026-01-01T00:00:00Z"))

        assertEquals("reelio-media", after.getString("legacy_bucket"))
        assertTrue(MediaWire.isPersisted(after.toString(), MediaSlot.VIDEO))
        assertFalse(MediaWire.isPersisted(after.toString(), MediaSlot.THUMBNAIL))
    }

    @Test fun `a malformed column never throws and never claims a reference`() {
        assertFalse(MediaWire.isPersisted("not json", MediaSlot.VIDEO))
        assertEquals("{}", MediaWire.withoutReferences("not json"))
        assertTrue(MediaWire.withPersistent("not json", MediaSlot.VIDEO,
            R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, digest, "video/mp4"), "video/mp4", 1, digest, "t")
            .let { JSONObject(it).has("video") })
    }

    @Test fun `withoutReferences clears both slots and nothing else`() {
        val video = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, digest, "video/mp4")
        val thumb = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.IMAGE, digest, "image/jpeg")
        val media = JSONObject()
            .put("keep", 1)
            .toString()
            .let { MediaWire.withPersistent(it, MediaSlot.VIDEO, video, "video/mp4", 1, digest, "t") }
            .let { MediaWire.withPersistent(it, MediaSlot.THUMBNAIL, thumb, "image/jpeg", 1, digest, "t") }

        val cleared = JSONObject(MediaWire.withoutReferences(media))

        assertEquals(1, cleared.getInt("keep"))
        assertFalse(cleared.has("video"))
        assertFalse(cleared.has("thumbnail"))
    }

    @Test fun `the slot ceilings are the ones the acquisition path can actually produce`() {
        assertEquals(R2ObjectKey.Kind.VIDEO, MediaSlot.VIDEO.kind)
        assertEquals(R2ObjectKey.Kind.IMAGE, MediaSlot.THUMBNAIL.kind)
        assertEquals(4L * 1024 * 1024, MediaSlot.THUMBNAIL.maxBytes)
        assertTrue(MediaSlot.VIDEO.maxBytes <= 32L * 1024 * 1024)
        assertTrue("only video and its poster frame are acquired", MediaSlot.of("audio") == null)
        assertTrue(MediaSlot.of("pdf") == null)
    }

    @Test fun `the mapper publishes a persisted reference and never a source url`() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, digest, "video/mp4")
        val media = MediaWire.withPersistent("{}", MediaSlot.VIDEO, key, "video/mp4", 2048, digest, "2026-01-01T00:00:00Z")

        val outbound = RoomKnowledgeMapper.toPayload(reel(media), emptyList(), RoomKnowledgeMapper.NoObjects)
        assertTrue("mapper rejected: $outbound", outbound is RoomKnowledgeMapper.Outbound.Ready)

        val published = (outbound as RoomKnowledgeMapper.Outbound.Ready).payload
        val entry = published.getValue("media").jsonArray.single().jsonObject
        assertEquals("video", entry.getValue("kind").jsonPrimitive.content)
        assertEquals(key.value, entry.getValue("objectKey").jsonPrimitive.content)
        assertEquals(digest, entry.getValue("sha256").jsonPrimitive.content)
        assertEquals(2048L, entry.getValue("sizeBytes").jsonPrimitive.long)
    }

    private fun reel(media: String) = com.boz.reeliov1.data.local.ReelEntity(
        id = reelId,
        userId = uid,
        platform = "INSTAGRAM",
        platformContentId = "ABC123",
        canonicalIdentity = "instagram:ABC123",
        contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/ABC123",
        canonicalUrl = "https://www.instagram.com/reel/ABC123",
        metadataJson = JSONObject().put("title", "A reel").toString(),
        mediaJson = media,
        transcriptJson = """{"text":"spoken words","language":"en","segments":[{"text":"spoken","start_ms":0,"end_ms":10}]}""",
        processingJson = COMPLETED_PROCESSING,
        schemaVersion = 1,
        revision = 3,
        createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null,
        syncState = "LOCAL_ONLY",
        remoteVersion = 0,
        baseRemoteVersion = 0
    )

    private fun reelJson(media: String) = JSONObject()
        .put("id", reelId)
        .put("schema_version", 1)
        .put("revision", 1)
        .put(
            "identity",
            JSONObject()
                .put("platform", "INSTAGRAM")
                .put("canonical_identity", "instagram:ABC123")
                .put("content_type", "video")
                .put("original_url", "https://www.instagram.com/reel/ABC123")
                .put("canonical_url", "https://www.instagram.com/reel/ABC123")
                .put("aliases", org.json.JSONArray())
        )
        .put("metadata", JSONObject())
        .put("media", JSONObject(media))
        .put("transcript", JSONObject().put("text", "spoken").put("segments", org.json.JSONArray()))
        .put("processing", JSONObject(COMPLETED_PROCESSING))
        .put("created_at", "2026-01-01T00:00:00Z")
        .put("updated_at", "2026-01-01T00:00:00Z")
        .put("notes", org.json.JSONArray())

    private companion object {
        /** A record `ReelDto` accepts: a completed reel must carry both languages and a transcript. */
        const val COMPLETED_PROCESSING =
            """{"status":"completed","version":3,"groq_model":"m","started_at":"2026-01-01T00:00:00Z",""" +
                """"completed_at":"2026-01-01T00:01:00Z","ar":{"explanation":"شرح","summary":"ملخص","key_points":["نقطة"],"tags":["عربي"]},""" +
                """"en":{"explanation":"why","summary":"sum","key_points":["point"],"tags":["english"]}}"""
    }
}

package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.library.LinkDetection
import com.boz.reeliov1.data.library.LinkKind
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.RelatedLink
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
import com.boz.reeliov1.data.library.RelatedLinksStorage
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.sha256Hex
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the Room <-> knowledge projection.
 *
 * Two properties matter more than any individual field and are asserted directly:
 *
 *  1. Every payload this mapper emits is **accepted by [KnowledgeSyncPolicy]** — otherwise the real
 *     outbox would reject it and the record would never sync, at 3am, in production.
 *  2. The **payload is a fixed point** (`payload -> Room -> payload == payload`), which is what stops a
 *     pulled record from being pushed straight back out as a conflicting local edit.
 */
class RoomKnowledgeMapperTest {

    private val uid = "firebase-uid-alice"
    private val reelId = UUID.randomUUID().toString()

    // ---------------------------------------------------------------------------------------------
    // fixtures
    // ---------------------------------------------------------------------------------------------

    private fun language(
        summary: String,
        explanation: String,
        keyPoints: List<String>,
        tags: List<String>,
        title: String? = null
    ): JSONObject = JSONObject()
        .put("explanation", explanation)
        .put("summary", summary)
        .put("key_points", JSONArray(keyPoints))
        .put("tags", JSONArray(tags))
        .put("title", title ?: JSONObject.NULL)

    private fun processing(
        status: String = "completed",
        ar: JSONObject? = language("ملخص", "شرح", listOf("نقطة أولى"), listOf("عربي")),
        en: JSONObject? = language("Summary", "Explanation", listOf("First point"), listOf("english"))
    ): String = JSONObject()
        .put("status", status)
        .put("version", 3)
        .put("stage", JSONObject.NULL)
        .put("groq_model", "llama-3.1-8b")
        .put("started_at", "2024-01-02T03:04:05Z")
        .put("completed_at", if (status == "completed") "2024-01-02T03:05:00Z" else JSONObject.NULL)
        .put("failure_code", JSONObject.NULL)
        .apply { ar?.let { put("ar", it) }; en?.let { put("en", it) } }
        .toString()

    private fun metadata(
        title: String = "A reel",
        description: String = "A description",
        creator: String = "someone",
        creatorId: String = "creator-1",
        durationMs: Long = 42_000,
        publishedAt: String = "2024-01-01T00:00:00Z"
    ): String = JSONObject()
        .put("title", title)
        .put("description", description)
        .put("creator", creator)
        .put("creator_id", creatorId)
        .put("duration_ms", durationMs)
        .put("published_at", publishedAt)
        .toString()

    private fun reel(
        id: String = reelId,
        platform: String = "INSTAGRAM",
        url: String = "https://www.instagram.com/reel/ABC123",
        metadataJson: String = metadata(),
        mediaJson: String = """{"thumbnail":null,"video":null}""",
        transcriptJson: String = """{"text":"spoken words","language":"en","segments":[{"text":"spoken","start_ms":0,"end_ms":10}]}""",
        processingJson: String = processing(),
        linksJson: String = RelatedLinksStorage.NOT_RUN_JSON
    ): ReelEntity = ReelEntity(
        id = id,
        userId = uid,
        platform = platform,
        platformContentId = "ABC123",
        canonicalIdentity = "instagram:ABC123",
        contentType = "VIDEO",
        originalUrl = url,
        canonicalUrl = url,
        metadataJson = metadataJson,
        mediaJson = mediaJson,
        transcriptJson = transcriptJson,
        processingJson = processingJson,
        schemaVersion = 1,
        revision = 4,
        createdAtMs = 1_700_000_000_000,
        updatedAtMs = 1_700_000_500_000,
        deletedAtMs = null,
        syncState = "SYNCED",
        remoteVersion = 4,
        baseRemoteVersion = 4,
        linksJson = linksJson
    )

    private fun note(id: String, text: String = "a note"): NoteEntity = NoteEntity(
        id = id, reelId = reelId, userId = uid, text = text,
        createdAtMs = 1_700_000_100_000, updatedAtMs = 1_700_000_100_000,
        deletedAtMs = null, syncState = "SYNCED", remoteVersion = 1, revision = 1
    )

    private val noteA = UUID.randomUUID().toString()
    private val noteB = UUID.randomUUID().toString()

    private fun ready(source: ReelEntity, notes: List<NoteEntity> = emptyList(), catalog: RoomKnowledgeMapper.ObjectCatalog = RoomKnowledgeMapper.NoObjects): JsonObject {
        val outbound = RoomKnowledgeMapper.toPayload(source, notes, catalog)
        assertTrue("expected a publishable payload but got $outbound", outbound is RoomKnowledgeMapper.Outbound.Ready)
        return (outbound as RoomKnowledgeMapper.Outbound.Ready).payload
    }

    private fun applied(payload: JsonObject, existing: ReelEntity? = null, notes: List<NoteEntity> = emptyList(), revision: Long = 5): RoomKnowledgeMapper.Inbound.Applied {
        val inbound = RoomKnowledgeMapper.fromPayload(uid, reelId, payload, revision, NOW, existing, notes)
        assertTrue("expected the payload to apply but got $inbound", inbound is RoomKnowledgeMapper.Inbound.Applied)
        return inbound as RoomKnowledgeMapper.Inbound.Applied
    }

    /**
     * T09: absence of `notes` may mean the empty set, but an unreadable notes container may not.
     * Treating a malformed shape as empty would infer deletion from a document this build never
     * understood.
     */
    @Test
    fun `malformed notes container is rejected instead of treated as an empty set`() {
        val payload = JsonObject(ready(reel()).toMutableMap() + ("notes" to buildJsonObject { put("invalid", true) }))
        assertEquals(
            RoomKnowledgeMapper.Inbound.Rejected("MALFORMED_NOTES"),
            RoomKnowledgeMapper.fromPayload(uid, reelId, payload, 5, NOW)
        )
    }

    /** T09: a note entry without an id cannot be silently omitted from the represented ID set. */
    @Test
    fun `note entry without an id is rejected instead of silently dropped`() {
        val payload = JsonObject(
            ready(reel()).toMutableMap() + ("notes" to buildJsonArray { add(buildJsonObject { put("text", "no id") }) })
        )
        assertEquals(
            RoomKnowledgeMapper.Inbound.Rejected("MALFORMED_NOTE_ID"),
            RoomKnowledgeMapper.fromPayload(uid, reelId, payload, 5, NOW)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // T14: mixed schema 2/3 whole-document contract
    // ---------------------------------------------------------------------------------------------

    private fun goldenPayload(version: Long, withActionItems: Boolean = false): JsonObject = buildJsonObject {
        put("schemaVersion", version)
        put("title", "Golden title")
        put("originalUrl", "https://www.instagram.com/reel/GOLD123")
        put("platform", "instagram")
        put("createdAtMs", 1_700_000_000_000L)
        put("source", buildJsonObject {
            put("creator", "golden"); put("description", "golden description"); put("durationMs", 1_000L)
        })
        put("summary", buildJsonObject { put("en", "English summary"); put("ar", "ملخص") })
        put("explanation", buildJsonObject { put("en", "English explanation"); put("ar", "شرح") })
        put("keyPoints", buildJsonArray { add(buildJsonObject { put("en", "Point"); put("ar", "نقطة") }) })
        put("tags", buildJsonArray { add(JsonPrimitive("golden-tag")) })
        put("processing", buildJsonObject {
            put("status", "completed"); put("completedAt", "2024-01-02T03:05:00Z")
        })
        put("transcript", """{"text":"spoken words","segments":[]}""")
        put("notes", buildJsonArray { add(buildJsonObject { put("id", noteA); put("text", "golden note") }) })
        if (withActionItems) {
            put("actionItems", buildJsonArray { add(buildJsonObject { put("en", "do"); put("ar", "افعل") }) })
        }
    }

    /** T14/G26: schema-2 and schema-3 documents retain every representable field on round trip. */
    @Test
    fun `v2 and v3 round trip preserves representable content`() {
        for (version in 2L..KnowledgeSyncPolicy.SCHEMA_VERSION.toLong()) {
            val inbound = applied(goldenPayload(version))
            assertTrue("schema $version pending: ${inbound.pendingObjects}", inbound.pendingObjects.isEmpty())
            assertTrue("schema $version unrepresentable: ${inbound.unrepresentable}", inbound.unrepresentable.isEmpty())
            val outbound = ready(inbound.reel, inbound.notes)
            assertWireValid(outbound)
            assertEquals("Golden title", outbound.str("title"))
            assertEquals("https://www.instagram.com/reel/GOLD123", outbound.str("originalUrl"))
            assertEquals("golden", outbound.obj("source").str("creator"))
            assertEquals("golden description", outbound.obj("source").str("description"))
            assertEquals("English summary", outbound.obj("summary").str("en"))
            assertEquals("ملخص", outbound.obj("summary").str("ar"))
            assertEquals("English explanation", outbound.obj("explanation").str("en"))
            assertEquals("Point", outbound.arr("keyPoints").single().obj().str("en"))
            assertEquals(listOf("golden-tag"), outbound.arr("tags").map { it.jsonPrimitive.content })
            assertEquals(noteA, outbound.arr("notes").single().obj().str("id"))
            assertEquals("golden note", outbound.arr("notes").single().obj().str("text"))
        }
    }

    /** T14/G26: an inline field Room cannot store is surfaced, never dropped by an edit. */
    @Test
    fun `inline unrepresentable fields cannot be dropped on edit`() {
        val inbound = applied(goldenPayload(KnowledgeSyncPolicy.SCHEMA_VERSION.toLong(), withActionItems = true))
        assertTrue("actionItems must be visible: ${inbound.unrepresentable}", inbound.unrepresentable.contains("actionItems"))
    }

    /**
     * T14/G26: an already-installed whole-document writer that omits a field replaces it. This client
     * cannot constrain that binary; the test records why the rollout gate is a production blocker.
     */
    @Test
    fun `old writer replacement demonstrates rollout blocker`() {
        val existing = reel(metadataJson = metadata(description = "rich local description"))
        val oldWriter = buildJsonObject {
            put("schemaVersion", 2)
            put("title", "Old writer title")
            put("originalUrl", "https://www.instagram.com/reel/ABC123")
            put("platform", "instagram")
            put("createdAtMs", 1_700_000_000_000L)
            put("processing", buildJsonObject {
                put("status", "completed"); put("completedAt", "2024-01-02T03:05:00Z")
            })
            put("transcript", """{"text":"spoken words","segments":[]}""")
        }
        val inbound = applied(oldWriter, existing = existing)
        val metadata = JSONObject(inbound.reel.metadataJson)
        assertEquals(
            "an absent source field from an old writer replaces the local description",
            JSONObject.NULL, metadata.get("description")
        )
    }

    @Test
    fun `two-device seed fixture is readable`() {
        val seed = ReelEntity(
            id = reelId, userId = uid, platform = "INSTAGRAM", platformContentId = "p-$reelId",
            canonicalIdentity = "instagram:$reelId", contentType = "VIDEO",
            originalUrl = "https://www.instagram.com/reel/$reelId", canonicalUrl = "https://www.instagram.com/reel/$reelId",
            metadataJson = """{"title":"Two device source"}""",
            mediaJson = """{"thumbnail":null,"video":null}""",
            transcriptJson = """{"text":"transcript","segments":[]}""",
            processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"ملخص","explanation":"شرح","key_points":["نقطة"]},"en":{"summary":"summary","explanation":"why","key_points":["point"]}}""",
            schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
            deletedAtMs = null, syncState = "PENDING", remoteVersion = 0, baseRemoteVersion = 0
        )
        val live = note(noteA, "live body")
        val deleted = note(noteB, "deleted history").copy(deletedAtMs = 1_700_000_000_500L)
        val reade = runCatching { com.boz.reeliov1.data.local.RoomReelMapper.toReel(seed, listOf(live, deleted)) }
        assertTrue("shape=${reade.exceptionOrNull()}", reade.isSuccess)
        assertTrue(RoomKnowledgeMapper.toPayload(seed, listOf(live, deleted)) is RoomKnowledgeMapper.Outbound.Ready)
    }

    /** Every emitted payload must survive the real wire policy, or the outbox would reject it. */
    private fun assertWireValid(payload: JsonObject) {
        KnowledgeSyncPolicy.validate(uid, reelId, payload)
        val bytes = payload.toString().toByteArray(Charsets.UTF_8).size
        assertTrue("payload $bytes exceeds the wire budget", bytes <= KnowledgeSyncPolicy.MAX_PAYLOAD_BYTES)
    }

    // ---------------------------------------------------------------------------------------------
    // outbound: faithful serialization
    // ---------------------------------------------------------------------------------------------

    @Test
    fun outboundCarriesEveryContractField() {
        val payload = ready(reel(), listOf(note(noteA, "first"), note(noteB, "second")))
        assertWireValid(payload)

        assertEquals(KnowledgeSyncPolicy.SCHEMA_VERSION.toLong(), payload.getValue("schemaVersion").jsonPrimitive.content.toLong())
        assertEquals("A reel", payload.str("title"))
        assertEquals("https://www.instagram.com/reel/ABC123", payload.str("originalUrl"))
        assertEquals("instagram", payload.str("platform"))
        assertEquals(1_700_000_000_000L, payload.getValue("createdAtMs").jsonPrimitive.content.toLong())

        // Bilingual AI output keeps its language identity; it is never merged into one string.
        assertEquals("ملخص", payload.obj("summary").str("ar"))
        assertEquals("Summary", payload.obj("summary").str("en"))
        assertEquals("شرح", payload.obj("explanation").str("ar"))
        assertEquals("Explanation", payload.obj("explanation").str("en"))
        assertEquals(1, payload.arr("keyPoints").size)

        // Tags are the ordered union: Arabic first, then English.
        assertEquals(listOf("عربي", "english"), payload.arr("tags").map { it.jsonPrimitive.content })

        // Source metadata survives, without the internal `_legacy` marker.
        val source = payload.obj("source")
        assertEquals("A description", source.str("description"))
        assertEquals("someone", source.str("creator"))
        assertEquals("creator-1", source.str("creatorId"))
        assertEquals("2024-01-01T00:00:00Z", source.str("publishedAt"))
        assertEquals(42_000L, source.getValue("durationMs").jsonPrimitive.content.toLong())
        assertTrue("_legacy must never reach Firestore", !payload.toString().contains("_legacy"))

        // Notes carry ids and bodies, sorted so the payload is stable across calls.
        assertEquals(listOf(noteA, noteB).sorted(), payload.arr("notes").map { it.obj().str("id") })

        // The transcript column is carried whole, so segments are not lost.
        assertTrue(payload.str("transcript").contains("segments"))

        val processing = payload.obj("processing")
        assertEquals("COMPLETED", processing.str("status"))
        assertEquals("2024-01-02T03:05:00Z", processing.str("completedAt"))
        assertEquals("llama-3.1-8b", processing.obj("models").str("en"))
    }

    @Test
    fun outboundIsDeterministic() {
        val first = ready(reel(), listOf(note(noteB), note(noteA)))
        val second = ready(reel(), listOf(note(noteA), note(noteB)))
        assertEquals(first, second)
    }

    @Test
    fun deletedRowsAreNeverPublished() {
        val tombstone = reel().copy(deletedAtMs = 1_700_000_900_000)
        assertEquals(
            RoomKnowledgeMapper.Outbound.Rejected("DELETED_ROW"),
            RoomKnowledgeMapper.toPayload(tombstone, emptyList())
        )
    }

    @Test
    fun `over-budget inline notes are a visible rejection, not an escaped exception`() {
        val notes = (1..5).map {
            note(UUID.randomUUID().toString(), "a".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES))
        }
        assertEquals(
            RoomKnowledgeMapper.Outbound.Rejected("PAYLOAD_TOO_LARGE"),
            RoomKnowledgeMapper.toPayload(reel(), notes)
        )
    }

    @Test
    fun `canonical media without a digest is a visible rejection, not an escaped exception`() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, "media-1", "video/mp4").value
        val mediaJson =
            """{"thumbnail":null,"video":{"persistent":{"object_key":"$key","mime_type":"video/mp4","size_bytes":10,"sha256":null}}}"""
        val outbound = runCatching {
            RoomKnowledgeMapper.toPayload(reel(mediaJson = mediaJson), emptyList())
        }.getOrElse { RoomKnowledgeMapper.Outbound.Rejected("THREW:${it::class.simpleName}") }
        assertEquals(RoomKnowledgeMapper.Outbound.Rejected("MALFORMED_MEDIA"), outbound)
    }

    @Test
    fun youtubeWatchUrlsPublishAsQueryFreeVideoLinks() {
        for (url in listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://m.youtube.com/watch?feature=share&v=dQw4w9WgXcQ&token=secret"
        )) {
            val payload = ready(reel(url = url).copy(platform = "YOUTUBE"))
            assertEquals("https://youtu.be/dQw4w9WgXcQ", payload.str("originalUrl"))
            assertWireValid(payload)
            assertTrue(!payload.toString().contains("secret"))
            val restored = applied(payload)
            assertEquals("dQw4w9WgXcQ", restored.reel.platformContentId)
            assertEquals(payload, ready(restored.reel, restored.notes))
        }
    }

    @Test
    fun ambiguousOrUnsafeWatchUrlsRemainRejected() {
        for (url in listOf(
            "https://youtube.com.evil.test/watch?v=dQw4w9WgXcQ",
            "https://youtube.com@evil.test/watch?v=dQw4w9WgXcQ",
            "https://youtube.com/watch?v=dQw4w9WgXcQ#fragment",
            "https://youtube.com/watch?v=dQw4w9WgXcQ&v=aaaaaaaaaaa",
            "https://youtube.com/watch?v=bad",
            "https://youtube.com/watch?feature=share",
            "https://youtube.com:444/watch?v=dQw4w9WgXcQ",
            "https://youtube.com/playlist?v=dQw4w9WgXcQ",
            "https://cdn.example.com/v.mp4?X-Amz-Signature=abc"
        )) {
            assertEquals(url, RoomKnowledgeMapper.Outbound.Rejected("UNSUPPORTED_URL"),
                RoomKnowledgeMapper.toPayload(reel(url = url), emptyList()))
        }
    }

    @Test
    fun signedOrCredentialBearingUrlsAreRejected() {
        val signed = reel(url = "https://cdn.example.com/v.mp4?X-Amz-Signature=abc")
        assertEquals(
            RoomKnowledgeMapper.Outbound.Rejected("UNSUPPORTED_URL"),
            RoomKnowledgeMapper.toPayload(signed, emptyList())
        )
    }

    @Test
    fun aiTitleIsUsedWhenMetadataHasNone() {
        val noTitle = reel(
            metadataJson = JSONObject(metadata()).put("title", JSONObject.NULL).toString(),
            processingJson = processing(
                ar = language("ملخص", "شرح", listOf("نقطة"), listOf("عربي"), title = "عنوان"),
                en = language("Summary", "Explanation", listOf("First point"), listOf("english"), title = "Title")
            )
        )
        assertEquals("عنوان", ready(noTitle).str("title"))
    }

    @Test
    fun aTitlelessReelIsRejectedRatherThanPublished() {
        val untitled = reel(
            metadataJson = JSONObject(metadata()).put("title", JSONObject.NULL).toString(),
            processingJson = processing(ar = null, en = null)
        )
        assertEquals(
            RoomKnowledgeMapper.Outbound.Rejected("MISSING_TITLE"),
            RoomKnowledgeMapper.toPayload(untitled, emptyList())
        )
    }

    // ---------------------------------------------------------------------------------------------
    // outbound: oversize content becomes a reference, never a truncation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun oversizeContentIsReportedAsWorkInsteadOfTruncated() {
        val big = "س".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES) // 2 bytes per char: double the budget
        val oversized = reel(
            processingJson = processing(
                ar = language(big, "شرح", listOf("نقطة"), listOf("عربي")),
                en = language("Summary", "Explanation", listOf("First point"), listOf("english"))
            )
        )
        val outbound = RoomKnowledgeMapper.toPayload(oversized, emptyList())
        assertTrue(outbound is RoomKnowledgeMapper.Outbound.NeedsObjects)
        val missing = (outbound as RoomKnowledgeMapper.Outbound.NeedsObjects).missing
        assertEquals(listOf("summary:ar"), missing.map { it.slot })
        assertEquals(RoomKnowledgeMapper.Reason.CONTENT_OVERFLOW, missing.single().reason)
        assertEquals(big.toByteArray(Charsets.UTF_8).size.toLong(), missing.single().bytes)
        assertEquals(sha256Hex(big), missing.single().sha256)
    }

    @Test
    fun anUploadedObjectCompletesThePayloadAsAnOwnerScopedReference() {
        val big = "x".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1)
        val oversized = reel(
            processingJson = processing(
                ar = language("ملخص", "شرح", listOf("نقطة"), listOf("عربي")),
                en = language(big, "Explanation", listOf("First point"), listOf("english"))
            )
        )
        val stored = RoomKnowledgeMapper.StoredObject(
            objectKey = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, "reel-content-1", "text/plain"),
            mime = "text/plain",
            sizeBytes = big.toByteArray(Charsets.UTF_8).size.toLong(),
            sha256 = sha256Hex(big)
        )
        val payload = ready(oversized, catalog = { sha256 -> stored.takeIf { it.sha256 == sha256 } })
        assertWireValid(payload)

        val content = payload.obj("summary").obj("en")
        assertEquals(stored.objectKey.value, content.str("objectKey"))
        assertEquals(stored.sha256, content.str("sha256"))
        // Nothing is inline any more: no truncated copy can be mistaken for the real value.
        assertNull(content["text"])
        assertTrue(R2ObjectKey.parseOwned(uid, content.str("objectKey")).sameOwnerAs(uid))
    }

    @Test
    fun transcriptOverflowUsesTheTranscriptKind() {
        val segments = (1..400).joinToString(",") { """{"text":"segment $it","start_ms":$it,"end_ms":${it + 1}}""" }
        val bigTranscript = """{"text":"spoken words","segments":[$segments]}"""
        val outbound = RoomKnowledgeMapper.toPayload(reel(transcriptJson = bigTranscript), emptyList())
        val missing = (outbound as RoomKnowledgeMapper.Outbound.NeedsObjects).missing
        assertEquals("transcript", missing.single().slot)
        assertEquals(R2ObjectKey.Kind.TRANSCRIPT, missing.single().kind)
        assertEquals("application/json", missing.single().mime)
    }

    // ---------------------------------------------------------------------------------------------
    // outbound: media
    // ---------------------------------------------------------------------------------------------

    @Test
    fun persistedMediaIsReferencedButSignedSourceUrlsNeverAre() {
        val digest = "b".repeat(64)
        val media = """{
            "thumbnail":{"state":"persisted","source_url":null,"source_expires_at":null,
              "persistent":{"storage":"r2","bucket":"primary","object_key":"reelio/thumb.jpg",
                            "mime_type":"image/jpeg","size_bytes":2048,
                            "persisted_at":"2024-01-02T03:04:05Z","sha256":"$digest"}},
            "video":{"state":"source","source_url":"https://cdn.example.com/v.mp4",
              "source_expires_at":"2024-01-02T04:04:05Z","persistent":null}}"""
        val stored = RoomKnowledgeMapper.StoredObject(
            objectKey = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.IMAGE, "thumb-1", "image/jpeg"),
            mime = "image/jpeg", sizeBytes = 2048, sha256 = digest
        )
        val payload = ready(reel(mediaJson = media), catalog = { sha -> stored.takeIf { it.sha256 == sha } })
        assertWireValid(payload)
        val entries = payload.arr("media")
        assertEquals(1, entries.size)
        assertEquals("thumbnail", entries.single().obj().str("kind"))
        assertEquals(stored.objectKey.value, entries.single().obj().str("objectKey"))
        // A transient source URL is never knowledge, and a signed one must never reach Firestore.
        assertTrue(!payload.toString().contains("cdn.example.com"))
        assertTrue(!payload.toString().contains("X-Amz-Signature"))
    }

    @Test
    fun legacyMediaKeyWithoutAStoredCopyIsReportedAsWork() {
        val media = """{"thumbnail":null,"video":{"state":"persisted","source_url":null,"source_expires_at":null,
            "persistent":{"storage":"r2","bucket":"primary","object_key":"reelio/legacy/v.mp4",
                          "mime_type":"video/mp4","size_bytes":4096,
                          "persisted_at":"2024-01-02T03:04:05Z","sha256":null}}}"""
        val outbound = RoomKnowledgeMapper.toPayload(reel(mediaJson = media), emptyList())
        val missing = (outbound as RoomKnowledgeMapper.Outbound.NeedsObjects).missing
        assertEquals("media:video", missing.single().slot)
        assertEquals(RoomKnowledgeMapper.Reason.MEDIA_CHECKSUM_UNKNOWN, missing.single().reason)
    }

    @Test
    fun aCanonicalMediaKeyIsEmittedAsIs() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, "video-upload-1", "video/mp4")
        val digest = "c".repeat(64)
        val media = """{"thumbnail":null,"video":{"state":"persisted","source_url":null,"source_expires_at":null,
            "persistent":{"storage":"r2","bucket":"primary","object_key":"${key.value}",
                          "mime_type":"video/mp4","size_bytes":8192,
                          "persisted_at":"2024-01-02T03:04:05Z","sha256":"$digest"}}}"""
        val payload = ready(reel(mediaJson = media))
        assertWireValid(payload)
        assertEquals(key.value, payload.arr("media").single().obj().str("objectKey"))
    }

    // ---------------------------------------------------------------------------------------------
    // inbound: safe application
    // ---------------------------------------------------------------------------------------------

    @Test
    fun inboundRestoresTheWholeRecord() {
        val payload = ready(reel(), listOf(note(noteA, "kept")))
        val applied = applied(payload)

        assertEquals(uid, applied.reel.userId)
        assertEquals("A reel", JSONObject(applied.reel.metadataJson).getString("title"))
        assertEquals("A description", JSONObject(applied.reel.metadataJson).getString("description"))
        assertEquals(42_000L, JSONObject(applied.reel.metadataJson).getLong("duration_ms"))
        assertEquals("completed", JSONObject(applied.reel.processingJson).getString("status"))
        assertEquals("ملخص", JSONObject(applied.reel.processingJson).getJSONObject("ar").getString("summary"))
        assertEquals("Summary", JSONObject(applied.reel.processingJson).getJSONObject("en").getString("summary"))
        assertEquals("spoken words", JSONObject(applied.reel.transcriptJson).getString("text"))
        assertEquals("instagram", applied.reel.canonicalIdentity!!.substringBefore(':'))
        assertEquals(1, applied.notes.size)
        assertEquals("kept", applied.notes.single().text)
        assertEquals("SYNCED", applied.reel.syncState)
        assertEquals(5L, applied.reel.remoteVersion)
    }

    /** The load-bearing property: a pulled record must not come back out as a different payload. */
    @Test
    fun thePayloadIsAFixedPoint() {
        val original = ready(reel(), listOf(note(noteA, "kept"), note(noteB)))
        val applied = applied(original)
        val reparsed = ready(applied.reel, applied.notes)
        assertEquals(original, reparsed)
        assertWireValid(reparsed)
    }

    @Test
    fun aFixedPointHoldsWhenTheTwoLanguagesHaveDifferentKeyPointCounts() {
        val original = ready(
            reel(processingJson = processing(
                ar = language("ملخص", "شرح", listOf("واحد", "اثنان", "ثلاثة"), listOf("عربي")),
                en = language("Summary", "Explanation", listOf("One"), listOf("english", "extra"))
            ))
        )
        val applied = applied(original)
        assertEquals(original, ready(applied.reel, applied.notes))
    }

    @Test
    fun arabicAndEnglishContentNeverCrossContaminate() {
        val payload = ready(reel())
        val applied = applied(payload)
        val ar = JSONObject(applied.reel.processingJson).getJSONObject("ar")
        val en = JSONObject(applied.reel.processingJson).getJSONObject("en")
        assertEquals("ملخص", ar.getString("summary"))
        assertEquals("Summary", en.getString("summary"))
        assertEquals("نقطة أولى", ar.getJSONArray("key_points").getString(0))
        assertEquals("First point", en.getJSONArray("key_points").getString(0))
    }

    // ---------------------------------------------------------------------------------------------
    // related links (schema 4)
    // ---------------------------------------------------------------------------------------------

    private fun link(id: String, url: String, origin: LinkOrigin = LinkOrigin.USER) =
        RelatedLink(id, url, LinkKind.WEBSITE, origin, 7L)

    private fun linksJson(vararg items: RelatedLink, detection: LinkDetection = LinkDetection.DONE) =
        RelatedLinksCodec.encode(RelatedLinks(detection, items.toList()))

    @Test
    fun `a reel without link state is written at the base schema with no links field`() {
        val payload = ready(reel())
        assertEquals(KnowledgeSyncPolicy.SCHEMA_VERSION.toLong(), payload.getValue("schemaVersion").jsonPrimitive.content.toLong())
        assertTrue(!payload.containsKey("links"))
    }

    @Test
    fun `a reel with link state is written at the links schema and is wire valid`() {
        val payload = ready(reel(linksJson = linksJson(link("l1", "https://widget.dev"), link("l2", "https://b.dev", LinkOrigin.DETECTED))))
        assertWireValid(payload)
        assertEquals(KnowledgeSyncPolicy.LINKS_SCHEMA_VERSION.toLong(), payload.getValue("schemaVersion").jsonPrimitive.content.toLong())
        assertEquals(listOf("l1", "l2"), payload.obj("links").arr("items").map { it.obj().str("id") })
        assertEquals("DONE", payload.obj("links").str("detection"))
    }

    @Test
    fun `detection that ran and found nothing is still published so other devices learn it`() {
        val payload = ready(reel(linksJson = linksJson()))
        assertWireValid(payload)
        assertEquals(0, payload.obj("links").arr("items").size)
    }

    /**
     * 4.1: an installed build that only knows schema 3 treats a higher version as a future schema and
     * holds without writing (`FutureSchema`), so it cannot rewrite the whole document without links.
     */
    @Test
    fun `a links document is a future schema for a build that only knows the base schema`() {
        val payload = ready(reel(linksJson = linksJson(link("l1", "https://widget.dev"))))
        val version = payload.getValue("schemaVersion").jsonPrimitive.content.toLong()
        assertTrue(version > KnowledgeSyncPolicy.SCHEMA_VERSION)
    }

    @Test
    fun `links round trip through the payload as a fixed point`() {
        val original = reel(linksJson = linksJson(link("l1", "https://widget.dev"), link("l2", "https://docs.b.dev/x", LinkOrigin.DETECTED)))
        val payload = ready(original)
        val back = applied(payload).reel
        assertEquals(RelatedLinksCodec.decode(original.linksJson).links, RelatedLinksCodec.decode(back.linksJson).links)
        assertEquals(payload, ready(back))
    }

    @Test
    fun `invalid inbound link elements are dropped and reported while valid ones apply`() {
        val payload = JsonObject(ready(reel(linksJson = linksJson(link("l1", "https://widget.dev")))).toMutableMap().also {
            it["links"] = buildJsonObject {
                put("detection", "DONE")
                put("items", buildJsonArray {
                    add(buildJsonObject { put("id", "ok"); put("url", "https://widget.dev"); put("kind", "WEBSITE"); put("origin", "USER"); put("createdAtMs", 1L) })
                    add(buildJsonObject { put("id", "bad"); put("url", "javascript:alert(1)"); put("kind", "WEBSITE"); put("origin", "USER"); put("createdAtMs", 1L) })
                })
            }
        })
        val result = applied(payload)
        assertEquals(listOf("ok"), RelatedLinksCodec.decode(result.reel.linksJson).links.items.map { it.id })
        assertTrue(result.unrepresentable.contains("links"))
    }

    @Test
    fun `an unreadable links container keeps the local links and is reported`() {
        val existing = reel(linksJson = linksJson(link("l1", "https://widget.dev")))
        val payload = JsonObject(ready(existing).toMutableMap().also { it["links"] = buildJsonArray { add(JsonPrimitive("x")) } })
        val result = applied(payload, existing = existing)
        assertEquals(existing.linksJson, result.reel.linksJson)
        assertTrue(result.unrepresentable.contains("links"))
    }

    @Test
    fun `a base schema document never discards the links already stored locally`() {
        val existing = reel(linksJson = linksJson(link("l1", "https://widget.dev")))
        val payload = ready(reel())
        assertEquals(existing.linksJson, applied(payload, existing = existing).reel.linksJson)
    }

    @Test
    fun `links that would overflow the record are left out so the reel still publishes`() {
        val long = "https://widget.dev/" + "a".repeat(1_900)
        val many = (1 until 20).map { link("l$it", "$long$it") }.toTypedArray()
        val outbound = RoomKnowledgeMapper.toPayload(reel(linksJson = linksJson(*many)), emptyList())
        assertTrue("expected Ready but was $outbound", outbound is RoomKnowledgeMapper.Outbound.Ready)
        val payload = (outbound as RoomKnowledgeMapper.Outbound.Ready).payload
        assertTrue(!payload.containsKey("links"))
        assertEquals(KnowledgeSyncPolicy.SCHEMA_VERSION.toLong(), payload.getValue("schemaVersion").jsonPrimitive.content.toLong())
        assertWireValid(payload)
    }

    @Test
    fun futureSchemaIsNeverGuessedAt() {
        val payload = JSONObject(ready(reel()).toString()).put("schemaVersion", 9).toString()
        val inbound = RoomKnowledgeMapper.fromPayload(
            uid, reelId, kotlinx.serialization.json.Json.parseToJsonElement(payload) as JsonObject, 1, NOW
        )
        assertEquals(RoomKnowledgeMapper.Inbound.FutureSchema(9), inbound)
    }

    @Test
    fun anOlderSchemaIsRejectedRatherThanHalfApplied() {
        val payload = JSONObject(ready(reel()).toString()).put("schemaVersion", 1).toString()
        val inbound = RoomKnowledgeMapper.fromPayload(
            uid, reelId, kotlinx.serialization.json.Json.parseToJsonElement(payload) as JsonObject, 1, NOW
        )
        assertEquals(RoomKnowledgeMapper.Inbound.Rejected("UNSUPPORTED_SCHEMA_VERSION"), inbound)
    }

    @Test
    fun aPlatformRoomCannotStoreIsRejected() {
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString()).put("platform", "other").toString()
        ) as JsonObject
        assertEquals(
            RoomKnowledgeMapper.Inbound.Rejected("PLATFORM_NOT_LOCAL"),
            RoomKnowledgeMapper.fromPayload(uid, reelId, payload, 1, NOW)
        )
    }

    @Test
    fun fieldTheLocalModelCannotHoldIsReportedNotDropped() {
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString())
                .put("actionItems", JSONArray().put(JSONObject().put("ar", "افعل").put("en", "Do")))
                .toString()
        ) as JsonObject
        val applied = applied(payload)
        assertTrue(applied.unrepresentable.contains("actionItems"))
    }

    @Test
    fun unknownOptionalFieldIsReportedAndIgnored() {
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString()).put("futureField", "value").toString()
        ) as JsonObject
        val applied = applied(payload)
        assertTrue(applied.unrepresentable.contains("futureField"))
        assertEquals("A reel", JSONObject(applied.reel.metadataJson).getString("title"))
    }

    @Test
    fun aCompletedRecordWithoutBothLanguagesIsRefused() {
        val broken = JSONObject(ready(reel()).toString())
            .put("summary", JSONObject().put("en", "only english"))
            .put("explanation", JSONObject().put("en", "only english"))
            .put("keyPoints", JSONArray().put(JSONObject().put("en", "point")))
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(broken.toString()) as JsonObject
        assertEquals(
            RoomKnowledgeMapper.Inbound.Rejected("INCOMPLETE_COMPLETED_RECORD"),
            RoomKnowledgeMapper.fromPayload(uid, reelId, payload, 1, NOW)
        )
    }

    @Test
    fun perLanguageAiTitlesSurviveAPullBecauseTheWireCannotCarryThem() {
        val existing = reel(
            processingJson = processing(
                ar = language("ملخص", "شرح", listOf("نقطة أولى"), listOf("عربي"), title = "عنوان"),
                en = language("Summary", "Explanation", listOf("First point"), listOf("english"), title = "Title")
            )
        )
        val applied = applied(ready(reel()), existing = existing)
        val ar = JSONObject(applied.reel.processingJson).getJSONObject("ar")
        assertEquals("عنوان", ar.getString("title"))
    }

    @Test
    fun importedProvenanceSurvivesAPull() {
        val legacy = JSONObject()
            .put("created_at", "2023-05-05T05:05:05Z")
            .put("updated_at", "2023-05-06T05:05:05Z")
            .put("aliases", JSONArray())
        val existing = reel(metadataJson = JSONObject(metadata()).put("_legacy", legacy).toString())
        val applied = applied(ready(reel()), existing = existing)
        assertEquals("2023-05-05T05:05:05Z", JSONObject(applied.reel.metadataJson).getJSONObject("_legacy").getString("created_at"))
    }

    @Test
    fun identityTierIsPreservedRatherThanReinvented() {
        val existing = reel().copy(canonicalIdentity = "instagram:server-owned", platformContentId = "server-id")
        val applied = applied(ready(reel()), existing = existing)
        assertEquals("instagram:server-owned", applied.reel.canonicalIdentity)
        assertEquals("server-id", applied.reel.platformContentId)
    }

    @Test
    fun aNonUuidIdIsRejectedBecauseTheLocalReaderRequiresOne() {
        val payload = ready(reel())
        assertEquals(
            RoomKnowledgeMapper.Inbound.Rejected("LOCAL_SHAPE_INVALID"),
            RoomKnowledgeMapper.fromPayload(uid, "reel_1", payload, 1, NOW)
        )
    }

    @Test
    fun aNoteBodyThatOnlyExistsInR2KeepsTheLocalCopy() {
        val big = "y".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1)
        val stored = RoomKnowledgeMapper.StoredObject(
            objectKey = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, "note-body-1", "text/plain"),
            mime = "text/plain", sizeBytes = big.length.toLong(), sha256 = sha256Hex(big)
        )
        val payload = ready(reel(), listOf(note(noteA, big)), catalog = { sha -> stored.takeIf { it.sha256 == sha } })
        val local = note(noteA, "the device's copy")
        val applied = applied(payload, notes = listOf(local))
        assertEquals("the device's copy", applied.notes.single().text)
        assertEquals(listOf("note:$noteA"), applied.pendingObjects.map { it.slot })
    }

    @Test
    fun mediaFromTheCloudIsRestoredAsAPersistedReference() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, "video-1", "video/mp4")
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString())
                .put("media", JSONArray().put(JSONObject()
                    .put("kind", "video").put("mime", "video/mp4").put("sizeBytes", 1024)
                    .put("sha256", "d".repeat(64)).put("objectKey", key.value)))
                .toString()
        ) as JsonObject
        val applied = applied(payload)
        val video = JSONObject(applied.reel.mediaJson).getJSONObject("video")
        assertEquals("persisted", video.getString("state"))
        assertEquals(key.value, video.getJSONObject("persistent").getString("object_key"))
        // A reference is durable cloud state; it is not a queued local download.
        assertTrue(applied.pendingObjects.isEmpty())
    }

    @Test
    fun aDeviceThatAlreadyHoldsTheMediaDoesNotQueueADownload() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, "video-1", "video/mp4")
        val heldMedia = """{"thumbnail":null,"video":{"state":"persisted","source_url":null,"source_expires_at":null,
            "persistent":{"storage":"r2","bucket":"primary","object_key":"reelio/local-video.mp4",
                          "mime_type":"video/mp4","size_bytes":1024,
                          "persisted_at":"2024-01-02T03:04:05Z","sha256":"${"d".repeat(64)}"}}}"""
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString())
                .put("media", JSONArray().put(JSONObject()
                    .put("kind", "video").put("mime", "video/mp4").put("sizeBytes", 1024)
                    .put("sha256", "d".repeat(64)).put("objectKey", key.value)))
                .toString()
        ) as JsonObject
        val applied = applied(payload, existing = reel(mediaJson = heldMedia))
        assertTrue(applied.pendingObjects.isEmpty())
        // The cloud reference replaces the device-local one: it is the only copy both devices share.
        assertEquals(key.value, JSONObject(applied.reel.mediaJson).getJSONObject("video")
            .getJSONObject("persistent").getString("object_key"))
    }

    // --- T3: inbound media is lossless ------------------------------------------------------------
    // A media entry the mapper cannot represent must hold the whole document, never be skipped while
    // the apply claims to have carried the complete record. Every case below is durable and visible:
    // the bridge maps a rejection or a non-empty `unrepresentable` list to a recovery hold that keeps
    // the full remote base and writes no watermark.

    private fun withMedia(vararg entries: JSONObject): JsonObject =
        kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString()).put("media", JSONArray(entries.toList())).toString()
        ) as JsonObject

    private fun mediaEntry(
        slot: String,
        key: String,
        mime: String,
        size: Long = 1024,
        sha: String = "d".repeat(64)
    ) = JSONObject()
        .put("kind", slot).put("mime", mime).put("sizeBytes", size).put("sha256", sha).put("objectKey", key)

    private fun videoKey() = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, "video-1", "video/mp4")
    private fun imageKey() = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.IMAGE, "thumb-1", "image/png")

    private fun rejected(payload: JsonObject, existing: ReelEntity? = null): String {
        val inbound = RoomKnowledgeMapper.fromPayload(uid, reelId, payload, 5, NOW, existing, emptyList())
        assertTrue("expected a rejection but got $inbound", inbound is RoomKnowledgeMapper.Inbound.Rejected)
        return (inbound as RoomKnowledgeMapper.Inbound.Rejected).code
    }

    @Test
    fun aNonObjectMediaEntryIsRejectedRatherThanSkipped() {
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString()).put("media", JSONArray().put("not-an-object")).toString()
        ) as JsonObject
        assertEquals("MALFORMED_MEDIA", rejected(payload))
    }

    @Test
    fun aMediaContainerThatIsNotAnArrayIsRejected() {
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString()).put("media", "not-a-list").toString()
        ) as JsonObject
        assertEquals("MALFORMED_MEDIA", rejected(payload))
    }

    @Test
    fun aMediaEntryWithoutAKeyIsRejected() {
        val entry = JSONObject()
            .put("kind", "video").put("mime", "video/mp4").put("sizeBytes", 1024).put("sha256", "d".repeat(64))
        assertEquals("MALFORMED_MEDIA_KEY", rejected(withMedia(entry)))
    }

    @Test
    fun aMediaSlotWhoseKeyKindDoesNotMatchTheSlotIsRejected() {
        // A thumbnail key can never stand in for the video slot, even with a video MIME type.
        assertEquals("MEDIA_KIND_MISMATCH", rejected(withMedia(mediaEntry("video", imageKey().value, "video/mp4"))))
    }

    @Test
    fun aMediaEntryWithAnInvalidDigestOrSizeIsRejected() {
        assertEquals(
            "MALFORMED_MEDIA",
            rejected(withMedia(mediaEntry("video", videoKey().value, "video/mp4", sha = "not-a-digest")))
        )
        assertEquals(
            "MALFORMED_MEDIA",
            rejected(withMedia(mediaEntry("video", videoKey().value, "video/mp4", size = 0)))
        )
    }

    @Test
    fun duplicateEntriesForOneSlotAreRejectedAsAmbiguous() {
        val payload = withMedia(
            mediaEntry("video", videoKey().value, "video/mp4"),
            mediaEntry("video", videoKey().value, "video/mp4")
        )
        assertEquals("MEDIA_SLOT_DUPLICATE", rejected(payload))
    }

    @Test
    fun aDeviceSlotTheModelCannotHoldIsRetainedAsUnrepresentableRatherThanDropped() {
        val audio = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.AUDIO, "audio-1", "audio/mpeg")
        val inbound = RoomKnowledgeMapper.fromPayload(
            uid, reelId, withMedia(mediaEntry("audio", audio.value, "audio/mpeg")), 5, NOW
        )
        assertTrue("expected the record to be held, not applied, but got $inbound", inbound is RoomKnowledgeMapper.Inbound.Applied)
        assertEquals(listOf("media:audio"), (inbound as RoomKnowledgeMapper.Inbound.Applied).unrepresentable)
    }

    @Test
    fun aCarriedReferenceOutsideThisOwnerIsRejectedBeforeItIsTrusted() {
        // No media arrived, so the device's existing reference would be carried forward verbatim.
        // A retained foreign reference would then be trusted by every later resolver on this device.
        val foreign = R2ObjectKey.allocate("someone-else", R2ObjectKey.Kind.IMAGE, "thumb-1", "image/png")
        val carried = JSONObject().put(
            "thumbnail",
            JSONObject().put("state", "persisted").put("persistent", JSONObject().put("object_key", foreign.value))
        )
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString()).toString()
        ) as JsonObject
        assertEquals(
            "CROSS_OWNER_OBJECT_REFERENCE",
            rejected(payload, existing = reel(mediaJson = carried.toString()))
        )
    }

    @Test
    fun aLegacyFlatKeyCarriedReferenceIsNamedAndHeldRatherThanBlamingTheRemote() {
        // The legacy importer can leave a flat key such as `reelio/video.mp4` on a real Room row. No
        // media arrived, so it would be carried forward. It is not canonical, so it is not trusted;
        // the hold names the slot so review can repair the local reference instead of seeing a
        // misleading MALFORMED_MEDIA about a well-formed remote document.
        val carried = JSONObject().put(
            "video",
            JSONObject().put("state", "persisted").put("persistent", JSONObject().put("object_key", "reelio/video.mp4"))
        )
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            JSONObject(ready(reel()).toString()).toString()
        ) as JsonObject
        val inbound = RoomKnowledgeMapper.fromPayload(
            uid, reelId, payload, 5, NOW, reel(mediaJson = carried.toString()), emptyList()
        )
        assertTrue("expected a durable hold but got $inbound", inbound is RoomKnowledgeMapper.Inbound.Applied)
        assertEquals(
            listOf("media:video:local-reference-invalid"),
            (inbound as RoomKnowledgeMapper.Inbound.Applied).unrepresentable
        )
    }

    @Test
    fun theDocumentIdIsTheReelIdAndNoteIdsComeFromThePayload() {
        val payload = ready(reel(), listOf(note(noteA)))
        val applied = applied(payload)
        assertEquals(reelId, applied.reel.id)
        assertEquals(listOf(noteA), applied.notes.map { it.id })
        assertEquals(reelId, applied.notes.single().reelId)
    }

    private companion object {
        const val NOW = 1_700_002_000_000L
    }
}

private fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("missing string $key")

private fun JsonObject.obj(key: String): JsonObject = this.getValue(key) as JsonObject

private fun JsonObject.arr(key: String): List<kotlinx.serialization.json.JsonElement> =
    this.getValue(key) as kotlinx.serialization.json.JsonArray

private fun kotlinx.serialization.json.JsonElement.obj(): JsonObject = this as JsonObject

private fun JsonObject.obj(): JsonObject = this

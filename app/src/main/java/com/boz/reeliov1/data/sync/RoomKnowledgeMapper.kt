package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.library.RelatedLinksCodec
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksStorage
import com.boz.reeliov1.data.home.SourceRoute
import com.boz.reeliov1.data.home.SourceValidation
import com.boz.reeliov1.data.home.SourceValidator
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.RoomReelMapper
import com.boz.reeliov1.data.local.sha256Hex
import java.time.Instant
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * The missing half of the knowledge tier: a deterministic, reversible projection between a Room reel
 * row and the [KnowledgeSyncPolicy] payload stored in Firestore.
 *
 * The two directions have deliberately different jobs, and conflating them is what makes sync code
 * lose data:
 *
 *  - **Outbound** ([toPayload]) is *faithful*: every field the wire contract can carry is carried, and
 *    anything it cannot carry comes back as a structured [Outbound.NeedsObjects] or
 *    [Outbound.Rejected] instead of being truncated. A payload silently poorer than the row it came
 *    from is worse than no payload at all, because the second device then overwrites the richer copy.
 *  - **Inbound** ([fromPayload]) is *safe*: it never writes a row the app cannot read back, and it
 *    merges rather than replaces for the facts the wire contract does not carry (per-language AI
 *    titles, the identity tier, this device's already-persisted media). Anything it genuinely cannot
 *    represent is listed in [Inbound.Applied.unrepresentable].
 *
 * The invariant that keeps sync convergent is not `Room -> payload -> Room == Room` (the contract is
 * intentionally narrower than the row) but the **payload fixed point**:
 *
 *     payload -> Room -> payload == payload
 *
 * which is what stops a pulled record from bouncing straight back out as a conflicting local edit.
 *
 * Bytes never travel inline past [KnowledgeSyncPolicy.INLINE_TEXT_BYTES]; larger values become an
 * owner-scoped [R2ObjectKey] reference, and the mapper refuses to emit a reference to an object it was
 * never told exists ([ObjectCatalog]). So "content too large" becomes a *work item* — upload these
 * digests — not a truncation.
 */
object RoomKnowledgeMapper {

    /** Content digests the caller has already durably stored under a canonical, owner-scoped key. */
    fun interface ObjectCatalog {
        /** @return the stored object for [sha256], or null when the bytes are still local-only. */
        fun find(sha256: String): StoredObject?
    }

    /** Nothing has been stored yet: every oversize value is reported as missing. */
    val NoObjects = ObjectCatalog { null }

    /** A referencable R2 object. [objectKey] is a valid [R2ObjectKey] owned by the caller. */
    data class StoredObject(
        val objectKey: R2ObjectKey,
        val mime: String,
        val sizeBytes: Long,
        val sha256: String
    ) {
        fun toJson(): JsonObject = buildJsonObject {
            put("objectKey", objectKey.value)
            put("mime", mime)
            put("sizeBytes", sizeBytes)
            put("sha256", sha256)
        }
    }

    /** One piece of work the caller must complete before the record can be published losslessly. */
    data class MissingObject(
        /** Stable slot address, e.g. `summary:ar`, `transcript`, `note:<id>`, `media:video`. */
        val slot: String,
        val reason: Reason,
        val mime: String,
        val sha256: String,
        val bytes: Long,
        val kind: R2ObjectKey.Kind
    )

    enum class Reason {
        /** Text exceeded the inline budget and is not in R2 yet. */
        CONTENT_OVERFLOW,

        /** A persisted media object still carries the legacy bucket key, so it is not addressable. */
        MEDIA_KEY_NOT_CANONICAL,

        /** A persisted media object cannot be addressed at all: its digest was never recorded. */
        MEDIA_CHECKSUM_UNKNOWN
    }

    sealed interface Outbound {
        data class Ready(val payload: JsonObject) : Outbound

        /** Not publishable yet. Upload [missing] and retry with a catalog that resolves them. */
        data class NeedsObjects(val missing: List<MissingObject>) : Outbound

        /** Permanently unrepresentable: never enqueue, because the outbox would retry it forever. */
        data class Rejected(val code: String) : Outbound
    }

    sealed interface Inbound {
        data class Applied(
            val reel: ReelEntity,
            /** Live notes to upsert. Local notes are never deleted here: tombstones own that. */
            val notes: List<NoteEntity>,
            /** Referenced objects this device does not hold yet; the transfer layer must fetch them. */
            val pendingObjects: List<MissingObject>,
            /** Slots the Room model cannot store. Reported so nothing disappears without a trace. */
            val unrepresentable: List<String>
        ) : Inbound

        data class Rejected(val code: String) : Inbound

        /** Written by a newer client. Keep local data untouched; never guess at an unknown shape. */
        data class FutureSchema(val version: Long) : Inbound
    }

    /** Rejects travel as exceptions internally so the happy path stays linear; none escape. */
    private class Reject(val code: String) : Exception(code)

    // ---------------------------------------------------------------------------------------------
    // Room -> payload
    // ---------------------------------------------------------------------------------------------

    fun toPayload(
        reel: ReelEntity,
        notes: List<NoteEntity>,
        catalog: ObjectCatalog = NoObjects
    ): Outbound {
        if (reel.deletedAtMs != null) return Outbound.Rejected("DELETED_ROW")
        val missing = mutableListOf<MissingObject>()
        return try {
            val meta = runCatching { JSONObject(reel.metadataJson) }.getOrNull() ?: throw Reject("MALFORMED_METADATA")
            val processing = runCatching { JSONObject(reel.processingJson) }.getOrNull() ?: JSONObject()
            val ar = processing.optJSONObject("ar")
            val en = processing.optJSONObject("en")
            val links = linksOut(reel.linksJson)
            val full = buildJsonObject {
                put("schemaVersion", if (links != null) KnowledgeSyncPolicy.LINKS_SCHEMA_VERSION else KnowledgeSyncPolicy.SCHEMA_VERSION)
                put("title", title(meta, ar, en))
                put("originalUrl", originalUrl(reel.originalUrl))
                put("platform", platformWire(reel.platform))
                put("createdAtMs", reel.createdAtMs.also { if (it < 0) throw Reject("MALFORMED_CREATED_AT") })
                processingBlock(processing)?.let { put("processing", it) }
                localized("summary", ar.soft("summary"), en.soft("summary"), catalog, missing)?.let { put("summary", it) }
                localized("explanation", ar.soft("explanation"), en.soft("explanation"), catalog, missing)?.let { put("explanation", it) }
                keyPoints(ar, en, catalog, missing)?.let { put("keyPoints", it) }
                actionItems(ar, en)?.let { put("actionItems", it) }
                tags(ar, en)?.let { put("tags", it) }
                media(reel.mediaJson, catalog, missing).takeIf { it.isNotEmpty() }?.let { put("media", it) }
                transcript(reel.transcriptJson, catalog, missing)?.let { put("transcript", it) }
                notesOut(notes, catalog, missing).takeIf { it.isNotEmpty() }?.let { put("notes", it) }
                source(meta)?.let { put("source", it) }
                links?.let { put("links", it) }
            }
            if (missing.isNotEmpty()) return Outbound.NeedsObjects(missing.distinct())
            // Never publish a row this build cannot read back: a record that the UI would throw on is
            // worse in the cloud than locally, because every device would then pull the same poison.
            runCatching { RoomReelMapper.toReel(reel, notes) }.getOrElse { throw Reject("LOCAL_SHAPE_INVALID") }
            // The document has one hard total budget. Individual values may each fit the inline tier
            // and still exceed it together, so this is a per-record, durable refusal — never a raw
            // IllegalArgumentException that escapes the mapper and aborts the whole sync pass.
            // Links are the one optional extra: when they alone push the record over budget the reel still
            // publishes at the base schema, and the links stay on this device (never a lost reel).
            val payload = if (links != null && full.byteSize() > KnowledgeSyncPolicy.MAX_PAYLOAD_BYTES) {
                JsonObject(full - "links" + ("schemaVersion" to JsonPrimitive(KnowledgeSyncPolicy.SCHEMA_VERSION)))
            } else full
            if (payload.byteSize() > KnowledgeSyncPolicy.MAX_PAYLOAD_BYTES) throw Reject("PAYLOAD_TOO_LARGE")
            Outbound.Ready(payload)
        } catch (reject: Reject) {
            Outbound.Rejected(reject.code)
        }
    }

    private fun JsonObject.byteSize() = toString().toByteArray(Charsets.UTF_8).size

    /** Null for a reel that has never been analyzed and has no links: it stays at the base schema. */
    private fun linksOut(linksJson: String): JsonObject? {
        val links = RelatedLinksCodec.decode(linksJson).links
        if (links == RelatedLinks()) return null
        return buildJsonObject {
            put("detection", links.detection.name)
            put("items", buildJsonArray {
                links.items.forEach { item ->
                    add(buildJsonObject {
                        put("id", item.id); put("url", item.url); put("kind", item.kind.name)
                        put("origin", item.origin.name); put("createdAtMs", item.createdAtMs)
                    })
                }
            })
        }
    }

    /**
     * Inbound links. An absent field (a base-schema document) or an unreadable container never discards
     * links already stored here; unreadable elements are dropped and reported, never applied.
     */
    private fun linksIn(wire: JsonElement?, existing: ReelEntity?, unrepresentable: MutableList<String>): String {
        val kept = existing?.linksJson ?: RelatedLinksStorage.NOT_RUN_JSON
        if (wire == null) return kept
        if (wire !is JsonObject) { unrepresentable += "links"; return kept }
        val decoded = RelatedLinksCodec.decode(wire.toString())
        if (decoded.errorCode == RelatedLinksCodec.MALFORMED) { unrepresentable += "links"; return kept }
        if (decoded.errorCode != null) unrepresentable += "links"
        return RelatedLinksCodec.encode(decoded.links)
    }

    /**
     * The wire title. `metadata.title` wins; a bilingual AI title is the fallback so a reel whose only
     * title is AI-generated still publishes one instead of failing the required-field check.
     */
    private fun title(meta: JSONObject, ar: JSONObject?, en: JSONObject?): String {
        val value = listOf(meta.soft("title"), ar.soft("title"), en.soft("title"))
            .firstOrNull { it != null && it.isNotBlank() } ?: throw Reject("MISSING_TITLE")
        if (value.toByteArray(Charsets.UTF_8).size > MAX_TITLE_BYTES) throw Reject("TITLE_TOO_LONG")
        return value
    }

    /** Only credential-free HTTPS URLs: a signed URL is a bearer capability and must not be stored. */
    private fun originalUrl(url: String): String {
        if (!url.startsWith("https://") || url.contains('#') || url.contains('@') ||
            url.toByteArray(Charsets.UTF_8).size > MAX_URL_BYTES
        ) throw Reject("UNSUPPORTED_URL")
        if ('?' in url) {
            // A watch URL needs ?v= to identify the video. Publish only that validated identity,
            // never the original query (which can contain tracking or bearer credentials).
            val source = (SourceValidator.validate(url) as? SourceValidation.Valid)?.source
                ?: throw Reject("UNSUPPORTED_URL")
            val route = source.route as? SourceRoute.YoutubeVideo ?: throw Reject("UNSUPPORTED_URL")
            if (source.operationalUrl.encodedPath != "/watch") throw Reject("UNSUPPORTED_URL")
            return "https://youtu.be/${route.videoId}"
        }
        return url
    }

    private fun platformWire(platform: String): String =
        platform.lowercase().takeIf { it in WIRE_PLATFORMS } ?: "other"

    private fun processingBlock(processing: JSONObject): JsonObject? {
        val status = processing.soft("status")?.uppercase() ?: return null
        if (status !in WIRE_STATUSES) throw Reject("MALFORMED_PROCESSING")
        val version = processing.optLong("version", 1L)
        if (version <= 0L) throw Reject("MALFORMED_PROCESSING")
        return buildJsonObject {
            put("status", status)
            put("version", version)
            processing.soft("stage")?.let { put("stage", it.bounded("stage", MAX_STAGE_BYTES)) }
            processing.soft("failure_code")?.let { put("failureCode", it.bounded("failureCode", MAX_CODE_BYTES)) }
            processing.soft("started_at")?.let { put("startedAt", it.bounded("startedAt", MAX_INSTANT_BYTES)) }
            processing.soft("completed_at")?.let { put("completedAt", it.bounded("completedAt", MAX_INSTANT_BYTES)) }
            // Room stores one model per reel; the wire names it per language because it produced both
            // variants. Reading back takes either key, so the projection still converges.
            processing.soft("groq_model")?.let { model ->
                val bounded = model.bounded("models", MAX_MODEL_BYTES)
                put("models", buildJsonObject { put("ar", bounded); put("en", bounded) })
            }
        }
    }

    /** `{ "ar": <content>, "en": <content> }`, or null when neither language has the value. */
    private fun localized(
        slot: String,
        ar: String?,
        en: String?,
        catalog: ObjectCatalog,
        missing: MutableList<MissingObject>
    ): JsonObject? {
        val values = buildJsonObject {
            ar?.let { content("$slot:ar", it, R2ObjectKey.Kind.CONTENT, TEXT_PLAIN, catalog, missing)?.let { v -> put("ar", v) } }
            en?.let { content("$slot:en", it, R2ObjectKey.Kind.CONTENT, TEXT_PLAIN, catalog, missing)?.let { v -> put("en", v) } }
        }
        return values.takeIf { it.isNotEmpty() }
    }

    /**
     * Room keeps two independent per-language lists; the wire keeps one bilingual list ordered by
     * position and reading back splits each entry per language. So the projection is a fixed point even
     * when the two lists have different lengths: the index pairing is the same in both directions.
     */
    private fun keyPoints(
        ar: JSONObject?,
        en: JSONObject?,
        catalog: ObjectCatalog,
        missing: MutableList<MissingObject>
    ): JsonArray? {
        val arPoints = ar.strings("key_points")
        val enPoints = en.strings("key_points")
        if (arPoints.isEmpty() && enPoints.isEmpty()) return null
        if (maxOf(arPoints.size, enPoints.size) > KnowledgeSyncPolicy.MAX_KEY_POINTS) throw Reject("TOO_MANY_KEY_POINTS")
        val array = buildJsonArray {
            for (index in 0 until maxOf(arPoints.size, enPoints.size)) {
                val entry = buildJsonObject {
                    arPoints.getOrNull(index)?.let { text ->
                        content("keyPoints:$index:ar", text, R2ObjectKey.Kind.CONTENT, TEXT_PLAIN, catalog, missing)?.let { put("ar", it) }
                    }
                    enPoints.getOrNull(index)?.let { text ->
                        content("keyPoints:$index:en", text, R2ObjectKey.Kind.CONTENT, TEXT_PLAIN, catalog, missing)?.let { put("en", it) }
                    }
                }
                if (entry.isNotEmpty()) add(entry)
            }
        }
        return array.takeIf { it.isNotEmpty() }
    }

    /**
     * Action items are part of the contract but not of the local model: nothing in Room produces them
     * yet. They are carried when a reel does have them (a future column) and otherwise simply absent.
     */
    private fun actionItems(ar: JSONObject?, en: JSONObject?): JsonArray? {
        val arItems = ar.strings("action_items")
        val enItems = en.strings("action_items")
        if (arItems.isEmpty() && enItems.isEmpty()) return null
        if (maxOf(arItems.size, enItems.size) > KnowledgeSyncPolicy.MAX_ACTION_ITEMS) {
            throw Reject("TOO_MANY_ACTION_ITEMS")
        }
        val array = buildJsonArray {
            for (index in 0 until maxOf(arItems.size, enItems.size)) {
                add(buildJsonObject {
                    arItems.getOrNull(index)?.let { put("ar", JsonPrimitive(it)) }
                    enItems.getOrNull(index)?.let { put("en", JsonPrimitive(it)) }
                })
            }
        }
        return array.takeIf { it.isNotEmpty() }
    }

    /**
     * The wire carries one tag set because tags are language-neutral labels. Room stores a copy per
     * language, so outbound is the ordered union (Arabic first, then English) and inbound re-expands it
     * to both. Unioning a list is idempotent, which is why this converges.
     */
    private fun tags(ar: JSONObject?, en: JSONObject?): JsonArray? {
        val seen = LinkedHashSet<String>()
        (ar.strings("tags") + en.strings("tags")).forEach { tag ->
            if (tag.isNotBlank()) {
                if (tag.toByteArray(Charsets.UTF_8).size > MAX_TAG_BYTES) throw Reject("TAG_TOO_LONG")
                seen.add(tag)
            }
        }
        if (seen.isEmpty()) return null
        if (seen.size > KnowledgeSyncPolicy.MAX_TAGS) throw Reject("TOO_MANY_TAGS")
        return buildJsonArray { seen.forEach { add(JsonPrimitive(it)) } }
    }

    /**
     * Only *persisted* media can be referenced: a signed `source_url` is a bearer capability and is
     * never written to Firestore. A persisted object whose key is still on the legacy bucket scheme is
     * not addressable under [R2ObjectKey], so it is reported rather than dropped.
     */
    private fun media(
        mediaJson: String,
        catalog: ObjectCatalog,
        missing: MutableList<MissingObject>
    ): JsonArray {
        val media = runCatching { JSONObject(mediaJson) }.getOrNull() ?: return buildJsonArray { }
        return buildJsonArray {
            listOf("video" to R2ObjectKey.Kind.VIDEO, "thumbnail" to R2ObjectKey.Kind.IMAGE).forEach { (slot, kind) ->
                val persistent = media.optJSONObject(slot)?.optJSONObject("persistent")
                if (persistent == null) return@forEach
                val key = persistent.soft("object_key") ?: return@forEach
                val mime = persistent.soft("mime_type") ?: throw Reject("MALFORMED_MEDIA")
                val size = persistent.optLong("size_bytes", 0L)
                if (size <= 0L) throw Reject("MALFORMED_MEDIA")
                val digest = persistent.soft("sha256")
                if (digest != null && !SHA256.matches(digest)) throw Reject("MALFORMED_MEDIA")
                val parsed = runCatching { R2ObjectKey.parse(key) }.getOrNull()
                if (parsed != null && parsed.kind == kind) {
                    // A canonical key without a digest cannot be verified; reject this record through
                    // the mapper's normal control flow instead of throwing past it.
                    add(mediaEntry(slot, parsed, mime, size, digest ?: throw Reject("MALFORMED_MEDIA")))
                    return@forEach
                }
                // The key is not addressable. If the caller has re-stored the same bytes at a canonical
                // key the digest bridges the gap; otherwise this is a concrete, reportable work item.
                val bridged = digest?.let { catalog.find(it) }
                if (bridged == null || bridged.objectKey.kind != kind) {
                    missing += MissingObject(
                        slot = "media:$slot",
                        reason = if (digest == null) Reason.MEDIA_CHECKSUM_UNKNOWN else Reason.MEDIA_KEY_NOT_CANONICAL,
                        mime = mime,
                        sha256 = digest ?: "",
                        bytes = size,
                        kind = kind
                    )
                    return@forEach
                }
                add(mediaEntry(slot, bridged.objectKey, bridged.mime, bridged.sizeBytes, bridged.sha256))
            }
        }
    }

    private fun mediaEntry(slot: String, key: R2ObjectKey, mime: String, size: Long, sha256: String): JsonObject =
        buildJsonObject {
            put("kind", slot)
            put("mime", mime)
            put("sizeBytes", size)
            put("sha256", sha256)
            put("objectKey", key.value)
        }

    /**
     * The transcript column *is* a JSON document (text, language, provider, segments). The wire allows a
     * single content value, so the whole document is carried as JSON text — lossless, and JSON is an
     * allowed transcript mime type precisely so this stays representable.
     */
    private fun transcript(
        transcriptJson: String,
        catalog: ObjectCatalog,
        missing: MutableList<MissingObject>
    ): JsonElement? {
        if (transcriptJson.isBlank() || transcriptJson == "null") return null
        val document = runCatching { JSONObject(transcriptJson) }.getOrNull() ?: throw Reject("MALFORMED_TRANSCRIPT")
        if (document.optString("text").isBlank()) return null
        // Canonicalise through the same writer the inbound path uses, so the string that travels is a
        // fixed point of parse->write rather than whatever key order the picky JSON library of the day
        // happened to produce.
        return content("transcript", document.toString(), R2ObjectKey.Kind.TRANSCRIPT, JSON, catalog, missing)
    }

    private fun notesOut(
        notes: List<NoteEntity>,
        catalog: ObjectCatalog,
        missing: MutableList<MissingObject>
    ): JsonArray {
        val live = notes.filter { it.deletedAtMs == null }.sortedBy { it.id }
        if (live.size > KnowledgeSyncPolicy.MAX_NOTES) throw Reject("TOO_MANY_NOTES")
        return buildJsonArray {
            live.forEach { note ->
                if (!ENTITY_ID.matches(note.id)) throw Reject("MALFORMED_NOTE_ID")
                val text = content("note:${note.id}", note.text, R2ObjectKey.Kind.CONTENT, TEXT_PLAIN, catalog, missing)
                    ?: throw Reject("EMPTY_NOTE")
                add(buildJsonObject { put("id", note.id); put("text", text) })
            }
        }
    }

    private fun source(meta: JSONObject): JsonObject? {
        val values = buildJsonObject {
            meta.soft("description")?.let { put("description", it.bounded("description", MAX_DESCRIPTION_BYTES)) }
            meta.soft("creator")?.let { put("creator", it.bounded("creator", MAX_CREATOR_BYTES)) }
            meta.soft("creator_id")?.let { put("creatorId", it.bounded("creatorId", MAX_CREATOR_ID_BYTES)) }
            meta.soft("published_at")?.let { put("publishedAt", it.bounded("publishedAt", MAX_INSTANT_BYTES)) }
            if (meta.has("duration_ms") && !meta.isNull("duration_ms")) {
                val duration = meta.optLong("duration_ms", -1L)
                if (duration < 0L || duration > KnowledgeSyncPolicy.MAX_DURATION_MS) throw Reject("MALFORMED_DURATION")
                put("durationMs", duration)
            }
        }
        return values.takeIf { it.isNotEmpty() }
    }

    /**
     * Inline when it fits, otherwise an R2 reference. Never truncated: an unresolvable oversize value is
     * reported through [missing] so the caller uploads it and retries.
     */
    private fun content(
        slot: String,
        text: String,
        kind: R2ObjectKey.Kind,
        mime: String,
        catalog: ObjectCatalog,
        missing: MutableList<MissingObject>
    ): JsonElement? {
        if (text.isEmpty()) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= KnowledgeSyncPolicy.INLINE_TEXT_BYTES) return JsonPrimitive(text)
        val digest = sha256Hex(text)
        val stored = catalog.find(digest)
        if (stored == null) {
            missing += MissingObject(slot, Reason.CONTENT_OVERFLOW, mime, digest, bytes.size.toLong(), kind)
            return null
        }
        return stored.toJson()
    }

    // ---------------------------------------------------------------------------------------------
    // payload -> Room
    // ---------------------------------------------------------------------------------------------

    fun fromPayload(
        uid: String,
        /** The document id, which is the reel id: neither the envelope nor the payload repeats it. */
        id: String,
        payload: JsonObject,
        /** Envelope revision to stamp on the row. Payloads carry no revision of their own. */
        revision: Long,
        nowMs: Long,
        existing: ReelEntity? = null,
        existingNotes: List<NoteEntity> = emptyList()
    ): Inbound {
        val pending = mutableListOf<MissingObject>()
        val unrepresentable = mutableListOf<String>()
        return try {
            val version = (payload["schemaVersion"] as? JsonPrimitive)
                ?.takeIf { !it.isString }?.longOrNull ?: throw Reject("UNSUPPORTED_SCHEMA_VERSION")
            if (version > KnowledgeSyncPolicy.MAX_SCHEMA_VERSION) return Inbound.FutureSchema(version)
            if (version < KnowledgeSyncPolicy.MIN_SCHEMA_VERSION) throw Reject("UNSUPPORTED_SCHEMA_VERSION")
            if (!ENTITY_ID.matches(id)) throw Reject("MALFORMED_ID")
            unrepresentable += payload.keys.filter { it !in ROOT_KEYS }

            val title = payload.text("title") ?: throw Reject("MISSING_TITLE")
            val url = payload.text("originalUrl") ?: throw Reject("MISSING_URL")
            if (!url.startsWith("https://") || url.contains('?') || url.contains('#') || url.contains('@')) {
                throw Reject("UNSUPPORTED_URL")
            }
            val platform = payload.text("platform") ?: throw Reject("MISSING_PLATFORM")
            if (platform !in WIRE_PLATFORMS) throw Reject("UNSUPPORTED_PLATFORM")
            // `other` is a legal wire value but not a Room value: refuse rather than invent a platform.
            if (platform == "other") throw Reject("PLATFORM_NOT_LOCAL")
            val createdAt = payload.number("createdAtMs") ?: throw Reject("MALFORMED_CREATED_AT")
            if (createdAt < 0L) throw Reject("MALFORMED_CREATED_AT")

            val metadataJson = metadataJson(title, payload["source"] as? JsonObject, existing)
            val processingJson = processingJson(payload, existing, pending)
            val transcriptJson = transcriptJson(payload["transcript"], existing, processingJson, pending, unrepresentable)
            val mediaJson = mediaJson(uid, payload["media"], existing, nowMs, unrepresentable)
            val notes = notesIn(uid, id, payload["notes"], revision, nowMs, existingNotes, pending, unrepresentable)
            // The contract has bilingual action items and Room has no column for them.
            if (payload["actionItems"] is JsonArray) unrepresentable += "actionItems"

            val entity = ReelEntity(
                id = id,
                userId = uid,
                platform = platform.uppercase(),
                platformContentId = existing?.platformContentId
                    ?: contentIdOf(platform, url).ifBlank { sha256Hex(url).take(PLATFORM_ID_FALLBACK_CHARS) },
                canonicalIdentity = existing?.canonicalIdentity ?: identityOf(platform, url),
                contentType = existing?.contentType ?: DEFAULT_CONTENT_TYPE,
                originalUrl = url,
                canonicalUrl = existing?.canonicalUrl ?: url,
                metadataJson = metadataJson,
                mediaJson = mediaJson,
                transcriptJson = transcriptJson,
                processingJson = processingJson,
                schemaVersion = existing?.schemaVersion ?: LOCAL_SCHEMA_VERSION,
                // The server revision is not a local mutation counter: an inbound document must not
                // overwrite (or fabricate) the local revision. A new row starts at 1; an existing row
                // keeps its own counter. The remote fact lives in `knowledge_remote_state` (T02).
                revision = existing?.revision ?: 1L,
                createdAtMs = createdAt,
                updatedAtMs = existing?.updatedAtMs ?: nowMs,
                deletedAtMs = null,
                syncState = SYNCED,
                remoteVersion = revision,
                baseRemoteVersion = revision,
                linksJson = linksIn(payload["links"], existing, unrepresentable)
            )
            // Last line of defence: the row must be readable by the exact parser the UI uses. A pull
            // that produces an unreadable row would take the whole library screen down with it.
            runCatching { RoomReelMapper.toReel(entity, notes) }.getOrElse { throw Reject("LOCAL_SHAPE_INVALID") }
            Inbound.Applied(entity, notes, pending.distinct(), unrepresentable.distinct())
        } catch (reject: Reject) {
            Inbound.Rejected(reject.code)
        }
    }

    private fun metadataJson(title: String, source: JsonObject?, existing: ReelEntity?): String {
        val previous = existing?.let { runCatching { JSONObject(it.metadataJson) }.getOrNull() }
        val json = JSONObject().put("title", title)
        json.put("description", source?.text("description") ?: JSONObject.NULL)
        json.put("creator", source?.text("creator") ?: JSONObject.NULL)
        json.put("creator_id", source?.text("creatorId") ?: JSONObject.NULL)
        json.put("duration_ms", source?.number("durationMs") ?: JSONObject.NULL)
        json.put("published_at", source?.text("publishedAt") ?: JSONObject.NULL)
        // Imported rows keep their provenance marker: it is the only record of the legacy timestamps
        // this row was created from, and no wire field can rebuild it.
        previous?.optJSONObject("_legacy")?.let { json.put("_legacy", it) }
        return json.toString()
    }

    /**
     * Rebuilds the processing column from the wire's split representation: status and version live under
     * `processing`, the bilingual AI output lives at the top level. Per-language AI titles have no wire
     * home, so the existing local title is preserved instead of being overwritten with nothing.
     */
    private fun processingJson(
        payload: JsonObject,
        existing: ReelEntity?,
        pending: MutableList<MissingObject>
    ): String {
        val previous = existing?.let { runCatching { JSONObject(it.processingJson) }.getOrNull() }
        val wire = payload["processing"] as? JsonObject
        val status = wire?.text("status")?.uppercase() ?: previous?.soft("status")?.uppercase() ?: "PENDING"
        if (status !in WIRE_STATUSES) throw Reject("MALFORMED_PROCESSING")
        val version = wire?.number("version") ?: previous?.optLong("version", 1L) ?: 1L
        if (version <= 0L) throw Reject("MALFORMED_PROCESSING")
        val models = wire?.get("models") as? JsonObject
        val completedAt = wire?.text("completedAt")
        // The local reader requires a completed row to have a completion time and forbids one otherwise.
        if (status == "COMPLETED" && completedAt == null) throw Reject("INCOMPLETE_COMPLETED_RECORD")
        val result = JSONObject()
            .put("status", status.lowercase())
            .put("version", version)
            .put("stage", wire?.text("stage") ?: JSONObject.NULL)
            .put("groq_model", models?.text("ar") ?: models?.text("en") ?: previous?.soft("groq_model") ?: JSONObject.NULL)
            .put("started_at", wire?.text("startedAt") ?: JSONObject.NULL)
            .put("completed_at", if (status == "COMPLETED") completedAt else JSONObject.NULL)
            .put("failure_code", wire?.text("failureCode") ?: JSONObject.NULL)

        val summary = payload["summary"] as? JsonObject
        val explanation = payload["explanation"] as? JsonObject
        val points = (payload["keyPoints"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        val tags = (payload["tags"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: emptyList()
        LANGUAGES.forEach { language ->
            val block = languageBlock(language, summary, explanation, points, tags, previous?.optJSONObject(language), pending)
            if (block != null) {
                result.put(language, block)
            } else if (previous?.optJSONObject(language) != null) {
                // Nothing arrived for this language: keep what the device already has rather than
                // deleting local AI output on the strength of an absent field.
                result.put(language, previous.optJSONObject(language))
            }
        }
        if (status == "COMPLETED" && (result.optJSONObject("ar") == null || result.optJSONObject("en") == null)) {
            throw Reject("INCOMPLETE_COMPLETED_RECORD")
        }
        return result.toString()
    }

    /**
     * The local reader requires explanation, summary and key points together: a partial language block
     * would make the whole row unreadable, so a partial one is reported, never written.
     */
    private fun languageBlock(
        language: String,
        summary: JsonObject?,
        explanation: JsonObject?,
        points: List<JsonObject>,
        tags: List<String>,
        previous: JSONObject?,
        pending: MutableList<MissingObject>
    ): JSONObject? {
        val summaryText = inline(summary?.get(language), "summary:$language", pending) ?: return null
        val explanationText = inline(explanation?.get(language), "explanation:$language", pending) ?: return null
        val keyPoints = points.mapNotNull { inline(it[language], "keyPoints:$language", pending) }.filter { it.isNotBlank() }
        if (keyPoints.isEmpty()) return null
        return JSONObject()
            .put("explanation", explanationText)
            .put("summary", summaryText)
            .put("key_points", JSONArray(keyPoints))
            .put("tags", JSONArray(tags))
            // No wire field carries a per-language AI title; keep whatever the device already has.
            .put("title", previous?.soft("title") ?: JSONObject.NULL)
    }

    /** Resolves an inline content value. An overflow reference cannot be read without the network. */
    private fun inline(value: JsonElement?, slot: String, pending: MutableList<MissingObject>): String? = when (value) {
        null, is JsonNull -> null
        is JsonPrimitive -> value.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
        is JsonObject -> {
            if (value.isEmpty()) {
                null
            } else {
                val key = value.text("objectKey")
                if (key == null) {
                    null
                } else {
                    pending += MissingObject(
                        slot = slot,
                        reason = Reason.CONTENT_OVERFLOW,
                        mime = value.text("mime") ?: JSON,
                        sha256 = value.text("sha256") ?: "",
                        bytes = value.number("sizeBytes") ?: 0L,
                        kind = R2ObjectKey.parseOrNull(key)?.kind ?: R2ObjectKey.Kind.CONTENT
                    )
                    null
                }
            }
        }
        is JsonArray -> null
    }

    /**
     * A transcript arriving as a reference cannot be materialised offline, and a completed row demands a
     * transcript. There the device's own copy wins; a device with no copy refuses the pull rather than
     * writing a processed row whose content is missing.
     */
    private fun transcriptJson(
        value: JsonElement?,
        existing: ReelEntity?,
        processingJson: String,
        pending: MutableList<MissingObject>,
        unrepresentable: MutableList<String>
    ): String {
        val completed = runCatching { JSONObject(processingJson).soft("status") }.getOrNull() == "completed"
        val resolved = inline(value, "transcript", pending)
        if (resolved == null) {
            val local = existing?.transcriptJson
            if (local != null && local != "null") return local
            if (completed) throw Reject("TRANSCRIPT_NOT_LOCAL")
            if (value != null && value !is JsonNull) unrepresentable += "transcript"
            return "null"
        }
        val document = runCatching { JSONObject(resolved) }.getOrNull()
        val text = document?.optString("text").orEmpty()
        if (document == null || text.isBlank()) throw Reject("MALFORMED_TRANSCRIPT")
        return document.toString()
    }

    /**
     * A referenced object is a durable R2 fact, not a local file, so it is restored as the same
     * `persisted` reference the row would have had on the device that uploaded it. Anything the media
     * projection cannot hold (audio, PDF) is reported instead of being dropped.
     */
    private fun mediaJson(
        uid: String,
        value: JsonElement?,
        existing: ReelEntity?,
        nowMs: Long,
        unrepresentable: MutableList<String>
    ): String {
        val previous = existing?.let { runCatching { JSONObject(it.mediaJson) }.getOrNull() }
        val incoming = mutableMapOf<String, JSONObject>()
        val seen = mutableSetOf<String>()
        if (value != null && value !is JsonNull) {
            // T3: a malformed container is not "no media"; the only lossless reading is to hold.
            val array = value as? JsonArray ?: throw Reject("MALFORMED_MEDIA")
            array.forEach { element ->
                // Every entry is either represented or refuses the document. Silently skipping one
                // would let a partial apply claim to be the complete record.
                val entry = element as? JsonObject ?: throw Reject("MALFORMED_MEDIA")
                val kind = entry.text("kind") ?: throw Reject("MALFORMED_MEDIA_KIND")
                if (kind !in MEDIA_SLOT_KINDS) throw Reject("MALFORMED_MEDIA_KIND")
                // Two entries for one slot are ambiguous: the device cannot keep both.
                if (!seen.add(kind)) throw Reject("MEDIA_SLOT_DUPLICATE")
                val mime = entry.text("mime") ?: throw Reject("MALFORMED_MEDIA")
                val rawKey = entry.text("objectKey") ?: throw Reject("MALFORMED_MEDIA_KEY")
                val key = runCatching { R2ObjectKey.parse(rawKey) }.getOrNull()
                    ?: throw Reject("MALFORMED_MEDIA_KEY")
                // The wire may name any key string because rules do not iterate list elements. Storing
                // a parseable key outside this owner's scope would leave a foreign reference trusted by
                // every later resolver here. Refuse the whole document (the base row and durable
                // evidence keep it visible) rather than persisting it.
                if (!key.sameOwnerAs(uid)) throw Reject("CROSS_OWNER_OBJECT_REFERENCE")
                val digest = entry.text("sha256")
                if (digest == null || !SHA256.matches(digest)) throw Reject("MALFORMED_MEDIA")
                val size = entry.number("sizeBytes") ?: throw Reject("MALFORMED_MEDIA")
                if (size <= 0L) throw Reject("MALFORMED_MEDIA")
                when (kind) {
                    "video" -> {
                        // The object key's kind and the slot must agree: a thumbnail key can never
                        // stand in for the video slot even with a video MIME type.
                        if (key.kind != R2ObjectKey.Kind.VIDEO ||
                            mime !in R2ObjectKey.Kind.VIDEO.mimes
                        ) throw Reject("MEDIA_KIND_MISMATCH")
                    }
                    "thumbnail" -> {
                        if (key.kind != R2ObjectKey.Kind.IMAGE || !mime.startsWith("image/")) {
                            throw Reject("MEDIA_KIND_MISMATCH")
                        }
                    }
                    else -> {
                        // A wire slot the Room media projection cannot hold (audio/pdf/image). It is
                        // named in `unrepresentable`, which the bridge turns into a durable hold that
                        // keeps the full remote base: visible and retained, never silently dropped.
                        unrepresentable += "media:$kind"
                        return@forEach
                    }
                }
                incoming[kind] = persistedReference(key, mime, size, digest, nowMs)
            }
        }
        // A carried reference survives only where no fresh entry replaced it, and it is revalidated
        // before this device trusts it again: it may be legacy, unparseable or foreign.
        val video = incoming["video"] ?: carried(previous, "video", uid, R2ObjectKey.Kind.VIDEO, unrepresentable)
        val thumbnail = incoming["thumbnail"] ?: carried(previous, "thumbnail", uid, R2ObjectKey.Kind.IMAGE, unrepresentable)
        return JSONObject()
            .put("thumbnail", thumbnail ?: JSONObject.NULL)
            .put("video", video ?: JSONObject.NULL)
            .toString()
    }

    private fun persistedReference(
        key: R2ObjectKey,
        mime: String,
        size: Long,
        digest: String,
        nowMs: Long
    ): JSONObject = JSONObject()
        .put("state", PERSISTED_STATE)
        .put("source_url", JSONObject.NULL)
        .put("source_expires_at", JSONObject.NULL)
        .put("persistent", JSONObject()
            .put("storage", "r2")
            .put("bucket", "primary")
            .put("object_key", key.value)
            .put("mime_type", mime)
            .put("size_bytes", size)
            .put("persisted_at", Instant.ofEpochMilli(nowMs).toString())
            .put("sha256", digest))

    /**
     * A slot already persisted on this device and not replaced by this pull. It is revalidated before
     * being kept: an unparseable, wrong-kind or foreign key is a durable hold, not a trusted reference.
     */
    private fun carried(
        previous: JSONObject?,
        slot: String,
        uid: String,
        kind: R2ObjectKey.Kind,
        unrepresentable: MutableList<String>
    ): JSONObject? {
        val held = previous.held(slot) ?: return null
        val rawKey = held.optJSONObject("persistent")?.soft("object_key")
        val key = rawKey?.let { runCatching { R2ObjectKey.parse(it) }.getOrNull() }
        if (key == null) {
            // A legacy/flat local key (for example `reelio/video.mp4` from the legacy importer) is a
            // real device reference this build cannot prove is a canonical owner-scoped object. Name
            // the slot and hold the document for review rather than blaming a well-formed remote as
            // MALFORMED_MEDIA. Nothing is trusted and nothing is applied.
            unrepresentable += "media:$slot:local-reference-invalid"
            return null
        }
        if (!key.sameOwnerAs(uid)) throw Reject("CROSS_OWNER_OBJECT_REFERENCE")
        if (key.kind != kind) throw Reject("MEDIA_KIND_MISMATCH")
        return held
    }

    private fun notesIn(
        uid: String,
        reelId: String,
        value: JsonElement?,
        revision: Long,
        nowMs: Long,
        existingNotes: List<NoteEntity>,
        pending: MutableList<MissingObject>,
        unrepresentable: MutableList<String>
    ): List<NoteEntity> {
        // T09: absence of the field may mean "no live notes", but an unreadable container may not.
        // Treating a malformed shape as empty would infer deletion from a document this build never
        // understood, and a note entry without an id would silently vanish from the represented set.
        if (value != null && value !is JsonNull && value !is JsonArray) throw Reject("MALFORMED_NOTES")
        val entries = (value as? JsonArray)?.map { it as? JsonObject ?: throw Reject("MALFORMED_NOTE") } ?: emptyList()
        if (entries.size > KnowledgeSyncPolicy.MAX_NOTES) throw Reject("TOO_MANY_NOTES")
        val byId = existingNotes.associateBy { it.id }
        return entries.mapNotNull { entry ->
            val noteId = entry.text("id") ?: throw Reject("MALFORMED_NOTE_ID")
            if (!ENTITY_ID.matches(noteId)) throw Reject("MALFORMED_NOTE_ID")
            val previous = byId[noteId]
            val text = inline(entry["text"], "note:$noteId", pending)
            if (text == null) {
                // The body lives in R2 and is not readable offline. Keep this device's copy when it has
                // one; otherwise say so rather than creating an empty note.
                if (previous != null) {
                    previous.copy(remoteVersion = revision)
                } else {
                    unrepresentable += "note:$noteId"
                    null
                }
            } else {
                NoteEntity(
                    id = noteId,
                    reelId = reelId,
                    userId = uid,
                    text = text,
                    createdAtMs = previous?.createdAtMs ?: nowMs,
                    updatedAtMs = previous?.updatedAtMs ?: nowMs,
                    deletedAtMs = null,
                    syncState = SYNCED,
                    remoteVersion = revision,
                    // Local counter, not the server revision (T02).
                    revision = 1L
                )
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * `platform:contentId` when the URL yields one, otherwise a stable digest of the URL itself. The
     * value must be non-blank because the local reader treats identity as required; deriving it from the
     * URL keeps it stable across devices, which is the only property identity actually needs.
     */
    private fun identityOf(platform: String, url: String): String {
        val contentId = contentIdOf(platform, url)
        return if (contentId.isNotBlank()) "$platform:$contentId" else "$platform:url:${sha256Hex(url).take(32)}"
    }

    /** Best-effort platform content id, mirroring the shapes the four supported platforms use. */
    private fun contentIdOf(platform: String, url: String): String {
        val parts = url.substringAfter("://").substringAfter('/', "").substringBefore('?').trimEnd('/')
            .split('/').filter { it.isNotEmpty() }
        fun after(marker: String): String? =
            parts.indexOf(marker).let { if (it >= 0) parts.getOrNull(it + 1) else null }
        val id = when (platform) {
            "youtube" -> when {
                parts.firstOrNull() == "watch" -> url.substringAfter("v=", "").substringBefore('&')
                parts.firstOrNull() == "shorts" -> parts.getOrNull(1)
                parts.firstOrNull() == "embed" -> parts.getOrNull(1)
                parts.size == 1 -> parts.first() // youtu.be/<id>
                else -> null
            }
            "instagram" -> after("reel") ?: after("p") ?: after("tv")
            "tiktok" -> after("video")
            "facebook" -> after("reel") ?: after("videos")
            else -> null
        }
        return id.orEmpty().filter { it.isLetterOrDigit() || it == '-' || it == '_' }
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

    private fun JsonObject.number(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    /** JSON null, absent and blank all mean "no value": the column writers use all three. */
    private fun JSONObject?.soft(key: String): String? {
        val value = this ?: return null
        if (!value.has(key) || value.isNull(key)) return null
        return (value.get(key) as? String)?.takeIf { it.isNotBlank() }
    }

    private fun JSONObject?.strings(key: String): List<String> =
        (this?.optJSONArray(key)?.let { array -> List(array.length()) { array.optString(it) } } ?: emptyList())
            .filter { it.isNotBlank() }

    /** A slot already persisted on this device, as opposed to one merely known to the cloud. */
    private fun JSONObject?.held(slot: String): JSONObject? =
        this?.optJSONObject(slot)?.takeIf { it.optString("state") == PERSISTED_STATE }

    private fun String.bounded(field: String, maxBytes: Int): String {
        if (toByteArray(Charsets.UTF_8).size > maxBytes) throw Reject("${field.uppercase()}_TOO_LONG")
        return this
    }

    private fun R2ObjectKey.Companion.parseOrNull(value: String): R2ObjectKey? =
        runCatching { R2ObjectKey.parse(value) }.getOrNull()

    private val ENTITY_ID = Regex("[A-Za-z0-9_-]{1,128}")
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val LANGUAGES = listOf("ar", "en")
    private val WIRE_PLATFORMS = setOf("instagram", "facebook", "tiktok", "youtube", "other")
    private val WIRE_STATUSES = setOf("PENDING", "PROCESSING", "COMPLETED", "FAILED")

    /** Wire media slots the contract can carry; only video/thumbnail are representable in Room. */
    private val MEDIA_SLOT_KINDS = setOf("video", "thumbnail", "audio", "image", "pdf")
    private val ROOT_KEYS = setOf(
        "schemaVersion", "title", "originalUrl", "platform", "createdAtMs", "processing", "summary",
        "explanation", "keyPoints", "actionItems", "tags", "media", "transcript", "notes", "source", "links"
    )

    private const val TEXT_PLAIN = "text/plain"
    private const val JSON = "application/json"
    private const val LOCAL_SCHEMA_VERSION = 1
    private const val SYNCED = "SYNCED"
    private const val PERSISTED_STATE = "persisted"
    private const val DEFAULT_CONTENT_TYPE = "VIDEO"
    private const val PLATFORM_ID_FALLBACK_CHARS = 16

    private const val MAX_TITLE_BYTES = 1_024
    private const val MAX_URL_BYTES = 2_048
    private const val MAX_TAG_BYTES = 64
    private const val MAX_STAGE_BYTES = 64
    private const val MAX_CODE_BYTES = 64
    private const val MAX_MODEL_BYTES = 64
    private const val MAX_INSTANT_BYTES = 40
    private const val MAX_DESCRIPTION_BYTES = 4_096
    private const val MAX_CREATOR_BYTES = 256
    private const val MAX_CREATOR_ID_BYTES = 128
}

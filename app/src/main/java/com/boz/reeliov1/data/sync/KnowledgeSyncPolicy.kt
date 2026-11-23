package com.boz.reeliov1.data.sync

import kotlinx.serialization.json.*

/**
 * The production wire contract for a complete knowledge record.
 *
 * The earlier [com.boz.reeliov1.data.local.MetadataSyncPolicy] deliberately carried only the three
 * fields the library list needs, which made cloud sync lossy: summaries, explanations, key points,
 * action items, tags, processing preferences and note bodies never left the device. This policy is
 * that gap closed — one document per reel carries the whole record, so a fresh install on a second
 * device reconstructs the library rather than a list of titles.
 *
 * Firestore document boundaries
 * -----------------------------
 * A Firestore document is capped at 1 MiB inclusive of field names, and every read of the library
 * list costs one document per reel. Dumping transcripts and AI output inline would therefore buy a
 * read-cost regression for no benefit, and a long transcript alone can approach the cap. So the
 * design is a two tier payload:
 *
 *  - **Inline tier** — bounded, human-scale content lives in the document. [MAX_PAYLOAD_BYTES] is
 *    32 KiB, comfortably under the 1 MiB ceiling and far cheaper to read than the limit allows.
 *  - **Overflow tier** — anything that would exceed its field budget is replaced by an [Overflow]
 *    reference to a Cloudflare R2 object (see [R2ObjectKey]). Room and Firestore then hold only the
 *    stable key, MIME type, size and checksum; the bytes never enter either database.
 *
 * A field is genuinely one-of: it is either inline content or an overflow reference, never both, so
 * a reader never has to reconcile two competing sources of truth for the same value.
 *
 * Every rule here is mirrored by `firebase/firestore.rules`; the client cannot commit anything the
 * rules reject, which is what lets the receipt be computed client-side.
 */
object KnowledgeSyncPolicy {

    /** Inline byte ceiling for one whole record. Chosen well below Firestore's 1 MiB document cap. */
    const val MAX_PAYLOAD_BYTES = 32_768

    /** Largest content value that stays inline; beyond this the value must become an [Overflow]. */
    const val INLINE_TEXT_BYTES = 8_192

    /**
     * Schema revision of the knowledge payload. Distinct from the mutation envelope version.
     *
     * v3 adds the optional `source` object (description, creator, duration, publish time). v2 carried
     * only the title, so a second device restored titles without their source metadata. Readers accept
     * the whole [MIN_SCHEMA_VERSION]..[SCHEMA_VERSION] band, so a device that has not yet updated can
     * still write and be understood; writers always emit [SCHEMA_VERSION].
     */
    const val SCHEMA_VERSION = 3

    /**
     * v4 adds `links` (related links and whether detection ran). A document carries it only when the reel
     * has link state. A build that only knows [SCHEMA_VERSION] sees a higher version as a future schema and
     * holds without writing, so it can never rewrite the whole document without the links.
     */
    const val LINKS_SCHEMA_VERSION = 4

    /** Newest payload this build reads and validates. */
    const val MAX_SCHEMA_VERSION = LINKS_SCHEMA_VERSION

    const val MAX_LINKS = 20

    /** Oldest payload this build still understands. Older versions are rejected, never guessed at. */
    const val MIN_SCHEMA_VERSION = 2

    /** Longest accepted media duration: one week, chosen so a number cannot be a disguised timestamp. */
    const val MAX_DURATION_MS = 604_800_000L

    const val MAX_KEY_POINTS = 50
    const val MAX_ACTION_ITEMS = 50
    const val MAX_TAGS = 100
    const val MAX_MEDIA = 16
    const val MAX_NOTES = 200

    private val ID = Regex("[A-Za-z0-9_-]{1,128}")
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val PLATFORMS = setOf("instagram", "facebook", "tiktok", "youtube", "other")
    private val STATUSES = setOf("PENDING", "PROCESSING", "COMPLETED", "FAILED")
    private val MEDIA_KINDS = setOf("video", "audio", "image", "pdf", "thumbnail")

    /** A value that did not fit the inline tier and lives in R2 instead. */
    class Overflow(val key: R2ObjectKey, val mime: String, val sizeBytes: Long, val sha256: String) {
        fun toJson(): JsonObject = buildJsonObject {
            put("objectKey", key.value); put("mime", mime)
            put("sizeBytes", sizeBytes); put("sha256", sha256)
        }

        companion object {
            private val KEYS = setOf("objectKey", "mime", "sizeBytes", "sha256")
            fun parse(value: JsonElement, uid: String?): Overflow {
                require(value is JsonObject && value.keys == KEYS) { "MALFORMED_OVERFLOW" }
                val mime = value.text("mime", 128)
                val raw = value.text("objectKey", R2ObjectKey.MAX_LENGTH)
                val key = if (uid == null) R2ObjectKey.parse(raw) else R2ObjectKey.parseOwned(uid, raw)
                require(R2ObjectKey.isAllowedMime(key.kind, mime) || key.kind == R2ObjectKey.Kind.CONTENT) {
                    "OVERFLOW_MIME_MISMATCH"
                }
                val size = value.getValue("sizeBytes").jsonPrimitive
                require(!size.isString) { "MALFORMED_OVERFLOW" }
                val bytes = requireNotNull(size.longOrNull) { "MALFORMED_OVERFLOW" }
                require(bytes in 0..MAX_OBJECT_BYTES) { "OBJECT_TOO_LARGE" }
                val sha = value.text("sha256", 64)
                require(SHA256.matches(sha)) { "MALFORMED_OVERFLOW" }
                return Overflow(key, mime, bytes, sha)
            }
        }
    }

    /** Hard ceiling for one R2 object. Enforced again by the Worker on a real upload. */
    const val MAX_OBJECT_BYTES = 268_435_456L // 256 MiB

    /**
     * Validates one complete knowledge payload for [entityId].
     *
     * [uid] is optional. When it is supplied, every R2 key is additionally proven to belong to that
     * owner. When it is null the structure is still fully validated but ownership is not asserted,
     * because the authoritative check is the Cloudflare Worker re-deriving the scope from the
     * verified Firebase ID token before it issues a URL. A foreign key that reached Firestore is
     * therefore inert: the Worker refuses to serve it.
     *
     * Throws [IllegalArgumentException] with a stable code on any violation, exactly like the
     * metadata policy, so callers can treat a failure as a permanent protocol rejection.
     */
    fun validate(uid: String?, entityId: String, payload: JsonObject, deleted: Boolean = false) {
        require(ID.matches(entityId)) { "INVALID_ENTITY_ID" }
        if (deleted) {
            require(payload.isEmpty()) { "TOMBSTONE_MUST_BE_EMPTY" }
            return
        }
        require(ROOT_KEYS.containsAll(payload.keys)) { "UNEXPECTED_FIELDS" }
        val schema = payload.getValue("schemaVersion").jsonPrimitive
        require(!schema.isString) { "UNSUPPORTED_SCHEMA_VERSION" }
        val version = requireNotNull(schema.longOrNull) { "UNSUPPORTED_SCHEMA_VERSION" }
        require(version in MIN_SCHEMA_VERSION.toLong()..MAX_SCHEMA_VERSION.toLong()) { "UNSUPPORTED_SCHEMA_VERSION" }
        require((version >= LINKS_SCHEMA_VERSION) == payload.containsKey("links")) { "UNEXPECTED_FIELDS" }
        payload.optional("links")?.let { links(it) }
        // A field the declared version does not know about means the envelope is lying about itself.
        require(version >= 3L || !payload.containsKey("source")) { "UNEXPECTED_FIELDS" }
        payload.optional("source")?.let { source(it) }
        canonicalUrl(payload.text("originalUrl", 2048))
        payload.text("title", 1024)
        require(payload.getValue("platform").jsonPrimitive.content in PLATFORMS) { "UNSUPPORTED_PLATFORM" }
        nonNegative(payload, "createdAtMs")

        payload.optional("processing")?.let { processing(it) }
        payload.optional("summary")?.let { localized(it, uid, "summary") }
        payload.optional("explanation")?.let { localized(it, uid, "explanation") }
        payload.optional("keyPoints")?.let { bilingualList(it, uid, MAX_KEY_POINTS, "keyPoints") }
        payload.optional("actionItems")?.let { bilingualList(it, uid, MAX_ACTION_ITEMS, "actionItems") }
        payload.optional("tags")?.let { tags(it) }
        payload.optional("media")?.let { media(it, uid) }
        payload.optional("transcript")?.let { content(it, uid, R2ObjectKey.Kind.TRANSCRIPT, "transcript") }
        payload.optional("notes")?.let { notes(it, uid) }

        val size = payload.toString().toByteArray(Charsets.UTF_8).size
        require(size <= MAX_PAYLOAD_BYTES) { "PAYLOAD_TOO_LARGE" }
    }

    /**
     * True when [payload] is a legally tombstoned record. Readers use this rather than trusting a
     * locally cached `deleted` flag, so a resurrected document cannot re-enter the library.
     */
    fun isTombstone(payload: JsonObject): Boolean = payload.isEmpty()

    private fun processing(value: JsonElement) {
        val map = value as? JsonObject ?: error("MALFORMED_PROCESSING")
        require(PROCESSING_KEYS.containsAll(map.keys)) { "UNEXPECTED_FIELDS" }
        require(map.containsKey("status") && map.containsKey("version")) { "MALFORMED_PROCESSING" }
        require(map.getValue("status").jsonPrimitive.content in STATUSES) { "UNSUPPORTED_STATUS" }
        val version = map.getValue("version").jsonPrimitive
        require(!version.isString) { "MALFORMED_PROCESSING" }
        require((version.longOrNull ?: 0L) >= 1L) { "MALFORMED_PROCESSING" }
        map.optional("stage")?.let { map.text("stage", 64) }
        map.optional("failureCode")?.let { map.text("failureCode", 64) }
        map.optional("startedAt")?.let { map.text("startedAt", 40) }
        map.optional("completedAt")?.let { map.text("completedAt", 40) }
        map.optional("models")?.let { models ->
            val m = models as? JsonObject ?: error("MALFORMED_MODELS")
            require(m.keys.all { it == "ar" || it == "en" }) { "UNEXPECTED_FIELDS" }
            m.keys.forEach { m.text(it, 64) }
        }
    }

    /** Source metadata that travels with the record so a second device restores more than a title. */
    private fun source(value: JsonElement) {
        val map = value as? JsonObject ?: error("MALFORMED_source")
        require(map.isNotEmpty() && SOURCE_KEYS.containsAll(map.keys)) { "UNEXPECTED_FIELDS" }
        map.optional("description")?.let { map.text("description", 4_096) }
        map.optional("creator")?.let { map.text("creator", 256) }
        map.optional("creatorId")?.let { map.text("creatorId", 128) }
        map.optional("publishedAt")?.let { map.text("publishedAt", 40) }
        map.optional("durationMs")?.let {
            val primitive = it.jsonPrimitive
            require(!primitive.isString) { "MALFORMED_durationMs" }
            val duration = requireNotNull(primitive.longOrNull) { "MALFORMED_durationMs" }
            require(duration in 0..MAX_DURATION_MS) { "MALFORMED_durationMs" }
        }
    }

    /** `{ "ar": <content>, "en": <content> }`; a single missing language is legal, an empty map is not. */
    private fun localized(value: JsonElement, uid: String?, field: String) {
        val map = value as? JsonObject ?: error("MALFORMED_$field")
        require(map.isNotEmpty() && map.keys.all { it == "ar" || it == "en" }) { "UNEXPECTED_FIELDS" }
        map.keys.forEach { content(map.getValue(it), uid, R2ObjectKey.Kind.CONTENT, field) }
    }

    private fun bilingualList(value: JsonElement, uid: String?, max: Int, field: String) {
        val items = value as? JsonArray ?: error("MALFORMED_$field")
        require(items.size <= max) { "TOO_MANY_$field" }
        items.forEach { item ->
            val map = item as? JsonObject ?: error("MALFORMED_$field")
            require(map.isNotEmpty() && map.keys.all { it == "ar" || it == "en" }) { "UNEXPECTED_FIELDS" }
            map.keys.forEach { content(map.getValue(it), uid, R2ObjectKey.Kind.CONTENT, field) }
        }
    }

    /**
     * One content value: either an inline string within [INLINE_TEXT_BYTES] or an overflow reference.
     * A string that is too long is rejected rather than silently truncated, because truncation would
     * corrupt a user's AI output on the next pull.
     */
    private fun content(value: JsonElement, uid: String?, kind: R2ObjectKey.Kind, field: String) {
        if (value is JsonPrimitive && value.isString) {
            val text = value.content
            require(text.isNotEmpty()) { "EMPTY_$field" }
            require(text.toByteArray(Charsets.UTF_8).size <= INLINE_TEXT_BYTES) { "CONTENT_TOO_LARGE" }
            return
        }
        val overflow = Overflow.parse(value, uid)
        require(overflow.key.kind == kind || kind == R2ObjectKey.Kind.CONTENT) { "OVERFLOW_KIND_MISMATCH" }
    }

    private fun tags(value: JsonElement) {
        val items = value as? JsonArray ?: error("MALFORMED_TAGS")
        require(items.size <= MAX_TAGS) { "TOO_MANY_TAGS" }
        val seen = HashSet<String>()
        items.forEach { tag ->
            require(tag is JsonPrimitive && tag.isString) { "MALFORMED_TAGS" }
            val text = tag.content
            require(text.isNotEmpty() && text.length <= 64) { "MALFORMED_TAGS" }
            // Duplicate tags would make the remote document differ from the local one on every
            // round-trip, producing a false conflict.
            require(seen.add(text)) { "DUPLICATE_TAG" }
        }
    }

    /** R2 media references. Object keys must belong to [uid]; a foreign key is a hard rejection. */
    private fun media(value: JsonElement, uid: String?) {
        val items = value as? JsonArray ?: error("MALFORMED_MEDIA")
        require(items.size <= MAX_MEDIA) { "TOO_MANY_MEDIA" }
        val seen = HashSet<String>()
        items.forEach { item ->
            val map = item as? JsonObject ?: error("MALFORMED_MEDIA")
            require(map.keys == MEDIA_KEYS) { "UNEXPECTED_FIELDS" }
            require(map.getValue("kind").jsonPrimitive.content in MEDIA_KINDS) { "UNSUPPORTED_MEDIA_KIND" }
            val key = if (uid == null) {
                R2ObjectKey.parse(map.text("objectKey", R2ObjectKey.MAX_LENGTH))
            } else {
                R2ObjectKey.parseOwned(uid, map.text("objectKey", R2ObjectKey.MAX_LENGTH))
            }
            val mime = map.text("mime", 128)
            require(R2ObjectKey.isAllowedMime(key.kind, mime)) { "MEDIA_MIME_MISMATCH" }
            val size = map.getValue("sizeBytes").jsonPrimitive
            require(!size.isString) { "MALFORMED_MEDIA" }
            require((size.longOrNull ?: -1) in 0..MAX_OBJECT_BYTES) { "OBJECT_TOO_LARGE" }
            require(SHA256.matches(map.text("sha256", 64))) { "MALFORMED_MEDIA" }
            require(seen.add(key.value)) { "DUPLICATE_MEDIA" }
        }
    }

    private fun notes(value: JsonElement, uid: String?) {
        val items = value as? JsonArray ?: error("MALFORMED_NOTES")
        require(items.size <= MAX_NOTES) { "TOO_MANY_NOTES" }
        val seen = HashSet<String>()
        items.forEach { item ->
            val map = item as? JsonObject ?: error("MALFORMED_NOTES")
            require(map.keys == NOTE_KEYS) { "UNEXPECTED_FIELDS" }
            val id = map.text("id", 128)
            require(ID.matches(id)) { "MALFORMED_NOTES" }
            require(seen.add(id)) { "DUPLICATE_NOTE" }
            content(map.getValue("text"), uid, R2ObjectKey.Kind.CONTENT, "note")
        }
    }

    private fun nonNegative(payload: JsonObject, key: String) {
        val primitive = payload.getValue(key).jsonPrimitive
        require(!primitive.isString) { "MALFORMED_$key" }
        require((primitive.longOrNull ?: -1L) >= 0L) { "MALFORMED_$key" }
    }

    /**
     * Only credential-free HTTPS URLs are accepted. Signed R2 URLs are short-lived by definition, so
     * persisting one would both leak a bearer capability and stop working after it expired; the
     * canonical R2 key is stored instead.
     */
    private fun canonicalUrl(url: String) {
        require(url.startsWith("https://")) { "UNSUPPORTED_URL" }
        require(!url.contains('?') && !url.contains('#') && !url.contains('@')) { "UNSUPPORTED_URL" }
        require(url.length <= 2048) { "UNSUPPORTED_URL" }
    }

    private fun JsonObject.optional(key: String): JsonElement? =
        get(key)?.takeIf { it !is JsonNull }

    private fun JsonObject.text(key: String, maxBytes: Int): String {
        val primitive = getValue(key).jsonPrimitive
        require(primitive.isString) { "MALFORMED_$key" }
        val value = primitive.content
        require(value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= maxBytes) { "MALFORMED_$key" }
        return value
    }

    /** Structure only; element contents are validated leniently by the reader (see `RelatedLinksCodec`). */
    private fun links(value: JsonElement) {
        require(value is JsonObject && value.keys == LINKS_KEYS) { "MALFORMED_LINKS" }
        val detection = value.getValue("detection").jsonPrimitive
        require(detection.isString && detection.content in LINK_DETECTIONS) { "MALFORMED_LINKS" }
        val items = value.getValue("items")
        require(items is JsonArray && items.size <= MAX_LINKS && items.all { it is JsonObject }) { "MALFORMED_LINKS" }
    }

    private val ROOT_KEYS = setOf(
        "schemaVersion", "title", "originalUrl", "platform", "createdAtMs",
        "processing", "summary", "explanation", "keyPoints", "actionItems",
        "tags", "media", "transcript", "notes", "source", "links"
    )
    private val LINKS_KEYS = setOf("detection", "items")
    private val LINK_DETECTIONS = setOf("DONE", "NOT_RUN")
    private val SOURCE_KEYS =
        setOf("description", "creator", "creatorId", "durationMs", "publishedAt")
    private val PROCESSING_KEYS =
        setOf("status", "version", "stage", "failureCode", "startedAt", "completedAt", "models")
    private val MEDIA_KEYS = setOf("kind", "mime", "sizeBytes", "sha256", "objectKey")
    private val NOTE_KEYS = setOf("id", "text")
}

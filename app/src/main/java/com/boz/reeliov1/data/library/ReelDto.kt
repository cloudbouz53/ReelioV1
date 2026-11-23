package com.boz.reeliov1.data.library

import com.boz.reeliov1.data.sync.R2ObjectKey
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Wire JSON stays inside the data boundary; screens receive immutable product models. */
internal class ReelDto(private val json: JSONObject) {
    fun toModel(): Reel {
        val identity = json.getJSONObject("identity")
        val processing = json.optionalObject("processing") ?: JSONObject()
        val transcript = json.optionalObject("transcript")?.let { t ->
            Transcript(t.text("text"), t.optionalText("language"), t.optionalText("provider"),
                t.optionalText("provider_model"), t.optionalText("started_at"), t.optionalText("completed_at"),
                t.objects("segments", optional = true).map {
                    TranscriptSegment(it.text("text"), it.number("start_ms"), it.number("end_ms")).also { segment ->
                        require(segment.startMs >= 0 && segment.endMs >= segment.startMs)
                    }
                })
        }
        val result = ReelProcessing(
            enumValueOf(processing.optionalText("status", "pending")!!.uppercase()),
            processing.optionalNumber("version", 1)!!.checkedInt(),
            processing.optionalText("stage"), processing.optionalText("groq_model"),
            processing.optionalText("started_at"), processing.optionalText("completed_at"),
            processing.optionalText("failure_code"), processing.language("ar"), processing.language("en")
        )
        require(result.version > 0)
        if (result.status == ProcessingStatus.COMPLETED) {
            require(result.ar != null && result.en != null && result.completedAt != null &&
                result.failureCode == null && transcript != null)
        } else require(result.completedAt == null)
        val version = json.number("schema_version").checkedInt()
        require(version == 1)
        val metadata = json.optionalObject("metadata") ?: JSONObject()
        val media = json.optionalObject("media") ?: JSONObject()
        return Reel(
            json.text("id").validId(),
            ReelIdentity(enumValueOf(identity.text("platform")), identity.optionalText("platform_content_id"),
                identity.text("canonical_identity"), enumValueOf(identity.optionalText("content_type", "video")!!.uppercase()),
                identity.text("original_url").validHttps(), identity.text("canonical_url").validHttps(),
                identity.strings("aliases").onEach { it.validHttps() }),
            ReelMetadata(metadata.optionalText("title"), metadata.optionalText("description"),
                metadata.optionalText("creator"), metadata.optionalText("creator_id"),
                metadata.optionalNumber("duration_ms")?.also { require(it >= 0) }, metadata.optionalText("published_at")),
            ReelMedia(media.media("thumbnail", "image/"), media.media("video", "video/")),
            transcript, result, version, json.number("revision").checkedInt().also { require(it >= 1) },
            json.text("created_at"), json.text("updated_at"), json.objects("notes", optional = true).map { it.toNote() }
        )
    }

    companion object {
        fun fromModel(reel: Reel): JSONObject = obj(
            "id" to reel.id, "schema_version" to reel.schemaVersion,
            "identity" to with(reel.identity) { obj("platform" to platform.name,
                "platform_content_id" to platformContentId, "canonical_identity" to canonicalIdentity,
                "content_type" to contentType.name.lowercase(), "original_url" to originalUrl,
                "canonical_url" to canonicalUrl, "aliases" to JSONArray(aliases)) },
            "metadata" to metadata(reel.metadata),
            "media" to with(reel.media) { obj("thumbnail" to thumbnail?.toJson(), "video" to video?.toJson()) },
            "transcript" to reel.transcript?.let { t -> obj("text" to t.text, "language" to t.language,
                "provider" to t.provider, "provider_model" to t.providerModel, "started_at" to t.startedAt,
                "completed_at" to t.completedAt, "segments" to JSONArray(t.segments.map {
                    obj("text" to it.text, "start_ms" to it.startMs, "end_ms" to it.endMs)
                })) },
            "processing" to with(reel.processing) { obj("status" to status.name.lowercase(),
                "version" to version, "stage" to stage, "groq_model" to groqModel,
                "started_at" to startedAt, "completed_at" to completedAt, "failure_code" to failureCode,
                "ar" to ar?.toJson(), "en" to en?.toJson()) },
            "notes" to JSONArray(reel.notes.map { obj("id" to it.id, "text" to it.text,
                "created_at" to it.createdAt, "updated_at" to it.updatedAt) })
        )

        fun notes(json: JSONObject): List<ReelNote> = json.objects("notes").map { it.toNote() }

        fun metadata(m: ReelMetadata): JSONObject = with(m) { obj("title" to title,
            "description" to description, "creator" to creator, "creator_id" to creatorId,
            "duration_ms" to durationMs, "published_at" to publishedAt) }
    }
}

private fun JSONObject.toNote() = ReelNote(text("id").validId(), text("text"), text("created_at"), text("updated_at"))

internal fun obj(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply {
    pairs.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) }
}

internal fun JSONObject.text(key: String): String = (get(key) as? String
    ?: throw MalformedResponseException()).also { require(it.isNotBlank()) }
internal fun JSONObject.optionalText(key: String, default: String? = null): String? =
    if (!has(key)) default else if (isNull(key)) null else get(key) as? String ?: throw MalformedResponseException()
internal fun JSONObject.number(key: String): Long = when (val value = get(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw MalformedResponseException()
}
internal fun JSONObject.optionalNumber(key: String, default: Long? = null): Long? =
    if (!has(key)) default else if (isNull(key)) null else number(key)
internal fun Long.checkedInt(): Int = toInt().also { require(it.toLong() == this) }
internal fun JSONObject.optionalObject(key: String): JSONObject? = if (!has(key) || isNull(key)) null
    else getJSONObject(key)
internal fun JSONObject.strings(key: String): List<String> {
    val array = getJSONArray(key)
    return List(array.length()) { index -> array.get(index) as? String ?: throw MalformedResponseException() }
}
internal fun JSONObject.objects(key: String, optional: Boolean = false): List<JSONObject> {
    if (optional && !has(key)) return emptyList()
    val array = getJSONArray(key)
    return List(array.length()) { array.getJSONObject(it) }
}
internal fun String.validId(): String = also { require(UUID.fromString(it).toString() == it) }
internal fun String.validHttps(): String = also {
    val url = it.toHttpUrlOrNull() ?: throw MalformedResponseException()
    require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
}
private fun JSONObject.language(key: String): LanguageResult? = optionalObject(key)?.let { j ->
    LanguageResult(j.text("explanation"), j.text("summary"), j.strings("key_points").also {
        require(it.isNotEmpty() && it.all(String::isNotBlank))
    }, if (j.has("tags")) j.strings("tags").also { require(it.all(String::isNotBlank)) } else emptyList(),
        j.optionalText("title")?.also { require(it.isNotBlank()) })
}
private fun LanguageResult.toJson() = obj("explanation" to explanation, "summary" to summary,
                                         "key_points" to JSONArray(keyPoints), "tags" to JSONArray(tags),
                                         "title" to title)
/**
 * An R2 object key must be one of exactly two shapes: the legacy flat bucket prefix, or the
 * owner-scoped [R2ObjectKey] the cloud tier uses. The second shape is not optional — a record pulled
 * from Firestore references objects by it — and the traversal/query checks are kept for the legacy
 * shape, which [R2ObjectKey.parse] already performs for the scoped one.
 */
internal fun validObjectKey(key: String): Boolean =
    (key.startsWith("reelio/") && key.split('/').none { part -> part in setOf("", ".", "..") } &&
        !key.contains('?') && !key.contains('#')) ||
        runCatching { R2ObjectKey.parse(key) }.isSuccess

private fun MediaReference.toJson() = obj("state" to state.name.lowercase(), "source_url" to sourceUrl,
    "source_expires_at" to sourceExpiresAt, "persistent" to persistent?.let { p ->
        obj("storage" to "r2", "bucket" to p.bucket, "object_key" to p.objectKey,
            "mime_type" to p.mimeType, "size_bytes" to p.sizeBytes,
            "persisted_at" to p.persistedAt, "sha256" to p.sha256)
    })
private fun JSONObject.media(key: String, mimePrefix: String): MediaReference? = optionalObject(key)?.let { j ->
    val persistent = j.optionalObject("persistent")?.let { p ->
        require(p.text("storage") == "r2" && p.text("bucket") == "primary")
        R2Reference(p.text("object_key").also { require(validObjectKey(it)) },
            p.text("mime_type").also { require(it.startsWith(mimePrefix)) },
            p.number("size_bytes").also { require(it > 0) }, p.text("persisted_at"), p.optionalText("sha256"))
    }
    val state = enumValueOf<MediaState>(j.optionalText("state", "pending")!!.uppercase())
    val sourceUrl = j.optionalText("source_url")?.validHttps()
    require((state == MediaState.PERSISTED) == (persistent != null))
    require(state != MediaState.SOURCE || sourceUrl != null)
    MediaReference(state, sourceUrl, j.optionalText("source_expires_at"), persistent)
}

internal class CategoryDto(private val json: JSONObject) {
    fun toModel() = Category(json.text("id").validId(), json.text("name"),
                             json.text("created_at"), json.text("updated_at"))
}

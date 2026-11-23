package com.boz.platformdetector.extraction.youtube

import com.boz.platformdetector.extraction.ContentType
import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ExtractionError
import com.boz.platformdetector.extraction.ExtractionException
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.RangePolicy
import com.boz.platformdetector.extraction.RequestContext
import com.boz.platformdetector.extraction.StreamKind
import com.boz.platformdetector.extraction.UnifiedMedia
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun youtubeError(category: ErrorCategory, detail: String): ExtractionError =
    ExtractionError(category, category.name.lowercase().replace('_', ' '), detail = detail)

internal class PendingFormat(val template: MediaStream, val challenge: JsFormatChallenge)
internal class ParsedPlayer(
    val media: UnifiedMedia?,
    val error: ExtractionError?,
    val pending: List<PendingFormat> = emptyList(),
    val directCount: Int = 0,
    val cipherCount: Int = 0,
    val sabrReference: HttpUrl? = null,
    val playability: String = "UNKNOWN",
    val playerVersion: String? = null,
)

internal object YoutubePlayerParser {
    /** Bounded semantic search permits response wrappers without selecting another video's data. */
    fun player(root: JsonElement, videoId: String): JsonObject {
        val candidates = objects(root).filter { it["playabilityStatus"] is JsonObject }.toList()
        candidates.firstOrNull { it.obj("videoDetails")?.str("videoId") == videoId }?.let { return it }
        val withoutId = candidates.firstOrNull { it.obj("videoDetails")?.str("videoId") == null }
        if (withoutId != null) return withoutId
        throw ExtractionException(youtubeError(if (candidates.isEmpty()) ErrorCategory.PARSE_DRIFT
            else ErrorCategory.ID_MISMATCH, "player-shape"))
    }

    private fun objects(root: JsonElement): Sequence<JsonObject> = sequence {
        val queue = ArrayDeque<Pair<JsonElement, Int>>()
        queue.add(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 512) {
            val (item, depth) = queue.removeFirst()
            if (item is JsonObject) yield(item)
            if (depth >= 8) continue
            val children = when (item) {
                is JsonObject -> item.values
                is JsonArray -> item
                else -> emptyList()
            }
            children.take((512 - queue.size).coerceAtLeast(0)).forEach { queue.add(it to depth + 1) }
        }
    }

    fun playability(status: JsonObject): ExtractionError? {
        val code = status.str("status") ?: return youtubeError(ErrorCategory.PARSE_DRIFT, "missing-status")
        if (code == "OK") return null
        // Only inspect this status object. Never let unrelated recommendation text classify failure.
        val text = objects(status).flatMap { it.values.asSequence() }
            .filterIsInstance<JsonPrimitive>().mapNotNull { it.contentOrNull }.joinToString(" ").lowercase()
        val category = when {
            "not a bot" in text || "automated queries" in text -> ErrorCategory.BOT_CHECK
            "private" in text -> ErrorCategory.PRIVATE_CONTENT
            code in setOf("AGE_CHECK_REQUIRED", "AGE_VERIFICATION_REQUIRED", "CONTENT_CHECK_REQUIRED") ||
                listOf("confirm your age", "age-restricted", "age restricted", "inappropriate").any { it in text } ||
                status["desktopLegacyAgeGateReason"] != null -> ErrorCategory.AGE_RESTRICTED
            "made for kids" in text || "kids client" in text -> ErrorCategory.KIDS_CLIENT_UNSUPPORTED
            listOf("po token", "potoken", "proof of origin").any { it in text } -> ErrorCategory.PO_TOKEN_REQUIRED
            code == "LOGIN_REQUIRED" -> ErrorCategory.LOGIN_REQUIRED
            "not found" in text || "removed" in text || "does not exist" in text -> ErrorCategory.CONTENT_NOT_FOUND
            code == "ERROR" -> ErrorCategory.CONTENT_NOT_FOUND
            code in setOf("UNPLAYABLE", "LIVE_STREAM_OFFLINE") -> ErrorCategory.CONTENT_UNAVAILABLE
            else -> ErrorCategory.PARSE_DRIFT
        }
        return youtubeError(category, "playability-rejected")
    }

    fun parse(root: JsonElement, videoId: String, profile: ClientProfile): ParsedPlayer {
        val response = player(root, videoId)
        val status = response.obj("playabilityStatus")!!
        val statusCode = status.str("status")?.takeIf { it.matches(Regex("[A-Z_]{1,48}")) } ?: "UNKNOWN"
        playability(status)?.let { return ParsedPlayer(null, it, playability = statusCode) }
        val details = response.obj("videoDetails")
            ?: throw ExtractionException(youtubeError(ErrorCategory.PARSE_DRIFT, "missing-details"))
        if (details.str("videoId") != videoId) throw ExtractionException(youtubeError(ErrorCategory.ID_MISMATCH, "video-id"))
        if (response["streamingData"] != null && response["streamingData"] !is JsonObject)
            throw ExtractionException(youtubeError(ErrorCategory.PARSE_DRIFT, "streaming-data-shape"))
        val sd = response.obj("streamingData")
            ?: return ParsedPlayer(null, youtubeError(ErrorCategory.NO_MEDIA, "no-streaming-data"), playability = statusCode)
        val streams = mutableListOf<MediaStream>()
        val pending = mutableListOf<PendingFormat>()
        var cipherCount = 0
        var directCount = 0
        val range = if (profile.name == YoutubeClient.VISIONOS) RangePolicy.HEADER else RangePolicy.UNKNOWN
        for ((key, progressive) in listOf("formats" to true, "adaptiveFormats" to false)) {
            val entries = sd[key]
            if (entries != null && entries !is JsonArray) throw ExtractionException(youtubeError(ErrorCategory.PARSE_DRIFT, "formats-shape"))
            for (entry in (entries as? JsonArray).orEmpty().take(256)) {
                val format = entry as? JsonObject ?: continue
                val mime = format.str("mimeType") ?: continue
                val type = mime.substringBefore(';').trim()
                val kind = when {
                    progressive -> StreamKind.PROGRESSIVE
                    type.startsWith("audio/") -> StreamKind.AUDIO_ONLY
                    type.startsWith("video/") -> StreamKind.VIDEO_ONLY
                    else -> continue
                }
                val cipher = format.str("signatureCipher") ?: format.str("cipher")
                val cipherParams = cipher?.let { "https://cipher.invalid/?$it".toHttpUrlOrNull() }
                val direct = mediaUrl(format.str("url"))
                val url = direct ?: mediaUrl(cipherParams?.queryParameter("url"))
                val signature = if (direct == null) cipherParams?.queryParameter("s") else null
                val n = url?.queryParameter("n")?.takeIf { profile.needsJsPlayer }
                val needsSignature = direct == null && cipher != null
                val template = MediaStream(
                    url = url ?: YoutubeUrls.webUrl(videoId), kind = kind, mimeType = type,
                    codec = mime.substringAfter("codecs=", "").trim().trim('"').takeIf { it.isNotEmpty() },
                    width = format.str("width")?.toIntOrNull(), height = format.str("height")?.toIntOrNull(),
                    fps = format.str("fps")?.toDoubleOrNull(), bitrate = format.str("bitrate")?.toLongOrNull(),
                    qualityLabel = listOfNotNull(format.str("itag")?.let { "itag-$it" }, format.str("qualityLabel")).joinToString("-").ifEmpty { null },
                    contentLength = format.str("contentLength")?.toLongOrNull(), rangePolicy = range,
                    expiresAt = expiry(url),
                )
                if (needsSignature || n != null) {
                    cipherCount++
                    pending += PendingFormat(template, JsFormatChallenge(format.str("itag"), url, signature,
                        cipherParams?.queryParameter("sp") ?: "signature", n))
                } else if (direct != null) {
                    streams += template
                    directCount++
                }
            }
        }
        for ((key, kind) in listOf("hlsManifestUrl" to StreamKind.HLS, "dashManifestUrl" to StreamKind.DASH_MANIFEST)) {
            val url = mediaUrl(sd.str(key)) ?: continue
            val stream = MediaStream(url, kind, rangePolicy = range, expiresAt = expiry(url))
            val n = url.queryParameter("n")?.takeIf { profile.needsJsPlayer }
            if (n != null) {
                cipherCount++
                pending += PendingFormat(stream, JsFormatChallenge(null, url, null, "signature", n))
            } else streams += stream
        }
        val sabr = mediaUrl(sd.str("serverAbrStreamingUrl"))
        val error = if (streams.isNotEmpty()) null else when {
            pending.isNotEmpty() -> youtubeError(ErrorCategory.CIPHER_REQUIRED, "transform-required")
            sabr != null -> youtubeError(ErrorCategory.SABR_REQUIRED, "sabr-only")
            else -> youtubeError(ErrorCategory.NO_USABLE_STREAMS, "empty-streams")
        }
        val thumbnail = (details.obj("thumbnail")?.get("thumbnails") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }?.maxByOrNull { it.str("width")?.toIntOrNull() ?: 0 }
            ?.str("url")?.toHttpUrlOrNull()
        val jsPath = response.obj("assets")?.str("js")?.substringBefore('?')?.split('/').orEmpty()
        val playerIndex = jsPath.indexOf("player")
        val playerVersion = jsPath.getOrNull(playerIndex + 1)?.takeIf { playerIndex >= 0 && it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
        val media = UnifiedMedia(Platform.YOUTUBE, videoId, ContentType.VIDEO,
            title = details.str("title"), creator = details.str("author"),
            durationSeconds = details.str("lengthSeconds")?.toDoubleOrNull(), thumbnailUrl = thumbnail,
            streams = streams, requestContext = RequestContext(mapOf("User-Agent" to profile.userAgent)),
            sourceClient = profile.name.name, strategy = "innertube-player")
        return ParsedPlayer(media, error, pending, directCount, cipherCount, sabr, statusCode, playerVersion)
    }

    fun expiry(url: HttpUrl?): Long? {
        if (url == null) return null
        // Manifest URLs commonly encode expiry in /expire/<seconds>/ rather than the query.
        val path = url.pathSegments
        val expiryIndex = path.indexOf("expire")
        val seconds = (url.queryParameter("expire")
            ?: if (expiryIndex >= 0) path.getOrNull(expiryIndex + 1) else null)?.toLongOrNull()
        return seconds?.takeIf { it > 0 && it <= Long.MAX_VALUE / 1_000 }?.times(1_000)
    }

    fun mediaUrl(value: String?): HttpUrl? = value?.toHttpUrlOrNull()?.takeIf {
        it.scheme == "https" && it.username.isEmpty() && it.password.isEmpty() &&
            (it.host == "googlevideo.com" || it.host.endsWith(".googlevideo.com"))
    }
}

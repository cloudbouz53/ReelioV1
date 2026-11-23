package com.boz.platformdetector.extraction.facebook

import com.boz.platformdetector.extraction.ContentType
import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ErrorMapper
import com.boz.platformdetector.extraction.ExtractionException
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.RangePolicy
import com.boz.platformdetector.extraction.RequestContext
import com.boz.platformdetector.extraction.StreamKind
import com.boz.platformdetector.extraction.UnifiedMedia
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object FacebookPayload {
    private val json = Json { ignoreUnknownKeys = true }
    private val scripts = Regex("<script\\b([^>]*)>(.*?)</script\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val deliveryKeys = setOf("videoDeliveryLegacyFields", "videoDeliveryResponseFragment", "video_delivery_response",
        "browser_native_hd_url", "browser_native_sd_url", "dash_manifest_xml_string", "playable_url", "playable_url_quality_hd")

    fun parse(html: String, id: String, pageUrl: HttpUrl, status: Int = 200,
        requestContext: RequestContext = RequestContext(), jsonPayload: String? = null): UnifiedMedia {
        if (status == 429) facebookFailure(ErrorCategory.RATE_LIMITED, "http-429", status)
        if (Regex("<(?:form|input)[^>]*(?:checkpoint|captcha)", RegexOption.IGNORE_CASE).containsMatchIn(html)) {
            facebookFailure(ErrorCategory.BOT_CHECK, "checkpoint", status)
        }
        val matches = mutableListOf<JsonObject>()
        var otherVideos = false
        var nodes = 0
        fun visit(element: JsonElement, depth: Int) {
            if (++nodes > 150_000 || depth > 80) facebookFailure(ErrorCategory.PARSE_DRIFT, "json-limit", status)
            when (element) {
                is JsonObject -> {
                    val objectId = element.contentId()
                    if (objectId == id) matches += element
                    else if (objectId != null && element.isVideo()) otherVideos = true
                    element.values.forEach { visit(it, depth + 1) }
                }
                is JsonArray -> element.forEach { visit(it, depth + 1) }
                else -> Unit
            }
        }
        var unavailable = false
        if (jsonPayload != null) {
            val lines = jsonPayload.removePrefix("for (;;);").lineSequence().filter { it.isNotBlank() }.iterator()
            var count = 0
            while (lines.hasNext()) {
                val line = lines.next()
                if (++count > 1500 || line.length > 3 * 1024 * 1024 || !safeJsonDepth(line)) {
                    facebookFailure(ErrorCategory.PARSE_DRIFT, "json-limit", status)
                }
                val root = try { json.parseToJsonElement(line) } catch (_: SerializationException) {
                    facebookFailure(ErrorCategory.PARSE_DRIFT, "query-json", status)
                }
                val data = (root as? JsonObject)?.get("data") as? JsonObject
                if (data?.get("video") == JsonNull) unavailable = true
                visit(root, 0)
            }
        } else {
            for ((index, script) in scripts.findAll(html).withIndex()) {
                if (index >= 1500) facebookFailure(ErrorCategory.PARSE_DRIFT, "script-limit", status)
                val attributes = script.groupValues[1]
                val content = script.groupValues[2].trim()
                if (!attributes.contains("data-sjs", true) && !attributes.contains("application/json", true)) continue
                val decoded = if (content.startsWith("&")) htmlDecode(content) else content
                if (decoded.length > 3 * 1024 * 1024 || !safeJsonDepth(decoded)) facebookFailure(ErrorCategory.PARSE_DRIFT, "json-limit", status)
                val root = try { json.parseToJsonElement(decoded) } catch (_: SerializationException) { continue }
                visit(root, 0)
            }
        }
        val streams = mutableListOf<MediaStream>()
        var title: String? = null
        var caption: String? = null
        var creator: String? = null
        var duration: Double? = null
        var thumbnail: HttpUrl? = null
        val seenManifests = mutableSetOf<String>()
        fun collect(element: JsonElement, depth: Int, dimensions: Pair<Int?, Int?>) {
            if (depth > 80) return
            when (element) {
                is JsonObject -> {
                    if (element.isVideo() && element.contentId()?.let { it != id } == true) return
                    val width = element.text("width")?.toIntOrNull() ?: dimensions.first
                    val height = element.text("height")?.toIntOrNull() ?: dimensions.second
                    fun progressive(key: String, quality: String) {
                        val url = element.text(key)?.let(::htmlDecode)?.toHttpUrlOrNull() ?: return
                        streams += MediaStream(url, StreamKind.PROGRESSIVE, mimeType = "video/mp4", qualityLabel = quality,
                            width = width.takeIf { quality == "HD" }, height = height.takeIf { quality == "HD" },
                            rangePolicy = RangePolicy.HEADER, expiresAt = facebookExpiry(url))
                    }
                    progressive("browser_native_hd_url", "HD")
                    progressive("browser_native_sd_url", "SD")
                    progressive("playable_url_quality_hd", "HD")
                    progressive("playable_url", "SD")
                    // Kept for the older public SSR equivalent, never inferred from unrelated fields.
                    val xml = (element.text("dash_manifest_xml_string") ?: element.text("dash_manifest"))?.let(::manifestDecode)
                    val remote = (element.text("dash_manifest_url") ?: element.text("playable_url_dash"))?.let(::htmlDecode)?.toHttpUrlOrNull()
                    if (xml != null && seenManifests.add(xml)) streams += FacebookDash.streams(xml, remote ?: pageUrl, remote != null)
                    else if (xml == null && remote != null) streams += MediaStream(remote, StreamKind.DASH_MANIFEST,
                        mimeType = "application/dash+xml", expiresAt = facebookExpiry(remote))
                    element.values.forEach { collect(it, depth + 1, width to height) }
                }
                is JsonArray -> element.forEach { collect(it, depth + 1, dimensions) }
                else -> Unit
            }
        }
        for (video in matches) {
            collect(video, 0, null to null)
            title = title ?: video.textOrTextObject("title") ?: video.text("name")
            val story = video["creation_story"] as? JsonObject
            caption = caption ?: story?.path("message", "text")?.string()
                ?: story?.path("comet_sections", "message", "story", "message", "text")?.string()
            creator = creator ?: video.path("owner", "name")?.string()
                ?: story?.path("short_form_video_context", "video_owner", "name")?.string()
            duration = duration ?: video.text("playable_duration_in_ms")?.toDoubleOrNull()?.div(1000)
                ?: video.text("length_in_second")?.toDoubleOrNull() ?: video.text("playable_duration")?.toDoubleOrNull()
            thumbnail = thumbnail ?: (video.path("preferred_thumbnail", "image", "uri")?.string()
                ?: video.path("thumbnailImage", "uri")?.string() ?: video.path("image", "uri")?.string()
                ?: video.text("first_frame_thumbnail"))?.let(::htmlDecode)?.toHttpUrlOrNull()
        }
        val usable = streams.distinctBy { it.kind to it.url }
        if (usable.isEmpty()) {
            if (unavailable) facebookFailure(ErrorCategory.CONTENT_UNAVAILABLE, "video-unavailable", status)
            val visible = htmlDecode(html).replace('’', '\'')
            when {
                visible.contains("This content isn't available", true) || visible.contains("This video isn't available", true) ->
                    facebookFailure(ErrorCategory.CONTENT_UNAVAILABLE, "unavailable-page", status)
                Regex("<(?:form|input)[^>]*(?:login_form|action=[\"'][^\"']*/login)", RegexOption.IGNORE_CASE).containsMatchIn(html) ||
                    visible.contains("You must log in to continue", true) -> facebookFailure(ErrorCategory.LOGIN_REQUIRED, "login-page", status)
                status !in 200..299 -> throw ExtractionException(ErrorMapper.http(status))
                matches.any { it.isVideo() } -> facebookFailure(ErrorCategory.NO_USABLE_STREAMS, "target-without-streams", status)
                otherVideos -> facebookFailure(ErrorCategory.ID_MISMATCH, "only-related-videos", status)
                else -> facebookFailure(ErrorCategory.PARSE_DRIFT, "missing-video-payload", status)
            }
        }
        return UnifiedMedia(Platform.FACEBOOK, id, ContentType.VIDEO,
            title = title ?: meta(html, "og:title")?.takeUnless { it == "Facebook" },
            caption = caption ?: meta(html, "og:description"), creator = creator,
            durationSeconds = duration?.takeIf { it.isFinite() && it >= 0 },
            thumbnailUrl = thumbnail ?: meta(html, "og:image")?.toHttpUrlOrNull(),
            streams = usable, requestContext = requestContext, sourceClient = "desktop-navigation", strategy = "facebook-ssr")
    }

    private fun JsonObject.isVideo() = text("__typename") == "Video" || keys.any { it in deliveryKeys } ||
        containsKey("creation_story") || containsKey("playable_duration_in_ms")
    private fun JsonObject.contentId() = text("videoId") ?: text("video_id") ?: text("id")
    private fun JsonObject.text(key: String) = get(key)?.string()
    private fun JsonElement.string(): String? = (this as? JsonPrimitive)?.takeUnless { it.content == "null" }?.content
    private fun JsonObject.textOrTextObject(key: String) = text(key) ?: path(key, "text")?.string()
    private fun JsonObject.path(vararg keys: String): JsonElement? {
        var value: JsonElement = this
        keys.forEach { value = (value as? JsonObject)?.get(it) ?: return null }
        return value
    }

    internal fun safeJsonDepth(text: String): Boolean {
        var depth = 0
        var quoted = false
        var escaped = false
        for (character in text) {
            if (quoted) {
                if (escaped) escaped = false else if (character == '\\') escaped = true else if (character == '"') quoted = false
            } else when (character) {
                '"' -> quoted = true
                '{', '[' -> if (++depth > 80) return false
                '}', ']' -> depth--
            }
        }
        return true
    }

    private fun meta(html: String, name: String): String? {
        val tags = Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE)
        val attributes = Regex("([\\w:-]+)\\s*=\\s*([\"'])(.*?)\\2", RegexOption.DOT_MATCHES_ALL)
        for (tag in tags.findAll(html)) {
            val values = attributes.findAll(tag.value).associate { it.groupValues[1].lowercase() to it.groupValues[3] }
            if (values["property"] == name || values["name"] == name) return values["content"]?.let(::htmlDecode)
        }
        return null
    }
}

internal fun htmlDecode(text: String): String = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|quot|apos|lt|gt);", RegexOption.IGNORE_CASE)
    .replace(text) { match ->
        when (val entity = match.groupValues[1].lowercase()) {
            "amp" -> "&"
            "quot" -> "\""
            "apos" -> "'"
            "lt" -> "<"
            "gt" -> ">"
            else -> {
                val code = if (entity.startsWith("#x")) entity.drop(2).toIntOrNull(16) else entity.drop(1).toIntOrNull()
                if (code != null && Character.isValidCodePoint(code) && code !in 0xd800..0xdfff) String(Character.toChars(code)) else match.value
            }
        }
    }

internal fun manifestDecode(text: String): String {
    var decoded = text
    repeat(3) {
        if (decoded.trimStart().startsWith('<')) return decoded
        // Decode only an outer HTML envelope: XML's own &amp; must survive JSON unescaping.
        if (decoded.trimStart().startsWith('&')) decoded = htmlDecode(decoded)
        decoded = Regex("\\\\u([0-9a-fA-F]{4})").replace(decoded) { it.groupValues[1].toInt(16).toChar().toString() }
            .replace("\\\"", "\"").replace("\\/", "/").replace("\\n", "\n").replace("\\r", "\r")
    }
    return decoded
}

package com.boz.platformdetector.extraction.instagram

import com.boz.platformdetector.extraction.ContentType
import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.MediaImage
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.RangePolicy
import com.boz.platformdetector.extraction.RequestContext
import com.boz.platformdetector.extraction.StreamKind
import com.boz.platformdetector.extraction.UnifiedMedia
import com.boz.platformdetector.extraction.facebook.htmlDecode
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Bounded semantic discovery, independent of Relay/ScheduledServerJS wrapper paths. */
internal object InstagramPayload {
    private val json = Json
    private val scripts = Regex("<script\\b([^>]*)>(.*?)</script\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val jsonType = Regex("\\btype\\s*=\\s*(?:[\"']application/(?:ld\\+)?json[\"']|application/(?:ld\\+)?json(?=\\s|$))", RegexOption.IGNORE_CASE)
    private val mediaKeys = setOf("video_versions", "video_dash_manifest", "carousel_media", "image_versions2")

    data class Discovery(val media: JsonObject?, val payloadPresent: Boolean, val targetMatched: Boolean) {
        override fun toString(): String = "Discovery(media=<redacted>, payloadPresent=$payloadPresent, targetMatched=$targetMatched)"
    }

    fun discover(html: String, target: InstagramUrl): Discovery {
        var remaining = 60_000
        var payloadPresent = false
        var matched = false
        val candidates = mutableListOf<JsonObject>()
        fun visit(element: JsonElement, depth: Int, encodedDepth: Int) {
            if (depth > 64 || remaining-- <= 0) return
            when (element) {
                is JsonObject -> {
                    val hasShape = mediaKeys.any { it in element }
                    val semantic = hasShape || element.string("__typename")?.contains("Media") == true
                    if (hasShape || "xig_polaris_media" in element || "shortcode_media" in element) payloadPresent = true
                    val code = element.string("code") ?: element.string("shortcode")
                    val pk = element.string("pk") ?: element.string("id")?.removePrefix("POLARIS_")?.substringBefore('_')
                    if ((code == target.shortcode || (code == null && pk == target.mediaPk)) && semantic) {
                        matched = true
                        candidates += element
                    }
                    element.values.forEach { visit(it, depth + 1, encodedDepth) }
                }
                is JsonArray -> element.forEach { visit(it, depth + 1, encodedDepth) }
                is JsonPrimitive -> {
                    val value = element.contentOrNull
                    if (element.isString && encodedDepth < 3 && value != null && value.length <= 524_288 &&
                        value.trimStart().firstOrNull() in listOf('{', '[', '"')) {
                        decode(value)?.let { visit(it, depth + 1, encodedDepth + 1) }
                    }
                }
            }
        }
        scripts.findAll(html).take(256).forEach { script ->
            val attrs = script.groupValues[1]
            val content = script.groupValues[2].trim()
            if ((jsonType.containsMatchIn(attrs) || Regex("\\bdata-sjs\\b", RegexOption.IGNORE_CASE).containsMatchIn(attrs)) &&
                content.length <= 2_097_152) {
                decode(content)?.let { visit(it, 0, 0) }
            }
        }
        // Prefer an actual media body over its gated envelope or a related feed's summary.
        val best = candidates.maxByOrNull { candidate ->
            (if (candidate["video_versions"] is JsonArray) 8 else 0) +
                (if (candidate["video_dash_manifest"] is JsonPrimitive) 4 else 0) +
                (if (candidate["carousel_media"] is JsonArray) 16 else 0) +
                (if (candidate["image_versions2"] is JsonObject) 2 else 0)
        }
        return Discovery(best, payloadPresent, matched)
    }

    private fun decode(value: String): JsonElement? = try {
        json.parseToJsonElement(value)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun parse(html: String, target: InstagramUrl, status: Int, finalUrl: HttpUrl,
        discovery: Discovery = discover(html, target)): UnifiedMedia {
        classifyStatus(status, finalUrl)
        val item = discovery.media
        if (item == null) {
            classifyShell(html, status)
            fail(if (discovery.payloadPresent) ErrorCategory.PARSE_DRIFT else ErrorCategory.NO_MEDIA,
                if (discovery.payloadPresent) "target-payload-missing" else "empty-page-shell", status)
        }
        val user = item.obj("user") ?: item.obj("owner")
        if (item.bool("is_private") == true || user?.bool("is_private") == true) {
            fail(ErrorCategory.PRIVATE_CONTENT, "private-target", status)
        }
        val gate = item["gating_ruling"]?.toString().orEmpty().lowercase()
        if (gate.contains("private")) fail(ErrorCategory.PRIVATE_CONTENT, "private-gate", status)
        if (gate.contains("login") || gate.contains("logged_in")) fail(ErrorCategory.LOGIN_REQUIRED, "login-gate", status)
        val carousel = item["carousel_media"] as? JsonArray
        val parts = carousel?.take(100) ?: listOf(item)
        val streams = mutableListOf<MediaStream>()
        val images = mutableListOf<MediaImage>()
        val posters = mutableListOf<MediaImage>()
        var manifestDuration: Double? = null
        for ((position, element) in parts.withIndex()) {
            val part = element as? JsonObject ?: continue
            val itemIndex = if (carousel != null) position else null
            (part["video_versions"] as? JsonArray)?.take(100)?.forEach { element ->
                val version = element as? JsonObject ?: return@forEach
                val url = version.string("url")?.mediaUrl() ?: return@forEach
                streams += MediaStream(url, StreamKind.PROGRESSIVE, mimeType = "video/mp4",
                    width = version.int("width"), height = version.int("height"),
                    qualityLabel = version.string("type")?.let { "type-$it" },
                    rangePolicy = RangePolicy.HEADER, expiresAt = instagramExpiry(url), itemIndex = itemIndex)
            }
            part.string("video_dash_manifest")?.takeIf { it.isNotBlank() }?.let { xml ->
                val dash = InstagramDash.parse(xml, target.canonical)
                if (carousel == null) manifestDuration = dash.durationSeconds
                if (dash.valid) {
                    val first = dash.streams.firstOrNull()?.url ?: target.canonical
                    streams += MediaStream(first, StreamKind.DASH_MANIFEST, mimeType = "application/dash+xml",
                        inlineManifest = xml, rangePolicy = RangePolicy.HEADER,
                        expiresAt = dash.streams.mapNotNull { it.expiresAt }.minOrNull(), itemIndex = itemIndex)
                    streams += dash.streams.map { it.copy(itemIndex = itemIndex) }
                }
            }
            val candidates = part.obj("image_versions2")?.get("candidates") as? JsonArray
            // Video poster candidates are thumbnails, not additional carousel image items.
            if (part.int("media_type") != 2 && part["video_versions"] !is JsonArray && part.string("video_dash_manifest").isNullOrBlank()) {
                candidates?.take(100)?.forEach { element ->
                    val image = element as? JsonObject ?: return@forEach
                    image.string("url")?.mediaUrl()?.let {
                        images += MediaImage(it, image.int("width"), image.int("height"), itemIndex = itemIndex)
                    }
                }
            } else if (carousel != null) {
                candidates?.take(100)?.forEach { element ->
                    val image = element as? JsonObject ?: return@forEach
                    image.string("url")?.mediaUrl()?.let {
                        posters += MediaImage(it, image.int("width"), image.int("height"), itemIndex = itemIndex)
                    }
                }
            }
        }
        val uniqueStreams = streams.distinctBy { Triple(it.itemIndex, it.kind, it.url) }
        if (uniqueStreams.isEmpty() && images.isEmpty()) {
            classifyShell(html, status)
            fail(ErrorCategory.PARSE_DRIFT, "unknown-target-shape", status)
        }
        val caption = (item.obj("caption")?.string("text") ?: item.string("caption"))?.let(::htmlDecode)
        val poster = item.obj("image_versions2")?.get("candidates") as? JsonArray
        val thumbnail = poster?.mapNotNull { it as? JsonObject }?.maxByOrNull {
            (it.int("width") ?: 0).toLong() * (it.int("height") ?: 0)
        }?.string("url")?.mediaUrl() ?: item.string("display_uri")?.mediaUrl() ?: images.firstOrNull()?.url
        return UnifiedMedia(Platform.INSTAGRAM, target.shortcode,
            if (carousel != null) ContentType.CAROUSEL else if (uniqueStreams.isNotEmpty()) ContentType.VIDEO else ContentType.IMAGE,
            caption = caption, creator = user?.string("username"),
            durationSeconds = item.double("video_duration") ?: item.double("duration") ?: manifestDuration,
            thumbnailUrl = thumbnail, streams = uniqueStreams, images = images.distinctBy { it.itemIndex to it.url },
            requestContext = RequestContext(), sourceClient = "instagram-web", strategy = "ssr-json",
            posters = posters.distinctBy { it.itemIndex to it.url }, publishedAt = item.long("taken_at")?.times(1000))
    }

    fun classifyStatus(status: Int, url: HttpUrl) {
        if (url.encodedPath.startsWith("/accounts/login")) fail(ErrorCategory.LOGIN_REQUIRED, "login-redirect", status)
        if (url.encodedPath.startsWith("/challenge/") || url.encodedPath.startsWith("/checkpoint/")) {
            fail(ErrorCategory.CHALLENGE_REQUIRED, "challenge-redirect", status)
        }
        when (status) {
            404, 410 -> fail(ErrorCategory.CONTENT_NOT_FOUND, "http-not-found", status)
            429 -> fail(ErrorCategory.RATE_LIMITED, "http-rate-limit", status)
            401 -> fail(ErrorCategory.LOGIN_REQUIRED, "http-login", status)
        }
        if (status !in 200..299) fail(ErrorCategory.HTTP_FAILURE, "page-http-failure", status)
    }

    private fun classifyShell(html: String, status: Int) {
        // Login links and translated error strings occur in normal SSR scripts. They are not evidence.
        val visible = html.replace(scripts, " ")
            .replace(Regex("<style\\b[^>]*>.*?</style>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("<[^>]*>"), " ").replace("&#39;", "'").replace("&apos;", "'")
            .replace(Regex("\\s+"), " ").lowercase()
        when {
            "please wait a few minutes" in visible -> fail(ErrorCategory.RATE_LIMITED, "wait-message", status)
            "sorry, this page isn't available" in visible || "sorry, this page isn’t available" in visible ->
                fail(ErrorCategory.CONTENT_NOT_FOUND, "unavailable-page", status)
            "this account is private" in visible || "this post is private" in visible ->
                fail(ErrorCategory.PRIVATE_CONTENT, "private-message", status)
            "log in to continue" in visible || "login_required" in visible ||
                Regex("<input\\b[^>]*\\bname=[\"'](?:username|password)[\"']", RegexOption.IGNORE_CASE).containsMatchIn(html) ->
                fail(ErrorCategory.LOGIN_REQUIRED, "login-form-shell", status)
            "challenge_required" in visible || "confirm you're human" in visible ->
                fail(ErrorCategory.CHALLENGE_REQUIRED, "challenge-shell", status)
        }
    }
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it >= 0 && it.isFinite() }
private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
private fun String.mediaUrl(): HttpUrl? = toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }

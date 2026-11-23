package com.boz.platformdetector.extraction.tiktok

import com.boz.platformdetector.extraction.ContentType
import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.MediaImage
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object TiktokParser {
    private fun JsonElement?.obj() = this as? JsonObject
    private fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.text(key: String) = get(key).text()
    private fun JsonObject.number(key: String) = text(key)?.toLongOrNull()?.takeIf { it > 0 }
    private fun JsonObject.dimension(key: String) = number(key)?.takeIf { it <= Int.MAX_VALUE }?.toInt()

    fun parse(html: String, requestedId: String, requestContext: RequestContext): UnifiedMedia {
        val script = Regex("<script\\b([^>]*)>(.*?)</script\\s*>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .findAll(html).firstOrNull { TiktokHtml.attributesForId("<script ${it.groupValues[1]}>",
                "__UNIVERSAL_DATA_FOR_REHYDRATION__") != null }?.groupValues?.get(2)
            ?: tiktokFailure(ErrorCategory.PARSE_DRIFT, "rehydration-missing")
        val root = try { Json.parseToJsonElement(script) }
            catch (_: SerializationException) { tiktokFailure(ErrorCategory.PARSE_DRIFT, "invalid-rehydration") }
        val details = mutableListOf<JsonObject>()
        var remaining = 4096
        fun search(element: JsonElement, depth: Int) {
            if (depth > 16 || --remaining < 0) return
            when (element) {
                is JsonObject -> {
                    (element["webapp.video-detail"] as? JsonObject)?.let(details::add)
                    element.values.forEach { search(it, depth + 1) }
                }
                is JsonArray -> element.forEach { search(it, depth + 1) }
                else -> Unit
            }
        }
        search(root, 0)
        fun item(detail: JsonObject) = detail["itemInfo"].obj()?.get("itemStruct").obj()
        val detail = details.firstOrNull { item(it)?.text("id") == requestedId } ?: details.firstOrNull()
            ?: tiktokFailure(ErrorCategory.PARSE_DRIFT, "video-detail-missing")
        checkStatus(detail)
        val post = item(detail) ?: tiktokFailure(ErrorCategory.PARSE_DRIFT, "item-struct-missing")
        val id = post.text("id") ?: tiktokFailure(ErrorCategory.PARSE_DRIFT, "item-id-missing")
        if (id != requestedId) tiktokFailure(ErrorCategory.ID_MISMATCH, "requested-id-mismatch")
        val video = post["video"].obj()
        if (video == null && (post["isContentClassified"] as? JsonPrimitive)?.booleanOrNull == true) {
            tiktokFailure(ErrorCategory.LOGIN_REQUIRED, "classified-content")
        }
        val streams = mutableListOf<MediaStream>()
        fun addStreams(value: JsonElement?, kind: StreamKind, width: Int? = null, height: Int? = null,
            bitrate: Long? = null, size: Long? = null, codec: String? = null, watermark: Boolean? = null) {
            urls(value).forEach { url ->
                // TikTok HTML URLs are not playable media, even when presented as formats.
                if (TiktokUrl.hostSupported(url)) return@forEach
                streams += MediaStream(url, kind, mimeType = if (kind == StreamKind.AUDIO_ONLY) null else "video/mp4",
                    codec = codec, width = width, height = height, bitrate = bitrate, contentLength = size,
                    isWatermarked = watermark, rangePolicy = RangePolicy.HEADER, expiresAt = expiry(url))
            }
        }
        if (video != null) {
            (video["bitrateInfo"] as? JsonArray)?.take(128)?.forEach { entry ->
                val info = entry.obj() ?: return@forEach
                val addr = info["PlayAddr"].obj() ?: return@forEach
                val keyCodec = Regex("_(h264|h265|bytevc1|bytevc2)_").find(addr.text("UrlKey").orEmpty())?.groupValues?.get(1)
                val codec = info.text("CodecType")?.takeUnless { it.toIntOrNull() != null }
                    ?: info.text("codec") ?: keyCodec
                addStreams(addr["UrlList"], StreamKind.PROGRESSIVE,
                    addr.dimension("Width") ?: info.dimension("width"),
                    addr.dimension("Height") ?: info.dimension("height"),
                    info.number("Bitrate") ?: info.number("bitrate"), addr.number("DataSize"),
                    if (codec == "bytevc1") "h265" else codec)
            }
            addStreams(video["playAddr"], StreamKind.PROGRESSIVE, video.dimension("width"), video.dimension("height"))
            // The reference web extractor explicitly identifies downloadAddr as watermarked.
            addStreams(video["downloadAddr"], StreamKind.PROGRESSIVE, video.dimension("width"), video.dimension("height"), watermark = true)
        }
        val music = post["music"].obj()
        addStreams(music?.get("playUrl"), StreamKind.AUDIO_ONLY)
        val images = (post["imagePost"].obj()?.get("images") as? JsonArray)?.take(512)?.mapIndexedNotNull { index, element ->
            val image = element.obj() ?: return@mapIndexedNotNull null
            val display = image["imageURL"].obj() ?: image["displayImage"].obj() ?: image
            val url = urls(display).firstOrNull() ?: return@mapIndexedNotNull null
            MediaImage(url, display.dimension("width") ?: display.dimension("imageWidth"),
                display.dimension("height") ?: display.dimension("imageHeight"), itemIndex = index)
        }.orEmpty()
        if (streams.isEmpty() && images.isEmpty()) tiktokFailure(ErrorCategory.NO_USABLE_STREAMS, "empty-post")
        val author = post["author"].obj()
        val uniqueId = author?.text("uniqueId")
        val nickname = author?.text("nickname")
        val creator = if (uniqueId != null && nickname != null && uniqueId != nickname) "$uniqueId ($nickname)" else uniqueId ?: nickname
        return UnifiedMedia(Platform.TIKTOK, id,
            when { images.size > 1 -> ContentType.CAROUSEL; images.size == 1 -> ContentType.IMAGE; else -> ContentType.VIDEO },
            title = post.text("desc"), caption = post.text("desc"), creator = creator,
            durationSeconds = video?.text("duration")?.toDoubleOrNull()?.takeIf { it > 0 && it.isFinite() }
                ?: music?.text("duration")?.toDoubleOrNull()?.takeIf { it > 0 && it.isFinite() },
            thumbnailUrl = urls(video?.get("cover")).firstOrNull() ?: images.firstOrNull()?.url,
            streams = streams.distinctBy { it.url to it.kind }, images = images, requestContext = requestContext,
            sourceClient = "web", strategy = TiktokExtractor.STRATEGY)
    }

    private fun checkStatus(detail: JsonObject) {
        val status = detail.text("statusCode")?.toIntOrNull()
        if (status == 0 || (status == null && detail["itemInfo"] != null)) return
        val message = detail.text("statusMsg").orEmpty().lowercase()
        val category = when {
            status == 10216 || status == 10222 || "private" in message -> ErrorCategory.PRIVATE_CONTENT
            "log in" in message || "login" in message || "sign in" in message -> ErrorCategory.LOGIN_REQUIRED
            "not found" in message || "deleted" in message || "doesn't exist" in message -> ErrorCategory.CONTENT_NOT_FOUND
            else -> ErrorCategory.CONTENT_UNAVAILABLE
        }
        tiktokFailure(category, when {
            status == 10204 && "geo_fencing" in message -> "geo-restricted"
            status == 10204 -> "access-denied-10204"
            else -> "video-status"
        })
    }

    private fun urls(value: JsonElement?, depth: Int = 0): List<HttpUrl> {
        if (depth > 5) return emptyList()
        return when (value) {
            is JsonPrimitive -> listOfNotNull(value.contentOrNull?.let {
                (if (it.startsWith("//")) "https:$it" else it).toHttpUrlOrNull()
                    ?.takeIf { url -> url.username.isEmpty() && url.password.isEmpty() }
            })
            is JsonArray -> value.take(32).flatMap { urls(it, depth + 1) }
            is JsonObject -> listOf("UrlList", "urlList", "url_list", "src", "url", "download")
                .flatMap { urls(value[it], depth + 1) }
            else -> emptyList()
        }
    }

    internal fun expiry(url: HttpUrl): Long? = url.queryParameterNames.firstOrNull {
        it.equals("expire", true) || it.equals("x-expires", true)
    }?.let { name -> url.queryParameter(name)?.toLongOrNull()?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000) }
}

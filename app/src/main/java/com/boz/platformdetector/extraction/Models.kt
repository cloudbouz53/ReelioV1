package com.boz.platformdetector.extraction

import okhttp3.HttpUrl
import okhttp3.Request

/** Supported origin platforms; CDN hosts are handled by each extractor. */
enum class Platform { YOUTUBE, INSTAGRAM, FACEBOOK, TIKTOK }

/** Overall post shape, including image-only posts and mixed carousels. */
enum class ContentType { VIDEO, IMAGE, CAROUSEL, TEXT }

/** PROGRESSIVE means a playable muxed audio/video resource. */
enum class StreamKind { PROGRESSIVE, VIDEO_ONLY, AUDIO_ONLY, HLS, DASH_MANIFEST }

/** Whether a consumer should use an HTTP Range header; UNKNOWN requires probing. */
enum class RangePolicy { HEADER, NONE, UNKNOWN }

/** Fetch credentials. Treat this object as sensitive; its string form redacts all values.
 * Explicit cookies override a Cookie header and same-name session cookies;
 * other destination-matching session cookies still apply.
 */
class RequestContext(
    headers: Map<String, String> = emptyMap(),
    cookies: Map<String, String> = emptyMap(),
) {
    val headers: Map<String, String> = headers.toMap()
    val cookies: Map<String, String> = cookies.toMap()

    /** Apply media headers and cookies. Do not print the resulting Request. */
    fun applyTo(builder: Request.Builder): Request.Builder {
        headers.forEach { (name, value) -> builder.header(name, value) }
        if (cookies.isNotEmpty()) {
            builder.header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
        }
        return builder
    }

    override fun toString(): String = "RequestContext(headers=<redacted:${headers.size}>, cookies=<redacted:${cookies.size}>)"
}

/** Stream metadata. All timestamps are UTC epoch milliseconds; bitrate is bits/second.
 * A null requestContext inherits the enclosing media context. Inline XML stays in memory.
 */
data class MediaStream(
    val url: HttpUrl,
    val kind: StreamKind,
    val mimeType: String? = null,
    val codec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val fps: Double? = null,
    val bitrate: Long? = null,
    val qualityLabel: String? = null,
    val contentLength: Long? = null,
    val isWatermarked: Boolean? = null,
    val requestContext: RequestContext? = null,
    val rangePolicy: RangePolicy = RangePolicy.UNKNOWN,
    val expiresAt: Long? = null,
    val inlineManifest: String? = null,
    /** The 0-based carousel item this stream belongs to; null for single-item posts. */
    val itemIndex: Int? = null,
) {
    override fun toString(): String = "MediaStream(kind=$kind, url=${UrlSanitizer.origin(url)}, " +
        "width=$width, height=$height, itemIndex=$itemIndex, metadata=<redacted>)"
}

/** One full-size image or carousel item. */
data class MediaImage(
    val url: HttpUrl,
    val width: Int? = null,
    val height: Int? = null,
    /** The 0-based carousel item this image belongs to; null for single-item posts. */
    val itemIndex: Int? = null,
) {
    override fun toString(): String = "MediaImage(url=${UrlSanitizer.origin(url)}, width=$width, height=$height, itemIndex=$itemIndex)"
}

/** Extracted post. expiresAt defaults to the earliest known stream expiry, in epoch millis. */
data class UnifiedMedia(
    val platform: Platform,
    val contentId: String,
    val contentType: ContentType,
    val title: String? = null,
    val caption: String? = null,
    val creator: String? = null,
    val durationSeconds: Double? = null,
    val thumbnailUrl: HttpUrl? = null,
    val streams: List<MediaStream> = emptyList(),
    val images: List<MediaImage> = emptyList(),
    val requestContext: RequestContext = RequestContext(),
    val extractedAt: Long = System.currentTimeMillis(),
    val expiresAt: Long? = streams.mapNotNull { it.expiresAt }.minOrNull(),
    val sourceClient: String? = null,
    val strategy: String = "default",
    /** Cover images of VIDEO items inside a carousel, keyed by itemIndex. Never part of [images]. */
    val posters: List<MediaImage> = emptyList(),
    /** Source publication time, UTC epoch millis (IG taken_at*1000, FB creation_time*1000). */
    val publishedAt: Long? = null,
) {
    override fun toString(): String = "UnifiedMedia(platform=$platform, contentType=$contentType, " +
        "streams=${streams.size}, images=${images.size}, metadata=<redacted>)"
}

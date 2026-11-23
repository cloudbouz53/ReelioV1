package com.boz.platformdetector.extraction

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request

/** Typed, static failures for media redirect traversal. */
enum class ValidationRedirectFailure {
    TOO_MANY_REDIRECTS, REDIRECT_LOOP, INSECURE_REDIRECT, MISSING_LOCATION, INVALID_LOCATION,
}

enum class ValidationManifestFailure {
    NO_STANDALONE_REPRESENTATION, NO_VARIANT, NO_SEGMENT, UNSUPPORTED_TEMPLATE,
    PLAYLIST_TOO_LARGE, INVALID_MANIFEST, INVALID_BYTE_RANGE, REQUEST_LIMIT,
}

/** Bounded probe result. failureReason is static safe text; no response body or URL is retained. */
data class ValidationResult(
    val ok: Boolean,
    val status: Int? = null,
    val contentType: String? = null,
    val totalLength: Long? = null,
    val bytesRead: Int = 0,
    val durationMs: Long = 0,
    val failureReason: String? = null,
    val rangeIgnored: Boolean = false,
    val redirectCount: Int = 0,
    val redirectFailure: ValidationRedirectFailure? = null,
    val manifestFailure: ValidationManifestFailure? = null,
    val manifestHops: Int = 0,
    val manifestStatuses: List<Int> = emptyList(),
    val mediaMagic: String? = null,
)

/** Follows at most two bounded playlists to actual media. Manifest flows allow at most three
 * HTTP attempts including redirects; direct probes retain the independent redirect-hop bound.
 * Playlist bodies are capped at 256 KiB and media prefixes at rangeEnd + 1 (maximum 64 KiB).
 */
class MediaValidator(private val rangeEnd: Int = 1023, private val maxHops: Int = 5) {
    init {
        require(rangeEnd in 7..65535)
        require(maxHops >= 0)
    }

    private enum class Phase { HLS, DASH, MEDIA }

    suspend fun validate(
        stream: MediaStream,
        requestContext: RequestContext,
        session: PlatformSession,
    ): ValidationResult = withContext(Dispatchers.IO) {
        val coroutineContext = currentCoroutineContext()
        val started = System.nanoTime()
        var status: Int? = null
        var type: String? = null
        var total: Long? = null
        var count = 0
        var ignored = false
        var redirects = 0
        var manifestHops = 0
        val manifestStatuses = mutableListOf<Int>()
        var detectedMagic: String? = null
        fun result(reason: String? = null, redirectFailure: ValidationRedirectFailure? = null,
            manifestFailure: ValidationManifestFailure? = null) =
            ValidationResult(reason == null, status, type, total,
                count, elapsedMs(started), reason, ignored, redirects, redirectFailure, manifestFailure,
                manifestHops, manifestStatuses.toList(), detectedMagic)
        fun manifestFailure(failure: ValidationManifestFailure): ValidationResult = result(when (failure) {
            ValidationManifestFailure.NO_VARIANT -> "no variant"
            ValidationManifestFailure.NO_SEGMENT -> "no segment"
            ValidationManifestFailure.UNSUPPORTED_TEMPLATE -> "unsupported template"
            ValidationManifestFailure.PLAYLIST_TOO_LARGE -> "playlist too large"
            ValidationManifestFailure.INVALID_BYTE_RANGE -> "invalid manifest byte range"
            ValidationManifestFailure.REQUEST_LIMIT -> "manifest request limit"
            ValidationManifestFailure.NO_STANDALONE_REPRESENTATION -> "inline manifest has no standalone representation"
            ValidationManifestFailure.INVALID_MANIFEST -> "unrecognized manifest bytes"
        }, manifestFailure = failure)
        try {
            val remoteManifest = stream.inlineManifest == null && stream.kind in setOf(StreamKind.HLS, StreamKind.DASH_MANIFEST)
            var current = if (stream.kind == StreamKind.DASH_MANIFEST && stream.inlineManifest != null) {
                DashManifest.firstStandalone(stream.inlineManifest, stream.url)
                    ?: return@withContext manifestFailure(ValidationManifestFailure.NO_STANDALONE_REPRESENTATION)
            } else stream.url
            var phase = when {
                !remoteManifest -> Phase.MEDIA
                stream.kind == StreamKind.HLS -> Phase.HLS
                else -> Phase.DASH
            }
            var offset = 0L
            var probeLength = rangeEnd + 1L
            val context = stream.requestContext ?: requestContext
            val visited = mutableSetOf(RedirectPolicy.identity(current))
            var requests = 0
            var validation: ValidationResult? = null
            while (validation == null) {
                coroutineContext.ensureActive()
                if (remoteManifest && requests >= 3) return@withContext manifestFailure(ValidationManifestFailure.REQUEST_LIMIT)
                val builder = context.applyTo(Request.Builder().url(current))
                if (!RedirectPolicy.keepsMediaCredentials(stream.url, current)) {
                    builder.removeHeader("Cookie").removeHeader("Authorization").removeHeader("Proxy-Authorization")
                }
                builder.removeHeader("Range").header("Accept-Encoding", "identity").get()
                val requestedEnd = offset + probeLength - 1
                if (phase == Phase.MEDIA) builder.header("Range", "bytes=$offset-$requestedEnd")
                requests++
                validation = session.readResponse(builder.build()) { response ->
                    status = response.code
                    type = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                    if (phase != Phase.MEDIA) manifestStatuses += response.code
                    if (RedirectPolicy.isRedirect(response.code)) {
                        if (redirects >= maxHops) return@readResponse result("too many redirects", ValidationRedirectFailure.TOO_MANY_REDIRECTS)
                        val location = response.header("Location")?.takeIf { it.isNotBlank() }
                            ?: return@readResponse result("missing Location", ValidationRedirectFailure.MISSING_LOCATION)
                        val next = RedirectPolicy.target(current, location)
                            ?: return@readResponse result("invalid redirect Location", ValidationRedirectFailure.INVALID_LOCATION)
                        if (current.isHttps && !next.isHttps) return@readResponse result("insecure redirect", ValidationRedirectFailure.INSECURE_REDIRECT)
                        if (!visited.add(RedirectPolicy.identity(next))) return@readResponse result("redirect loop", ValidationRedirectFailure.REDIRECT_LOOP)
                        current = next
                        redirects++
                        return@readResponse null
                    }
                    if (status != 206 && status != 200) return@readResponse result("unexpected HTTP status")
                    val body = response.body
                    val length = body.contentLength()
                    if (phase != Phase.MEDIA) {
                        val cap = 262_144
                        if (length > cap) return@readResponse manifestFailure(ValidationManifestFailure.PLAYLIST_TOO_LARGE)
                        val bytes = ByteArray(cap + 1)
                        var used = 0
                        val source = body.byteStream()
                        while (used < bytes.size) {
                            coroutineContext.ensureActive()
                            val read = source.read(bytes, used, bytes.size - used)
                            if (read == -1) break
                            used += read
                        }
                        coroutineContext.ensureActive()
                        if (used > cap) return@readResponse manifestFailure(ValidationManifestFailure.PLAYLIST_TOO_LARGE)
                        if (status == 206) {
                            val range = Regex("bytes 0-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
                                .matchEntire(response.header("Content-Range").orEmpty().trim())
                            val end = range?.groupValues?.get(1)?.toLongOrNull()
                            val size = range?.groupValues?.get(2)?.toLongOrNull()
                            if (end == null || size == null || size != used.toLong() || end != size - 1)
                                return@readResponse manifestFailure(ValidationManifestFailure.INVALID_MANIFEST)
                        }
                        manifestHops++
                        val text = bytes.copyOf(used).toString(Charsets.UTF_8)
                        val next: okhttp3.HttpUrl
                        if (phase == Phase.HLS) {
                            val selection = HlsManifest.select(text, current, allowVariant = manifestHops == 1)
                            selection.failure?.let { return@readResponse manifestFailure(it) }
                            val resource = selection.resource ?: return@readResponse manifestFailure(ValidationManifestFailure.NO_SEGMENT)
                            next = resource.url
                            phase = if (resource.variant) Phase.HLS else Phase.MEDIA
                            offset = resource.offset
                            probeLength = minOf(resource.length ?: (rangeEnd + 1L), rangeEnd + 1L)
                        } else {
                            if (DashManifest.parse(text) == null) return@readResponse manifestFailure(ValidationManifestFailure.INVALID_MANIFEST)
                            val standalone = DashManifest.firstStandalone(text, current)
                            if (standalone != null) next = standalone else {
                                val initialization = DashManifest.firstInitialization(text, current)
                                    ?: return@readResponse manifestFailure(ValidationManifestFailure.UNSUPPORTED_TEMPLATE)
                                next = initialization.url
                                offset = initialization.offset
                                probeLength = minOf(initialization.length ?: (rangeEnd + 1L), rangeEnd + 1L)
                            }
                            phase = Phase.MEDIA
                        }
                        if (current.isHttps && !next.isHttps) return@readResponse result("insecure redirect", ValidationRedirectFailure.INSECURE_REDIRECT)
                        if (!visited.add(RedirectPolicy.identity(next))) return@readResponse result("redirect loop", ValidationRedirectFailure.REDIRECT_LOOP)
                        current = next
                        return@readResponse null
                    }
                    if (!mediaType(type)) return@readResponse result("non-media content type")
                    var expected: Long? = null
                    if (status == 206) {
                        val range = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|[*])", RegexOption.IGNORE_CASE)
                            .matchEntire(response.header("Content-Range").orEmpty().trim())
                            ?: return@readResponse result("invalid Content-Range")
                        val start = range.groupValues[1].toLongOrNull()
                        val end = range.groupValues[2].toLongOrNull()
                        total = range.groupValues[3].toLongOrNull()
                        if (start != offset || end == null || end !in offset..requestedEnd ||
                            (range.groupValues[3] != "*" && (total == null || total!! <= end))) {
                            return@readResponse result("inconsistent Content-Range")
                        }
                        expected = end - offset + 1
                        if (length >= 0 && length != expected) return@readResponse result("inconsistent Content-Length")
                    } else {
                        ignored = true
                        if (response.header("Content-Range") != null) return@readResponse result("unexpected Content-Range")
                        if (offset != 0L) return@readResponse result("Range ignored for byte offset")
                        // A CDN may ignore Range; the bounded prefix read below still validates safely.
                        total = length.takeIf { it >= 0 }
                    }
                    val bytes = ByteArray(probeLength.toInt())
                    val source = body.byteStream()
                    while (count < bytes.size) {
                        coroutineContext.ensureActive()
                        val read = source.read(bytes, count, bytes.size - count)
                        if (read == -1) break
                        count += read
                    }
                    coroutineContext.ensureActive()
                    if (count == 0) return@readResponse result("empty body")
                    if (expected != null && count.toLong() != expected) return@readResponse result("truncated range")
                    detectedMagic = magic(bytes.copyOf(count))
                    if (detectedMagic == null) return@readResponse result("unrecognized media bytes")
                    result()
                }
            }
            validation
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            result("media probe failed")
        }
    }

    private fun mediaType(type: String?): Boolean = type != null &&
        (type.startsWith("video/") || type.startsWith("audio/") || type in setOf(
            "application/octet-stream", "application/mp2t", "application/mp4"))

    private fun magic(bytes: ByteArray): String? {
        fun byte(index: Int) = bytes.getOrNull(index)?.toInt()?.and(255)
        if (bytes.size >= 8) {
            val box = bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII)
            val size = (0..3).fold(0L) { value, index -> (value shl 8) or (byte(index) ?: 0).toLong() }
            if (box in setOf("ftyp", "styp", "moof", "sidx") && (size == 0L || size >= 8L)) return box
        }
        if (byte(0) == 0x1a && byte(1) == 0x45 && byte(2) == 0xdf && byte(3) == 0xa3) return "webm"
        if (bytes.size >= 188 && byte(0) == 0x47 && (bytes.size < 376 || byte(188) == 0x47)) return "mpeg-ts"
        if (bytes.toString(Charsets.UTF_8).startsWith("ID3")) return "id3"
        if (byte(0) == 0xff && byte(1)?.and(0xf6) == 0xf0) return "aac"
        return null
    }
}

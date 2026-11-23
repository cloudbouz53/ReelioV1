package com.boz.platformdetector.download

import com.boz.platformdetector.extraction.HlsManifest
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.RequestContext
import com.boz.platformdetector.extraction.StreamKind
import okhttp3.HttpUrl

class SegmentResource(val url: HttpUrl, val slice: ByteSlice? = null)
/** Referential identity keeps independent manifest program clocks out of the same pair. */
class SourceFamily
class TrackSource(val stream: MediaStream, val resources: List<SegmentResource>? = null,
    val family: SourceFamily? = if (resources == null) null else SourceFamily(),
    val credentialOrigin: HttpUrl = stream.url)
class HlsVariant(val url: HttpUrl, val height: Int?, val bandwidth: Long?, val codecs: String?, val audioGroup: String?)
class HlsAudio(val url: HttpUrl, val group: String, val default: Boolean)
class HlsMaster(val variants: List<HlsVariant>, val audio: List<HlsAudio>)

/** VOD only: finite, literal references; no decryption, discontinuity stitching or live polling. */
object HlsDownloadPlan {
    const val MAX_SEGMENTS = 10_000
    fun attributes(value: String): Map<String, String> =
        Regex("([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]*))(?:,|$)").findAll(value)
            .associate { it.groupValues[1] to (it.groups[2]?.value ?: it.groupValues[3]) }

    private fun lines(text: String): List<String> {
        if (text.length > 1_048_576) throw DownloadFailure("MANIFEST_TOO_LARGE")
        val lines = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t').lines().map(String::trim)
        if (lines.firstOrNull() != "#EXTM3U") throw DownloadFailure("INVALID_HLS")
        lines.filter { it.startsWith("#EXT-X-KEY:") || it.startsWith("#EXT-X-SESSION-KEY:") }.forEach {
            if (attributes(it.substringAfter(':'))["METHOD"] != "NONE") throw DownloadFailure("ENCRYPTED_HLS")
        }
        return lines
    }

    fun master(text: String, base: HttpUrl): HlsMaster? {
        val lines = lines(text)
        val variants = mutableListOf<HlsVariant>()
        val audio = mutableListOf<HlsAudio>()
        lines.forEachIndexed { index, line ->
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attr = attributes(line.substringAfter(':'))
                val uri = lines.drop(index + 1).firstOrNull { it.isNotEmpty() }
                    ?.takeUnless { it.startsWith('#') } ?: throw DownloadFailure("INVALID_HLS")
                variants += HlsVariant(resolve(base, uri), attr["RESOLUTION"]?.substringAfter('x')?.toIntOrNull(),
                    (attr["AVERAGE-BANDWIDTH"] ?: attr["BANDWIDTH"])?.toLongOrNull(), attr["CODECS"], attr["AUDIO"])
                if (variants.size > 32) throw DownloadFailure("MANIFEST_LIMIT")
            }
            if (line.startsWith("#EXT-X-MEDIA:")) {
                val attr = attributes(line.substringAfter(':'))
                if (attr["TYPE"] == "AUDIO" && attr["URI"] != null) audio += HlsAudio(resolve(base, attr.getValue("URI")),
                    attr["GROUP-ID"] ?: throw DownloadFailure("INVALID_HLS"), attr["DEFAULT"] == "YES")
                if (audio.size > 32) throw DownloadFailure("MANIFEST_LIMIT")
            }
        }
        if (variants.size > 32 || audio.size > 32) throw DownloadFailure("MANIFEST_LIMIT")
        return variants.takeIf { it.isNotEmpty() }?.let { HlsMaster(it, audio) }
    }

    fun segments(text: String, base: HttpUrl): List<SegmentResource> {
        val lines = lines(text)
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF:") }) throw DownloadFailure("INVALID_HLS")
        if (lines.none { it == "#EXT-X-ENDLIST" }) throw DownloadFailure("HLS_LIVE_UNSUPPORTED")
        if (lines.any { it == "#EXT-X-DISCONTINUITY" || it == "#EXT-X-GAP" }) throw DownloadFailure("HLS_DISCONTINUITY")
        // Reuse the extraction parser's literal media-reference validation.
        if (HlsManifest.select(text, base, allowVariant = false).resource == null) throw DownloadFailure("INVALID_HLS")
        val resources = mutableListOf<SegmentResource>()
        var pending: String? = null
        var previous: SegmentResource? = null
        var lastMap: SegmentResource? = null
        var mediaCount = 0
        lines.forEach { line ->
            when {
                line.startsWith("#EXT-X-MAP:") -> {
                    val attr = attributes(line.substringAfter(':'))
                    val url = resolve(base, attr["URI"] ?: throw DownloadFailure("INVALID_HLS"))
                    val resource = SegmentResource(url, attr["BYTERANGE"]?.let { range(if ('@' in it) it else "$it@0", url, null) })
                    if (lastMap == null || lastMap!!.url != resource.url || lastMap!!.slice != resource.slice) {
                        // Multiple initialization periods need timestamp stitching, not concatenation.
                        if (lastMap != null) throw DownloadFailure("HLS_MAP_CHANGE")
                        resources += resource
                        lastMap = resource
                    }
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> pending = line.substringAfter(':')
                line.isNotEmpty() && !line.startsWith('#') -> {
                    val url = resolve(base, line)
                    val resource = SegmentResource(url, pending?.let { range(it, url, previous) })
                    pending = null
                    resources += resource
                    previous = resource
                    if (++mediaCount > MAX_SEGMENTS) throw DownloadFailure("SEGMENT_LIMIT")
                }
            }
        }
        if (mediaCount == 0 || pending != null) throw DownloadFailure("INVALID_HLS")
        return resources
    }

    private fun range(value: String, url: HttpUrl, previous: SegmentResource?): ByteSlice {
        val parts = value.split('@')
        val length = parts.firstOrNull()?.toLongOrNull()?.takeIf { it > 0 } ?: throw DownloadFailure("INVALID_RANGE")
        val offset = if (parts.size == 1) {
            val prior = previous?.takeIf { it.url == url }?.slice ?: throw DownloadFailure("INVALID_RANGE")
            prior.offset + prior.length
        } else if (parts.size == 2) parts[1].toLongOrNull() ?: throw DownloadFailure("INVALID_RANGE") else throw DownloadFailure("INVALID_RANGE")
        if (offset < 0 || offset > Long.MAX_VALUE - length) throw DownloadFailure("INVALID_RANGE")
        return ByteSlice(offset, length)
    }

    internal fun resolve(base: HttpUrl, literal: String): HttpUrl = base.resolve(literal)
        ?.takeIf { it.username.isEmpty() && it.password.isEmpty() && (!base.isHttps || it.isHttps) }
        ?: throw DownloadFailure("INVALID_MANIFEST_URL")
}

class HlsDownloader(private val transport: DownloadTransport, private val sdkInt: Int) {
    suspend fun expand(stream: MediaStream, context: RequestContext): List<TrackSource> {
        val family = SourceFamily()
        var current = stream
        repeat(3) {
            val (text, base) = transport.text(current.url, context, credentialOrigin = stream.url)
            val master = HlsDownloadPlan.master(text, base)
            if (master == null) return listOf(TrackSource(current.copy(kind = StreamKind.PROGRESSIVE, mimeType = "video/mp4"),
                HlsDownloadPlan.segments(text, base), family, stream.url))
            val variants = master.variants.map { variant ->
                stream.copy(url = variant.url, kind = StreamKind.PROGRESSIVE, height = variant.height,
                    bitrate = variant.bandwidth, codec = variant.codecs, mimeType = "video/mp4")
            }
            val selected = DownloadSelection.choose(variants, sdkInt)?.video ?: throw DownloadFailure("NO_USABLE_STREAMS")
            val variant = master.variants.first { it.url == selected.url }
            val audio = master.audio.filter { it.group == variant.audioGroup }.sortedByDescending { it.default }.firstOrNull()
            if (audio == null) {
                current = selected
            } else {
                val (videoText, videoBase) = transport.text(selected.url, context, credentialOrigin = stream.url)
                val (audioText, audioBase) = transport.text(audio.url, context, credentialOrigin = stream.url)
                val audioCodec = variant.codecs?.split(',')?.firstOrNull { DownloadSelection.aac(it) || DownloadSelection.webAudio(it) }
                    ?: "mp4a.40.2"
                return listOf(
                    TrackSource(selected.copy(kind = StreamKind.VIDEO_ONLY), HlsDownloadPlan.segments(videoText, videoBase), family, stream.url),
                    TrackSource(stream.copy(url = audio.url, kind = StreamKind.AUDIO_ONLY, codec = audioCodec),
                        HlsDownloadPlan.segments(audioText, audioBase), family, stream.url))
            }
        }
        throw DownloadFailure("MANIFEST_LIMIT")
    }
}

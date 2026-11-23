package com.boz.platformdetector.download

import com.boz.platformdetector.extraction.ContentType
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.StreamKind
import com.boz.platformdetector.extraction.UnifiedMedia

/** Only static codes cross the UI boundary. Never retain transport exception messages. */
class DownloadFailure(val code: String) : Exception(code)

enum class Container(val extension: String, val mime: String) {
    MP4("mp4", "video/mp4"), WEBM("webm", "video/webm"),
}

data class DownloadChoice(val videoSource: TrackSource, val audioSource: TrackSource? = null,
    val container: Container = Container.MP4) {
    val video: MediaStream get() = videoSource.stream
    val audio: MediaStream? get() = audioSource?.stream
    val height: Int get() = video.height ?: 0
}

object DownloadSelection {
    fun qualityLabel(width: Int?, height: Int?): Int = listOfNotNull(width, height).filter { it > 0 }.minOrNull() ?: 0

    /** Establish the first video item before expiry/codec filtering; never jump to another item. */
    fun firstItem(media: UnifiedMedia, now: Long = System.currentTimeMillis()): List<MediaStream> {
        if (media.contentType == ContentType.IMAGE) throw DownloadFailure("NO_MEDIA")
        val videos = media.streams.filter { it.kind != StreamKind.AUDIO_ONLY }
        if (videos.isEmpty()) throw DownloadFailure("NO_MEDIA")
        val item = videos.minOf { it.itemIndex ?: -1 }
        return media.streams.filter { (it.itemIndex ?: -1) == item && (it.expiresAt == null || it.expiresAt > now) }
    }

    fun choose(streams: List<MediaStream>, sdkInt: Int): DownloadChoice? = chooseSources(streams.map(::TrackSource), sdkInt)

    fun chooseSources(sources: List<TrackSource>, sdkInt: Int): DownloadChoice? {
        val usable = sources.filterNot { av1(it.stream.codec) }.filter { candidate ->
            candidate.stream.isWatermarked != true || sources.none { other ->
                other.stream.kind == candidate.stream.kind && other.stream.itemIndex == candidate.stream.itemIndex &&
                    other.stream.isWatermarked != true && !av1(other.stream.codec) &&
                    (other.stream.height ?: 0) >= (candidate.stream.height ?: 0)
            }
        }
        val progressive = usable.filter { it.stream.kind == StreamKind.PROGRESSIVE }
            .mapNotNull { source -> progressiveContainer(source.stream, sdkInt)?.let { DownloadChoice(source, container = it) } }
        val pairs = usable.filter { it.stream.kind == StreamKind.VIDEO_ONLY }.mapNotNull { video ->
            usable.filter { it.stream.kind == StreamKind.AUDIO_ONLY && it.stream.itemIndex == video.stream.itemIndex && it.family === video.family }
                .sortedWith(compareBy<TrackSource> { it.resources != null }.thenByDescending { it.stream.bitrate ?: 0L }).firstNotNullOfOrNull { audio ->
                    pairContainer(video.stream.codec, audio.stream.codec, sdkInt)?.let { DownloadChoice(video, audio, it) }
                }
        }
        val directProgressive = progressive.filter { it.videoSource.resources == null }
        // API 24 cannot remux MP4 B-frames. A complete direct file avoids that operation.
        val choices = if (sdkInt == 24 && directProgressive.isNotEmpty()) directProgressive else progressive + pairs
        val mp4 = choices.filter { it.container == Container.MP4 }.best()
        // WebM must buy at least 20% more height (and 120 pixels), rather than a codec tie.
        val webm = choices.filter { it.container == Container.WEBM }.best()
        return if (webm != null && (mp4 == null || webm.height >= maxOf(mp4.height + 120, mp4.height * 12 / 10))) webm else mp4
    }

    private fun List<DownloadChoice>.best(): DownloadChoice? = sortedWith(
        compareByDescending<DownloadChoice> { it.height }
            .thenBy { it.audio != null } // at equal height progressive saves IO and mux risk
            .thenBy { it.videoSource.resources != null || it.audioSource?.resources != null }
            .thenByDescending { it.video.bitrate ?: 0L }).firstOrNull()

    fun pairContainer(video: String?, audio: String?, sdkInt: Int): Container? = when {
        mp4Video(video) && aac(audio) -> Container.MP4
        webVideo(video) && webAudio(audio, sdkInt) -> Container.WEBM
        else -> null
    }

    private fun progressiveContainer(stream: MediaStream, sdkInt: Int): Container? {
        val codec = stream.codec
        if (codec.isNullOrBlank()) return if (stream.mimeType?.lowercase() in setOf("video/mp4", "video/mp2t", "application/mp2t")) Container.MP4 else null
        return when {
            mp4Video(codec) && !webAudio(codec) -> Container.MP4
            webVideo(codec) && webAudio(codec, sdkInt) -> Container.WEBM
            else -> null
        }
    }

    fun av1(codec: String?) = codec?.lowercase()?.let { "av01" in it || "av1" in it || "bytevc2" in it } == true
    fun mp4Video(codec: String?) = codec?.lowercase()?.let {
        listOf("avc1", "avc3", "h264", "h.264", "hvc1", "hev1", "hevc", "h265").any(it::contains)
    } == true
    fun aac(codec: String?) = codec?.lowercase()?.let { "mp4a" in it || "aac" in it } == true
    fun webVideo(codec: String?) = codec?.lowercase()?.let { listOf("vp09", "vp9", "vp08", "vp8").any(it::contains) } == true
    fun webAudio(codec: String?) = codec?.lowercase()?.let { "opus" in it || "vorbis" in it } == true
    private fun webAudio(codec: String?, sdkInt: Int) = webAudio(codec) && (sdkInt >= 29 || codec?.contains("opus", ignoreCase = true) != true)
}

object DownloadNames {
    fun fileName(platform: String, contentId: String, role: String, extension: String): String {
        require(role in setOf("audio", "video", "final"))
        require(extension in setOf("m4a", "mp4", "webm"))
        fun clean(value: String, limit: Int) = value.replace(Regex("[^A-Za-z0-9_-]"), "_")
            .take(limit).ifBlank { "media" }
        // No URL or query text can ever become a filename, even with a malformed content ID.
        val id = if (contentId.contains(Regex("[:/?=&]"))) "media" else clean(contentId, 80)
        return "${clean(platform.lowercase(), 16)}_${id}_${role}.$extension"
    }
}

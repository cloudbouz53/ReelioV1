package com.boz.platformdetector.transcription

import com.boz.platformdetector.download.DownloadSelection
import com.boz.platformdetector.download.TrackSource
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.StreamKind

data class TranscriptionSource(val track: TrackSource, val mimeType: String, val extension: String, val audioOnly: Boolean)

object TranscriptionMediaSelector {
    /** Smallest existing stream that is still comfortably sufficient for speech.
     * We choose among existing encodes, never transcode.
     */
    const val SPEECH_MIN_BITRATE = 48_000L

    /** Best source for speech transcription, or null. [allowProgressive]=false restricts to audio-only. */
    fun select(platform: Platform, sources: List<TrackSource>, allowProgressive: Boolean = true,
        now: Long = System.currentTimeMillis()): TranscriptionSource? {
        val candidates = sources.mapIndexedNotNull { index, track ->
            val stream = track.stream
            if (stream.expiresAt != null && stream.expiresAt <= now) return@mapIndexedNotNull null
            // TikTok music.playUrl is the post's sound/music, not necessarily its spoken soundtrack.
            if (platform == Platform.TIKTOK && stream.kind == StreamKind.AUDIO_ONLY) return@mapIndexedNotNull null
            val format = format(stream) ?: return@mapIndexedNotNull null
            val source = TranscriptionSource(track, format.first, format.second, stream.kind == StreamKind.AUDIO_ONLY)
            val tags = if (platform == Platform.YOUTUBE) youtubeTags(stream) else emptyList()
            Candidate(source, index, languageRank(tags), tags.any { it.substringBefore('=') == "drc" })
        }
        val audio = candidates.filter { it.source.audioOnly }.minWithOrNull(audioOrder)
        if (audio != null) return audio.source
        return if (allowProgressive) candidates.filter { !it.source.audioOnly }
            .minWithOrNull(progressiveOrder)?.source else null
    }

    private fun format(stream: MediaStream): Pair<String, String>? {
        val mime = stream.mimeType?.trim()?.lowercase()
        return when (stream.kind) {
            StreamKind.AUDIO_ONLY -> when {
                mime == "audio/mp4" || mime == "audio/x-m4a" ||
                    (mime.isNullOrBlank() && DownloadSelection.aac(stream.codec)) -> "audio/mp4" to "m4a"
                mime == "audio/webm" || (mime == null && DownloadSelection.webAudio(stream.codec)) -> "audio/webm" to "webm"
                mime == "audio/ogg" -> "audio/ogg" to "ogg"
                mime == "audio/aac" -> "audio/aac" to "aac"
                else -> null
            }
            StreamKind.PROGRESSIVE -> when {
                mime == "video/mp4" -> "video/mp4" to "mp4"
                mime == "video/webm" -> "video/webm" to "webm"
                mime == null && DownloadSelection.mp4Video(stream.codec) -> "video/mp4" to "mp4"
                mime == null && DownloadSelection.webVideo(stream.codec) -> "video/webm" to "webm"
                else -> null
            }
            else -> null // Manifests, MPEG-TS/HLS and video-only cannot supply a supported audio file.
        }
    }

    private fun youtubeTags(stream: MediaStream): List<String> = stream.url.queryParameterValues("xtags")
        .filterNotNull().flatMap { it.split(':', ',', ';', '&') }

    private fun languageRank(tags: List<String>): Int = when {
        tags.any { it.startsWith("acont=dubbed") } -> 2
        "acont=original" in tags -> 0
        else -> 1
    }

    private data class Candidate(val source: TranscriptionSource, val index: Int, val language: Int, val drc: Boolean) {
        val stream get() = source.track.stream
        val segmented get() = source.track.resources != null
        val bitrateBand get() = when {
            stream.bitrate == null -> 1
            stream.bitrate!! >= SPEECH_MIN_BITRATE -> 0
            else -> 2
        }
        val rankedBitrate get() = stream.bitrate?.let { if (it < SPEECH_MIN_BITRATE) -it else it } ?: 0L
    }

    private val audioOrder = compareBy<Candidate> { it.segmented }
        .thenBy { it.language }.thenBy { it.drc }
        .thenBy { it.bitrateBand }.thenBy { it.rankedBitrate }
        .thenBy(nullsLast()) { it.stream.contentLength }
        .thenBy { when (it.source.mimeType) { "audio/mp4" -> 0; "audio/webm" -> 1; else -> 2 } }
        .thenBy { it.index }

    private val progressiveOrder = compareBy<Candidate> { it.stream.isWatermarked == true }
        .thenBy { it.segmented }
        .thenBy(nullsLast()) { it.stream.contentLength }
        .thenBy(nullsLast()) { it.stream.bitrate }
        .thenBy(nullsLast()) { it.stream.height }
        .thenBy { it.index }
}

package com.boz.platformdetector.extraction

/** Deterministic playable-stream ordering; expired and over-height candidates are excluded.
 * Indexed streams are grouped in carousel item order, with unindexed streams first.
 * At equal quality, known non-watermarked then compatibility-friendly codecs win.
 * Input order resolves complete ties, preserving extractor intent.
 */
object StreamSelector {
    fun rank(streams: List<MediaStream>, maxHeight: Int? = null, now: Long = System.currentTimeMillis()): List<MediaStream> {
        require(maxHeight == null || maxHeight > 0)
        return streams.filter { (it.expiresAt == null || it.expiresAt > now) &&
            (maxHeight == null || it.height == null || it.height <= maxHeight) }
            .sortedWith(compareBy<MediaStream> { it.itemIndex }
                .thenBy { kindRank(it.kind) }
                .thenByDescending { it.height ?: 0 }
                .thenByDescending { it.bitrate ?: 0L }
                .thenBy { when (it.isWatermarked) { false -> 0; null -> 1; true -> 2 } }
                .thenByDescending { compatibility(it.codec) })
    }

    /** Returns the first complete ranked pair within one item (including null == null). */
    fun bestAdaptivePair(streams: List<MediaStream>, maxHeight: Int? = null, now: Long = System.currentTimeMillis()): AdaptivePair? {
        val ranked = rank(streams, maxHeight, now)
        for (video in ranked.filter { it.kind == StreamKind.VIDEO_ONLY }) {
            val audio = ranked.firstOrNull { it.kind == StreamKind.AUDIO_ONLY && it.itemIndex == video.itemIndex }
                ?: continue
            return AdaptivePair(video, audio)
        }
        return null
    }

    private fun kindRank(kind: StreamKind): Int = when (kind) {
        StreamKind.PROGRESSIVE -> 0
        StreamKind.HLS, StreamKind.DASH_MANIFEST -> 1
        StreamKind.VIDEO_ONLY -> 2
        StreamKind.AUDIO_ONLY -> 3
    }
    private fun compatibility(codec: String?): Int {
        val value = codec?.lowercase().orEmpty()
        return (if ("avc1" in value || "h264" in value || "h.264" in value) 1 else 0) +
            (if ("mp4a" in value || "aac" in value) 1 else 0)
    }
}

/** Separate components requiring a consumer that can mux/play adaptive media. */
data class AdaptivePair(val video: MediaStream, val audio: MediaStream)

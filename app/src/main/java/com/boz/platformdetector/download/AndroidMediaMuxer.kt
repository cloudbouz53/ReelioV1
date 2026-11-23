package com.boz.platformdetector.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class MediaInfo(val container: Container, val video: Boolean, val audio: Boolean, val width: Int, val height: Int, val needsRemux: Boolean, val durationMs: Long? = null)

interface MediaMuxing {
    fun inspect(file: File, requireBoth: Boolean = false): MediaInfo
    suspend fun mux(inputs: List<Pair<File, String?>>, output: File, container: Container, requireBoth: Boolean)
}

/** Framework-only stream copy. Every extractor and muxer is released on failure/cancellation. */
class AndroidMediaMuxer : MediaMuxing {
    override fun inspect(file: File, requireBoth: Boolean): MediaInfo = guarded {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
            val video = formats.firstOrNull { it.mime().startsWith("video/") }
            val audio = formats.firstOrNull { it.mime().startsWith("audio/") }
            if ((requireBoth && (video == null || audio == null)) || (video == null && audio == null)) fail()
            val videoMime = video?.mime()
            val audioMime = audio?.mime()
            if (audioMime == "audio/opus" && Build.VERSION.SDK_INT < 29) fail()
            val container = when {
                (videoMime == null || videoMime in setOf("video/avc", "video/hevc")) &&
                    (audioMime == null || audioMime == "audio/mp4a-latm") -> Container.MP4
                (videoMime == null || videoMime in setOf("video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9")) &&
                    (audioMime == null || audioMime in setOf("audio/opus", "audio/vorbis")) -> Container.WEBM
                else -> fail()
            }
            val first = file.inputStream().use { input -> ByteArray(8).also { input.read(it) } }
            val isMp4 = first.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp"
            val isWebm = first.take(4).map { it.toInt().and(255) } == listOf(0x1a, 0x45, 0xdf, 0xa3)
            val durationUs = formats.mapNotNull {
                if (it.containsKey(MediaFormat.KEY_DURATION)) it.getLong(MediaFormat.KEY_DURATION) else null
            }.maxOrNull()
            var durationMs = durationUs?.let { it / 1000L }?.takeIf { it > 0 }
            if (durationMs == null) {
                durationMs = runCatching {
                    val retriever = android.media.MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
                    } finally {
                        retriever.release()
                    }
                }.getOrNull() ?: extractMp4DurationMs(file)
            }
            MediaInfo(container, video != null, audio != null,
                video?.let { if (it.containsKey(MediaFormat.KEY_WIDTH)) it.getInteger(MediaFormat.KEY_WIDTH) else 0 } ?: 0,
                video?.let { if (it.containsKey(MediaFormat.KEY_HEIGHT)) it.getInteger(MediaFormat.KEY_HEIGHT) else 0 } ?: 0,
                if (container == Container.MP4) !isMp4 else !isWebm,
                durationMs)
        } finally { extractor.release() }
    }

    /** null role copies video+audio from one input; explicit roles copy one track each. */
    override suspend fun mux(inputs: List<Pair<File, String?>>, output: File, container: Container, requireBoth: Boolean) {
        val coroutine = currentCoroutineContext()
        val extractors = mutableListOf<MediaExtractor>()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            val writer = MediaMuxer(output.absolutePath, if (container == Container.MP4)
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4 else MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
            muxer = writer
            data class Track(val extractor: MediaExtractor, val index: Int, val target: Int, val bufferSize: Int)
            val tracks = mutableListOf<Track>()
            var videoCount = 0
            var audioCount = 0
            inputs.forEach { (file, role) ->
                val probe = MediaExtractor()
                try {
                    probe.setDataSource(file.absolutePath)
                    for (index in 0 until probe.trackCount) {
                        val format = probe.getTrackFormat(index)
                        val mime = format.mime()
                        val isVideo = mime.startsWith("video/")
                        val isAudio = mime.startsWith("audio/")
                        if ((!isVideo && !isAudio) || (role == "video" && !isVideo) || (role == "audio" && !isAudio)) continue
                        if (mime == "audio/opus" && Build.VERSION.SDK_INT < 29) fail()
                        if ((isVideo && videoCount > 0) || (isAudio && audioCount > 0)) continue
                        val valid = if (container == Container.MP4) mime in setOf("video/avc", "video/hevc", "audio/mp4a-latm")
                            else mime in setOf("video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9", "audio/opus", "audio/vorbis")
                        if (!valid) fail()
                        if (isVideo) {
                            videoCount++
                            if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                                val rotation = format.getInteger(MediaFormat.KEY_ROTATION)
                                if (rotation in setOf(0, 90, 180, 270) && container == Container.MP4) writer.setOrientationHint(rotation)
                                format.setInteger(MediaFormat.KEY_ROTATION, 0)
                            }
                        } else audioCount++
                        // Independent cursors avoid seeking one track while consuming another.
                        val source = MediaExtractor()
                        extractors += source
                        source.setDataSource(file.absolutePath)
                        source.selectTrack(index)
                        val size = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 8 * 1024 * 1024
                        if (size > 32 * 1024 * 1024) fail()
                        tracks += Track(source, index, writer.addTrack(format), maxOf(1_048_576, size))
                    }
                } finally { probe.release() }
            }
            if (tracks.isEmpty() || (requireBoth && (videoCount != 1 || audioCount != 1))) fail()
            writer.start()
            started = true
            // One program-clock offset preserves the relative start times of separate renditions. Only -1 means
            // end of stream: AAC priming makes an audio track start slightly before zero, which is a real sample.
            val start = tracks.map { it.extractor.sampleTime }.filter { it != END_OF_STREAM }.minOrNull() ?: fail()
            val buffers = tracks.map { ByteBuffer.allocateDirect(it.bufferSize) }
            val counts = IntArray(tracks.size)
            val info = MediaCodec.BufferInfo()
            while (true) {
                coroutine.ensureActive()
                val next = tracks.indices.filter { tracks[it].extractor.sampleTime != END_OF_STREAM }
                    .minByOrNull { (tracks[it].extractor.sampleTime - start).coerceAtLeast(0) } ?: break
                val track = tracks[next]
                val source = track.extractor
                if (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) fail()
                val buffer = buffers[next]
                buffer.clear()
                val size = source.readSampleData(buffer, 0)
                if (size < 0 || size > buffer.capacity()) fail()
                info.set(0, size, (source.sampleTime - start).coerceAtLeast(0),
                    if (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                buffer.position(0)
                buffer.limit(size)
                writer.writeSampleData(track.target, buffer, info)
                counts[next]++
                source.advance()
            }
            if (counts.any { it == 0 }) fail()
            writer.stop()
            started = false
            coroutine.ensureActive()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            coroutine.ensureActive()
            fail()
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            extractors.forEach { runCatching { it.release() } }
        }
        inspect(output, requireBoth)
    }

    private fun MediaFormat.mime() = getString(MediaFormat.KEY_MIME).orEmpty()
    private fun fail(): Nothing = throw DownloadFailure("MUX_FAILED")
    private companion object { const val END_OF_STREAM = -1L }
    private inline fun <T> guarded(block: () -> T): T = try { block() } catch (_: Exception) { fail() }
}

internal fun extractMp4DurationMs(file: File): Long? = runCatching {
    file.inputStream().use { input ->
        val header = ByteArray(8)
        while (input.read(header) == 8) {
            var size = (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (header[i].toLong() and 0xff) }
            val type = String(header, 4, 4, Charsets.US_ASCII)
            var headerLen = 8
            if (size == 1L) {
                val large = ByteArray(8)
                if (input.read(large) != 8) break
                size = (0 until 8).fold(0L) { acc, i -> (acc shl 8) or (large[i].toLong() and 0xff) }
                headerLen = 16
            }
            if (size < headerLen) break
            val bodySize = size - headerLen
            if (type == "moov") {
                val moovBytes = ByteArray(bodySize.toInt().coerceAtMost(4 * 1024 * 1024))
                var read = 0
                while (read < moovBytes.size) {
                    val n = input.read(moovBytes, read, moovBytes.size - read)
                    if (n <= 0) break
                    read += n
                }
                var offset = 0
                while (offset + 8 <= read) {
                    var boxSize = (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (moovBytes[offset + i].toLong() and 0xff) }
                    val boxType = String(moovBytes, offset + 4, 4, Charsets.US_ASCII)
                    var boxHeaderLen = 8
                    if (boxSize == 1L && offset + 16 <= read) {
                        boxSize = (0 until 8).fold(0L) { acc, i -> (acc shl 8) or (moovBytes[offset + 8 + i].toLong() and 0xff) }
                        boxHeaderLen = 16
                    }
                    if (boxType == "mvhd" && offset + boxSize <= read) {
                        val version = moovBytes[offset + boxHeaderLen].toInt() and 0xff
                        if (version == 0 && offset + boxHeaderLen + 16 <= read) {
                            val timescale = (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (moovBytes[offset + boxHeaderLen + 12 + i].toLong() and 0xff) }
                            val duration = (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (moovBytes[offset + boxHeaderLen + 16 + i].toLong() and 0xff) }
                            if (timescale > 0 && duration > 0) return duration * 1000L / timescale
                        } else if (version == 1 && offset + boxHeaderLen + 28 <= read) {
                            val timescale = (0 until 4).fold(0L) { acc, i -> (acc shl 8) or (moovBytes[offset + boxHeaderLen + 20 + i].toLong() and 0xff) }
                            val duration = (0 until 8).fold(0L) { acc, i -> (acc shl 8) or (moovBytes[offset + boxHeaderLen + 24 + i].toLong() and 0xff) }
                            if (timescale > 0 && duration > 0) return duration * 1000L / timescale
                        }
                    }
                    if (boxSize < boxHeaderLen || boxSize > read - offset) break
                    offset += boxSize.toInt()
                }
                break
            } else {
                var remaining = bodySize
                while (remaining > 0) {
                    val skipped = input.skip(remaining)
                    if (skipped <= 0) {
                        if (input.read() == -1) break
                        remaining--
                    } else {
                        remaining -= skipped
                    }
                }
            }
        }
        null
    }
}.getOrNull()

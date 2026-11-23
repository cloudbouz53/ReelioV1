package com.boz.reeliov1.data.processing

import android.content.Context
import android.os.Build
import android.util.Log
import com.boz.platformdetector.download.AndroidMediaMuxer
import com.boz.platformdetector.download.ByteSlice
import com.boz.platformdetector.download.Container
import com.boz.platformdetector.download.DashDownloadPlan
import com.boz.platformdetector.download.DownloadFailure
import com.boz.platformdetector.download.DownloadSelection
import com.boz.platformdetector.download.DownloadTransport
import com.boz.platformdetector.download.HlsDownloader
import com.boz.platformdetector.download.MediaMuxing
import com.boz.platformdetector.download.Mp4CodecProbe
import com.boz.platformdetector.download.OptionalManifests
import com.boz.platformdetector.download.TrackSource
import com.boz.platformdetector.extraction.ExtractionException
import com.boz.platformdetector.extraction.ExtractionHttpClient
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.PlatformDetector
import com.boz.platformdetector.extraction.StreamKind
import com.boz.platformdetector.extraction.UnifiedMedia
import com.boz.platformdetector.extraction.defaultExtractionEngine
import com.boz.platformdetector.transcription.TranscriptionMediaSelector
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/**
 * On-device artifacts for one submission. [audio] is always audio-only, in a format OpenRouter's
 * transcription endpoint documents (m4a, webm, ogg or aac); it is never uploaded to the backend.
 */
internal data class AcquiredMedia(
    val identityJson: String,
    val metadataJson: String,
    val video: File,
    val videoMime: String,
    val audio: File,
    val audioMime: String,
    val thumbnailSourceUrl: String?,
    val videoSourceUrl: String?,
    private val directory: File,
    val thumbnail: File? = null,
    val thumbnailMime: String? = null,
) : Closeable {
    override fun close() { directory.deleteRecursively() }
}

/** On-device pipeline steps, reported in order as each one starts. */
internal enum class AcquisitionStage { DETECTION, EXTRACTION, TRANSCRIPTION_MEDIA, VIDEO }

/** Static, credential-free failure code (extraction category or download code) and the step it came from. */
internal class AcquisitionFailure(val code: String, val stage: AcquisitionStage, val retryable: Boolean) : Exception(code)

internal fun interface MediaAcquisition {
    suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit): AcquiredMedia

    /** The callback may start transcription while video acquisition continues. */
    suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit,
                        onAudioReady: (File, String) -> Unit): AcquiredMedia = acquire(url, onStage)

    /**
     * As above, and the callback also receives the source description (already known when the audio is ready)
     * so generation can start without waiting for the video. Implementations that cannot supply it pass null.
     */
    suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit,
                        onAudioReady: (File, String, String?) -> Unit): AcquiredMedia =
        acquire(url, onStage) { audio: File, mime: String -> onAudioReady(audio, mime, null) }
}

/**
 * PlatformDetector's proven on-device path: the same extraction engine, transcription-source selector,
 * download transport and framework muxer, writing only to app-private cache.
 */
internal class AndroidMediaAcquisition(
    private val root: File,
    private val http: ExtractionHttpClient = ExtractionHttpClient(),
    private val extract: suspend (String) -> ExtractionResult = defaultExtractionEngine(http = http)::extract,
    private val muxer: MediaMuxing = AndroidMediaMuxer(),
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) : MediaAcquisition {
    constructor(context: Context) : this(File(context.cacheDir, "processing-upload"))

    init { purgeStale(root) }

    override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit): AcquiredMedia =
        acquire(url, onStage) { _, _ -> }

    override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit,
                                 onAudioReady: (File, String) -> Unit): AcquiredMedia =
        acquire(url, onStage) { audio: File, mime: String, _: String? -> onAudioReady(audio, mime) }

    override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit,
                                 onAudioReady: (File, String, String?) -> Unit): AcquiredMedia {
        val directory = File(root, UUID.randomUUID().toString())
        val timings = Timings()
        var stage = AcquisitionStage.DETECTION
        fun enter(next: AcquisitionStage) { stage = next; timings.mark(next.name); onStage(next) }
        try {
            enter(AcquisitionStage.DETECTION)
            val platform = PlatformDetector.detect(url).platform
            enter(AcquisitionStage.EXTRACTION)
            val media = when (val result = extract(url)) {
                is ExtractionResult.Success -> result.media
                is ExtractionResult.Failure -> {
                    log("extraction platform=$platform code=${result.error.category} " +
                        "status=${result.error.httpStatus} " +
                        "detail=${result.error.detail?.takeIf { it.matches(Regex("[A-Za-z0-9_. -]{1,64}")) }} " +
                        "requests=${result.diagnostics.requestCount} redirects=${result.diagnostics.redirectCount}")
                    throw ExtractionException(result.error)
                }
            }
            if (!directory.mkdirs()) throw IOException("STORAGE_FAILED")
            enter(AcquisitionStage.TRANSCRIPTION_MEDIA)
            val streams = DownloadSelection.firstItem(media)
            val sources = streams.filter { it.kind != StreamKind.HLS && it.kind != StreamKind.DASH_MANIFEST }
                .map(::TrackSource).toMutableList()
            val manifests = OptionalManifests()
            var dashExpanded = false
            val fetcher = Fetcher(media)
            if (TranscriptionMediaSelector.select(media.platform, sources, allowProgressive = false) == null) {
                dashExpanded = true
                streams.filter { it.kind == StreamKind.DASH_MANIFEST }.take(4).forEach {
                    sources += manifests.expand { fetcher.expandDash(it) }
                }
            }
            val transcription = TranscriptionMediaSelector.select(media.platform, sources)
                ?: throw DownloadFailure(manifests.error?.code ?: "NO_AUDIO_SOURCE")
            val audio = File(directory, "media.${transcription.extension}")
            fetcher.fetch(transcription.track, audio)
            val (speech, speechMime) = if (transcription.audioOnly) audio to transcription.mimeType
                else speechTrack(audio, directory)
            onAudioReady(speech, speechMime, media.caption)

            enter(AcquisitionStage.VIDEO)
            val candidates = sources.toMutableList()
            streams.filter { it.kind == StreamKind.HLS }.take(4).forEach {
                candidates += manifests.expand { fetcher.expandHls(it) }
            }
            if (platform == Platform.FACEBOOK) probeProgressiveCodecs(candidates, transcription.track, fetcher)
            if (!dashExpanded && DownloadSelection.chooseSources(candidates, sdkInt) == null) {
                streams.filter { it.kind == StreamKind.DASH_MANIFEST }.take(4).forEach {
                    candidates += manifests.expand { fetcher.expandDash(it) }
                }
            }
            val choice = DownloadSelection.chooseSources(candidates, sdkInt)
                ?: throw DownloadFailure("NO_USABLE_STREAMS")
            val final = buildVideo(choice.videoSource, choice.audioSource, transcription.track, audio,
                choice.container, directory, fetcher)
            currentCoroutineContext().ensureActive()
            val info = muxer.inspect(final, requireBoth = true)
            if (!info.video || !info.audio) throw DownloadFailure("MUX_FAILED")
            if (!transcription.audioOnly && audio != final) audio.delete()
            val thumbnail = fetcher.thumbnail(directory)
            val durationMs = media.durationSeconds?.takeIf { it.isFinite() && it > 0 }
                ?.let { (it * 1000.0).coerceAtMost(Long.MAX_VALUE.toDouble()).toLong() }
                ?: info.durationMs
            timings.mark("DONE")
            log("platform=$platform ${timings.summary()} audio=${if (transcription.audioOnly) "track" else "copied"} $speechMime durationMs=$durationMs")
            return AcquiredMedia(
                identityJson = identity(media, url).toString(),
                metadataJson = metadata(media, durationMs).toString(),
                video = final,
                videoMime = info.container.mime,
                audio = speech,
                audioMime = speechMime,
                thumbnailSourceUrl = media.thumbnailUrl?.toString(),
                videoSourceUrl = choice.video.url.toString(),
                directory = directory,
                thumbnail = thumbnail?.first,
                thumbnailMime = thumbnail?.second,
            )
        } catch (cancelled: CancellationException) {
            directory.deleteRecursively()
            throw cancelled
        } catch (failure: Exception) {
            directory.deleteRecursively()
            currentCoroutineContext().ensureActive()
            val mapped = when (failure) {
                is AcquisitionFailure -> failure
                is ExtractionException -> AcquisitionFailure(failure.error.category.name, stage,
                    retryable = failure.error.category.name in RETRYABLE_EXTRACTION)
                is DownloadFailure -> AcquisitionFailure(failure.code, stage, retryable = failure.code != "NO_MEDIA" &&
                    failure.code != "NO_AUDIO_SOURCE" && failure.code != "NO_USABLE_STREAMS")
                is IOException -> AcquisitionFailure("NETWORK", stage, retryable = true)
                else -> AcquisitionFailure("DOWNLOAD_FAILED", stage, retryable = false)
            }
            // Static category/code only: never the URL, cookies or headers.
            log("failed stage=$stage code=${mapped.code} cause=${failure.javaClass.simpleName} ${timings.summary()}")
            throw mapped
        }
    }

    /**
     * Stream-copies the audio track out of an already downloaded video (no re-encode, no new download), since
     * OpenRouter transcription documents audio formats only.
     */
    private suspend fun speechTrack(video: File, directory: File): Pair<File, String> {
        val container = muxer.inspect(video).container
        val speech = File(directory, if (container == Container.MP4) "speech.m4a" else "speech.webm")
        muxer.mux(listOf(video to "audio"), speech, container, requireBoth = false)
        return speech to if (container == Container.MP4) "audio/mp4" else "audio/webm"
    }

    /**
     * Facebook's progressive URLs carry no codec, and its HD one can be VP9 in MP4, which neither MediaMuxer path
     * accepts. Reading each header first lets selection rank only streams the pipeline can consume. When a
     * header is unreadable or incomplete, the stream stays unverified, as before.
     */
    private suspend fun probeProgressiveCodecs(candidates: MutableList<TrackSource>, keep: TrackSource, fetcher: Fetcher) {
        candidates.indices.filter { index ->
            val source = candidates[index]
            source !== keep && source.resources == null && source.stream.kind == StreamKind.PROGRESSIVE &&
                source.stream.codec.isNullOrBlank()
        }.take(4).forEach { index ->
            val source = candidates[index]
            val entries = try { fetcher.head(source)?.let(Mp4CodecProbe::sampleEntries) }
                catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
                ?: return@forEach
            candidates[index] = TrackSource(source.stream.copy(codec = entries.joinToString(",")),
                family = source.family, credentialOrigin = source.credentialOrigin)
        }
        log("progressive codecs ${candidates.filter { it.stream.kind == StreamKind.PROGRESSIVE }
            .joinToString(" ") { "${it.stream.qualityLabel}=${it.stream.codec ?: "unknown"}" }}")
    }

    /** PlatformDetector's FinalVideoBuilder choice: a source already fetched for transcription is reused in place. */
    private suspend fun buildVideo(
        videoSource: TrackSource,
        audioSource: TrackSource?,
        transcriptionSource: TrackSource,
        transcriptionFile: File,
        container: Container,
        directory: File,
        fetcher: Fetcher,
    ): File {
        suspend fun fetch(source: TrackSource, name: String): File {
            if (source === transcriptionSource) return transcriptionFile
            return File(directory, name).also { fetcher.fetch(source, it) }
        }
        return if (audioSource != null) {
            val video = fetch(videoSource, "video.raw")
            val audio = fetch(audioSource, "mux-audio.raw")
            val output = File(directory, "final.${container.extension}")
            muxer.mux(listOf(video to "video", audio to "audio"), output, container, requireBoth = true)
            if (video != transcriptionFile) video.delete()
            if (audio != transcriptionFile) audio.delete()
            output
        } else {
            val progressive = fetch(videoSource, "progressive.raw")
            val info = muxer.inspect(progressive, requireBoth = true)
            if (!info.needsRemux && videoSource.resources == null) progressive else {
                val output = File(directory, "final.${info.container.extension}")
                muxer.mux(listOf(progressive to null), output, info.container, requireBoth = true)
                if (progressive != transcriptionFile) progressive.delete()
                output
            }
        }
    }

    private inner class Fetcher(private val media: UnifiedMedia) {
        private val transport get() = DownloadTransport(http.session(media.platform))

        suspend fun thumbnail(directory: File): Pair<File, String>? {
            val url = media.thumbnailUrl ?: return null
            return transport.read(url, media.requestContext) { response, _ ->
                val mime = response.body.contentType()?.let { "${it.type}/${it.subtype}" }
                if (!response.isSuccessful || mime !in setOf("image/jpeg", "image/png", "image/webp", "image/gif"))
                    throw DownloadFailure("THUMBNAIL_FAILED")
                val source = response.body.source()
                source.request(MAX_THUMBNAIL_BYTES + 1)
                if (source.buffer.size !in 1..MAX_THUMBNAIL_BYTES) throw DownloadFailure("THUMBNAIL_FAILED")
                File(directory, "thumbnail").apply { writeBytes(source.readByteArray()) } to mime!!
            }
        }
        suspend fun expandDash(stream: MediaStream): List<TrackSource> {
            val (xml, base) = stream.inlineManifest?.let { it to stream.url }
                ?: transport.text(stream.url, stream.requestContext ?: media.requestContext)
            return DashDownloadPlan.expand(xml, base, stream)
        }
        suspend fun expandHls(stream: MediaStream): List<TrackSource> =
            HlsDownloader(transport, sdkInt).expand(stream, stream.requestContext ?: media.requestContext)

        /** First [Mp4CodecProbe.HEAD_BYTES] of a direct file, or null when the server does not answer with media. */
        suspend fun head(source: TrackSource): ByteArray? {
            val stream = source.stream
            return transport.read(stream.url, stream.requestContext ?: media.requestContext,
                ByteSlice(0, Mp4CodecProbe.HEAD_BYTES), source.credentialOrigin) { response, _ ->
                if (response.code !in 200..299) null
                else {
                    val buffer = ByteArray(Mp4CodecProbe.HEAD_BYTES.toInt())
                    val input = response.body.byteStream()
                    var filled = 0
                    while (filled < buffer.size) {
                        val count = input.read(buffer, filled, buffer.size - filled)
                        if (count < 0) break
                        filled += count
                    }
                    buffer.copyOf(filled)
                }
            }
        }

        suspend fun fetch(source: TrackSource, file: File) {
            val stream = source.stream
            val context = stream.requestContext ?: media.requestContext
            val resources = source.resources
            if (resources == null) transport.download(stream.url, context, stream.rangePolicy, file, source.credentialOrigin)
            else transport.segments(resources, context, file, source.credentialOrigin) { _, _ -> }
        }
    }

    private class Timings {
        private val started = System.nanoTime()
        private val marks = mutableListOf<Pair<String, Long>>()
        fun mark(name: String) { marks += name to (System.nanoTime() - started) / 1_000_000 }
        fun summary() = marks.joinToString(" ") { "${it.first}@${it.second}ms" }
    }

    private fun identity(media: UnifiedMedia, originalUrl: String): JSONObject {
        val canonical = when (media.platform) {
            Platform.YOUTUBE -> "https://www.youtube.com/watch?v=${media.contentId}"
            Platform.INSTAGRAM -> "https://www.instagram.com/p/${media.contentId}/"
            Platform.FACEBOOK -> if (media.contentId.all(Char::isDigit))
                "https://www.facebook.com/watch?v=${media.contentId}" else originalUrl
            Platform.TIKTOK -> originalUrl
        }
        return JSONObject().apply {
            put("platform", media.platform.name)
            put("platform_content_id", media.contentId)
            put("content_type", "video")
            put("original_url", originalUrl)
            put("canonical_url", canonical)
            put("aliases", JSONArray(linkedSetOf(originalUrl, canonical).toList()))
        }
    }

    private fun metadata(media: UnifiedMedia, durationMs: Long? = null) = JSONObject().apply {
        media.title?.let { put("title", it) }
        media.caption?.let { put("description", it) }
        media.creator?.let { put("creator", it) }
        val resolvedDuration = durationMs ?: media.durationSeconds?.takeIf { it.isFinite() && it > 0 }?.let {
            (it * 1000.0).coerceAtMost(Long.MAX_VALUE.toDouble()).toLong()
        }
        resolvedDuration?.takeIf { it > 0 }?.let {
            put("duration_ms", it)
        }
        media.publishedAt?.let { put("published_at", Instant.ofEpochMilli(it).toString()) }
    }

    internal companion object {
        private const val TAG = "ReelioAcquisition"
        private const val MAX_THUMBNAIL_BYTES = 4L * 1024 * 1024
        private val RETRYABLE_EXTRACTION = setOf("TIMEOUT", "RATE_LIMITED", "HTTP_FAILURE", "MEDIA_VALIDATION_FAILED")
        private val purged = AtomicBoolean(false)

        /** Removes leftovers of a killed process once; later instances never touch live directories. */
        internal fun purgeStale(root: File) {
            if (purged.compareAndSet(false, true)) root.listFiles()?.forEach { it.deleteRecursively() }
        }
    }
}

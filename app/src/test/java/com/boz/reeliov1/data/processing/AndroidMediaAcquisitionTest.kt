package com.boz.reeliov1.data.processing

import com.boz.platformdetector.download.Container
import com.boz.platformdetector.download.MediaInfo
import com.boz.platformdetector.download.MediaMuxing
import com.boz.platformdetector.download.Mp4Fixture
import com.boz.platformdetector.extraction.ContentType
import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ErrorMapper
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.StreamKind
import com.boz.platformdetector.extraction.UnifiedMedia
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Orchestration of PlatformDetector's selectors/transport inside ReelioV1's sandbox directory. */
class AndroidMediaAcquisitionTest {
    private lateinit var server: MockWebServer
    private lateinit var root: File
    private val bodies = mapOf("/audio" to "speech-audio", "/video" to "video-only", "/music" to "post-music",
        "/small" to "small-progressive", "/large" to "large-progressive", "/reel" to "reel-progressive")
    private val muxed = mutableListOf<List<Pair<File, String?>>>()

    private val muxer = object : MediaMuxing {
        override fun inspect(file: File, requireBoth: Boolean) = MediaInfo(Container.MP4, true, true, 0, 0, needsRemux = false)
        override suspend fun mux(inputs: List<Pair<File, String?>>, output: File, container: Container, requireBoth: Boolean) {
            muxed += inputs.map { (file, role) -> File(file.path) to role }
            output.writeText(inputs.joinToString("+") { it.first.readText() })
        }
    }

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                return bodies[path]?.let { MockResponse(code = 200, body = it) } ?: MockResponse(code = 404)
            }
        }
        server.start()
        root = Files.createTempDirectory("reelio-acquisition-").toFile()
    }

    @After fun tearDown() {
        server.close()
        root.deleteRecursively()
    }

    private fun url(path: String): HttpUrl = server.url(path)

    private fun acquisition(media: UnifiedMedia) = acquisitionFor { ExtractionResult.Success(media) }

    private fun acquisitionFor(extract: suspend (String) -> ExtractionResult) =
        AndroidMediaAcquisition(root, extract = extract, muxer = muxer, sdkInt = 34, log = {})

    private fun requestedPaths(): List<String> = (0 until server.requestCount).map { server.takeRequest().url.encodedPath }

    @Test fun platformThumbnailsAreAcquiredForUpload_andFailuresAreNotSilentlySaved() = runBlocking {
        for ((platform, input) in listOf(
            Platform.YOUTUBE to "https://youtube.com/shorts/abc123",
            Platform.TIKTOK to "https://www.tiktok.com/@demo/video/1234567890123456789",
            Platform.INSTAGRAM to "https://www.instagram.com/reel/ABC123/",
            Platform.FACEBOOK to "https://www.facebook.com/reel/123456789012345",
        )) {
            val thumbnail = "platform-thumbnail-$platform"
            val prior = server.dispatcher
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.url.encodedPath == "/thumbnail")
                        MockResponse(code = 200, headers = okhttp3.Headers.headersOf("Content-Type", "image/png"), body = thumbnail)
                    else MockResponse(code = 200, body = "media")
            }
            val media = UnifiedMedia(platform, "abc123", ContentType.VIDEO,
                thumbnailUrl = url("/thumbnail"), streams = listOf(
                    MediaStream(url("/reel"), StreamKind.PROGRESSIVE, "video/mp4", "avc1,mp4a")))
            acquisition(media).acquire(input) {}.use {
                assertEquals(thumbnail, it.thumbnail!!.readText())
                assertEquals("image/png", it.thumbnailMime)
            }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = if (request.url.encodedPath == "/thumbnail")
                    MockResponse(code = 403) else MockResponse(code = 200, body = "media")
            }
            val failure = runCatching { acquisition(media).acquire(input) {} }.exceptionOrNull()
            assertTrue(failure.toString(), failure is AcquisitionFailure)
            server.dispatcher = prior
        }
    }

    @Test fun youtube_transcribesSeparateAudioTrack_andMuxesPlayableVideoWithoutRefetchingIt() = runBlocking {
        val media = UnifiedMedia(Platform.YOUTUBE, "9Ohl-mjtBZU", ContentType.VIDEO, streams = listOf(
            MediaStream(url("/video"), StreamKind.VIDEO_ONLY, "video/mp4", "avc1.4d401f", height = 1280, bitrate = 2_000_000),
            MediaStream(url("/audio"), StreamKind.AUDIO_ONLY, "audio/mp4", "mp4a.40.2", bitrate = 64_000),
        ))
        val stages = mutableListOf<AcquisitionStage>()

        acquisition(media).acquire("https://youtube.com/shorts/9Ohl-mjtBZU") { stages += it }.use { acquired ->
            assertEquals(AcquisitionStage.entries, stages)
            assertEquals("media.m4a", acquired.audio.name)
            assertEquals("audio/mp4", acquired.audioMime)
            assertEquals("speech-audio", acquired.audio.readText())
            assertEquals("video-only+speech-audio", acquired.video.readText())
            assertEquals("video/mp4", acquired.videoMime)
            assertTrue(acquired.video.canonicalPath.startsWith(root.canonicalPath))
        }
        assertEquals("the audio track is downloaded once", listOf("/audio", "/video"), requestedPaths())
        assertTrue("sandbox job directory is deleted on close", root.listFiles()!!.isEmpty())
    }

    @Test fun tiktok_neverTranscribesMusicTrack_usesSmallestProgressiveVideo() = runBlocking {
        val media = UnifiedMedia(Platform.TIKTOK, "1", ContentType.VIDEO, streams = listOf(
            MediaStream(url("/large"), StreamKind.PROGRESSIVE, "video/mp4", "h264", height = 1024, contentLength = 200),
            MediaStream(url("/small"), StreamKind.PROGRESSIVE, "video/mp4", "h264", height = 576, contentLength = 100),
            MediaStream(url("/music"), StreamKind.AUDIO_ONLY, "audio/mp4", "mp4a.40.2", bitrate = 128_000),
        ))

        acquisition(media).acquire("https://vt.tiktok.com/ZSgQykUV2/") {}.use { acquired ->
            assertEquals("the audio track is copied out of the small video", "speech.m4a", acquired.audio.name)
            assertEquals("audio/mp4", acquired.audioMime)
            assertEquals("small-progressive", acquired.audio.readText())
            assertEquals("large-progressive", acquired.video.readText())
            assertFalse("the transcription-only video is dropped", File(acquired.video.parentFile, "media.mp4").exists())
        }
        assertFalse("/music" in requestedPaths())
    }

    @Test fun instagram_singleProgressiveServesBothStages_andIsUploadedOnce() = runBlocking {
        val media = UnifiedMedia(Platform.INSTAGRAM, "DOq3xzwFIrv", ContentType.VIDEO, streams = listOf(
            MediaStream(url("/reel"), StreamKind.PROGRESSIVE, "video/mp4", height = 1280),
        ))

        acquisition(media).acquire("https://www.instagram.com/reel/DOq3xzwFIrv/") {}.use { acquired ->
            assertEquals("speech.m4a", acquired.audio.name)
            assertEquals("audio/mp4", acquired.audioMime)
            assertEquals("reel-progressive", acquired.audio.readText())
            assertEquals("reel-progressive", acquired.video.readText())
        }
        assertEquals("downloaded once; the audio is copied locally", listOf("/reel"), requestedPaths())
        assertEquals(listOf(listOf<String?>("audio")), muxed.map { inputs -> inputs.map { it.second } })
    }

    @Test fun facebook_dashAudioRepresentation_isPreferredOverProgressiveForTranscription() = runBlocking {
        val media = UnifiedMedia(Platform.FACEBOOK, "1", ContentType.VIDEO, streams = listOf(
            MediaStream(url("/large"), StreamKind.PROGRESSIVE, "video/mp4", qualityLabel = "HD"),
            MediaStream(url("/audio"), StreamKind.AUDIO_ONLY, "audio/mp4", "mp4a.40.5", bitrate = 66_000),
        ))

        acquisition(media).acquire("https://www.facebook.com/share/r/19Y1wFCg7U/") {}.use { acquired ->
            assertEquals("speech-audio", acquired.audio.readText())
            assertEquals("large-progressive", acquired.video.readText())
        }
    }

    @Test fun facebook_vp9InMp4HdProgressive_isSkippedForTheAvcProgressive_withoutDownloadingIt() = runBlocking {
        val heads = mapOf("/hd" to Mp4Fixture.file("vp09", "mp4a"), "/sd" to Mp4Fixture.file("avc1", "mp4a"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                heads[path]?.let { return MockResponse.Builder().code(200).body(okio.Buffer().write(it)).build() }
                return bodies[path]?.let { MockResponse(code = 200, body = it) } ?: MockResponse(code = 404)
            }
        }
        val media = UnifiedMedia(Platform.FACEBOOK, "1", ContentType.VIDEO, streams = listOf(
            MediaStream(url("/hd"), StreamKind.PROGRESSIVE, "video/mp4", qualityLabel = "HD", width = 1080, height = 1080),
            MediaStream(url("/sd"), StreamKind.PROGRESSIVE, "video/mp4", qualityLabel = "SD"),
            MediaStream(url("/video"), StreamKind.VIDEO_ONLY, "video/mp4", "vp09.00.40.08", height = 1080, bitrate = 1_872_083),
            MediaStream(url("/audio"), StreamKind.AUDIO_ONLY, "audio/mp4", "mp4a.40.29", bitrate = 49_237),
        ))

        acquisition(media).acquire("https://www.facebook.com/reel/1") {}.use { acquired ->
            assertEquals("speech-audio", acquired.audio.readText())
            assertArrayEquals(heads.getValue("/sd"), acquired.video.readBytes())
            assertEquals(url("/sd").toString(), acquired.videoSourceUrl)
        }
        val paths = requestedPaths()
        assertEquals("VP9 is only probed, never fully fetched or muxed", 1, paths.count { it == "/hd" })
        assertFalse("/video" in paths)
    }

    @Test fun facebook_unreadableProgressiveHeader_keepsThePreviousSelection() = runBlocking {
        val media = UnifiedMedia(Platform.FACEBOOK, "1", ContentType.VIDEO, streams = listOf(
            MediaStream(url("/large"), StreamKind.PROGRESSIVE, "video/mp4", qualityLabel = "HD"),
            MediaStream(url("/audio"), StreamKind.AUDIO_ONLY, "audio/mp4", "mp4a.40.5", bitrate = 66_000),
        ))
        acquisition(media).acquire("https://www.facebook.com/reel/1") {}.use { acquired ->
            assertEquals("large-progressive", acquired.video.readText())
        }
    }

    @Test fun extractionFailure_isTypedWithStage_andLeavesNoArtifacts() = runBlocking {
        val acquisition = acquisitionFor { ExtractionResult.Failure(ErrorMapper.error(ErrorCategory.LOGIN_REQUIRED)) }
        try {
            acquisition.acquire("https://www.instagram.com/reel/abc/") {}
            fail("expected failure")
        } catch (failure: AcquisitionFailure) {
            assertEquals("LOGIN_REQUIRED", failure.code)
            assertEquals(AcquisitionStage.EXTRACTION, failure.stage)
            assertFalse(failure.retryable)
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun unsupportedUrl_failsAtDetection_beforeAnyExtraction() = runBlocking {
        var extracted = false
        try {
            acquisitionFor { extracted = true; error("unreachable") }.acquire("https://example.com/video") {}
            fail("expected failure")
        } catch (failure: AcquisitionFailure) {
            assertEquals("UNSUPPORTED_URL", failure.code)
            assertEquals(AcquisitionStage.DETECTION, failure.stage)
        }
        assertFalse(extracted)
    }

    @Test fun downloadHttpFailure_isTypedAndCleanedUp() = runBlocking {
        val media = UnifiedMedia(Platform.YOUTUBE, "x", ContentType.VIDEO, streams = listOf(
            MediaStream(url("/missing"), StreamKind.AUDIO_ONLY, "audio/mp4", "mp4a.40.2", bitrate = 64_000),
            MediaStream(url("/video"), StreamKind.VIDEO_ONLY, "video/mp4", "avc1", height = 720),
        ))
        try {
            acquisition(media).acquire("https://youtube.com/shorts/9Ohl-mjtBZU") {}
            fail("expected failure")
        } catch (failure: AcquisitionFailure) {
            assertEquals("HTTP_404", failure.code)
            assertEquals(AcquisitionStage.TRANSCRIPTION_MEDIA, failure.stage)
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun cancellation_stopsTheDownload_andDeletesPartialArtifacts() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse.Builder().code(200).body("x".repeat(64 * 1024)).throttleBody(1024, 1, TimeUnit.SECONDS).build()
        }
        val media = UnifiedMedia(Platform.INSTAGRAM, "x", ContentType.VIDEO, streams = listOf(
            MediaStream(url("/reel"), StreamKind.PROGRESSIVE, "video/mp4", height = 720),
        ))
        val downloading = CompletableDeferred<Unit>()
        val job = async(Dispatchers.IO) {
            acquisition(media).acquire("https://www.instagram.com/reel/x/") {
                if (it == AcquisitionStage.TRANSCRIPTION_MEDIA) downloading.complete(Unit)
            }
        }
        withTimeout(5_000) { downloading.await() }
        Thread.sleep(300)
        withTimeout(5_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        assertArrayEquals(emptyArray<File>(), root.listFiles())
    }
}

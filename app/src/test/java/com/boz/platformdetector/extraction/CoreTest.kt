package com.boz.platformdetector.extraction

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    private val youtube = "https://youtube.com/watch?v=x".toHttpUrl()
    private fun stream(kind: StreamKind = StreamKind.PROGRESSIVE, height: Int = 720,
        bitrate: Long = 1_000, watermark: Boolean? = false, codec: String = "avc1,mp4a",
        expires: Long? = null) = MediaStream(youtube, kind, height = height, bitrate = bitrate,
        isWatermarked = watermark, codec = codec, expiresAt = expires)

    @Test fun detectorAcceptsSupportedHostsAndNormalizes() {
        mapOf(Platform.YOUTUBE to listOf("youtube.com", "www.youtube.com", "m.youtube.com", "mobile.youtube.com",
            "music.youtube.com", "youtu.be", "www.youtube-nocookie.com"),
            Platform.INSTAGRAM to listOf("instagram.com", "www.instagram.com", "instagr.am"),
            Platform.FACEBOOK to listOf("facebook.com", "m.facebook.com", "web.facebook.com", "fb.watch"),
            Platform.TIKTOK to listOf("tiktok.com", "www.tiktok.com", "vm.tiktok.com", "vt.tiktok.com"))
            .forEach { (platform, hosts) -> hosts.forEach { host ->
                val detected = PlatformDetector.detect("$host/abc")
                assertEquals(platform, detected.platform)
                assertEquals("https", detected.url.scheme)
            } }
        assertEquals("http", PlatformDetector.detect("HTTP://WWW.YOUTUBE.COM/x").url.scheme)
    }

    @Test fun detectorRejectsLookalikesAndInvalidSchemes() {
        listOf("notyoutube.com", "youtube.com.evil.io", "evil.instagram.com", "tiktok.com.evil.io")
            .forEach { expectError(ErrorCategory.UNSUPPORTED_URL) { PlatformDetector.detect(it) } }
        listOf("", "ftp://youtube.com/x", "javascript:youtube.com", "https://", "https://user:secret@youtube.com")
            .forEach { expectError(ErrorCategory.INVALID_URL) { PlatformDetector.detect(it) } }
        assertEquals("https://youtube.com/watch", UrlSanitizer.safe("https://youtube.com/watch?token=secret#x".toHttpUrl()))
    }

    @Test fun sanitizerBoundsManifestPathsWithoutLeakingSignedValues() {
        val manifest = "https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1760000000/" +
            "ei/AbC123VisitorBound/ip/1.2.3.4/id/xyz/source/youtube/sig/AJfQdSswRAIg123Signature/file/index.m3u8"
        for (kind in listOf("hls_variant", "dash")) {
            assertEquals("https://manifest.googlevideo.com/api/manifest/$kind/...",
                UrlSanitizer.safe(manifest.replace("hls_variant", kind).toHttpUrl()))
        }
        assertEquals("https://cdn.example.com/v/t66.xxx/123_n.mp4",
            UrlSanitizer.safe("https://cdn.example.com/v/t66.xxx/123_n.mp4?signature=secret#fragment".toHttpUrl()))
        val token = "A1".repeat(21)
        assertEquals("https://v16.tiktokcdn.com/tos-maliva-ve-0068c799-us/[redacted]/download/...",
            UrlSanitizer.safe("https://v16.tiktokcdn.com/tos-maliva-ve-0068c799-us/$token/download/video.mp4".toHttpUrl()))
    }

    @Test fun sanitizerRedactsSuspiciousKeptSegmentsAndRemovesCredentials() {
        for (segment in listOf("x".repeat(41), "auth=value", "auth%2Fvalue", "1.2.3.4", "2001:db8::1",
            "[2001:db8::1]", "a1b2c3d4e5f60718", "AbCdEf123456AbCdEf123456")) {
            for (position in 0..2) {
                val segments = mutableListOf("media", "video", "file.mp4")
                segments[position] = segment
                val url = "https://user:password@cdn.example.com/${segments.joinToString("/")}?token=secret#fragment".toHttpUrl()
                segments[position] = "[redacted]"
                assertEquals("https://cdn.example.com/${segments.joinToString("/")}", UrlSanitizer.safe(url))
            }
        }
        assertEquals("https://[2001:db8::1]/v/t66.xxx/123_n.mp4/...",
            UrlSanitizer.safe("https://user:password@[2001:db8::1]/v/t66.xxx/123_n.mp4/secret?token=secret#fragment".toHttpUrl()))
        val filename = "x".repeat(36) + ".mp4"
        assertEquals("https://cdn.example.com/$filename",
            UrlSanitizer.safe("https://cdn.example.com/$filename".toHttpUrl()))
        assertEquals("https://cdn.example.com/", UrlSanitizer.safe("https://cdn.example.com/?token=secret#fragment".toHttpUrl()))
        assertEquals("https://cdn.example.com/v/", UrlSanitizer.safe("https://cdn.example.com/v/".toHttpUrl()))
    }

    private fun extractor(platform: Platform = Platform.YOUTUBE, supports: Boolean = true,
        block: suspend (ExtractionContext) -> ExtractionResult = {
            ExtractionResult.Success(UnifiedMedia(platform, "x", ContentType.VIDEO, streams = listOf(stream())))
        }) = object : MediaExtractor {
        override val platform = platform
        override fun supports(url: HttpUrl) = supports
        override suspend fun extract(url: HttpUrl, context: ExtractionContext) = block(context)
    }

    @Test fun registryRoutesInOrderAndDistinguishesFailures() {
        val first = extractor(supports = false)
        val second = extractor()
        val registry = ExtractorRegistry(listOf(first, extractor(Platform.TIKTOK), second, extractor()))
        assertSame(second, registry.route(youtube.toString()).second)
        expectError(ErrorCategory.UNSUPPORTED_URL) { registry.route("https://instagram.com/x") }
        expectError(ErrorCategory.UNSUPPORTED_URL) { registry.route("https://example.com") }
        expectError(ErrorCategory.INVALID_URL) { registry.route("file:///tmp/x") }
    }

    @Test fun errorsAreTypedAndDoNotEchoExceptionText() {
        mapOf(401 to ErrorCategory.LOGIN_REQUIRED, 403 to ErrorCategory.CONTENT_UNAVAILABLE,
            404 to ErrorCategory.CONTENT_NOT_FOUND, 410 to ErrorCategory.CONTENT_NOT_FOUND,
            408 to ErrorCategory.TIMEOUT, 504 to ErrorCategory.TIMEOUT,
            429 to ErrorCategory.RATE_LIMITED, 500 to ErrorCategory.HTTP_FAILURE).forEach { (status, category) ->
            assertEquals(category, ErrorMapper.http(status).category)
            assertEquals(status, ErrorMapper.http(status).httpStatus)
        }
        assertEquals(ErrorCategory.TIMEOUT, ErrorMapper.exception(SocketTimeoutException("cookie=secret")).category)
        assertEquals(ErrorCategory.TIMEOUT, ErrorMapper.exception(InterruptedIOException("timeout")).category)
        val error = ErrorMapper.exception(IOException("cookie=secret"))
        assertEquals(ErrorCategory.HTTP_FAILURE, error.category)
        assertFalse(error.toString().contains("secret"))
    }

    @Test fun engineMapsFailuresTimeoutAndPreservesCancellation() = runTest {
        suspend fun category(input: String, impl: MediaExtractor = extractor()): ErrorCategory =
            (ExtractionEngine(listOf(impl)).extract(input) as ExtractionResult.Failure).error.category
        assertEquals(ErrorCategory.INVALID_URL, category("ftp://youtube.com"))
        assertEquals(ErrorCategory.UNSUPPORTED_URL, category("https://example.com"))
        assertEquals(ErrorCategory.PARSE_DRIFT, category(youtube.toString(), extractor { error("Cookie: secret") }))
        assertEquals(ErrorCategory.HTTP_FAILURE, category(youtube.toString(), extractor { throw IOException("secret") }))
        assertEquals(ErrorCategory.TIMEOUT, category(youtube.toString(), extractor { throw SocketTimeoutException() }))
        val timed = ExtractionEngine(listOf(extractor { delay(100); error("unreachable") }), timeoutMs = 10)
        assertEquals(ErrorCategory.TIMEOUT, (timed.extract(youtube.toString()) as ExtractionResult.Failure).error.category)
        val expected = CancellationException("caller")
        try { ExtractionEngine(listOf(extractor { throw expected })).extract(youtube.toString()); fail() }
        catch (actual: CancellationException) { assertEquals(expected.message, actual.message) }
        val pending = ExtractionEngine(listOf(extractor { awaitCancellation() }))
        try { withTimeout(5) { pending.extract(youtube.toString()) }; fail() }
        catch (_: CancellationException) { /* outer timeout must not become a result */ }
        val failure = ExtractionEngine(listOf(extractor {
            throw ExtractionException(ExtractionError(ErrorCategory.PRIVATE_CONTENT, "Cookie: secret", detail = "Cookie: secret"))
        })).extract(youtube.toString()) as ExtractionResult.Failure
        assertEquals(ErrorCategory.PRIVATE_CONTENT, failure.error.category)
        assertFalse(failure.toString().contains("secret"))
    }

    @Test fun diagnosticsAcceptsOnlyListedKeysAndSafeValues() {
        val expectedKeys = setOf("visitorDataCache", "client", "clientsTried", "jsInvoked", "directFormats",
            "cipherFormats", "sabrOnlyFormats", "playability", "challengePresent", "powIterations",
            "cookieBoundValidation", "noCookieStatus", "payloadSource", "targetMatched", "httpMs", "rangeIgnored")
        assertEquals(expectedKeys, DiagnosticsRecorder.SAFE_EXTRA_KEYS)
        val recorder = DiagnosticsRecorder()
        expectedKeys.forEach { recorder.extra(it, "safe-token_1.0") }
        recorder.extra("unlisted", "safe-token")
        recorder.extra("client", "Cookie=secret")
        recorder.extra("playability", "x".repeat(65))
        recorder.extra("payloadSource", "")
        assertEquals(expectedKeys.associateWith { "safe-token_1.0" }, recorder.snapshot().extras)
    }

    @Test fun enginePreservesOnlyBoundedSafeFailureDetailAndKeepsMessageStatic() = runTest {
        for (thrown in listOf(false, true)) {
            for (detail in listOf("sabr-only", "second-challenge", "a".repeat(64), "a".repeat(65), "Cookie=secret", "", null)) {
                val error = ExtractionError(ErrorCategory.BOT_CHECK, "Cookie: secret", 403, detail)
                val engine = ExtractionEngine(listOf(extractor {
                    if (thrown) throw ExtractionException(error)
                    ExtractionResult.Failure(error)
                }))
                val result = engine.extract(youtube.toString()) as ExtractionResult.Failure
                assertEquals(ErrorCategory.BOT_CHECK, result.error.category)
                assertEquals(403, result.error.httpStatus)
                assertEquals("bot check", result.error.message)
                val expected = detail?.takeIf { it in listOf("sabr-only", "second-challenge", "a".repeat(64)) }
                assertEquals(expected, result.error.detail)
                assertFalse(result.toString().contains("secret"))
            }
        }
    }

    @Test fun engineRanksStreamsKeepsImagesAndRecordsSafeDiagnostics() = runTest {
        val adaptive = stream(StreamKind.VIDEO_ONLY, 1080)
        val progressive = stream()
        val engine = ExtractionEngine(listOf(extractor { context ->
            context.recorder.parse(3)
            context.recorder.challenge(4)
            context.recorder.js(5)
            context.recorder.extra("client", "VISIONOS")
            context.recorder.extra("cookie", "secret")
            ExtractionResult.Success(UnifiedMedia(Platform.YOUTUBE, "x", ContentType.VIDEO,
                streams = listOf(adaptive, progressive), strategy = "direct"))
        }))
        val result = engine.extract(youtube.toString()) as ExtractionResult.Success
        assertEquals(progressive, result.media.streams.first())
        assertEquals(3L, result.diagnostics.parseMs)
        assertEquals(4L, result.diagnostics.challengeMs)
        assertEquals(5L, result.diagnostics.jsMs)
        assertEquals(mapOf("client" to "VISIONOS"), result.diagnostics.extras)
        val image = ExtractionEngine(listOf(extractor { ExtractionResult.Success(UnifiedMedia(
            Platform.YOUTUBE, "image", ContentType.IMAGE, images = listOf(MediaImage(youtube)))) }))
        assertTrue(image.extract(youtube.toString()) is ExtractionResult.Success)
        val empty = ExtractionEngine(listOf(extractor { ExtractionResult.Success(UnifiedMedia(
            Platform.YOUTUBE, "empty", ContentType.VIDEO)) }))
        assertEquals(ErrorCategory.NO_USABLE_STREAMS, (empty.extract(youtube.toString()) as ExtractionResult.Failure).error.category)
    }

    @Test fun selectorRanksKindQualityWatermarkCodecAndExcludesExpiredAndTall() {
        val progressive = stream()
        val adaptive = stream(StreamKind.VIDEO_ONLY, 2160)
        val hls = stream(StreamKind.HLS, 1080)
        assertEquals(listOf(progressive, hls, adaptive), StreamSelector.rank(listOf(adaptive, hls, progressive)))
        val watermarked = stream(watermark = true)
        val hevc = stream(codec = "hvc1")
        assertEquals(listOf(progressive, hevc, watermarked), StreamSelector.rank(listOf(watermarked, hevc, progressive)))
        assertTrue(StreamSelector.rank(listOf(stream(expires = 10)), now = 10).isEmpty())
        assertEquals(listOf(progressive), StreamSelector.rank(listOf(stream(height = 1080), progressive), maxHeight = 720))
        assertEquals(1080, StreamSelector.rank(listOf(progressive, stream(height = 1080))).first().height)
        assertEquals(2_000L, StreamSelector.rank(listOf(progressive, stream(bitrate = 2_000))).first().bitrate)
        val audio = stream(StreamKind.AUDIO_ONLY, height = 0)
        assertEquals(AdaptivePair(adaptive, audio), StreamSelector.bestAdaptivePair(listOf(audio, progressive, adaptive)))
        assertNull(StreamSelector.bestAdaptivePair(listOf(adaptive)))
    }

    @Test fun selectorPreservesCarouselItemOrderAndStableQualityTies() {
        val low = stream(StreamKind.VIDEO_ONLY, height = 360)
        val first = stream().copy(url = "https://cdn.example.com/first.mp4".toHttpUrl())
        val tied = first.copy(url = "https://cdn.example.com/tied.mp4".toHttpUrl())
        val high = stream(height = 1080)
        val unindexed = listOf(low, first, high, tied)
        assertTrue(unindexed.all { it.itemIndex == null })
        assertEquals(listOf(high, first, tied, low), StreamSelector.rank(unindexed))

        val itemZeroLow = low.copy(itemIndex = 0)
        val itemZeroFirst = first.copy(itemIndex = 0)
        val itemZeroTied = tied.copy(itemIndex = 0)
        val itemOne = high.copy(itemIndex = 1)
        val indexed = listOf(itemOne, itemZeroLow, itemZeroFirst, itemZeroTied)
        assertEquals(listOf(itemZeroFirst, itemZeroTied, itemZeroLow, itemOne), StreamSelector.rank(indexed))
        assertEquals(listOf(high, itemZeroFirst, itemZeroTied, itemZeroLow, itemOne),
            StreamSelector.rank(indexed + high))
        assertNull(MediaImage(youtube, 640, 480).itemIndex)
        assertEquals(2, MediaImage(youtube, 640, 480, itemIndex = 2).itemIndex)
    }

    @Test fun adaptivePairsNeverCrossCarouselItemsOrMixIndexedAndUnindexedTracks() {
        val videoZero = stream(StreamKind.VIDEO_ONLY).copy(itemIndex = 0)
        val audioOne = stream(StreamKind.AUDIO_ONLY).copy(itemIndex = 1)
        val videoOne = videoZero.copy(itemIndex = 1, height = 1080)
        val audioZero = audioOne.copy(itemIndex = 0)
        assertNull(StreamSelector.bestAdaptivePair(listOf(videoZero, audioOne)))
        assertNull(StreamSelector.bestAdaptivePair(listOf(videoZero.copy(itemIndex = null), audioOne)))
        assertNull(StreamSelector.bestAdaptivePair(listOf(videoZero, audioOne.copy(itemIndex = null))))
        assertEquals(AdaptivePair(videoOne, audioOne), StreamSelector.bestAdaptivePair(listOf(videoZero, audioOne, videoOne)))
        assertEquals(AdaptivePair(videoZero, audioZero), StreamSelector.bestAdaptivePair(listOf(videoOne, audioOne, videoZero, audioZero)))
        assertEquals(AdaptivePair(videoZero.copy(itemIndex = null), audioOne.copy(itemIndex = null)),
            StreamSelector.bestAdaptivePair(listOf(videoZero.copy(itemIndex = null), audioOne.copy(itemIndex = null))))
    }

    @Test fun platformCookieJarsAreIsolatedEvenOnSameHost() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val http = ExtractionHttpClient()
            val yt = http.session(Platform.YOUTUBE)
            val tt = http.session(Platform.TIKTOK)
            val url = server.url("/x")
            server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "sid=secret; Path=/").body("ok").build())
            yt.execute(Request.Builder().url(url).build()).close()
            assertEquals("secret", yt.cookiesFor(url).single().value)
            assertTrue(tt.cookiesFor(url).isEmpty())
            assertSame(yt.client.connectionPool, tt.client.connectionPool)
            assertSame(yt.client.dispatcher, tt.client.dispatcher)
            tt.addCookie(url, Cookie.Builder().name("challenge").value("answer").hostOnlyDomain(url.host).build())
            assertEquals("challenge", tt.cookiesFor(url).single().name)
            assertEquals("sid", yt.cookiesFor(url).single().name)
            server.takeRequest()
            repeat(2) { server.enqueue(MockResponse.Builder().body("ok").build()) }
            yt.execute(Request.Builder().url(url).build()).close()
            assertEquals("sid=secret", server.takeRequest().headers["Cookie"])
            tt.execute(Request.Builder().url(url).build()).close()
            assertEquals("challenge=answer", server.takeRequest().headers["Cookie"])
            assertEquals("secret", yt.requestContext(url).cookies["sid"])
        }
    }

    @Test fun cancellationCancelsPendingHttpCall() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().headersDelay(2, TimeUnit.SECONDS).body("ok").build())
            val session = ExtractionHttpClient().session(Platform.YOUTUBE)
            val task = async { session.execute(Request.Builder().url(server.url("/")).build()).close() }
            delay(50)
            task.cancelAndJoin()
            assertTrue(task.isCancelled)
        }
    }

    @Test fun redirectsTrackHopsAndRejectLoopsLimitsAndNonHttp() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.TIKTOK)
            val request = Request.Builder().url(server.url("/a")).build()
            val recorder = DiagnosticsRecorder(Platform.TIKTOK)
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/b").build())
            server.enqueue(MockResponse.Builder().code(307).addHeader("Location", "/c").build())
            server.enqueue(MockResponse.Builder().body("ok").build())
            val final = RedirectResolver().resolve(request, session.recording(recorder), recorder)
            final.response.close()
            assertEquals("/c", final.url.encodedPath)
            assertEquals(2, final.hopCount)
            assertEquals(2, recorder.snapshot().redirectCount)
            assertEquals(3, recorder.snapshot().requestCount)
            for (location in listOf("/a", "ftp://example.com/x")) {
                server.enqueue(MockResponse.Builder().code(302).addHeader("Location", location).build())
                try { RedirectResolver().resolve(request, session); fail() }
                catch (error: ExtractionException) { assertEquals(ErrorCategory.REDIRECT_FAILURE, error.error.category) }
            }
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/b").build())
            try { RedirectResolver(0).resolve(request, session); fail() }
            catch (error: ExtractionException) { assertEquals(ErrorCategory.REDIRECT_FAILURE, error.error.category) }
        }
    }

    private fun expectError(category: ErrorCategory, block: () -> Unit) {
        try { block(); fail("Expected $category") }
        catch (exception: ExtractionException) { assertEquals(category, exception.error.category) }
    }
}

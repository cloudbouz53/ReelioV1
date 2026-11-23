package com.boz.platformdetector.extraction

import java.util.concurrent.TimeUnit
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.EventListener
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Request
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class MediaValidatorTest {
    private val mp4 = byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0, 0, 0, 0)

    private fun response(bytes: ByteArray = mp4, status: Int = 206, type: String = "video/mp4",
        contentRange: String? = "bytes 0-${bytes.size - 1}/10000"): MockResponse = MockResponse.Builder()
        .code(status).addHeader("Content-Type", type).apply {
            contentRange?.let { addHeader("Content-Range", it) }
        }.body(Buffer().write(bytes)).build()

    private fun redirect(location: String?, status: Int = 302): MockResponse = MockResponse.Builder()
        .code(status).apply { location?.let { addHeader("Location", it) } }.body("redirect").build()

    @Test fun followsAllMediaRedirectStatusesAndResendsRangeAndContext() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.FACEBOOK)
            val context = RequestContext(mapOf("User-Agent" to "probe-agent", "Referer" to "https://example.com/",
                "Authorization" to "Bearer fixture", "Range" to "bytes=9-10", "Accept-Encoding" to "gzip"),
                mapOf("sid" to "fixture"))
            val bytes = mp4 + ByteArray(1024 - mp4.size)
            for (status in listOf(301, 302, 303, 307, 308)) {
                server.enqueue(redirect("/final", status))
                server.enqueue(response(bytes))
                val result = MediaValidator().validate(MediaStream(server.url("/start"), StreamKind.PROGRESSIVE),
                    context, session)
                assertTrue(result.toString(), result.ok)
                assertEquals(1, result.redirectCount)
                assertNull(result.redirectFailure)
                assertEquals(206, result.status)
                assertEquals(1024, result.bytesRead)
                repeat(2) {
                    val request = server.takeRequest()
                    assertEquals("GET", request.method)
                    assertEquals("bytes=0-1023", request.headers["Range"])
                    assertEquals("identity", request.headers["Accept-Encoding"])
                    assertEquals("probe-agent", request.headers["User-Agent"])
                    assertEquals("https://example.com/", request.headers["Referer"])
                    assertEquals("Bearer fixture", request.headers["Authorization"])
                    assertEquals("sid=fixture", request.headers["Cookie"])
                }
            }
        }
    }

    @Test fun followsTwoHopsAndAcceptsExactlyTheDefaultLimit() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.FACEBOOK)
            for (hops in listOf(2, 5)) {
                repeat(hops) { server.enqueue(redirect("/hop-${it + 1}")) }
                server.enqueue(response())
                val result = MediaValidator().validate(MediaStream(server.url("/start"), StreamKind.PROGRESSIVE),
                    RequestContext(), session)
                assertTrue(result.toString(), result.ok)
                assertEquals(hops, result.redirectCount)
                repeat(hops + 1) { assertEquals("bytes=0-1023", server.takeRequest().headers["Range"]) }
            }
        }
    }

    @Test fun rejectsRedirectsBeyondTheConfiguredAndDefaultLimits() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.FACEBOOK)
            for (limit in listOf(0, 2, 5)) {
                repeat(limit + 1) { server.enqueue(redirect("/hop-${it + 1}")) }
                val validator = if (limit == 5) MediaValidator() else MediaValidator(maxHops = limit)
                val result = validator.validate(MediaStream(server.url("/start"), StreamKind.PROGRESSIVE),
                    RequestContext(), session)
                assertFalse(result.ok)
                assertEquals(ValidationRedirectFailure.TOO_MANY_REDIRECTS, result.redirectFailure)
                assertEquals("too many redirects", result.failureReason)
                assertEquals(limit, result.redirectCount)
                assertEquals(0, result.bytesRead)
                repeat(limit + 1) { server.takeRequest() }
            }
            assertEquals(10, server.requestCount)
        }
    }

    @Test fun rejectsLoopsIncludingFragmentOnlyChanges() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.FACEBOOK)
            for (twoHops in listOf(false, true)) {
                if (twoHops) server.enqueue(redirect("/second"))
                server.enqueue(redirect("/start#different"))
                val result = MediaValidator().validate(MediaStream(server.url("/start"), StreamKind.PROGRESSIVE),
                    RequestContext(), session)
                assertFalse(result.ok)
                assertEquals(ValidationRedirectFailure.REDIRECT_LOOP, result.redirectFailure)
                assertEquals(if (twoHops) 1 else 0, result.redirectCount)
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun rejectsMissingBlankAndNonHttpLocations() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.FACEBOOK)
            for (location in listOf(null, "", "ftp://example.com/media", "https://")) {
                server.enqueue(redirect(location))
                val result = MediaValidator().validate(MediaStream(server.url("/start"), StreamKind.PROGRESSIVE),
                    RequestContext(), session)
                assertFalse(result.ok)
                assertEquals(if (location.isNullOrBlank()) ValidationRedirectFailure.MISSING_LOCATION
                    else ValidationRedirectFailure.INVALID_LOCATION, result.redirectFailure)
                assertEquals(0, result.redirectCount)
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun rejectsHttpsDowngradeBeforeContactingDestination() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val calls = AtomicInteger()
            // A synthetic HTTPS response avoids certificates and any non-loopback transport.
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                calls.incrementAndGet()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302)
                    .message("Found").header("Location", server.url("/insecure").toString())
                    .body("redirect".toResponseBody()).build()
            }.build()
            val result = MediaValidator().validate(MediaStream("https://cdn.example.com/media".toHttpUrl(),
                StreamKind.PROGRESSIVE), RequestContext(), ExtractionHttpClient(client).session(Platform.FACEBOOK))
            assertFalse(result.ok)
            assertEquals(ValidationRedirectFailure.INSECURE_REDIRECT, result.redirectFailure)
            assertEquals(0, result.redirectCount)
            assertEquals(1, calls.get())
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun scopesCredentialsToOriginalRegistrableDomainAndStillUsesDestinationJar() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = OkHttpClient.Builder().dns { listOf(InetAddress.getByName("127.0.0.1")) }.build()
            val session = ExtractionHttpClient(client).session(Platform.FACEBOOK)
            val original = server.url("/start").newBuilder().host("a.example.co.uk").build()
            val sibling = original.newBuilder().host("b.example.co.uk").encodedPath("/sibling").build()
            val foreign = original.newBuilder().host("other.co.uk").encodedPath("/foreign").build()
            val anotherForeign = foreign.newBuilder().host("child.other.co.uk").encodedPath("/child").build()
            session.addCookie(foreign, okhttp3.Cookie.Builder().name("jar").value("destination")
                .domain("other.co.uk").build())
            for (cookieMap in listOf(emptyMap(), mapOf("sid" to "explicit"))) {
                server.enqueue(redirect(sibling.toString()))
                server.enqueue(redirect(foreign.toString()))
                server.enqueue(redirect(anotherForeign.toString()))
                server.enqueue(response())
                val context = RequestContext(mapOf("cOoKiE" to "sid=header", "aUtHoRiZaTiOn" to "Bearer fixture",
                    "Proxy-Authorization" to "proxy fixture", "User-Agent" to "probe-agent"), cookieMap)
                val result = MediaValidator().validate(MediaStream(original, StreamKind.PROGRESSIVE,
                    requestContext = context), RequestContext(mapOf("Cookie" to "parent=unused")), session)
                assertTrue(result.toString(), result.ok)
                assertEquals(3, result.redirectCount)
                repeat(2) {
                    val request = server.takeRequest()
                    assertEquals(if (cookieMap.isEmpty()) "sid=header" else "sid=explicit", request.headers["Cookie"])
                    assertEquals("Bearer fixture", request.headers["Authorization"])
                    assertEquals("proxy fixture", request.headers["Proxy-Authorization"])
                }
                repeat(2) {
                    val request = server.takeRequest()
                    assertEquals("jar=destination", request.headers["Cookie"])
                    assertNull(request.headers["Authorization"])
                    assertNull(request.headers["Proxy-Authorization"])
                    assertEquals("probe-agent", request.headers["User-Agent"])
                    assertEquals("bytes=0-1023", request.headers["Range"])
                }
            }
        }
    }

    @Test fun credentialPolicyDoesNotTreatPublicSuffixesOrUnrelatedIpsAsOneDomain() {
        for ((original, target, keep) in listOf(
            Triple("a.example.com", "b.example.com", true),
            Triple("a.example.co.uk", "other.co.uk", false),
            Triple("a.github.io", "b.github.io", false),
            Triple("127.0.0.1", "127.0.0.2", false),
            Triple("localhost", "localhost", true),
        )) {
            assertEquals(keep, RedirectPolicy.keepsMediaCredentials("https://$original/".toHttpUrl(),
                "https://$target/".toHttpUrl()))
        }
    }

    @Test fun closesRedirectBodyBeforeNextHopAndOnRedirectFailure() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val closed = AtomicInteger()
            val client = OkHttpClient.Builder().addNetworkInterceptor { chain ->
                if (chain.request().url.encodedPath == "/final") assertEquals(1, closed.get())
                val response = chain.proceed(chain.request())
                if (response.code != 302) response else {
                    val body = response.body
                    val source = object : ForwardingSource(body.source()) {
                        override fun close() { closed.incrementAndGet(); super.close() }
                    }.buffer()
                    response.newBuilder().body(object : ResponseBody() {
                        override fun contentType() = body.contentType()
                        override fun contentLength() = body.contentLength()
                        override fun source() = source
                    }).build()
                }
            }.build()
            val session = ExtractionHttpClient(client).session(Platform.FACEBOOK)
            val stream = MediaStream(server.url("/start"), StreamKind.PROGRESSIVE)
            server.enqueue(redirect("/final"))
            server.enqueue(response())
            assertTrue(MediaValidator().validate(stream, RequestContext(), session).ok)
            assertEquals(1, closed.get())
            server.enqueue(redirect(null))
            assertFalse(MediaValidator().validate(stream, RequestContext(), session).ok)
            assertEquals(2, closed.get())
            server.enqueue(redirect("/final"))
            assertFalse(MediaValidator(maxHops = 0).validate(stream, RequestContext(), session).ok)
            assertEquals(3, closed.get())
        }
    }

    @Test fun validates206AndPropagatesRedactedRequestContext() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response())
            val context = RequestContext(mapOf("User-Agent" to "probe-agent", "Referer" to "https://example.com/",
                "Authorization" to "Bearer secret", "X-Api-Key" to "private-key", "Cookie" to "old=wrong"), mapOf("sid" to "cookie-secret"))
            val session = ExtractionHttpClient().session(Platform.TIKTOK)
            session.addCookie(server.url("/"), Cookie.Builder().name("page-session").value("unrelated")
                .hostOnlyDomain(server.url("/").host).path("/").build())
            session.addCookie(server.url("/"), Cookie.Builder().name("sid").value("stale-session-value")
                .hostOnlyDomain(server.url("/").host).path("/").build())
            val result = MediaValidator().validate(MediaStream(server.url("/media"), StreamKind.PROGRESSIVE),
                context, session)
            assertTrue(result.toString(), result.ok)
            assertEquals(206, result.status)
            assertEquals(10000L, result.totalLength)
            assertEquals(16, result.bytesRead)
            val request = server.takeRequest()
            assertEquals("bytes=0-1023", request.headers["Range"])
            assertEquals("identity", request.headers["Accept-Encoding"])
            assertEquals("page-session=unrelated; sid=cookie-secret", request.headers["Cookie"])
            assertEquals("probe-agent", request.headers["User-Agent"])
            assertEquals("https://example.com/", request.headers["Referer"])
            assertEquals("Bearer secret", request.headers["Authorization"])
            assertFalse(context.toString().contains("secret"))
            assertFalse(context.toString().contains("private-key"))
            assertFalse(context.toString().contains("wrong"))
            val built = HeaderProfiles.document("chrome").applyTo(Request.Builder().url(server.url("/"))).build()
            assertEquals("navigate", built.header("Sec-Fetch-Mode"))
            assertEquals("document", built.header("Sec-Fetch-Dest"))
        }
    }

    @Test fun acceptsIgnoredRangeWithBoundedReadsForKnownAndUnknownLengths() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.YOUTUBE)
            val stream = MediaStream(server.url("/"), StreamKind.PROGRESSIVE)
            server.enqueue(response(status = 200, contentRange = null))
            val small = MediaValidator().validate(stream, RequestContext(), session)
            assertTrue(small.ok)
            assertTrue(small.rangeIgnored)
            server.enqueue(MockResponse.Builder().addHeader("Content-Type", "video/mp4")
                .chunkedBody(Buffer().write(mp4), 4).build())
            assertTrue(MediaValidator().validate(stream, RequestContext(), session).ok)
            server.enqueue(response(mp4 + ByteArray(2048), status = 200, contentRange = null))
            val large = MediaValidator().validate(stream, RequestContext(), session)
            assertTrue(large.ok)
            assertTrue(large.rangeIgnored)
            assertEquals(1024, large.bytesRead)
            assertEquals(2064L, large.totalLength)
        }
    }

    @Test fun rejectsHttpHtmlEmptyRangesAndBadMagic() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.INSTAGRAM)
            val stream = MediaStream(server.url("/"), StreamKind.PROGRESSIVE)
            val failures = listOf(
                response(status = 403), response(type = "text/html"),
                response(bytes = "<html>blocked</html>".toByteArray(), type = "application/octet-stream"),
                response(bytes = byteArrayOf(), status = 200, contentRange = null),
                response(contentRange = null), response(contentRange = "bytes 1-16/10000"),
                response(contentRange = "bytes 0-15/15"), response(contentRange = "bytes 0-9999/10000"),
                response(contentRange = "bytes 0-15/999999999999999999999999"),
                response(contentRange = "invalid"), response(contentRange = "bytes 0-16/10000"),
                response(bytes = ByteArray(16)),
            )
            failures.forEachIndexed { index, response ->
                server.enqueue(response)
                val result = MediaValidator().validate(stream, RequestContext(), session)
                assertFalse("case $index: $result", result.ok)
                assertNotNull(result.failureReason)
            }
        }
    }

    @Test fun recognizesAllRequiredMagicTypesAndBoundsUnknownLengthReads() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.FACEBOOK)
            val stream = MediaStream(server.url("/"), StreamKind.PROGRESSIVE)
            listOf("video/mp4" to mp4, "video/webm" to byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte()),
                "video/mp2t" to (byteArrayOf(0x47) + ByteArray(187)), "audio/mpeg" to "ID3hello".toByteArray(),
                "audio/aac" to byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x00, 0x00))
                .forEach { (type, bytes) ->
                    server.enqueue(response(bytes, type = type))
                    val result = MediaValidator().validate(stream, RequestContext(), session)
                    assertTrue("$type: $result", result.ok)
                }
            server.enqueue(MockResponse.Builder().addHeader("Content-Type", "video/mp4")
                .chunkedBody(Buffer().write(mp4 + ByteArray(10000)), 512).build())
            val bounded = MediaValidator(31).validate(stream, RequestContext(), session)
            assertTrue(bounded.ok)
            assertEquals(32, bounded.bytesRead)
        }
    }

    @Test fun inlineDashValidatesFirstStandaloneRepresentationAndStreamContextOverridesMedia() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response())
            val stream = MediaStream(server.url("/manifest"), StreamKind.DASH_MANIFEST,
                inlineManifest = "<MPD><Period><AdaptationSet><Representation><BaseURL>/media?a=1&amp;b=2</BaseURL>" +
                    "</Representation><Representation><BaseURL>/second</BaseURL></Representation></AdaptationSet></Period></MPD>",
                requestContext = RequestContext(mapOf("Referer" to "https://override.example/")))
            val session = ExtractionHttpClient().session(Platform.INSTAGRAM)
            assertTrue(MediaValidator().validate(stream, RequestContext(mapOf("Referer" to "https://parent.example/")), session).ok)
            val request = server.takeRequest()
            assertEquals("/media?a=1&b=2", request.url.encodedPath + "?" + request.url.encodedQuery)
            assertEquals("https://override.example/", request.headers["Referer"])
            assertFalse(MediaValidator().validate(stream.copy(inlineManifest = "<MPD/>"), RequestContext(), session).ok)
            assertFalse(MediaValidator().validate(stream.copy(inlineManifest = "<BaseURL>ftp://example.com</BaseURL>"), RequestContext(), session).ok)
        }
    }

    @Test fun engineValidatesTopCandidatesAndPromotesSuccessWithSessionCookies() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val first = MediaStream(server.url("/bad"), StreamKind.PROGRESSIVE, height = 1080)
            val second = MediaStream(server.url("/good"), StreamKind.PROGRESSIVE, height = 720)
            val extractor = object : MediaExtractor {
                override val platform = Platform.YOUTUBE
                override fun supports(url: okhttp3.HttpUrl) = true
                override suspend fun extract(url: okhttp3.HttpUrl, context: ExtractionContext): ExtractionResult {
                    context.session.addCookie(server.url("/"), okhttp3.Cookie.Builder().name("sid").value("jar-secret")
                        .hostOnlyDomain(server.url("/").host).build())
                    return ExtractionResult.Success(UnifiedMedia(platform, "x", ContentType.VIDEO, streams = listOf(first, second)))
                }
            }
            server.enqueue(response(status = 403))
            server.enqueue(response())
            val engine = ExtractionEngine(listOf(extractor), validateTopN = 2)
            val result = engine.extract("https://youtube.com/x") as ExtractionResult.Success
            assertEquals(listOf(second), result.media.streams)
            assertEquals(2, result.diagnostics.requestCount)
            repeat(2) { assertEquals("sid=jar-secret", server.takeRequest().headers["Cookie"]) }
            server.enqueue(response(status = 403))
            server.enqueue(response(status = 403))
            val failure = engine.extract("https://youtube.com/x") as ExtractionResult.Failure
            assertEquals(ErrorCategory.MEDIA_VALIDATION_FAILED, failure.error.category)
            assertEquals(403, failure.error.httpStatus)
            assertEquals("unexpected HTTP status", failure.error.detail)
        }
    }

    @Test fun engineFallsBackAfterTopCandidateFailsAndRetainsUnprobedCandidates() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val first = MediaStream(server.url("/first"), StreamKind.PROGRESSIVE, height = 1080)
            val second = MediaStream(server.url("/second"), StreamKind.PROGRESSIVE, height = 720)
            val third = MediaStream(server.url("/third"), StreamKind.PROGRESSIVE, height = 480)
            val extractor = object : MediaExtractor {
                override val platform = Platform.YOUTUBE
                override fun supports(url: okhttp3.HttpUrl) = true
                override suspend fun extract(url: okhttp3.HttpUrl, context: ExtractionContext) = ExtractionResult.Success(
                    UnifiedMedia(platform, "fixture", ContentType.VIDEO, streams = listOf(first, second, third)))
            }
            server.enqueue(response(status = 403))
            server.enqueue(response())
            server.enqueue(response())
            val result = ExtractionEngine(listOf(extractor), validateTopN = 1)
                .extract("https://youtube.com/x") as ExtractionResult.Success
            assertEquals(listOf(second, third), result.media.streams)
            assertEquals(2, server.requestCount)
            assertEquals("/first", server.takeRequest().target)
            assertEquals("/second", server.takeRequest().target)
        }
    }

    @Test fun engineStopsAfterTopCandidatePassesWithoutExtraProbes() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val streams = listOf(
                MediaStream(server.url("/first"), StreamKind.PROGRESSIVE, height = 1080),
                MediaStream(server.url("/second"), StreamKind.PROGRESSIVE, height = 720),
                MediaStream(server.url("/third"), StreamKind.PROGRESSIVE, height = 480),
            )
            val extractor = object : MediaExtractor {
                override val platform = Platform.YOUTUBE
                override fun supports(url: okhttp3.HttpUrl) = true
                override suspend fun extract(url: okhttp3.HttpUrl, context: ExtractionContext) = ExtractionResult.Success(
                    UnifiedMedia(platform, "fixture", ContentType.VIDEO, streams = streams))
            }
            repeat(streams.size) { server.enqueue(response()) }
            val result = ExtractionEngine(listOf(extractor), validateTopN = 1)
                .extract("https://youtube.com/x") as ExtractionResult.Success
            assertEquals(streams, result.media.streams)
            assertEquals(1, server.requestCount)
            assertEquals("/first", server.takeRequest().target)
        }
    }

    @Test fun engineBoundsDefaultFallbacksAndRetainsFirstProbeFailure() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val streams = (1..4).map {
                MediaStream(server.url("/candidate-$it"), StreamKind.PROGRESSIVE, height = 1200 - it * 200)
            }
            val extractor = object : MediaExtractor {
                override val platform = Platform.YOUTUBE
                override fun supports(url: okhttp3.HttpUrl) = true
                override suspend fun extract(url: okhttp3.HttpUrl, context: ExtractionContext) = ExtractionResult.Success(
                    UnifiedMedia(platform, "fixture", ContentType.VIDEO, streams = streams))
            }
            server.enqueue(response(bytes = ByteArray(16)))
            server.enqueue(response(status = 403))
            server.enqueue(response(status = 500))
            server.enqueue(response(status = 502))
            val failure = ExtractionEngine(listOf(extractor), validateTopN = 1)
                .extract("https://youtube.com/x") as ExtractionResult.Failure
            assertEquals(ErrorCategory.MEDIA_VALIDATION_FAILED, failure.error.category)
            assertEquals(206, failure.error.httpStatus)
            assertEquals("unrecognized media bytes", failure.error.detail)
            assertEquals(3, server.requestCount)
            (1..3).forEach { assertEquals("/candidate-$it", server.takeRequest().target) }
        }
    }

    @Test fun engineWithoutFallbacksStopsAfterFirstProbeFailure() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val streams = listOf(
                MediaStream(server.url("/first"), StreamKind.PROGRESSIVE, height = 1080),
                MediaStream(server.url("/second"), StreamKind.PROGRESSIVE, height = 720),
            )
            val extractor = object : MediaExtractor {
                override val platform = Platform.YOUTUBE
                override fun supports(url: okhttp3.HttpUrl) = true
                override suspend fun extract(url: okhttp3.HttpUrl, context: ExtractionContext) = ExtractionResult.Success(
                    UnifiedMedia(platform, "fixture", ContentType.VIDEO, streams = streams))
            }
            server.enqueue(response(status = 403))
            server.enqueue(response())
            val failure = ExtractionEngine(listOf(extractor), validateTopN = 1, validationFallbacks = 0)
                .extract("https://youtube.com/x") as ExtractionResult.Failure
            assertEquals(ErrorCategory.MEDIA_VALIDATION_FAILED, failure.error.category)
            assertEquals(403, failure.error.httpStatus)
            assertEquals("unexpected HTTP status", failure.error.detail)
            assertEquals(1, server.requestCount)
            assertEquals("/first", server.takeRequest().target)
        }
    }

    @Test(expected = IllegalArgumentException::class) fun engineRejectsNegativeValidationFallbacks() {
        ExtractionEngine(emptyList(), validationFallbacks = -1)
    }

    @Test fun readsCompleteBoundedManifestsAndThenRequiresMediaBytes() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.YOUTUBE)
            for ((kind, type, prefix) in listOf(
                Triple(StreamKind.HLS, "application/vnd.apple.mpegurl", "#EXTM3U\n#EXTINF:5,\n/media.mp4\n"),
                Triple(StreamKind.DASH_MANIFEST, "video/vnd.mpeg.dash.mpd", "<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"><Period><AdaptationSet><Representation><BaseURL>/media.mp4</BaseURL></Representation></AdaptationSet></Period></MPD>"),
                Triple(StreamKind.DASH_MANIFEST, "application/dash+xml", "<MPD><Period><AdaptationSet><Representation><BaseURL>/media.mp4</BaseURL></Representation></AdaptationSet></Period></MPD>"),
            )) {
                val bytes = prefix.toByteArray() + ByteArray(10000) { ' '.code.toByte() }
                for (chunked in listOf(false, true)) {
                    val builder = MockResponse.Builder().addHeader("Content-Type", type)
                    server.enqueue(if (chunked) builder.chunkedBody(Buffer().write(bytes), 512).build()
                        else builder.body(Buffer().write(bytes)).build())
                    server.enqueue(response())
                    val result = MediaValidator().validate(MediaStream(server.url("/manifest"), kind), RequestContext(), session)
                    assertTrue(result.toString(), result.ok)
                    assertEquals(16, result.bytesRead)
                    assertEquals("ftyp", result.mediaMagic)
                    assertEquals(1, result.manifestHops)
                    assertNull(server.takeRequest().headers["Range"])
                    assertEquals("bytes=0-1023", server.takeRequest().headers["Range"])
                }
            }
            server.enqueue(response(status = 200, contentRange = null))
            val wrong = MediaValidator().validate(MediaStream(server.url("/not-hls"), StreamKind.HLS), RequestContext(), session)
            assertFalse(wrong.ok)
            assertEquals("unrecognized manifest bytes", wrong.failureReason)
            server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/vnd.apple.mpegurl")
                .body("<html>not a playlist</html>").build())
            assertFalse(MediaValidator().validate(MediaStream(server.url("/html"), StreamKind.HLS), RequestContext(), session).ok)
        }
    }

    @Test fun inlineDashResolvesEveryBaseUrlLevelAndSkipsSegmentedRepresentations() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response())
            val xml = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><BaseURL>/root/</BaseURL><Period><BaseURL>period/</BaseURL><AdaptationSet mimeType="video/mp4"><BaseURL>video/</BaseURL><Representation><SegmentTemplate media="chunk.m4s"/><BaseURL>segmented.mp4</BaseURL></Representation><Representation><BaseURL>file.mp4?a=1&amp;b=2</BaseURL></Representation></AdaptationSet></Period></MPD>"""
            val stream = MediaStream(server.url("/manifest.mpd"), StreamKind.DASH_MANIFEST, inlineManifest = xml)
            val result = MediaValidator().validate(stream, RequestContext(), ExtractionHttpClient().session(Platform.INSTAGRAM))
            assertTrue(result.toString(), result.ok)
            assertEquals("/root/period/video/file.mp4?a=1&b=2", server.takeRequest().target)
        }
    }

    @Test fun inlineDashRejectsInheritedSegmentsDirectoriesAndUnsafeXmlWithoutRequests() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.INSTAGRAM)
            val template = "<MPD>ROOT<BaseURL>/root/</BaseURL><Period>PERIOD<AdaptationSet>ADAPTATION<Representation>REPRESENTATION<BaseURL>file.mp4</BaseURL></Representation></AdaptationSet></Period></MPD>"
            val invalid = mutableListOf("<MPD/>", "<MPD><broken>",
                "<MPD><BaseURL>/root/</BaseURL><Period><AdaptationSet><Representation/></AdaptationSet></Period></MPD>",
                "<!DOCTYPE MPD [<!ENTITY x SYSTEM 'file:///unread'>]><MPD>&x;</MPD>")
            for (level in listOf("ROOT", "PERIOD", "ADAPTATION", "REPRESENTATION")) {
                for (segment in listOf("SegmentTemplate", "SegmentList")) {
                    invalid += template.replace(level, "<$segment/>")
                        .replace("ROOT", "").replace("PERIOD", "").replace("ADAPTATION", "").replace("REPRESENTATION", "")
                }
            }
            for (xml in invalid) {
                val result = MediaValidator().validate(MediaStream(server.url("/manifest"), StreamKind.DASH_MANIFEST,
                    inlineManifest = xml), RequestContext(), session)
                assertFalse(result.ok)
                assertEquals(ValidationManifestFailure.NO_STANDALONE_REPRESENTATION, result.manifestFailure)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun engineRetainsProbeReasonWhenSuccessfulHttpContainsInvalidMedia() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response(bytes = ByteArray(16)))
            val extractor = object : MediaExtractor {
                override val platform = Platform.YOUTUBE
                override fun supports(url: okhttp3.HttpUrl) = true
                override suspend fun extract(url: okhttp3.HttpUrl, context: ExtractionContext) = ExtractionResult.Success(
                    UnifiedMedia(platform, "fixture", ContentType.VIDEO,
                        streams = listOf(MediaStream(server.url("/invalid"), StreamKind.PROGRESSIVE))))
            }
            val failure = ExtractionEngine(listOf(extractor), validateTopN = 1).extract("https://youtube.com/x") as ExtractionResult.Failure
            assertEquals(ErrorCategory.MEDIA_VALIDATION_FAILED, failure.error.category)
            assertEquals(206, failure.error.httpStatus)
            assertEquals("unrecognized media bytes", failure.error.detail)
        }
    }

    @Test fun overallTimeoutCancelsSlowValidationBody() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(redirect("/slow-body"))
            server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Type", "video/mp4")
                .addHeader("Content-Range", "bytes 0-15/10000").body(Buffer().write(mp4))
                .bodyDelay(2, TimeUnit.SECONDS).build())
            val extractor = object : MediaExtractor {
                override val platform = Platform.YOUTUBE
                override fun supports(url: okhttp3.HttpUrl) = true
                override suspend fun extract(url: okhttp3.HttpUrl, context: ExtractionContext) = ExtractionResult.Success(
                    UnifiedMedia(platform, "slow", ContentType.VIDEO, streams = listOf(
                        MediaStream(server.url("/slow"), StreamKind.PROGRESSIVE))))
            }
            val started = System.nanoTime()
            val result = ExtractionEngine(listOf(extractor), timeoutMs = 150, validateTopN = 1)
                .extract("https://youtube.com/x") as ExtractionResult.Failure
            assertEquals(ErrorCategory.TIMEOUT, result.error.category)
            assertTrue("Timeout should cancel body IO promptly", (System.nanoTime() - started) / 1_000_000 < 1200)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun callerCancellationCancelsRedirectedHopWaitingForHeaders() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(redirect("/slow-headers"))
            server.enqueue(MockResponse.Builder().headersDelay(2, TimeUnit.SECONDS).body("slow").build())
            val cancelled = CountDownLatch(1)
            val client = OkHttpClient.Builder().eventListener(object : EventListener() {
                override fun canceled(call: Call) { cancelled.countDown() }
            }).build()
            val session = ExtractionHttpClient(client).session(Platform.FACEBOOK)
            val task = async {
                try {
                    MediaValidator().validate(MediaStream(server.url("/start"), StreamKind.PROGRESSIVE),
                        RequestContext(), session)
                    fail("Caller cancellation must propagate")
                } catch (expected: CancellationException) {
                    throw expected
                }
            }
            withContext(Dispatchers.IO) {
                repeat(2) { assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
            }
            task.cancelAndJoin()
            assertTrue(task.isCancelled)
            assertTrue(cancelled.await(1, TimeUnit.SECONDS))
        }
    }
}

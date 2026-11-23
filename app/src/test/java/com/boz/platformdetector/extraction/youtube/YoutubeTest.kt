package com.boz.platformdetector.extraction.youtube

import com.boz.platformdetector.extraction.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class YoutubeTest {
    private val id = "jNQXAC9IVRw"
    private val input = "https://www.youtube.com/watch?v=$id"
    private val profile = clientProfiles.getValue(YoutubeClient.VISIONOS)
    private fun fixture(name: String) = requireNotNull(javaClass.getResource("/fixtures/youtube/$name.json")).readText()
    private fun parse(name: String, p: ClientProfile = profile) = YoutubePlayerParser.parse(Json.parseToJsonElement(fixture(name)), id, p)
    private fun extractor(order: List<YoutubeClient> = YoutubeClient.entries,
        solver: JsChallengeSolver = UnavailableJsChallengeSolver()) = YoutubeExtractor(order, solver)

    private fun engine(extractor: YoutubeExtractor = extractor(), handler: (okhttp3.Request) -> Pair<Int, String>): ExtractionEngine {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val (status, body) = handler(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture").body(body.toResponseBody()).build()
        }.build()
        return ExtractionEngine(listOf(extractor), http = ExtractionHttpClient(client))
    }
    private val visitorResponse = """{"responseContext":{"visitorData":"SENSITIVE_VISITOR"}}"""
    private fun usableResponse() = fixture("synthetic-all-kinds").replace("expire=2000000000", "expire=4102444800")

    @Test fun parsesAllRequestedUrlsAndIgnoresUnrelatedQueryParameters() {
        listOf("https://youtube.com/watch?v=$id&t=12&si=x&feature=y&list=z", "https://youtu.be/$id?si=x",
            "https://www.youtube.com/shorts/$id", "https://m.youtube.com/live/$id", "https://music.youtube.com/watch?v=$id",
            "https://youtube.com/embed/$id", "https://www.youtube-nocookie.com/embed/$id").forEach {
            assertEquals(it, id, YoutubeUrls.videoId(it.toHttpUrl()))
        }
        assertEquals("aZ09_-bC123", YoutubeUrls.videoId("https://youtu.be/aZ09_-bC123".toHttpUrl()))
    }

    @Test fun rejectsMalformedIdsAndLookalikes() = runBlocking {
        listOf("https://youtube.com/watch?v=short", "https://youtube.com/watch?v=${id}x", "https://youtu.be/abcdefghij!",
            "https://youtube.com/watch", "https://youtube.com/playlist?list=$id", "https://youtube.com/shorts/$id/extra",
            "https://youtube.com/watch?v=$id&v=$id", "https://youtube.com.evil/watch?v=$id").forEach {
            assertNull(it, YoutubeUrls.videoId(it.toHttpUrl()))
        }
        val result = engine { error("Invalid URLs must not request the network") }.extract("https://youtube.com/watch?v=no")
        assertEquals(ErrorCategory.INVALID_URL, (result as ExtractionResult.Failure).error.category)
    }

    @Test fun requestProfilesMatchNativeHeadersAndContext() {
        for (p in clientProfiles.values) {
            val request = playerRequest(p, "SENSITIVE_VISITOR", id)
            assertEquals(p.userAgent, request.header("User-Agent"))
            assertEquals(p.numericId.toString(), request.header("X-YouTube-Client-Name"))
            assertEquals(p.version, request.header("X-YouTube-Client-Version"))
            assertEquals("SENSITIVE_VISITOR", request.header("X-Goog-Visitor-Id"))
            assertNull(request.header("Authorization"))
            assertNull(request.header("Origin"))
            val buffer = Buffer(); request.body!!.writeTo(buffer)
            val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            assertEquals(id, body.str("videoId"))
            assertEquals(setOf("context", "videoId"), body.keys)
            val client = body.obj("context")!!.obj("client")!!
            assertEquals(p.name.name, client.str("clientName"))
            assertEquals(p.version, client.str("clientVersion"))
            assertEquals(p.osVersion, client.str("osVersion"))
            assertEquals(p.deviceModel, client.str("deviceModel"))
            assertEquals("SENSITIVE_VISITOR", client.str("visitorData"))
            assertFalse(p.needsJsPlayer); assertFalse(p.supportsCookies); assertFalse(p.needsPlayerPoToken)
            val visitorRequest = playerRequest(p)
            assertEquals("/youtubei/v1/visitor_id", visitorRequest.url.encodedPath)
            assertNull(visitorRequest.header("X-Goog-Visitor-Id"))
        }
        assertEquals(101, profile.numericId)
        assertTrue(clientProfiles.getValue(YoutubeClient.ANDROID_VR).needsMediaPoToken)
    }

    @Test fun visitorCacheHitsExpiresAndInvalidatesWithoutEvictingNewerGeneration() = runTest {
        var now = 0L; var loads = 0
        val cache = VisitorDataCache(100) { now }
        suspend fun get() = cache.get { "visitor-${++loads}" }
        val first = get(); assertFalse(first.hit)
        assertTrue(get().hit); assertEquals(1, loads)
        now = 100
        val second = get(); assertFalse(second.hit); assertEquals(2, loads)
        cache.invalidate(first); assertTrue(get().hit)
        cache.invalidate(second); assertFalse(get().hit); assertEquals(3, loads)
        assertFalse(first.toString().contains(first.value))
    }

    @Test fun visitorCacheIsSingleFlightAndLoaderCancellationDoesNotPoisonIt() = runTest {
        val cache = VisitorDataCache(); var loads = 0
        val leases = (1..20).map { async { cache.get { loads++; delay(10); "visitor" } } }.awaitAll()
        assertEquals(1, loads); assertEquals(1, leases.count { !it.hit })
        val empty = VisitorDataCache()
        val task = async { empty.get { awaitCancellation() } }; delay(1); task.cancelAndJoin()
        assertEquals("fresh", empty.get { "fresh" }.value)
    }

    @Test fun parsesEveryStreamKindAndMetadata() {
        val parsed = parse("synthetic-all-kinds")
        val media = parsed.media!!
        assertEquals(StreamKind.entries.toSet(), media.streams.map { it.kind }.toSet())
        val stream = media.streams.first()
        assertEquals("itag-18-360p", stream.qualityLabel)
        assertEquals("video/mp4", stream.mimeType); assertEquals("avc1.42001E, mp4a.40.2", stream.codec)
        assertEquals(640, stream.width); assertEquals(360, stream.height); assertEquals(30.0, stream.fps)
        assertEquals(400_000L, stream.bitrate); assertEquals(1_000_000L, stream.contentLength)
        assertEquals(2_000_000_000_000L, stream.expiresAt); assertEquals(RangePolicy.HEADER, stream.rangePolicy)
        assertEquals("VISIONOS", media.sourceClient); assertEquals(19.0, media.durationSeconds)
        assertNull(parsed.error)
    }

    @Test fun parsesSyntheticNativeClientResponses() {
        val vision = parse("visionos-synthetic-player")
        assertEquals(16, vision.directCount); assertEquals(17, vision.media!!.streams.size)
        assertEquals("SYNTHETIC parser clip", vision.media.title); assertEquals("Fixture Creator", vision.media.creator)
        assertEquals(19.0, vision.media.durationSeconds!!, 0.0)
        assertEquals("images.example.test", vision.media.thumbnailUrl!!.host)
        assertEquals("/fixture.jpg", vision.media.thumbnailUrl!!.encodedPath)
        assertNotNull(vision.sabrReference)
        assertEquals(1_792_358_153_000L, vision.media.streams.first().expiresAt)
        val vr = parse("android-vr-synthetic-player", clientProfiles.getValue(YoutubeClient.ANDROID_VR))
        assertEquals(StreamKind.PROGRESSIVE, vr.media!!.streams.first().kind)
        assertEquals(11, vr.directCount); assertEquals(RangePolicy.UNKNOWN, vr.media.streams.first().rangePolicy)
    }

    @Test fun cipherNAndSabrAreExcludedOnlyWhenUnusable() {
        val cipher = parse("synthetic-cipher")
        assertTrue(cipher.media!!.streams.isEmpty()); assertEquals(1, cipher.cipherCount)
        assertEquals("synthetic123", cipher.playerVersion)
        assertEquals("sig", cipher.pending.single().challenge.signatureParameter)
        assertEquals(ErrorCategory.CIPHER_REQUIRED, cipher.error!!.category)
        val alias = Json.parseToJsonElement(fixture("synthetic-cipher").replace("signatureCipher", "cipher"))
        assertEquals(1, YoutubePlayerParser.parse(alias, id, profile).cipherCount)
        // Native clients do not require n transformation, even when the URL contains n.
        assertEquals(1, parse("synthetic-n").media!!.streams.size)
        val needsJs = parse("synthetic-n", profile.copy(needsJsPlayer = true))
        assertTrue(needsJs.media!!.streams.isEmpty()); assertEquals("synthetic-n", needsJs.pending.single().challenge.n)
        val sabr = parse("synthetic-sabr")
        assertEquals(ErrorCategory.SABR_REQUIRED, sabr.error!!.category); assertNotNull(sabr.sabrReference)
        assertEquals(ErrorCategory.NO_USABLE_STREAMS, parse("synthetic-empty").error!!.category)
    }

    @Test fun mapsPlayabilityStatusAndSubreasons() {
        val expected = listOf(null, ErrorCategory.LOGIN_REQUIRED, ErrorCategory.BOT_CHECK, ErrorCategory.AGE_RESTRICTED,
            ErrorCategory.CONTENT_UNAVAILABLE, ErrorCategory.PRIVATE_CONTENT, ErrorCategory.CONTENT_NOT_FOUND,
            ErrorCategory.KIDS_CLIENT_UNSUPPORTED, ErrorCategory.PO_TOKEN_REQUIRED)
        Json.parseToJsonElement(fixture("synthetic-playability")).jsonArray.forEachIndexed { index, status ->
            assertEquals(expected[index], YoutubePlayerParser.playability(status.jsonObject)?.category)
        }
        assertEquals(ErrorCategory.BOT_CHECK, parse("synthetic-bot-check").error!!.category)
        assertEquals(ErrorCategory.PARSE_DRIFT, YoutubePlayerParser.playability(buildJsonObject {})!!.category)
    }

    @Test fun semanticSearchMatchesRequestedVideoAndRejectsDrift() {
        val right = Json.parseToJsonElement(fixture("synthetic-all-kinds"))
        val wrong = Json.parseToJsonElement(fixture("synthetic-all-kinds").replace(id, "abcdefghijk"))
        val wrapper = buildJsonObject { put("responses", buildJsonArray { add(wrong); add(right) }) }
        assertEquals(id, YoutubePlayerParser.parse(wrapper, id, profile).media!!.contentId)
        expectCategory(ErrorCategory.ID_MISMATCH) { YoutubePlayerParser.parse(wrong, id, profile) }
        expectCategory(ErrorCategory.PARSE_DRIFT) { YoutubePlayerParser.parse(buildJsonObject {}, id, profile) }
        val missing = right.jsonObject.toMutableMap().apply { remove("streamingData") }
        assertEquals(ErrorCategory.NO_MEDIA, YoutubePlayerParser.parse(JsonObject(missing), id, profile).error!!.category)
        val badShape = right.jsonObject.toMutableMap().apply { put("streamingData", buildJsonObject { put("formats", "wrong") }) }
        expectCategory(ErrorCategory.PARSE_DRIFT) { YoutubePlayerParser.parse(JsonObject(badShape), id, profile) }
    }

    @Test fun expiryParsingRejectsOverflowAndInvalidValues() {
        for (value in listOf("no", "-1", "0", Long.MAX_VALUE.toString())) {
            assertNull(YoutubePlayerParser.expiry("https://x.googlevideo.com/v?expire=$value".toHttpUrl()))
        }
        assertNull(YoutubePlayerParser.expiry("https://x.googlevideo.com/v".toHttpUrl()))
        assertEquals(2_000_000_000_000L, YoutubePlayerParser.expiry(
            "https://manifest.googlevideo.com/api/manifest/hls/expire/2000000000/file/index.m3u8".toHttpUrl()))
    }

    @Test fun fallbackHonorsConfiguredOrderAndWarmCache() = runBlocking {
        val clients = mutableListOf<String>()
        val engine = engine(extractor(listOf(YoutubeClient.ANDROID_VR, YoutubeClient.VISIONOS))) { request ->
            if (request.url.encodedPath.endsWith("visitor_id")) 200 to visitorResponse else {
                clients += request.header("X-YouTube-Client-Name")!!
                200 to if (clients.last() == "28") """{"playabilityStatus":{"status":"UNPLAYABLE","reason":"Made for kids unsupported"}}""" else usableResponse()
            }
        }
        val cold = engine.extract(input) as ExtractionResult.Success
        val warm = engine.extract(input) as ExtractionResult.Success
        assertEquals(listOf("28", "101", "28", "101"), clients)
        assertEquals(3, cold.diagnostics.requestCount); assertEquals(2, warm.diagnostics.requestCount)
        assertEquals("miss", cold.diagnostics.extras["visitorDataCache"]); assertEquals("hit", warm.diagnostics.extras["visitorDataCache"])
        assertEquals("ANDROID_VR.VISIONOS", warm.diagnostics.extras["clientsTried"])
        assertEquals("false", cold.diagnostics.extras["jsInvoked"])
        val diagnostics = cold.diagnostics.toString() + warm.diagnostics.toString()
        assertFalse(diagnostics.contains("SENSITIVE_VISITOR")); assertFalse(diagnostics.contains("expire="))
    }

    @Test fun botCheckRefreshesOnceThenFallsBackAndReturnsInformativeFailure() = runBlocking {
        val calls = AtomicInteger()
        val engine = engine { request ->
            calls.incrementAndGet()
            200 to if (request.url.encodedPath.endsWith("visitor_id")) visitorResponse else fixture("synthetic-bot-check")
        }
        val result = engine.extract(input) as ExtractionResult.Failure
        assertEquals(ErrorCategory.BOT_CHECK, result.error.category)
        assertEquals(5, calls.get()) // bootstrap, first player, fresh bootstrap, retry, fallback
        assertEquals("VISIONOS.ANDROID_VR", result.diagnostics.extras["clientsTried"])
    }

    @Test fun successfulFreshVisitorRetryDoesNotInvokeFallback() = runBlocking {
        var players = 0
        val result = engine { request -> 200 to when {
            request.url.encodedPath.endsWith("visitor_id") -> visitorResponse
            ++players == 1 -> fixture("synthetic-bot-check")
            else -> usableResponse()
        } }.extract(input) as ExtractionResult.Success
        assertEquals(2, players); assertEquals(4, result.diagnostics.requestCount)
        assertEquals("VISIONOS", result.diagnostics.extras["clientsTried"])
    }

    @Test fun jsBoundaryIsLazyAndUnavailableIsTyped() = runBlocking {
        var invocations = 0
        val solver = JsChallengeSolver { _, _ -> invocations++; UnavailableJsChallengeSolver().solve(null, emptyList()) }
        val direct = engine(extractor(solver = solver)) { r -> 200 to if (r.url.encodedPath.endsWith("visitor_id")) visitorResponse else usableResponse() }
        assertTrue(direct.extract(input) is ExtractionResult.Success); assertEquals(0, invocations)
        val cipher = engine(extractor(solver = solver)) { r -> 200 to if (r.url.encodedPath.endsWith("visitor_id")) visitorResponse else fixture("synthetic-cipher") }
        val result = cipher.extract(input) as ExtractionResult.Failure
        assertEquals(ErrorCategory.CIPHER_REQUIRED, result.error.category); assertEquals(2, invocations)
        assertEquals("true", result.diagnostics.extras["jsInvoked"])
        val sabr = engine(extractor(solver = solver)) { r -> 200 to if (r.url.encodedPath.endsWith("visitor_id")) visitorResponse else fixture("synthetic-sabr") }
        assertEquals(ErrorCategory.SABR_REQUIRED, (sabr.extract(input) as ExtractionResult.Failure).error.category)
        assertEquals(2, invocations)
    }

    @Test fun solverResultsPlugInAndTimeoutIsBounded() = runBlocking {
        val solved = JsChallengeSolver { version, challenges ->
            assertEquals("synthetic123", version)
            JsChallengeResult.Solved(mapOf(0 to challenges.single().url!!.newBuilder().setQueryParameter("expire", "4102444800").build()))
        }
        suspend fun run(solver: JsChallengeSolver) = engine(extractor(listOf(YoutubeClient.VISIONOS), solver)) { r ->
            200 to if (r.url.encodedPath.endsWith("visitor_id")) visitorResponse else fixture("synthetic-cipher")
        }.extract(input)
        assertTrue(run(solved) is ExtractionResult.Success)
        val timeout = run(JsChallengeSolver { _, _ -> awaitCancellation() }) as ExtractionResult.Failure
        assertEquals(ErrorCategory.CIPHER_REQUIRED, timeout.error.category)
        try { run(JsChallengeSolver { _, _ -> throw CancellationException("caller") }); fail() }
        catch (_: CancellationException) { /* cancellation must propagate */ }
    }

    @Test fun httpAndJsonFailuresRemainTypedAndRateLimitDoesNotRetry() = runBlocking {
        for ((status, body, category) in listOf(Triple(503, "bad", ErrorCategory.HTTP_FAILURE),
            Triple(429, "bad", ErrorCategory.RATE_LIMITED), Triple(200, "not-json", ErrorCategory.PARSE_DRIFT))) {
            var calls = 0
            val result = engine { calls++; status to body }.extract(input) as ExtractionResult.Failure
            assertEquals(category, result.error.category)
            if (status == 429) assertEquals(1, calls)
        }
    }

    private fun expectCategory(category: ErrorCategory, block: () -> Unit) {
        try { block(); fail("Expected $category") }
        catch (failure: ExtractionException) { assertEquals(category, failure.error.category) }
    }
}

package com.boz.platformdetector.extraction.tiktok

import com.boz.platformdetector.extraction.*
import java.security.MessageDigest
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test

class TiktokTest {
    private val id = "6742501081818877190"
    private val url = "https://www.tiktok.com/@official/video/$id".toHttpUrl()
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/fixtures/tiktok/$name")).readText()
    private fun expected(category: ErrorCategory, detail: String? = null, block: () -> Unit) {
        try { block(); fail("Expected $category") } catch (failure: ExtractionException) {
            assertEquals(category, failure.error.category)
            if (detail != null) assertEquals(detail, failure.error.detail)
        }
    }
    private fun challenge(nonce: Int, prefix: ByteArray = byteArrayOf(0, -1, -128, 65)): TiktokChallenge {
        val digest = MessageDigest.getInstance("SHA-256").digest(prefix + nonce.toString().toByteArray(Charsets.US_ASCII))
        val payload = buildJsonObject {
            putJsonObject("v") { put("a", prefix.toByteString().base64()); put("c", digest.toByteString().base64()) }
            put("fixture", true)
        }
        return TiktokChallenge(payload, prefix, digest, "_wafchallengeid", null)
    }
    private fun rehydration(detail: JsonObject) = "<script id='__UNIVERSAL_DATA_FOR_REHYDRATION__'>" +
        buildJsonObject { putJsonObject("new-wrapper") { put("webapp.video-detail", detail) } } + "</script>"
    private fun parsed(name: String = "video-synthetic.html", requestedId: String = id) =
        TiktokParser.parse(fixture(name), requestedId, RequestContext())

    @Test fun parsesEveryUrlFormAndIgnoresQuery() {
        listOf("tiktok.com/@a/video/$id", "www.tiktok.com/@a/photo/$id", "m.tiktok.com/v/$id.html").forEach {
            val parsed = TiktokUrl.parse("https://$it?tracking=ignored#ignored".toHttpUrl())
            assertEquals(id, parsed.id); assertNull(parsed.url.query); assertNull(parsed.url.fragment)
        }
        listOf("vm.tiktok.com/Ab12/", "vt.tiktok.com/Ab12", "tiktok.com/t/Ab12/", "www.tiktok.com/t/Ab12").forEach {
            assertNull(TiktokUrl.parse("https://$it?x=1".toHttpUrl()).id)
        }
    }

    @Test fun invalidUrlsStayTypedAndDoNotMakeRequests() = runBlocking {
        listOf("https://tiktok.com/@x", "https://tiktok.com/@a/video/nope", "https://tiktok.com/@a/video/1/extra",
            "https://tiktok.com/t/", "https://vm.tiktok.com/a/b", "https://tiktok.com.evil.test/@a/video/1",
            "https://m.tiktok.com/v/123", "https://user:password@www.tiktok.com/@a/video/1").forEach {
            expected(ErrorCategory.INVALID_URL) { TiktokUrl.parse(it.toHttpUrl()) }
        }
        val result = ExtractionEngine(listOf(TiktokExtractor())).extract("https://www.tiktok.com/not-a-post")
        assertEquals(ErrorCategory.INVALID_URL, (result as ExtractionResult.Failure).error.category)
        assertEquals(0, result.diagnostics.requestCount)
    }

    @Test fun fixturePowAnswerAndExactCookieEncoding() = runBlocking {
        val challenge = TiktokChallenge.parse(fixture("challenge-synthetic.html"))
        val recorder = DiagnosticsRecorder(Platform.TIKTOK)
        assertEquals(7, TiktokPowSolver().solve(challenge, recorder))
        assertEquals("8", recorder.snapshot().extras["powIterations"])
        val cookies = challenge.cookies(7, now = 1_000)
        val cookie = cookies.first()
        assertEquals("_wafchallengeid", cookie.name)
        assertEquals("tiktok.com", cookie.domain); assertEquals("/", cookie.path)
        assertFalse(cookie.hostOnly); assertTrue(cookie.secure); assertEquals(121_000L, cookie.expiresAt)
        assertTrue(cookie.matches("https://www.tiktok.com/@x/video/1".toHttpUrl()))
        assertFalse(cookie.matches("https://tiktok.com.evil.test/".toHttpUrl()))
        assertFalse(cookie.matches("http://www.tiktok.com/".toHttpUrl()))
        val decoded = Json.parseToJsonElement(checkNotNull(cookie.value.decodeBase64()).utf8()).jsonObject
        assertEquals(challenge.payload["v"], decoded["v"])
        assertEquals("Nw==", decoded["d"]?.jsonPrimitive?.content)
        assertEquals("fixture-request", cookies[1].value)
    }

    @Test fun emptyOriginalRequestCookieIsValidAndPreserved() = runBlocking {
        val html = fixture("challenge-synthetic.html").replace("fixture-request", "")
        val challenge = TiktokChallenge.parse(html)
        assertEquals("waforiginalreid" to "", challenge.originalRequestCookie)
        val cookies = challenge.cookies(TiktokPowSolver().solve(challenge, DiagnosticsRecorder()))
        assertEquals("", cookies.single { it.name == "waforiginalreid" }.value)
        for (invalid in listOf("bad;cookie", "bad cookie", "x".repeat(4097))) {
            expected(ErrorCategory.CHALLENGE_FAILED, "malformed-payload") {
                TiktokChallenge.parse(html.replace("id=\"rs\" class=\"\"", "id=\"rs\" class=\"$invalid\""))
            }
        }
    }

    @Test fun syntheticBinaryChallengeSolvesInNinetyFiveIterations() = runBlocking {
        val challenge = TiktokChallenge.parse(fixture("challenge-binary-synthetic.html"))
        val recorder = DiagnosticsRecorder(Platform.TIKTOK)
        assertEquals(32, challenge.prefix.size)
        assertEquals(32, challenge.expected.size)
        assertEquals(94, TiktokPowSolver().solve(challenge, recorder))
        assertEquals("95", recorder.snapshot().extras["powIterations"])
        assertEquals("_wafchallengeid", challenge.cookieName)
        // Deterministically generated public puzzle inputs; no captured session material.
        assertEquals(setOf("v"), challenge.payload.keys)
        assertEquals(setOf("a", "c"), challenge.payload["v"]!!.jsonObject.keys)
        assertNull(challenge.originalRequestCookie)
    }

    @Test fun currentChallengeWithEmptyOriginalCookieIsSolvable() = runBlocking {
        // Exercise an explicitly empty synthetic cookie, including on a warm session.
        val challenge = TiktokChallenge.parse(fixture("challenge-empty-cookie-synthetic.html"))
        assertEquals("waforiginalreid" to "", challenge.originalRequestCookie)
        assertEquals("_wafchallengeid", challenge.cookieName)
        val nonce = TiktokPowSolver().solve(challenge, DiagnosticsRecorder(Platform.TIKTOK))
        val cookies = challenge.cookies(nonce)
        assertEquals(2, cookies.size)
        assertEquals("", cookies.single { it.name == "waforiginalreid" }.value)
        val page = "https://www.tiktok.com/".toHttpUrl()
        val session = ExtractionHttpClient().session(Platform.TIKTOK)
        session.addCookie(page, okhttp3.Cookie.Builder().name("waforiginalreid").value("stale")
            .domain("tiktok.com").path("/").secure().build())
        cookies.forEach { session.addCookie(page, it) }
        assertEquals("", session.cookiesFor(page).single { it.name == "waforiginalreid" }.value)
        // A present but malformed original cookie is still rejected.
        val bad = fixture("challenge-empty-cookie-synthetic.html").replace("<p id=\"rs\" class=\"\">", "<p id=\"rs\" class=\"bad value!\">")
        expected(ErrorCategory.CHALLENGE_FAILED, "malformed-payload") { TiktokChallenge.parse(bad) }
    }

    @Test fun syntheticPowUsesDecodedBinaryPrefixAndDecimalAscii() = runBlocking {
        assertEquals(513, TiktokPowSolver().solve(challenge(513), DiagnosticsRecorder()))
        assertEquals(0, TiktokPowSolver(maxNonce = 0).solve(challenge(0), DiagnosticsRecorder()))
        assertEquals(255, TiktokPowSolver(maxNonce = 255).solve(challenge(255), DiagnosticsRecorder()))
    }

    @Test fun powBoundMalformedAndTimeoutAreDeterministic() = runBlocking {
        expected(ErrorCategory.CHALLENGE_FAILED, "not-found-within-bound") {
            runBlocking { TiktokPowSolver(maxNonce = 5).solve(challenge(6), DiagnosticsRecorder()) }
        }
        expected(ErrorCategory.CHALLENGE_FAILED, "timeout") {
            runBlocking { TiktokPowSolver(timeoutMs = 0).solve(challenge(0), DiagnosticsRecorder()) }
        }
        var time = 0L
        expected(ErrorCategory.CHALLENGE_FAILED, "timeout") {
            runBlocking { TiktokPowSolver(timeoutMs = 1, nanoTime = { time.also { time += 1_000_000 } })
                .solve(challenge(0), DiagnosticsRecorder()) }
        }
        listOf("%%%", "e30=", "eyJ2Ijp7ImEiOiJZUT09IiwiYyI6IllnPT0ifX0=").forEach { encoded ->
            expected(ErrorCategory.CHALLENGE_FAILED, "malformed-payload") {
                TiktokChallenge.parse("<i id='cs' class='$encoded'><i id='wci' class='_wafchallengeid'>")
            }
        }
        expected(ErrorCategory.CHALLENGE_REQUIRED) { TiktokChallenge.parse("Please wait...") }
        expected(ErrorCategory.CHALLENGE_REQUIRED) { TiktokChallenge.parse("<i id='cs' class='e30='>") }
    }

    @Test fun powCooperativelyCancels() = runBlocking {
        val impossible = challenge(1).copy(expected = ByteArray(32) { 127 })
        val task = async { TiktokPowSolver(timeoutMs = 60_000).solve(impossible, DiagnosticsRecorder()) }
        delay(10)
        task.cancelAndJoin()
        assertTrue(task.isCancelled)
    }

    @Test fun syntheticStructuredVideoAndGeoRestrictionParseOffline() {
        val media = TiktokParser.parse(fixture("video-structured-synthetic.html"), id, RequestContext())
        assertEquals(id, media.contentId)
        assertEquals(ContentType.VIDEO, media.contentType)
        assertEquals("Synthetic parser regression video", media.title)
        assertEquals("Synthetic parser regression video", media.caption)
        assertEquals("fixture_creator (Fixture Creator)", media.creator)
        assertEquals(27.0, media.durationSeconds!!, 0.0)
        assertEquals("cdn.example.test", media.thumbnailUrl!!.host)
        assertEquals("/captured/1.jpg", media.thumbnailUrl!!.encodedPath)
        assertTrue(media.streams.any { it.kind == StreamKind.PROGRESSIVE })
        assertTrue(media.streams.any { it.kind == StreamKind.AUDIO_ONLY })
        assertTrue(media.streams.all { it.url.host == "cdn.example.test" })
        assertEquals(540, media.streams.single { it.isWatermarked == true }.width)
        assertEquals(960, media.streams.single { it.isWatermarked == true }.height)
        expected(ErrorCategory.CONTENT_UNAVAILABLE, "geo-restricted") {
            TiktokParser.parse(fixture("status-synthetic.html"), "7107337212743830830", RequestContext())
        }
    }

    @Test fun syntheticEdgeMetadataWatermarkExpiryAndAudio() {
        val media = parsed()
        assertEquals(id, media.contentId); assertEquals(ContentType.VIDEO, media.contentType)
        assertEquals("Official fixture post", media.caption); assertEquals(media.caption, media.title)
        assertEquals("public_official (Public Official)", media.creator); assertEquals(12.0, media.durationSeconds!!, 0.0)
        assertEquals(4, media.streams.size)
        val quality = media.streams.first()
        assertEquals(StreamKind.PROGRESSIVE, quality.kind); assertEquals(1080, quality.width); assertEquals(1920, quality.height)
        assertEquals(1_500_000L, quality.bitrate); assertEquals(2_500_000L, quality.contentLength)
        assertEquals("h264", quality.codec); assertNull(quality.isWatermarked)
        assertEquals(2_000_000_200_000L, quality.expiresAt)
        assertTrue(media.streams.single { it.url.encodedPath == "/download.mp4" }.isWatermarked == true)
        assertNull(media.streams.single { it.url.encodedPath == "/play.mp4" }.isWatermarked)
        assertEquals(StreamKind.AUDIO_ONLY, media.streams.last().kind)
        assertEquals("/cover.jpg", media.thumbnailUrl?.encodedPath)
        assertNull(TiktokParser.expiry("https://cdn.example/x?expire=bad".toHttpUrl()))
        assertNull(TiktokParser.expiry("https://cdn.example/x?expire=9223372036854775807".toHttpUrl()))
        assertNull(TiktokParser.expiry("https://cdn.example/x?expire=-1".toHttpUrl()))
        assertEquals(9_000L, TiktokParser.expiry("https://cdn.example/x?X-Expires=9".toHttpUrl()))
    }

    @Test fun parsesPhotoCarouselAndSingleImage() {
        val html = fixture("photo-synthetic.html")
        val media = TiktokParser.parse(html, "2234567890123456789", RequestContext())
        assertEquals(ContentType.CAROUSEL, media.contentType); assertEquals(2, media.images.size)
        assertEquals(listOf(0, 1), media.images.map { it.itemIndex })
        assertEquals(1080, media.images.first().width); assertEquals(15.0, media.durationSeconds!!, 0.0)
        val root = Json.parseToJsonElement(Regex("<script[^>]*>(.*)</script>").find(html)!!.groupValues[1]).jsonObject
        val detail = root["__DEFAULT_SCOPE__"]!!.jsonObject["webapp.video-detail"]!!.jsonObject
        val item = detail["itemInfo"]!!.jsonObject["itemStruct"]!!.jsonObject
        val single = JsonObject(item + ("imagePost" to buildJsonObject {
            put("images", JsonArray(item["imagePost"]!!.jsonObject["images"]!!.jsonArray.take(1)))
        }) - "music")
        val changed = JsonObject(detail + ("itemInfo" to buildJsonObject { put("itemStruct", single) }))
        val one = TiktokParser.parse(rehydration(changed), "2234567890123456789", RequestContext())
        assertEquals(ContentType.IMAGE, one.contentType); assertTrue(one.streams.isEmpty())
        assertEquals(0, one.images.single().itemIndex)
    }

    @Test fun statusMappingIdMismatchAndParserDrift() {
        listOf(Triple(10216, "", ErrorCategory.PRIVATE_CONTENT), Triple(10222, "", ErrorCategory.PRIVATE_CONTENT),
            Triple(10204, "", ErrorCategory.CONTENT_UNAVAILABLE), Triple(999, "Video not found", ErrorCategory.CONTENT_NOT_FOUND),
            Triple(999, "Log in to view", ErrorCategory.LOGIN_REQUIRED), Triple(999, "Unavailable", ErrorCategory.CONTENT_UNAVAILABLE)).forEach { (code, msg, category) ->
            expected(category) { TiktokParser.parse(rehydration(buildJsonObject { put("statusCode", code); put("statusMsg", msg) }), id, RequestContext()) }
        }
        expected(ErrorCategory.ID_MISMATCH) { parsed(requestedId = "different") }
        expected(ErrorCategory.PARSE_DRIFT) { TiktokParser.parse("<html>shell</html>", id, RequestContext()) }
        expected(ErrorCategory.PARSE_DRIFT) { TiktokParser.parse("<script id='__UNIVERSAL_DATA_FOR_REHYDRATION__'>{</script>", id, RequestContext()) }
        expected(ErrorCategory.LOGIN_REQUIRED) {
            TiktokParser.parse(rehydration(buildJsonObject {
                put("statusCode", 0); putJsonObject("itemInfo") { putJsonObject("itemStruct") {
                    put("id", id); put("isContentClassified", true)
                } }
            }), id, RequestContext())
        }
        expected(ErrorCategory.NO_USABLE_STREAMS) {
            TiktokParser.parse(rehydration(buildJsonObject {
                put("statusCode", 0); putJsonObject("itemInfo") { putJsonObject("itemStruct") { put("id", id) } }
            }), id, RequestContext())
        }
    }

    @Test fun semanticSearchSelectsRequestedItemAmongWrappers() {
        val html = fixture("video-structured-synthetic.html")
        val json = Json.parseToJsonElement(Regex("<script[^>]*>(.*)</script>").find(html)!!.groupValues[1]).jsonObject
        val detail = json["__DEFAULT_SCOPE__"]!!.jsonObject["webapp.video-detail"]!!
        val unrelated = buildJsonObject { put("webapp.video-detail", buildJsonObject {
            put("statusCode", 0); putJsonObject("itemInfo") { putJsonObject("itemStruct") { put("id", "other") } }
        }) }
        val payload = buildJsonObject { putJsonArray("wrappers") {
            add(unrelated); add(buildJsonObject { put("webapp.video-detail", detail) })
        } }
        assertEquals(id, TiktokParser.parse("<script id='__UNIVERSAL_DATA_FOR_REHYDRATION__'>$payload</script>", id, RequestContext()).contentId)
    }

    @Test fun liveTestAssumptionPreventsDefaultNetworkUse() {
        if (System.getProperty("live") == "true") return
        try { TiktokLiveTest().coldWarmSamplesAndCookieComparison(); fail("Live test must self-skip") }
        catch (_: org.junit.AssumptionViolatedException) { /* The guard runs before creating a client. */ }
    }

    /** Virtual origin transport: only loopback is contacted; the test jar maps virtual TikTok/CDN
     * domains to that transport. Production uses the core's matching and isolated cookie jar. */
    private class Harness(val server: MockWebServer) {
        val cookies = mutableListOf<Cookie>()
        private val jar = object : CookieJar {
            override fun loadForRequest(url: HttpUrl) = cookies.toList()
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                cookies.forEach { value ->
                    this@Harness.cookies.removeAll { it.name == value.name }
                    this@Harness.cookies.add(value)
                }
            }
        }
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val original = chain.request()
            chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath +
                (original.url.encodedQuery?.let { "?$it" } ?: ""))).build())
        }.cookieJar(jar).build()
        val recorder = DiagnosticsRecorder(Platform.TIKTOK)
        val session = PlatformSession(client, jar).recording(recorder)
        val context = ExtractionContext(session, recorder)
        suspend fun extract(extractor: TiktokExtractor = TiktokExtractor(), input: HttpUrl = "https://www.tiktok.com/@official/video/6742501081818877190".toHttpUrl()) =
            extractor.extract(input, context) as ExtractionResult.Success
    }
    private fun MockWebServer.page(body: String, status: Int = 200, cookie: Boolean = false) {
        val response = MockResponse.Builder().code(status).body(body)
        if (cookie) {
            response.addHeader("Set-Cookie", "tt_chain_token=fixture-only; Path=/")
            response.addHeader("Set-Cookie", "ttwid=fixture-other; Path=/")
            response.addHeader("Set-Cookie", "msToken=fixture-other; Path=/")
            response.addHeader("Set-Cookie", "tt_csrf_token=fixture-other; Path=/")
        }
        enqueue(response.build())
    }
    private fun MockWebServer.media(status: Int = 206) {
        enqueue(MockResponse.Builder().code(status).addHeader("Content-Type", "video/mp4")
            .addHeader("Content-Range", "bytes 0-15/2000").body("0000ftypisom0000").build())
    }

    @Test fun challengeCookieStaysInPageSessionAndOnlyAllowlistedCookieIsExported() = runBlocking {
        MockWebServer().use { server ->
            server.start(); val harness = Harness(server)
            server.page(fixture("challenge-synthetic.html")); server.page(fixture("video-structured-synthetic.html"), cookie = true)
            val media = harness.extract().media
            assertNull(server.takeRequest().headers["Cookie"])
            val second = server.takeRequest()
            assertTrue(second.headers["Cookie"].orEmpty().contains("_wafchallengeid="))
            assertTrue(second.headers["Cookie"].orEmpty().contains("waforiginalreid=fixture-request"))
            assertTrue(media.streams.size > 3)
            assertEquals(mapOf("tt_chain_token" to "fixture-only"), media.requestContext.cookies)
            assertEquals(setOf("tt_chain_token"), TiktokExtractor.CDN_COOKIE_ALLOWLIST)
            assertTrue(harness.cookies.any { it.name == "_wafchallengeid" })
            assertTrue(harness.cookies.any { it.name == "ttwid" })
            assertEquals(TiktokExtractor.USER_AGENT, media.requestContext.headers["User-Agent"])
            assertEquals(TiktokExtractor.REFERER, media.requestContext.headers["Referer"])
            assertEquals("true", harness.recorder.snapshot().extras["challengePresent"])
            assertEquals("8", harness.recorder.snapshot().extras["powIterations"])
            assertNull(harness.recorder.snapshot().extras["cookieBoundValidation"])
            assertEquals(2, harness.recorder.snapshot().requestCount)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun secondChallengeAndDisabledSolverNeverLoop() = runBlocking {
        MockWebServer().use { server ->
            server.start(); val harness = Harness(server)
            repeat(2) { server.page(fixture("challenge-synthetic.html")) }
            expected(ErrorCategory.CHALLENGE_FAILED, "second-challenge") { runBlocking { harness.extract() } }
            assertEquals(2, server.requestCount)
            server.page(fixture("challenge-synthetic.html"))
            expected(ErrorCategory.CHALLENGE_REQUIRED, "solver-disabled") {
                runBlocking { harness.extract(TiktokExtractor(solveChallenges = false)) }
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun shortLinkFetchesCanonicalPostWithoutShareTrackingAndRecordsHopCount() = runBlocking {
        MockWebServer().use { server ->
            server.start(); val harness = Harness(server)
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "$url?_r=1&_t=fixture#share").build())
            server.page(fixture("video-structured-synthetic.html"))
            assertEquals(id, harness.extract(input = "https://vm.tiktok.com/Fixture/".toHttpUrl()).media.contentId)
            assertEquals(1, harness.recorder.snapshot().redirectCount)
            assertEquals(2, server.requestCount)
            assertEquals("/Fixture/", server.takeRequest().target)
            assertEquals(url.encodedPath, server.takeRequest().target)
        }
    }

    @Test fun mobileRedirectKeepsRequestedIdAndConsumesFinalPageOnce() = runBlocking {
        MockWebServer().use { server ->
            server.start(); val harness = Harness(server)
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", url.toString()).build())
            server.page(fixture("video-structured-synthetic.html"))
            assertEquals(id, harness.extract(input = "https://m.tiktok.com/v/$id.html".toHttpUrl()).media.contentId)
            assertEquals(2, server.requestCount)
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", url.toString()).build())
            server.page(fixture("video-structured-synthetic.html"))
            expected(ErrorCategory.ID_MISMATCH) { runBlocking {
                harness.extract(input = "https://m.tiktok.com/v/999.html".toHttpUrl())
            } }
        }
    }

    @Test fun classifiesPageHttpCaptchaAndLoginWithoutIpAssumptions() = runBlocking {
        MockWebServer().use { server ->
            server.start(); val harness = Harness(server)
            for ((status, body, category) in listOf(Triple(429, "rate limited", ErrorCategory.RATE_LIMITED),
                Triple(403, "access denied", ErrorCategory.CONTENT_UNAVAILABLE), Triple(404, "gone", ErrorCategory.CONTENT_NOT_FOUND),
                Triple(200, "Verify you are human: captcha", ErrorCategory.BOT_CHECK))) {
                server.page(body, status)
                expected(category) { runBlocking { harness.extract() } }
            }
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/login?next=fixture").build())
            expected(ErrorCategory.LOGIN_REQUIRED) { runBlocking { harness.extract() } }
            assertEquals(5, server.requestCount)
        }
    }
    @Test fun extractorReturnsCandidatesAndEngineCanValidateAnAlternativeAfter403() = runBlocking {
        MockWebServer().use { server ->
            server.start(); val harness = Harness(server)
            server.page(fixture("video-structured-synthetic.html"), cookie = true)
            val media = harness.extract().media
            assertEquals(1, server.requestCount)
            server.takeRequest()
            assertTrue(media.streams.size > 3)
            assertEquals(mapOf("tt_chain_token" to "fixture-only"), media.requestContext.cookies)
            val parsedExtractor = object : MediaExtractor {
                override val platform = Platform.TIKTOK
                override fun supports(url: HttpUrl) = true
                override suspend fun extract(url: HttpUrl, context: ExtractionContext) = ExtractionResult.Success(media)
            }
            server.media(403); server.media()
            val engine = ExtractionEngine(listOf(parsedExtractor), ExtractionHttpClient(harness.client), validateTopN = 2)
            val result = engine.extract(url.toString())
            assertTrue(result is ExtractionResult.Success)
            assertEquals(media.streams.size - 1, (result as ExtractionResult.Success).media.streams.size)
            assertEquals(3, server.requestCount)
            repeat(2) {
                val request = server.takeRequest()
                assertEquals("bytes=0-1023", request.headers["Range"])
                assertEquals("tt_chain_token=fixture-only", request.headers["Cookie"])
                assertEquals(TiktokExtractor.REFERER, request.headers["Referer"])
            }
        }
    }

    @Test fun firstPartySessionJarIsIndependentOfExportedMediaCookies() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.TIKTOK)
            server.page("page", cookie = true)
            session.execute(Request.Builder().url(server.url("/page")).build()).close()
            server.takeRequest()
            val exported = RequestContext(cookies = mapOf("tt_chain_token" to "fixture-only"))
            server.media()
            val result = MediaValidator().validate(MediaStream(server.url("/media"), StreamKind.PROGRESSIVE), exported, session)
            assertTrue(result.ok)
            assertEquals(setOf("tt_chain_token"), exported.cookies.keys)
            val sentNames = server.takeRequest().headers["Cookie"].orEmpty().split(';')
                .map { it.trim().substringBefore('=') }.toSet()
            // OkHttp still applies cookies matching its own first-party destination. This
            // is distinct from exporting cookies through RequestContext to other domains.
            assertEquals(setOf("tt_chain_token", "ttwid", "msToken", "tt_csrf_token"), sentNames)
        }
    }

}

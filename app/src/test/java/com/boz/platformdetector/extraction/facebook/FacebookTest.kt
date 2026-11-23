package com.boz.platformdetector.extraction.facebook

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ExtractionEngine
import com.boz.platformdetector.extraction.ExtractionException
import com.boz.platformdetector.extraction.ExtractionHttpClient
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.StreamKind
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.EventListener
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class FacebookTest {
    private val id = "10155529876156509"
    private val page = "https://www.facebook.com/reel/$id".toHttpUrl()
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/fixtures/facebook/$name")).readText()
    private fun parse(html: String, status: Int = 200) = FacebookPayload.parse(html, id, page, status)
    private fun script(json: String) = "<script type=\"application/json\" data-sjs>$json</script>"

    @Test fun parsesAllUrlFormsAndNormalizesHosts() {
        val forms = listOf("/reel/$id", "/watch/?v=$id", "/cnn/videos/$id")
        for (host in listOf("facebook.com", "www.facebook.com", "m.facebook.com", "web.facebook.com")) {
            for (path in forms) {
                val parsed = checkNotNull(FacebookUrls.parse("https://$host$path".toHttpUrl()))
                assertEquals(id, parsed.id)
                assertEquals("www.facebook.com", parsed.url.host)
            }
            for (path in listOf("/share/r/AbCd_123", "/share/v/AbCd-456")) {
                assertNull(checkNotNull(FacebookUrls.parse("https://$host$path".toHttpUrl())).id)
            }
        }
        assertNull(checkNotNull(FacebookUrls.parse("https://fb.watch/AbC_123/".toHttpUrl())).id)
        assertEquals("v=$id", FacebookUrls.parse("https://m.facebook.com/watch/?v=$id&tracking=x#fragment".toHttpUrl())?.url?.encodedQuery)
        assertFalse(FacebookExtractor().supports("https://facebook.com/profile".toHttpUrl()))
        listOf("https://facebook.com.evil.test/reel/$id", "https://evil.facebook.com/reel/$id",
            "https://facebook.com/reel/abc", "https://facebook.com/watch/?v=abc", "https://fb.watch/",
            "https://facebook.com/share/p/token", "https://user:password@facebook.com/reel/$id")
            .forEach { assertNull(FacebookUrls.parse(it.toHttpUrl())) }
    }

    @Test fun syntheticLegacyPayloadMapsProgressiveAndDash() {
        val media = parse(fixture("public-reel.html"))
        assertEquals(id, media.contentId)
        assertEquals("Fixture Publisher", media.creator)
        assertEquals(44.181, media.durationSeconds!!, 0.001)
        assertEquals("video.example.net", media.thumbnailUrl!!.host)
        assertEquals("/media-1.jpg", media.thumbnailUrl!!.encodedPath)
        val progressive = media.streams.filter { it.kind == StreamKind.PROGRESSIVE }
        assertEquals(setOf("HD", "SD"), progressive.map { it.qualityLabel }.toSet())
        assertEquals(1080, progressive.first { it.qualityLabel == "HD" }.height)
        assertEquals(1, media.streams.count { it.kind == StreamKind.DASH_MANIFEST })
        assertEquals(4, media.streams.count { it.kind == StreamKind.VIDEO_ONLY })
        assertEquals(1, media.streams.count { it.kind == StreamKind.AUDIO_ONLY })
        val video = media.streams.first { it.kind == StreamKind.VIDEO_ONLY && it.height == 1080 }
        assertEquals(1_872_083L, video.bitrate)
        assertTrue(video.codec!!.startsWith("vp09"))
        assertEquals(29.97, video.fps!!, 0.001)
        assertEquals(2_147_483_647_000L, media.expiresAt)
    }

    @Test fun matchesTargetAcrossFragmentsAndExcludesRelatedVideos() {
        val media = parse(fixture("multiple-videos.html"))
        assertEquals(id, media.contentId)
        assertEquals(8, media.streams.size)
        assertTrue(media.streams.all { it.url.host == "video.example.net" })
        val nested = script("""{"id":"$id","__typename":"Video","related":{"id":"999","__typename":"Video","browser_native_hd_url":"https://related.example.net/video.mp4"}}""")
        assertCategory(ErrorCategory.NO_USABLE_STREAMS) { parse(nested) }
        assertCategory(ErrorCategory.ID_MISMATCH) { parse(script("""{"id":"999","videoDeliveryLegacyFields":{"browser_native_hd_url":"https://related.example.net/video.mp4"}}""")) }
    }

    @Test fun mapsTargetMetadataAndOldPublicSsrEquivalent() {
        val media = parse(script("""{"videoId":"$id","title":{"text":"Public title"},"owner":{"name":"CNN"},"creation_story":{"message":{"text":"Public caption"}},"playable_duration":4.5,"image":{"uri":"https://video.example.net/thumb.jpg"},"playable_url_quality_hd":"https://video.example.net/hd.mp4","playable_url":"https://video.example.net/sd.mp4"}"""))
        assertEquals("Public title", media.title)
        assertEquals("Public caption", media.caption)
        assertEquals("CNN", media.creator)
        assertEquals(4.5, media.durationSeconds!!, 0.0)
        assertEquals(2, media.streams.size)
    }

    @Test fun handlesHtmlAndJsonEscapedManifestsAndRelativeBases() {
        val xml = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet mimeType="video/mp4" codecs="avc1" frameRate="30"><Representation bandwidth="1234" width="640" height="360"><BaseURL>/video.mp4?oe=7FFFFFFF&amp;test=1</BaseURL></Representation></AdaptationSet></Period></MPD>"""
        val variants = listOf(xml, xml.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"),
            xml.replace("<", "\\u003C").replace(">", "\\u003E").replace("\"", "\\\""))
        for (variant in variants) {
            val encoded = JsonPrimitive(variant).toString()
            val media = parse(script("""{"id":"$id","dash_manifest_xml_string":$encoded}"""))
            assertEquals(2, media.streams.size)
            val video = media.streams.single { it.kind == StreamKind.VIDEO_ONLY }
            assertEquals("1", video.url.queryParameter("test"))
            assertEquals(360, video.height)
            assertEquals(1234L, video.bitrate)
        }
        val templated = xml.replace("<BaseURL>", "<SegmentTemplate media=\"segment-\$Number\$.m4s\"/><BaseURL>")
        assertEquals(1, FacebookDash.streams(templated, page, false).size)
        assertTrue(FacebookDash.streams("<!DOCTYPE MPD [<!ENTITY x SYSTEM 'file:///unread'>]><MPD>&x;</MPD>", page, false).isEmpty())
        assertTrue(FacebookDash.streams("<MPD><broken>", page, false).isEmpty())
    }

    @Test fun failuresAreTypedWithoutGenericLoginFalsePositives() {
        assertCategory(ErrorCategory.CONTENT_UNAVAILABLE) { parse("<h1>This content isn&#39;t available</h1>") }
        assertCategory(ErrorCategory.LOGIN_REQUIRED) { parse("<form id=\"login_form\" action=\"/login/\"></form>") }
        assertCategory(ErrorCategory.BOT_CHECK) { parse("<form action=\"/checkpoint/\"></form>", 403) }
        assertCategory(ErrorCategory.RATE_LIMITED) { parse("retry later", 429) }
        assertCategory(ErrorCategory.CONTENT_UNAVAILABLE) { parse("forbidden", 403) }
        assertCategory(ErrorCategory.NO_USABLE_STREAMS) { parse(script("""{"id":"$id","__typename":"Video"}""")) }
        assertCategory(ErrorCategory.PARSE_DRIFT) { parse(script("{broken}")) }
        assertCategory(ErrorCategory.PARSE_DRIFT) { parse(script("[".repeat(90) + "0" + "]".repeat(90))) }
        assertEquals(8, parse(fixture("public-reel.html") + "<script>const captcha = true; const login = '/login/';</script>").streams.size)
    }

    @Test fun parsesHexExpirySafely() {
        assertEquals(2_147_483_647_000L, facebookExpiry("https://video.example.net/v?oe=7fffffff".toHttpUrl()))
        for (suffix in listOf("", "?oe=invalid", "?oe=FFFFFFFFFFFFFFFF", "?oe=0", "?oe=7FFFFFFFFFFFFFFF")) {
            assertNull(facebookExpiry("https://video.example.net/v$suffix".toHttpUrl()))
        }
    }

    @Test fun shareAndWatchRedirectsUseCoreResolverAndNavigationHeaders() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (form in listOf("https://facebook.com/share/r/token", "https://facebook.com/share/v/token", "https://fb.watch/token")) {
                server.enqueue(redirect("/intermediate"))
                server.enqueue(redirect(page.toString()))
                server.enqueue(response(fixture("public-reel.html")))
                val result = engine(server).extract(form) as ExtractionResult.Success
                assertEquals(2, result.diagnostics.redirectCount)
                assertEquals(3, result.diagnostics.requestCount)
                repeat(3) {
                    val request = server.takeRequest()
                    assertEquals("navigate", request.headers["Sec-Fetch-Mode"])
                    assertEquals("document", request.headers["Sec-Fetch-Dest"])
                }
            }
        }
    }

    private fun reelShell(target: String = id) = script("""{"define":[["LSD",[],{"token":"anonymous-test-token"}]],"expectedPreloaders":[{"queryID":"12345","variables":{"root_video_id":"$target"}}]}""")

    @Test fun anonymousReelQueryUsesOnlyPageSuppliedMatchingIdentity() {
        val query = checkNotNull(FacebookReelQuery.request(reelShell(), id, page))
        assertEquals("https://www.facebook.com/api/graphql/", query.url.toString())
        assertEquals("POST", query.method)
        assertEquals("anonymous-test-token", query.header("X-FB-LSD"))
        val form = query.body as okhttp3.FormBody
        assertEquals("doc_id", form.name(3))
        assertEquals("12345", form.value(3))
        assertTrue(form.value(4).contains(id))
        assertNull(FacebookReelQuery.request(reelShell("999"), id, page))
        assertNull(FacebookReelQuery.request(reelShell().replace("LSD", "Other"), id, page))
        assertNull(FacebookReelQuery.request(script("[".repeat(90) + "0" + "]".repeat(90)), id, page))
    }

    @Test fun reelShellFetchesOneQueryAndKeepsEmbeddedPayloadBehavior() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response(reelShell()))
            server.enqueue(response("""{"data":{"video":{"id":"$id","browser_native_sd_url":"https://video.example.net/final.mp4"}}}
{"extensions":{"is_final":true}}"""))
            val result = engine(server).extract(page.toString()) as ExtractionResult.Success
            assertEquals(id, result.media.contentId)
            assertEquals(1, result.media.streams.size)
            assertEquals("reel-query", result.diagnostics.extras["payloadSource"])
            assertEquals(2, result.diagnostics.requestCount)
            server.takeRequest()
            val query = server.takeRequest()
            assertEquals("/api/graphql/", query.url.encodedPath)
            assertEquals("POST", query.method)
            assertEquals("anonymous-test-token", query.headers["X-FB-LSD"])
        }
    }

    @Test fun unavailableReelAndMalformedQueryResponsesAreTyped() = runBlocking {
        for ((body, category) in listOf(
            """{"data":{"video":null}}""" to ErrorCategory.CONTENT_UNAVAILABLE,
            "not json" to ErrorCategory.PARSE_DRIFT,
            """{"data":{"video":{"id":"999","__typename":"Video","browser_native_sd_url":"https://video.example.net/other.mp4"}}}""" to ErrorCategory.ID_MISMATCH)) {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(response(reelShell()))
                server.enqueue(response(body))
                val result = engine(server).extract(page.toString()) as ExtractionResult.Failure
                assertEquals(category, result.error.category)
                assertEquals(2, result.diagnostics.requestCount)
            }
        }
    }

    @Test fun queryHttpFailureStopsWithoutTryingAnotherDocument() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response(reelShell()))
            server.enqueue(response("rate limited").newBuilder().code(429).build())
            val result = engine(server).extract(page.toString()) as ExtractionResult.Failure
            assertEquals(ErrorCategory.RATE_LIMITED, result.error.category)
            assertEquals(429, result.error.httpStatus)
            assertEquals(2, result.diagnostics.requestCount)
        }
    }

    @Test fun alternateDocumentCanSupplyTheMatchingReelQuery() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response("<html></html>"))
            server.enqueue(response(reelShell()))
            server.enqueue(response("""for (;;);{"data":{"video":{"video_id":"$id","browser_native_sd_url":"https://video.example.net/final.mp4"}}}"""))
            val result = engine(server).extract(page.toString()) as ExtractionResult.Success
            assertEquals(id, result.media.contentId)
            assertEquals("reel-query", result.diagnostics.extras["payloadSource"])
            assertEquals(3, result.diagnostics.requestCount)
            assertEquals("/reel/$id", server.takeRequest().target)
            assertEquals("/watch/?v=$id", server.takeRequest().target)
            assertEquals("/api/graphql/", server.takeRequest().target)
        }
    }

    @Test fun redirectLoginLoopLimitAndUnresolvedShortLinkAreTyped() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            suspend fun expect(category: ErrorCategory, url: String = "https://fb.watch/token") {
                val result = engine(server).extract(url) as ExtractionResult.Failure
                assertEquals(category, result.error.category)
            }
            server.enqueue(redirect("https://www.facebook.com/login/?next=reel"))
            server.enqueue(response("login"))
            expect(ErrorCategory.LOGIN_REQUIRED)
            server.enqueue(redirect("https://fb.watch/token"))
            expect(ErrorCategory.REDIRECT_FAILURE)
            repeat(6) { server.enqueue(redirect("/hop-$it")) }
            expect(ErrorCategory.REDIRECT_FAILURE)
            server.enqueue(response("no canonical numeric ID"))
            expect(ErrorCategory.REDIRECT_FAILURE)
            server.enqueue(redirect("https://facebook.com/reel/999"))
            server.enqueue(response(""))
            expect(ErrorCategory.ID_MISMATCH, page.toString())
        }
    }

    @Test fun progressiveValidationUsesMediaContextAndBoundedCoreRangeProbe() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response(fixture("public-reel.html")))
            val bytes = byteArrayOf(0, 0, 0, 16) + "ftypisom0000".toByteArray()
            server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Type", "video/mp4")
                .addHeader("Content-Range", "bytes 0-15/100000").body(Buffer().write(bytes)).build())
            val result = engine(server, validate = true).extract(page.toString()) as ExtractionResult.Success
            assertEquals(StreamKind.PROGRESSIVE, result.media.streams.first().kind)
            assertEquals(2, result.diagnostics.requestCount)
            server.takeRequest()
            val probe = server.takeRequest()
            assertEquals("bytes=0-1023", probe.headers["Range"])
            assertEquals(result.media.requestContext.headers["User-Agent"], probe.headers["User-Agent"])
            assertNull(probe.headers["Sec-Fetch-Mode"])
        }
    }

    @Test fun missingReelPayloadFallsBackToWatchForTheResolvedVideo() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(redirect(page.toString()))
            server.enqueue(response("<html><title>Facebook</title></html>"))
            server.enqueue(response(fixture("public-reel.html")))
            val result = engine(server).extract("https://www.facebook.com/share/r/token/") as ExtractionResult.Success
            assertEquals(id, result.media.contentId)
            assertEquals("/share/r/token/", server.takeRequest().target)
            assertEquals("/reel/$id", server.takeRequest().target)
            assertEquals("/watch/?v=$id", server.takeRequest().target)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun alternatePageCannotRedirectToAnotherVideo() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(redirect(page.toString()))
            server.enqueue(response("<html></html>"))
            server.enqueue(redirect("https://www.facebook.com/reel/999/"))
            server.enqueue(response(fixture("public-reel.html")))
            val result = engine(server).extract("https://www.facebook.com/share/r/token/") as ExtractionResult.Failure
            assertEquals(ErrorCategory.ID_MISMATCH, result.error.category)
        }
    }

    @Test fun parsesSnakeCaseVideoIdentityWithoutAcceptingRelatedVideos() {
        val media = parse(script("""{"video_id":"$id","browser_native_sd_url":"https://video.example.net/video.mp4"}"""))
        assertEquals(id, media.contentId)
        assertEquals(1, media.streams.size)
        assertCategory(ErrorCategory.ID_MISMATCH) {
            parse(script("""{"video_id":"999","browser_native_sd_url":"https://video.example.net/related.mp4"}"""))
        }
    }

    @Test fun cancellationClosesAThrottledFacebookBodyPromptly() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response(fixture("public-reel.html")).newBuilder()
                .throttleBody(1, 2, TimeUnit.SECONDS).build())
            val startedReading = CountDownLatch(1)
            val client = OkHttpClient.Builder().eventListener(object : EventListener() {
                override fun responseBodyStart(call: Call) { startedReading.countDown() }
            }).addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(server.url("/reel/$id")).build())
            }.build()
            val engine = ExtractionEngine(listOf(FacebookExtractor()), ExtractionHttpClient(client))
            val task = async { engine.extract(page.toString()) }
            assertTrue(withContext(Dispatchers.IO) { startedReading.await(2, TimeUnit.SECONDS) })
            delay(100)
            val started = System.nanoTime()
            withTimeout(1200) { task.cancelAndJoin() }
            assertTrue(task.isCancelled)
            assertTrue("Cancellation must interrupt blocked body IO", (System.nanoTime() - started) / 1_000_000 < 1200)
        }
    }

    @Test fun overallTimeoutAlsoInterruptsTheFacebookBodyRead() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(response(fixture("public-reel.html")).newBuilder().bodyDelay(2, TimeUnit.SECONDS).build())
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(server.url("/reel/$id")).build())
            }.build()
            val started = System.nanoTime()
            val result = ExtractionEngine(listOf(FacebookExtractor()), ExtractionHttpClient(client), timeoutMs = 250)
                .extract(page.toString()) as ExtractionResult.Failure
            assertEquals(ErrorCategory.TIMEOUT, result.error.category)
            assertTrue("Timeout must interrupt blocked body IO", (System.nanoTime() - started) / 1_000_000 < 1200)
        }
    }

    private fun engine(server: MockWebServer, validate: Boolean = false): ExtractionEngine {
        val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).addInterceptor { chain ->
            val original = chain.request()
            val path = original.url.encodedPath + (original.url.encodedQuery?.let { "?$it" } ?: "")
            chain.proceed(original.newBuilder().url(server.url(path)).build())
        }.build()
        return ExtractionEngine(listOf(FacebookExtractor()), http = ExtractionHttpClient(client), validateTopN = if (validate) 1 else 0)
    }

    private fun redirect(location: String) = MockResponse.Builder().code(302).addHeader("Location", location).build()
    private fun response(html: String) = MockResponse.Builder().body(html).build()
    private fun assertCategory(category: ErrorCategory, block: () -> Unit) {
        try { block(); fail("Expected $category") }
        catch (exception: ExtractionException) { assertEquals(category, exception.error.category) }
    }
}

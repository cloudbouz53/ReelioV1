package com.boz.platformdetector.extraction.instagram

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ExtractionEngine
import com.boz.platformdetector.extraction.ExtractionHttpClient
import com.boz.platformdetector.extraction.ExtractionResult
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class InstagramExtractorTest {
    private val input = "https://instagr.am/nasa/reels/DeTUk4sDSp-/?igsh=discard"

    @Test fun requestsCanonicalDocumentWithCoreProfileAndRecordsDiagnostics() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body(fixture()).build())
            val result = engine(server).extract(input) as ExtractionResult.Success
            val request = server.takeRequest()
            assertEquals("/reel/DeTUk4sDSp-/", request.target)
            assertEquals("navigate", request.headers["Sec-Fetch-Mode"])
            assertEquals("document", request.headers["Sec-Fetch-Dest"])
            assertTrue(request.headers["Accept"]!!.contains("text/html"))
            assertFalse(request.headers["User-Agent"]!!.contains("Googlebot"))
            assertNull(request.headers["Authorization"])
            assertNull(request.headers["Cookie"])
            assertEquals(1, result.diagnostics.requestCount)
            assertEquals("ssr-json", result.diagnostics.strategy)
            assertNull(result.media.title)
            assertTrue(result.media.caption!!.startsWith("SYNTHETIC:"))
            assertEquals(43.766666, result.media.durationSeconds!!, 0.000001)
            assertEquals("cdn.example.test", result.media.thumbnailUrl!!.host)
            assertEquals("true", result.diagnostics.extras["targetMatched"])
            assertEquals("ssr-json", result.diagnostics.extras["payloadSource"])
            assertEquals(11, result.diagnostics.streamCount)
            assertTrue(result.diagnostics.parseMs >= 0)
            assertEquals(0L, result.diagnostics.challengeMs)
            assertFalse(result.diagnostics.toString().contains("oe="))
        }
    }

    @Test fun stopsAtLoginChallengeOffsiteAndLoopRedirectsWithoutFetchingThem() = runBlocking {
        for ((location, category) in mapOf("/accounts/login/?next=removed" to ErrorCategory.LOGIN_REQUIRED,
            "/challenge/" to ErrorCategory.CHALLENGE_REQUIRED, "https://evil.example.test/" to ErrorCategory.REDIRECT_FAILURE,
            "/reel/DeTUk4sDSp-/" to ErrorCategory.REDIRECT_FAILURE)) {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse.Builder().code(302).addHeader("Location", location).build())
                val result = engine(server).extract(input) as ExtractionResult.Failure
                assertEquals(category, result.error.category)
                assertEquals(1, result.diagnostics.requestCount)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun followsBoundedInstagramRedirectsAndRetainsRequestedTarget() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/p/DeTUk4sDSp-/").build())
            server.enqueue(MockResponse.Builder().body(fixture()).build())
            val result = engine(server).extract(input) as ExtractionResult.Success
            assertEquals("DeTUk4sDSp-", result.media.contentId)
            assertEquals(2, result.diagnostics.requestCount)
            assertEquals(1, result.diagnostics.redirectCount)
        }
        MockWebServer().use { server ->
            server.start()
            repeat(5) { index -> server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/p/redirect$index/").build()) }
            val result = engine(server).extract(input) as ExtractionResult.Failure
            assertEquals(ErrorCategory.REDIRECT_FAILURE, result.error.category)
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun httpFailuresAndOversizedPagesAreTypedAndInvalidUrlsNeverRequest() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val engine = engine(server)
            val invalid = engine.extract("https://instagram.com/p/invalid.code/") as ExtractionResult.Failure
            assertEquals(ErrorCategory.INVALID_URL, invalid.error.category)
            assertEquals(0, server.requestCount)
            for ((status, category) in mapOf(404 to ErrorCategory.CONTENT_NOT_FOUND, 429 to ErrorCategory.RATE_LIMITED)) {
                server.enqueue(MockResponse.Builder().code(status).body("blocked").build())
                val result = engine.extract(input) as ExtractionResult.Failure
                assertEquals(category, result.error.category)
                assertEquals(status, result.error.httpStatus)
                assertEquals(1, result.diagnostics.requestCount)
            }
            server.enqueue(MockResponse.Builder().body(" ".repeat(4_194_305)).build())
            val oversized = engine.extract(input) as ExtractionResult.Failure
            assertEquals(ErrorCategory.PARSE_DRIFT, oversized.error.category)
            assertEquals("page-too-large", oversized.error.detail)
        }
    }

    @Test fun cancellationRemainsAttachedDuringHtmlRead() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body(fixture()).bodyDelay(2, TimeUnit.SECONDS).build())
            val task = async { engine(server).extract(input) }
            delay(100)
            task.cancelAndJoin()
            assertTrue(task.isCancelled)
        }
    }

    private fun engine(server: MockWebServer): ExtractionEngine {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val local = server.url(chain.request().url.encodedPath)
            chain.proceed(chain.request().newBuilder().url(local).build())
        }.build()
        return ExtractionEngine(listOf(InstagramExtractor()), http = ExtractionHttpClient(client))
    }

    private fun fixture(): String = requireNotNull(javaClass.getResource("/fixtures/instagram/reel.html")).readText()
}

package com.boz.platformdetector.extraction.facebook.post

import com.boz.platformdetector.extraction.*
import com.boz.platformdetector.extraction.facebook.FacebookExtractor
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class FacebookPostExtractorTest {
    @Test fun postUrlReturnsImageViaEngine() = runBlocking {
        MockWebServer().use { server ->
            server.start(); server.enqueue(MockResponse.Builder().body(FacebookPostParserTest().fixture("post-single-photo")).build())
            val result = engine(server).extract("https://facebook.com/science/posts/123456789") as ExtractionResult.Success
            assertEquals(ContentType.IMAGE, result.media.contentType)
            assertEquals("facebook-post-story", result.diagnostics.strategy)
            assertEquals("true", result.diagnostics.extras["targetMatched"])
            val request = server.takeRequest()
            assertEquals("navigate", request.headers["Sec-Fetch-Mode"])
            assertNull(request.headers["Cookie"])
        }
    }
    @Test fun shareLinkRedirectingToVideoDelegatesToVideoFlow() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "https://www.facebook.com/reel/10155529876156509").build())
            server.enqueue(MockResponse.Builder().body("<script data-sjs>" + "[".repeat(90) + "</script>").build())
            server.enqueue(MockResponse.Builder().body(video()).build())
            val result = engine(server).extract("https://facebook.com/share/p/token") as ExtractionResult.Success
            assertEquals(ContentType.VIDEO, result.media.contentType)
            assertEquals("10155529876156509", result.media.contentId)
            assertEquals(3, result.diagnostics.requestCount)
        }
    }
    @Test fun videoAttachmentDelegatesWithVideoIdNotPostId() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val html = """<script data-sjs>{"data":{"node_v2":{"__typename":"Story","post_id":"123456789","attachments":[{"styles":{"attachment":{"media":{"__typename":"Video","id":"10155529876156509"}}}}]}}}</script>"""
            server.enqueue(MockResponse.Builder().body(html).build()); server.enqueue(MockResponse.Builder().body(video()).build())
            val result = engine(server).extract("https://facebook.com/science/posts/123456789") as ExtractionResult.Success
            assertEquals(ContentType.VIDEO, result.media.contentType)
            server.takeRequest()
            assertEquals("/watch/?v=10155529876156509", server.takeRequest().target)
        }
    }
    @Test fun failuresRemainTyped() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for ((response, category) in listOf(MockResponse.Builder().code(429).body("wait").build() to ErrorCategory.RATE_LIMITED,
                MockResponse.Builder().body("<form action='/checkpoint/'></form>").build() to ErrorCategory.BOT_CHECK)) {
                server.enqueue(response)
                val result = engine(server).extract("https://facebook.com/science/posts/123456789") as ExtractionResult.Failure
                assertEquals(category, result.error.category)
            }
        }
    }
    internal fun engine(server: MockWebServer) = ExtractionEngine(listOf(FacebookExtractor()), ExtractionHttpClient(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
            chain.proceed(request.newBuilder().url(server.url(path)).build())
        }.build()))
    private fun video() = requireNotNull(javaClass.getResource("/fixtures/facebook/public-reel.html")).readText()
}

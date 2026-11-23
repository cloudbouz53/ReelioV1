package com.boz.platformdetector.extraction.facebook.post

import com.boz.platformdetector.extraction.*
import com.boz.platformdetector.extraction.facebook.*
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class FacebookVideoRegressionTest {
    private val url = "https://www.facebook.com/reel/10155529876156509".toHttpUrl()
    @Test fun existingFixturesProduceIdenticalUnifiedMediaAndNeverUsePostReader() = runBlocking {
        for (name in listOf("public-reel.html", "multiple-videos.html")) MockWebServer().use { server ->
            server.start()
            val html = requireNotNull(javaClass.getResource("/fixtures/facebook/$name")).readText()
            // A nonmatching Story is ignored by the video parser; dispatching to the Post reader would fail.
            val poison = """<script data-sjs>{"data":{"node_v2":{"__typename":"Story","post_id":"999","message":{"text":"Unrelated post"}}}}</script>"""
            server.enqueue(MockResponse.Builder().body(poison + html).build())
            val http = ExtractionHttpClient(okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(server.url(url.encodedPath)).build())
            }.build())
            val actual = (FacebookExtractor().extract(url, ExtractionContext(http.session(Platform.FACEBOOK), DiagnosticsRecorder(Platform.FACEBOOK))) as ExtractionResult.Success).media
            val expected = FacebookPayload.parse(html, "10155529876156509", url,
                requestContext = RequestContext(mapOf("User-Agent" to FacebookExtractor.USER_AGENT)))
            assertEquals(expected.copy(extractedAt = 0, requestContext = actual.requestContext), actual.copy(extractedAt = 0))
            assertEquals(expected.requestContext.headers, actual.requestContext.headers)
            assertEquals(expected.requestContext.cookies, actual.requestContext.cookies)
            assertEquals("facebook-ssr", actual.strategy)
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun videoPathStillFailsAtSixMiB() = runBlocking {
        MockWebServer().use { server ->
            server.start(); server.enqueue(MockResponse.Builder().body(" ".repeat(6 * 1024 * 1024 + 1)).build())
            val result = FacebookPostExtractorTest().engine(server).extract(url.toString()) as ExtractionResult.Failure
            assertEquals(ErrorCategory.PARSE_DRIFT, result.error.category); assertEquals("page-limit", result.error.detail)
        }
    }
}

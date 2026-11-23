package com.boz.platformdetector.download

import com.boz.platformdetector.extraction.*
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cookie
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class DownloadTransportTest {
    private fun partial(body: String, start: Long, end: Long, total: Long?) = MockResponse.Builder().code(206)
        .addHeader("Content-Range", "bytes $start-$end/${total ?: "*"}").body(body).build()
    private fun temp() = File.createTempFile("download-test", ".bin")

    @Test fun rangePlanningStopsExactlyAtTotal() {
        assertEquals(ByteSlice(0, 10), RangeChunks.next(0, 25, 10))
        assertEquals(ByteSlice(20, 5), RangeChunks.next(20, 25, 10))
        assertEquals(10L * 1024 * 1024, RangeChunks.next(0).length)
    }

    @Test fun sequentialChunksForwardHeadersAndSessionCookies() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.TIKTOK)
            session.addCookie(server.url("/"), Cookie.Builder().name("jar").value("fixture").hostOnlyDomain(server.hostName).build())
            server.enqueue(partial("abcd", 0, 3, 10))
            server.enqueue(partial("efgh", 4, 7, 10))
            server.enqueue(partial("ij", 8, 9, 10))
            val file = temp()
            try {
                val progress = mutableListOf<Pair<Long, Long?>>()
                DownloadTransport(session, 4).download(server.url("/media"), RequestContext(mapOf(
                    "User-Agent" to "fixture-agent", "Referer" to "https://example.com/")), RangePolicy.HEADER, file) { done, total -> progress += done to total }
                assertEquals("abcdefghij", file.readText())
                assertEquals(10L to 10L, progress.last())
                listOf("bytes=0-3", "bytes=4-7", "bytes=8-9").forEach { range ->
                    val request = server.takeRequest(2, TimeUnit.SECONDS)!!
                    assertEquals(range, request.headers["Range"])
                    assertEquals("jar=fixture", request.headers["Cookie"])
                    assertEquals("fixture-agent", request.headers["User-Agent"])
                    assertEquals("https://example.com/", request.headers["Referer"])
                }
            } finally { file.delete() }
        }
    }

    @Test fun ignoredFirstRangeStreamsTheBodyOnce() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body("abcdefghij").build())
            val file = temp()
            try {
                DownloadTransport(ExtractionHttpClient().session(Platform.YOUTUBE), 4)
                    .download(server.url("/media"), RequestContext(), RangePolicy.UNKNOWN, file)
                assertEquals("abcdefghij", file.readText())
                assertEquals(1, server.requestCount)
            } finally { file.delete() }
        }
    }

    @Test fun unknownTotalEndsOnShortChunkWithoutDuplicateBytes() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(partial("abcd", 0, 3, null))
            server.enqueue(partial("efgh", 4, 7, null))
            server.enqueue(partial("ij", 8, 9, null))
            val file = temp()
            try {
                val totals = mutableListOf<Long?>()
                DownloadTransport(ExtractionHttpClient().session(Platform.YOUTUBE), 4)
                    .download(server.url("/media"), RequestContext(), RangePolicy.HEADER, file) { _, total -> totals += total }
                assertEquals("abcdefghij", file.readText())
                assertTrue(totals.all { it == null })
                assertEquals(3, server.requestCount)
                listOf("bytes=0-3", "bytes=4-7", "bytes=8-11").forEach { assertEquals(it, server.takeRequest().headers["Range"]) }
            } finally { file.delete() }
        }
    }

    @Test fun unknownTotalEndsOn416ExactlyAtEof() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(partial("abcd", 0, 3, null))
            server.enqueue(partial("efgh", 4, 7, null))
            server.enqueue(MockResponse.Builder().code(416).addHeader("Content-Range", "bytes */8").body("error").build())
            val file = temp()
            try {
                DownloadTransport(ExtractionHttpClient().session(Platform.YOUTUBE), 4)
                    .download(server.url("/media"), RequestContext(), RangePolicy.UNKNOWN, file)
                assertEquals("abcdefgh", file.readText())
                assertEquals(3, server.requestCount)
            } finally { file.delete() }
        }
    }

    @Test fun unknownTotalDoesNotTreatNonEof416AsSuccess() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(partial("abcd", 0, 3, null))
            server.enqueue(MockResponse.Builder().code(416).addHeader("Content-Range", "bytes */10").build())
            val file = temp()
            try {
                val failure = assertThrows(DownloadFailure::class.java) { runBlocking {
                    DownloadTransport(ExtractionHttpClient().session(Platform.YOUTUBE), 4)
                        .download(server.url("/media"), RequestContext(), RangePolicy.HEADER, file)
                } }
                assertEquals("HTTP_416", failure.code)
            } finally { file.delete() }
        }
    }

    @Test fun ignoredLaterRangeReplacesOldBytesWithoutDuplication() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(partial("abcd", 0, 3, 10))
            server.enqueue(MockResponse.Builder().body("abcdefghij").build())
            val file = temp()
            try {
                DownloadTransport(ExtractionHttpClient().session(Platform.YOUTUBE), 4)
                    .download(server.url("/media"), RequestContext(), RangePolicy.UNKNOWN, file)
                assertEquals("abcdefghij", file.readText())
                assertEquals(2, server.requestCount)
            } finally { file.delete() }
        }
    }

    @Test fun noneNeverSendsRangeEvenIfContextContainsIt() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body("data").build())
            val file = temp()
            try {
                DownloadTransport(ExtractionHttpClient().session(Platform.FACEBOOK))
                    .download(server.url("/"), RequestContext(mapOf("Range" to "bytes=0-5")), RangePolicy.NONE, file)
                assertNull(server.takeRequest().headers["Range"])
            } finally { file.delete() }
        }
    }

    @Test fun sameSiteRedirectKeepsExplicitCredentialsAcrossSubdomains() = redirectCredentials(sameSite = true)

    @Test fun crossSiteRedirectDropsExplicitCredentialsAndKeepsDestinationJar() = redirectCredentials(sameSite = false)

    private fun redirectCredentials(sameSite: Boolean) = runBlocking {
        MockWebServer().use { origin -> MockWebServer().use { target ->
            origin.start()
            target.start()
            val originUrl = origin.url("/start").newBuilder().host("media.example.com").build()
            val targetUrl = target.url("/final").newBuilder().host(if (sameSite) "cdn.example.com" else "cdn.example.net").build()
            origin.enqueue(MockResponse.Builder().code(302).addHeader("Location", targetUrl).build())
            target.enqueue(MockResponse.Builder().body("media").build())
            val client = OkHttpClient.Builder().dns { listOf(InetAddress.getByName("127.0.0.1")) }.build()
            val session = ExtractionHttpClient(client).session(Platform.TIKTOK)
            session.addCookie(targetUrl, Cookie.Builder().name("destination").value("fixture").hostOnlyDomain(targetUrl.host).build())
            if (sameSite) session.addCookie(targetUrl, Cookie.Builder().name("explicit").value("stale")
                .hostOnlyDomain(targetUrl.host).build())
            val file = temp()
            try {
                DownloadTransport(session).download(originUrl, RequestContext(mapOf(
                    "Authorization" to "Bearer fixture", "Proxy-Authorization" to "Basic fixture",
                    "User-Agent" to "fixture-agent", "Referer" to "https://example.com/"),
                    mapOf("explicit" to "fixture")), RangePolicy.UNKNOWN, file)
                val first = origin.takeRequest()
                assertEquals("explicit=fixture", first.headers["Cookie"])
                assertEquals("Bearer fixture", first.headers["Authorization"])
                val redirected = target.takeRequest()
                assertEquals(if (sameSite) "Bearer fixture" else null, redirected.headers["Authorization"])
                assertEquals(if (sameSite) "Basic fixture" else null, redirected.headers["Proxy-Authorization"])
                assertEquals(if (sameSite) "destination=fixture; explicit=fixture" else "destination=fixture", redirected.headers["Cookie"])
                assertEquals("fixture-agent", redirected.headers["User-Agent"])
                assertEquals("https://example.com/", redirected.headers["Referer"])
                assertEquals("media", file.readText())
            } finally { file.delete() }
        } }
    }

    @Test fun segmentByteRangeCanBeSlicedFromIgnored200() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            repeat(2) { server.enqueue(MockResponse.Builder().body("0123456789").build()) }
            val file = temp()
            try {
                DownloadTransport(ExtractionHttpClient().session(Platform.INSTAGRAM)).segments(listOf(
                    SegmentResource(server.url("/media"), ByteSlice(2, 3)), SegmentResource(server.url("/media"), ByteSlice(7, 2))),
                    RequestContext(mapOf("User-Agent" to "fixture-agent"), mapOf("fixture" to "cookie")), file) { _, _ -> }
                assertEquals("23478", file.readText())
                repeat(2) {
                    val request = server.takeRequest()
                    assertEquals("fixture-agent", request.headers["User-Agent"])
                    assertEquals("fixture=cookie", request.headers["Cookie"])
                }
            } finally { file.delete() }
        }
    }
}

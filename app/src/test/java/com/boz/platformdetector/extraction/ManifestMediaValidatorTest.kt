package com.boz.platformdetector.extraction

import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ManifestMediaValidatorTest {
    private fun mp4(box: String = "ftyp") = byteArrayOf(0, 0, 0, 16) + box.toByteArray() + ByteArray(8)
    private fun playlist(text: String, type: String = "application/vnd.apple.mpegurl") =
        MockResponse.Builder().addHeader("Content-Type", type).body(text).build()
    private fun media(bytes: ByteArray = mp4(), offset: Long = 0, type: String = "video/mp4") =
        MockResponse.Builder().code(206).addHeader("Content-Type", type)
            .addHeader("Content-Range", "bytes $offset-${offset + bytes.size - 1}/100000")
            .body(Buffer().write(bytes)).build()
    private suspend fun validate(server: MockWebServer, kind: StreamKind = StreamKind.HLS) =
        MediaValidator().validate(MediaStream(server.url("/manifest"), kind), RequestContext(),
            ExtractionHttpClient().session(Platform.YOUTUBE))

    @Test fun masterToFirstVariantToMapRequiresActualInitBytesAndPreservesContext() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(playlist("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nfirst.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2000\nsecond.m3u8"))
            server.enqueue(playlist("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4?fixture=private\"\n#EXTINF:3,\nsegment.m4s"))
            server.enqueue(media())
            val context = RequestContext(mapOf("User-Agent" to "fixture-agent", "Referer" to "https://example.com/",
                "Authorization" to "Bearer fixture"), mapOf("sid" to "fixture"))
            val result = MediaValidator().validate(MediaStream(server.url("/manifest"), StreamKind.HLS), context,
                ExtractionHttpClient().session(Platform.YOUTUBE))
            assertTrue(result.toString(), result.ok)
            assertEquals(2, result.manifestHops)
            assertEquals(listOf(200, 200), result.manifestStatuses)
            assertEquals(206, result.status)
            assertEquals(16, result.bytesRead)
            assertEquals("video/mp4", result.contentType)
            assertEquals("ftyp", result.mediaMagic)
            assertEquals(3, server.requestCount)
            for ((index, target) in listOf("/manifest", "/first.m3u8", "/init.mp4?fixture=private").withIndex()) {
                val request = server.takeRequest()
                assertEquals(target, request.target)
                assertEquals(if (index == 2) "bytes=0-1023" else null, request.headers["Range"])
                assertEquals("fixture-agent", request.headers["User-Agent"])
                assertEquals("https://example.com/", request.headers["Referer"])
                assertEquals("Bearer fixture", request.headers["Authorization"])
                assertEquals("sid=fixture", request.headers["Cookie"])
            }
            assertFalse(result.toString().contains("private"))
        }
    }

    @Test fun mediaPlaylistProbesTheFirstTsSegment() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(playlist("#EXTM3U\n#EXTINF:5,\nfirst.ts\n#EXTINF:5,\nsecond.ts"))
            val bytes = ByteArray(1024).apply { for (index in indices step 188) this[index] = 0x47 }
            server.enqueue(media(bytes, type = "video/mp2t"))
            val result = validate(server)
            assertTrue(result.toString(), result.ok)
            assertEquals("mpeg-ts", result.mediaMagic)
            assertEquals(1024, result.bytesRead)
            assertEquals(1, result.manifestHops)
            server.takeRequest()
            assertEquals("/first.ts", server.takeRequest().target)
        }
    }

    @Test fun mapByteRangeUsesItsOffsetAndBoundsLengthAndChecksContentRange() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (length in listOf(16, 4096)) {
                server.enqueue(playlist("#EXTM3U\n#EXT-X-MAP:URI=\"all.mp4\",BYTERANGE=\"$length@512\"\n#EXTINF:5,\nall.mp4"))
                server.enqueue(media(offset = 512))
                val result = validate(server)
                assertTrue(result.toString(), result.ok)
                server.takeRequest()
                assertEquals("bytes=512-${512 + minOf(length, 1024) - 1}", server.takeRequest().headers["Range"])
            }
            server.enqueue(playlist("#EXTM3U\n#EXT-X-MAP:URI=\"all.mp4\",BYTERANGE=\"16@512\""))
            server.enqueue(media(offset = 0))
            assertEquals("inconsistent Content-Range", validate(server).failureReason)
        }
    }

    @Test fun remoteDashResolvesStandaloneRepresentationInheritance() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(playlist("""<MPD><BaseURL>/root/</BaseURL><Period><BaseURL>period/</BaseURL><AdaptationSet><BaseURL>video/</BaseURL><Representation><BaseURL>file.mp4</BaseURL></Representation></AdaptationSet></Period></MPD>""", "video/vnd.mpeg.dash.mpd"))
            server.enqueue(media())
            val result = validate(server, StreamKind.DASH_MANIFEST)
            assertTrue(result.toString(), result.ok)
            assertEquals(listOf(200), result.manifestStatuses)
            assertEquals("ftyp", result.mediaMagic)
            server.takeRequest()
            assertEquals("/root/period/video/file.mp4", server.takeRequest().target)
        }
    }

    @Test fun dashInitializationSupportsOnlyLiteralOrRepresentationScopedSubstitutions() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val prefix = """<MPD><BaseURL>/root/</BaseURL><Period><AdaptationSet>"""
            val suffix = """<Representation id="v1" bandwidth="1000"/></AdaptationSet></Period></MPD>"""
            for (tag in listOf(
                "<SegmentTemplate initialization=\"init-\$RepresentationID\$-\$Bandwidth\$.mp4\" media=\"\$Number\$.m4s\"/>",
                "<SegmentList><Initialization sourceURL=\"init-v1-1000.mp4\" range=\"100-115\"/></SegmentList>",
            )) {
                server.enqueue(playlist(prefix + tag + suffix, "application/dash+xml"))
                server.enqueue(media(offset = if ("SegmentList" in tag) 100 else 0))
                val result = validate(server, StreamKind.DASH_MANIFEST)
                assertTrue(result.toString(), result.ok)
                server.takeRequest()
                val request = server.takeRequest()
                assertEquals("/root/init-v1-1000.mp4", request.target)
                assertEquals(if ("SegmentList" in tag) "bytes=100-115" else "bytes=0-1023", request.headers["Range"])
            }
            for (tag in listOf("<SegmentTemplate media=\"\$Number\$.m4s\"/>",
                "<SegmentTemplate initialization=\"init-\$Number\$.mp4\"/>",
                "<SegmentTemplate initialization=\"init-\$Time\$.mp4\"/>")) {
                val before = server.requestCount
                server.enqueue(playlist(prefix + tag + suffix, "application/dash+xml"))
                val result = validate(server, StreamKind.DASH_MANIFEST)
                assertFalse(result.ok)
                assertEquals(ValidationManifestFailure.UNSUPPORTED_TEMPLATE, result.manifestFailure)
                assertEquals(before + 1, server.requestCount)
            }
        }
    }

    @Test fun declaredAndChunkedOversizePlaylistsAreTypedFailures() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (chunked in listOf(false, true)) {
                val bytes = "#EXTM3U\n".toByteArray() + ByteArray(262_144)
                val builder = MockResponse.Builder().addHeader("Content-Type", "application/vnd.apple.mpegurl")
                server.enqueue(if (chunked) builder.chunkedBody(Buffer().write(bytes), 8192).build()
                    else builder.body(Buffer().write(bytes)).build())
                val result = validate(server)
                assertFalse(result.ok)
                assertEquals(ValidationManifestFailure.PLAYLIST_TOO_LARGE, result.manifestFailure)
                assertEquals(0, result.bytesRead)
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun missingVariantsSegmentsAndInvalidRangesNeverPassOnPlaylistText() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for ((text, failure) in listOf(
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1" to ValidationManifestFailure.NO_VARIANT,
                "#EXTM3U\n#EXT-X-ENDLIST" to ValidationManifestFailure.NO_SEGMENT,
                "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"bad\"" to ValidationManifestFailure.INVALID_BYTE_RANGE,
                "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"0@0\"" to ValidationManifestFailure.INVALID_BYTE_RANGE,
            )) {
                server.enqueue(playlist(text))
                val result = validate(server)
                assertFalse(result.ok)
                assertEquals(failure, result.manifestFailure)
                assertEquals(0, result.bytesRead)
            }
        }
    }

    @Test fun redirectsConsumeTheSharedThreeRequestBudget() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/master").build())
            server.enqueue(playlist("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nvariant.m3u8"))
            server.enqueue(playlist("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\""))
            val result = validate(server)
            assertFalse(result.ok)
            assertEquals(ValidationManifestFailure.REQUEST_LIMIT, result.manifestFailure)
            assertEquals(3, server.requestCount)
            assertEquals(1, result.redirectCount)
            assertEquals(listOf(302, 200, 200), result.manifestStatuses)
        }
    }

    @Test fun manifestResourceHopsDropCrossDomainExplicitCredentials() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val original = server.url("/manifest").newBuilder().host("a.example.com").build()
            val destination = original.newBuilder().host("other.net").encodedPath("/init.mp4").build()
            server.enqueue(playlist("#EXTM3U\n#EXT-X-MAP:URI=\"$destination\""))
            server.enqueue(media())
            val client = OkHttpClient.Builder().dns { listOf(InetAddress.getByName("127.0.0.1")) }.build()
            val result = MediaValidator().validate(MediaStream(original, StreamKind.HLS),
                RequestContext(mapOf("Authorization" to "Bearer fixture", "User-Agent" to "fixture"), mapOf("sid" to "fixture")),
                ExtractionHttpClient(client).session(Platform.YOUTUBE))
            assertTrue(result.ok)
            assertEquals("sid=fixture", server.takeRequest().headers["Cookie"])
            val next = server.takeRequest()
            assertNull(next.headers["Cookie"])
            assertNull(next.headers["Authorization"])
            assertEquals("fixture", next.headers["User-Agent"])
        }
    }

    @Test fun fragmentedMp4BoxesPassButPlaylistTextAndShortTsDoNotCountAsMedia() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val session = ExtractionHttpClient().session(Platform.YOUTUBE)
            for (box in listOf("ftyp", "styp", "moof", "sidx")) {
                server.enqueue(media(mp4(box)))
                val result = MediaValidator().validate(MediaStream(server.url("/media"), StreamKind.VIDEO_ONLY), RequestContext(), session)
                assertTrue(result.ok)
                assertEquals(box, result.mediaMagic)
            }
            for (bytes in listOf("#EXTM3U\n".toByteArray(), "<MPD/>".toByteArray(), byteArrayOf(0x47, 0, 0, 0))) {
                server.enqueue(media(bytes))
                assertFalse(MediaValidator().validate(MediaStream(server.url("/media"), StreamKind.VIDEO_ONLY), RequestContext(), session).ok)
            }
        }
    }

    @Test fun cancellationRemainsAttachedWhileReadingTheResolvedMediaResource() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(playlist("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\""))
            server.enqueue(media().newBuilder().bodyDelay(2, TimeUnit.SECONDS).build())
            val task = async { validate(server) }
            withContext(Dispatchers.IO) { repeat(2) { assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)) } }
            withTimeout(1200) { task.cancelAndJoin() }
            assertTrue(task.isCancelled)
        }
    }
}

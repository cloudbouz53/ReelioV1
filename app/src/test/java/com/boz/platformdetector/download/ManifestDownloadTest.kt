package com.boz.platformdetector.download

import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.RequestContext
import com.boz.platformdetector.extraction.StreamKind
import com.boz.platformdetector.extraction.ExtractionHttpClient
import com.boz.platformdetector.extraction.Platform
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Cookie
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class ManifestDownloadTest {
    private val base = "https://example.com/path/list.m3u8".toHttpUrl()

    @Test fun hlsInitAndExplicitAndImplicitByteRanges() {
        val plan = HlsDownloadPlan.segments("""
            #EXTM3U
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="20@0"
            #EXT-X-BYTERANGE:30@20
            track.mp4
            #EXT-X-BYTERANGE:40
            track.mp4
            #EXT-X-ENDLIST
        """.trimIndent(), base)
        assertEquals(3, plan.size)
        assertEquals("/path/init.mp4", plan[0].url.encodedPath)
        assertEquals(ByteSlice(0, 20), plan[0].slice)
        assertEquals(ByteSlice(20, 30), plan[1].slice)
        assertEquals(ByteSlice(50, 40), plan[2].slice)
    }

    @Test fun encryptionIsRejectedBeforeFetchingAnything() {
        listOf("#EXT-X-KEY:METHOD=AES-128,URI=\"key\"", "#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"key\"").forEach { key ->
            val error = assertThrows(DownloadFailure::class.java) {
                HlsDownloadPlan.segments("#EXTM3U\n$key\nsegment.ts\n#EXT-X-ENDLIST", base)
            }
            assertEquals("ENCRYPTED_HLS", error.code)
        }
        assertEquals(1, HlsDownloadPlan.segments("#EXTM3U\n#EXT-X-KEY:METHOD=NONE\nsegment.ts\n#EXT-X-ENDLIST", base).size)
    }

    @Test fun implicitRangeRequiresSamePreviousResourceAndLiveFails() {
        assertEquals("INVALID_RANGE", assertThrows(DownloadFailure::class.java) {
            HlsDownloadPlan.segments("#EXTM3U\n#EXT-X-BYTERANGE:4\nx.mp4\n#EXT-X-ENDLIST", base)
        }.code)
        assertEquals("HLS_LIVE_UNSUPPORTED", assertThrows(DownloadFailure::class.java) {
            HlsDownloadPlan.segments("#EXTM3U\na.ts", base)
        }.code)
        assertEquals("SEGMENT_LIMIT", assertThrows(DownloadFailure::class.java) {
            HlsDownloadPlan.segments("#EXTM3U\n" + "a.ts\n".repeat(10_001) + "#EXT-X-ENDLIST", base)
        }.code)
    }

    @Test fun bestHlsVariantUsesMatchingSeparateAudioRendition() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body("""
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",DEFAULT=YES,URI="audio.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="a"
                low.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=5000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="a"
                high.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=9000,RESOLUTION=3840x2160,CODECS="av01.0.12M,mp4a.40.2",AUDIO="a"
                av1.m3u8
            """.trimIndent()).build())
            server.enqueue(MockResponse.Builder().body("#EXTM3U\n#EXT-X-MAP:URI=\"vinit.mp4\"\nv.m4s\n#EXT-X-ENDLIST").build())
            server.enqueue(MockResponse.Builder().body("#EXTM3U\n#EXT-X-MAP:URI=\"ainit.mp4\"\na.m4s\n#EXT-X-ENDLIST").build())
            val expanded = HlsDownloader(DownloadTransport(ExtractionHttpClient().session(Platform.YOUTUBE)), 29)
                .expand(MediaStream(server.url("/master.m3u8"), StreamKind.HLS), RequestContext(mapOf("User-Agent" to "fixture-agent")))
            val choice = DownloadSelection.chooseSources(expanded, 29)!!
            assertEquals(1080, choice.height)
            assertNotNull(choice.audio)
            assertSame(expanded[0].family, expanded[1].family)
            assertEquals(server.url("/master.m3u8"), expanded[0].credentialOrigin)
            assertEquals(listOf("/master.m3u8", "/high.m3u8", "/audio.m3u8"), (0..2).map {
                val request = server.takeRequest()
                assertEquals("fixture-agent", request.headers["User-Agent"])
                request.url.encodedPath
            })
            assertEquals("/vinit.mp4", expanded.first().resources!!.first().url.encodedPath)
        }
    }

    @Test fun dashReusesStandaloneRepresentationsAndPlansSegmentList() {
        val xml = """
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period>
            <AdaptationSet mimeType="video/mp4" codecs="avc1.640028"><Representation id="v" height="1080"><BaseURL>video.mp4</BaseURL></Representation></AdaptationSet>
            <AdaptationSet mimeType="audio/mp4" codecs="mp4a.40.2"><Representation id="a"><SegmentList><Initialization sourceURL="audio.mp4" range="0-19"/><SegmentURL media="audio.mp4" mediaRange="20-99"/></SegmentList></Representation></AdaptationSet>
            </Period></MPD>
        """.trimIndent()
        val expanded = DashDownloadPlan.expand(xml, base, MediaStream(base, StreamKind.DASH_MANIFEST))
        assertEquals(2, expanded.size)
        assertNull(expanded[0].resources)
        assertEquals("/path/video.mp4", expanded[0].stream.url.encodedPath)
        assertEquals(ByteSlice(20, 80), expanded[1].resources!![1].slice)
        assertNotNull(DownloadSelection.chooseSources(expanded, 29)!!.audio)
        assertSame(expanded[0].family, expanded[1].family)
        assertNotSame(expanded[0].family, DashDownloadPlan.expand(xml, base, MediaStream(base, StreamKind.DASH_MANIFEST))[0].family)
    }

    @Test fun dashFiniteTemplateProducesInitAndEveryTimelineSegment() {
        val dollar = '$'
        val xml = """
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet mimeType="video/mp4" codecs="avc1">
            <SegmentTemplate initialization="init-${dollar}RepresentationID$dollar.mp4" media="seg-${dollar}Number%03d$dollar-${dollar}Time$dollar.m4s"><SegmentTimeline><S t="0" d="100" r="2"/></SegmentTimeline></SegmentTemplate>
            <Representation id="v" height="720"/></AdaptationSet></Period></MPD>
        """.trimIndent()
        val resources = DashDownloadPlan.expand(xml, base, MediaStream(base, StreamKind.DASH_MANIFEST)).single().resources!!
        assertEquals(listOf("/path/init-v.mp4", "/path/seg-001-0.m4s", "/path/seg-002-100.m4s", "/path/seg-003-200.m4s"), resources.map { it.url.encodedPath })
    }

    @Test fun optionalManifestNetworkFailuresKeepExistingUsableChoices() = runBlocking {
        val progressive = TrackSource(MediaStream(base, StreamKind.PROGRESSIVE, mimeType = "video/mp4"))
        val sources = mutableListOf(progressive)
        val optional = OptionalManifests()
        for (failure in listOf(IOException("fixture"), InterruptedIOException("fixture timeout"))) {
            sources += optional.expand { throw failure }
            assertEquals("NETWORK_FAILED", optional.error!!.code)
            assertSame(progressive, DownloadSelection.chooseSources(sources, 29)!!.videoSource)
        }
        sources += optional.expand { throw IllegalArgumentException("fixture") }
        assertEquals("DOWNLOAD_FAILED", optional.error!!.code)
        assertSame(progressive, DownloadSelection.chooseSources(sources, 29)!!.videoSource)
    }

    @Test fun optionalManifestCancellationPropagates() {
        val optional = OptionalManifests()
        assertThrows(CancellationException::class.java) { runBlocking {
            optional.expand { throw CancellationException("fixture") }
        } }
        assertNull(optional.error)
    }

    @Test fun hlsChildrenKeepSameSiteCredentialsAndScopeCrossSitePlaylistsInitAndSegments() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            fun url(host: String, path: String) = server.url(path).newBuilder().host(host).build()
            val master = url("media.example.com", "/master.m3u8")
            val video = url("cdn.example.net", "/video.m3u8")
            val audio = url("audio.example.com", "/audio.m3u8")
            val init = url("cdn.example.net", "/init.mp4")
            val videoSegment = url("media.example.com", "/video.m4s")
            val audioSegment = url("cdn.example.net", "/audio.m4s")
            server.enqueue(MockResponse.Builder().body("""
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",DEFAULT=YES,URI="$audio"
                #EXT-X-STREAM-INF:BANDWIDTH=5000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="a"
                $video
            """.trimIndent()).build())
            server.enqueue(MockResponse.Builder().body("#EXTM3U\n#EXT-X-MAP:URI=\"$init\"\n$videoSegment\n#EXT-X-ENDLIST").build())
            server.enqueue(MockResponse.Builder().body("#EXTM3U\n$audioSegment\n#EXT-X-ENDLIST").build())
            repeat(3) { server.enqueue(MockResponse.Builder().body("media").build()) }
            val client = OkHttpClient.Builder().dns { listOf(InetAddress.getByName("127.0.0.1")) }.build()
            val session = ExtractionHttpClient(client).session(Platform.YOUTUBE)
            session.addCookie(video, Cookie.Builder().name("destination").value("fixture").hostOnlyDomain(video.host).build())
            val transport = DownloadTransport(session)
            val context = RequestContext(mapOf("Authorization" to "Bearer fixture", "User-Agent" to "fixture-agent", "Referer" to "https://example.com/"), mapOf("explicit" to "fixture"))
            val sources = HlsDownloader(transport, 29).expand(MediaStream(master, StreamKind.HLS), context)
            val file = File.createTempFile("manifest-test", ".bin")
            try {
                sources.forEach { source -> transport.segments(source.resources!!, context, file, source.credentialOrigin) { _, _ -> } }
                val requests = (0 until 6).map { server.takeRequest() }
                requests.forEach { request ->
                    val sameSite = request.url.host.endsWith("example.com")
                    assertEquals(if (sameSite) "Bearer fixture" else null, request.headers["Authorization"])
                    assertEquals(if (sameSite) "explicit=fixture" else "destination=fixture", request.headers["Cookie"])
                    assertEquals("fixture-agent", request.headers["User-Agent"])
                    assertEquals("https://example.com/", request.headers["Referer"])
                }
                assertEquals(listOf(master, video, audio, init, videoSegment, audioSegment), requests.map { it.url })
            } finally { file.delete() }
        }
    }

    @Test fun dashChildRequestsUseOriginalManifestCredentialScope() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val origin = server.url("/manifest.mpd").newBuilder().host("media.example.com").build()
            val child = server.url("/track.mp4").newBuilder().host("cdn.example.net").build()
            val xml = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet mimeType="video/mp4" codecs="avc1"><Representation><BaseURL>$child</BaseURL><SegmentList><Initialization range="0-3"/><SegmentURL mediaRange="4-7"/></SegmentList></Representation></AdaptationSet></Period></MPD>"""
            val source = DashDownloadPlan.expand(xml, origin, MediaStream(origin, StreamKind.DASH_MANIFEST)).single()
            assertEquals(origin, source.credentialOrigin)
            server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Range", "bytes 0-3/*").body("init").build())
            server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Range", "bytes 4-7/*").body("data").build())
            val client = OkHttpClient.Builder().dns { listOf(InetAddress.getByName("127.0.0.1")) }.build()
            val file = File.createTempFile("manifest-test", ".bin")
            try {
                DownloadTransport(ExtractionHttpClient(client).session(Platform.FACEBOOK)).segments(source.resources!!,
                    RequestContext(mapOf("Authorization" to "Bearer fixture", "User-Agent" to "fixture-agent"), mapOf("explicit" to "fixture")),
                    file, source.credentialOrigin) { _, _ -> }
                assertEquals("initdata", file.readText())
                repeat(2) {
                    val request = server.takeRequest()
                    assertNull(request.headers["Cookie"])
                    assertNull(request.headers["Authorization"])
                    assertEquals("fixture-agent", request.headers["User-Agent"])
                }
            } finally { file.delete() }
        }
    }
}

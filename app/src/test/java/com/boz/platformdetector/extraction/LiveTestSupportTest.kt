package com.boz.platformdetector.extraction

import com.boz.platformdetector.extraction.live.runColdWarm
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Exercises the live helper with injected extractors and loopback fixtures only. */
class LiveTestSupportTest {
    private var originalLive: String? = null
    private var originalMetricsDirectory: String? = null
    private lateinit var directory: File

    @Before fun configureLocalFixtures() {
        originalLive = System.getProperty("live")
        originalMetricsDirectory = System.getProperty("extraction.liveMetricsDir")
        val parent = File(originalMetricsDirectory ?: "build/live-metrics")
        check(parent.isDirectory || parent.mkdirs())
        directory = Files.createTempDirectory(parent.toPath(), "core-fix1-").toFile()
        System.setProperty("live", "true")
        System.setProperty("extraction.liveMetricsDir", directory.absolutePath)
    }

    @After fun restoreProperties() {
        for ((key, value) in mapOf("live" to originalLive, "extraction.liveMetricsDir" to originalMetricsDirectory)) {
            if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        }
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private fun engine(block: suspend (ExtractionContext) -> ExtractionResult): ExtractionEngine = ExtractionEngine(
        listOf(object : MediaExtractor {
            override val platform = Platform.YOUTUBE
            override fun supports(url: HttpUrl) = true
            override suspend fun extract(url: HttpUrl, context: ExtractionContext) = block(context)
        }),
    )

    private fun metrics(): List<JsonObject> = File(directory, "youtube.jsonl").readLines()
        .map { Json.parseToJsonElement(it).jsonObject }

    @Test fun metricsIncludeSafeExtrasAndValidatedStreamMetadata() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val mp4 = byteArrayOf(0, 0, 0, 16, 102, 116, 121, 112, 105, 115, 111, 109, 0, 0, 0, 0)
            repeat(2) {
                server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Range", "bytes 0-15/10000").body(Buffer().write(mp4)).build())
            }
            val engine = engine { context ->
                context.recorder.extra("clientsTried", "VISIONOS WEB")
                context.recorder.extra("directFormats", "2")
                context.recorder.extra("visitorData", "secret-visitor")
                ExtractionResult.Success(UnifiedMedia(Platform.YOUTUBE, "fixture", ContentType.VIDEO,
                    streams = listOf(MediaStream(server.url("/media?signed=private-signature"), StreamKind.PROGRESSIVE)),
                    requestContext = RequestContext(mapOf("Authorization" to "Bearer private-auth"), mapOf("sid" to "cookie-secret"))))
            }
            runColdWarm(engine, "https://youtube.com/fixture", Platform.YOUTUBE)
            val lines = metrics()
            assertEquals(listOf("cold", "warm"), lines.map { it.getValue("run").jsonPrimitive.content })
            for (line in lines) {
                assertEquals("PROGRESSIVE", line.getValue("kind").jsonPrimitive.content)
                assertEquals("video/mp4", line.getValue("contentType").jsonPrimitive.content)
                assertEquals("true", line.getValue("validationOk").jsonPrimitive.content)
                assertEquals("16", line.getValue("bytesRead").jsonPrimitive.content)
                assertEquals("ftyp", line.getValue("mediaMagic").jsonPrimitive.content)
                assertEquals("0", line.getValue("manifestHops").jsonPrimitive.content)
                assertEquals("[]", line.getValue("manifestStatuses").toString())
                val extras = line.getValue("extras").jsonObject
                assertEquals("VISIONOS WEB", extras.getValue("clientsTried").jsonPrimitive.content)
                assertEquals("2", extras.getValue("directFormats").jsonPrimitive.content)
                assertFalse(extras.containsKey("visitorData"))
                for (secret in listOf("private-signature", "private-auth", "cookie-secret", "secret-visitor")) {
                    assertFalse(line.toString().contains(secret))
                }
            }
        }
    }

    @Test fun failedRunAssertionsIdentifyEachCategoryAndHttpStatus() = runBlocking {
        var calls = 0
        val engine = engine {
            calls++
            val error = if (calls == 1) ErrorMapper.http(403).copy(category = ErrorCategory.BOT_CHECK)
                else ErrorMapper.http(429)
            ExtractionResult.Failure(error)
        }
        try {
            runColdWarm(engine, "https://youtube.com/fixture", Platform.YOUTUBE)
            fail("Expected classified assertion")
        } catch (failure: AssertionError) {
            assertTrue(failure.message.orEmpty().contains("cold=BOT_CHECK(403)"))
            assertTrue(failure.message.orEmpty().contains("warm=RATE_LIMITED(429)"))
        }
        assertEquals(2, metrics().size)
    }

    @Test fun manifestMetricsSeparatePlaylistStatusesFromFinalMediaProof() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            repeat(2) {
                server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .body("#EXTM3U\n#EXT-X-MAP:URI=\"/init.mp4?fixture=private-signature\"").build())
                server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Type", "video/mp4")
                    .addHeader("Content-Range", "bytes 0-15/10000")
                    .body(Buffer().write(byteArrayOf(0, 0, 0, 16) + "ftyp".toByteArray() + ByteArray(8))).build())
            }
            runColdWarm(engine {
                ExtractionResult.Success(UnifiedMedia(Platform.YOUTUBE, "fixture", ContentType.VIDEO,
                    streams = listOf(MediaStream(server.url("/playlist"), StreamKind.HLS))))
            }, "https://youtube.com/fixture", Platform.YOUTUBE)
            for (line in metrics()) {
                assertEquals("[200]", line.getValue("manifestStatuses").toString())
                assertEquals("1", line.getValue("manifestHops").jsonPrimitive.content)
                assertEquals("206", line.getValue("validationStatus").jsonPrimitive.content)
                assertEquals("ftyp", line.getValue("mediaMagic").jsonPrimitive.content)
                assertEquals("16", line.getValue("bytesRead").jsonPrimitive.content)
                assertEquals("video/mp4", line.getValue("contentType").jsonPrimitive.content)
                assertFalse(line.toString().contains("private-signature"))
            }
        }
    }

    @Test fun validationFailureAssertionsIdentifyEachRunAndStatus() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            repeat(2) { server.enqueue(MockResponse.Builder().code(403).build()) }
            val engine = engine {
                ExtractionResult.Success(UnifiedMedia(Platform.YOUTUBE, "fixture", ContentType.VIDEO,
                    streams = listOf(MediaStream(server.url("/blocked"), StreamKind.PROGRESSIVE))))
            }
            try {
                runColdWarm(engine, "https://youtube.com/fixture", Platform.YOUTUBE)
                fail("Expected validation assertion")
            } catch (failure: AssertionError) {
                assertTrue(failure.message.orEmpty().contains("cold=MEDIA_VALIDATION_FAILED(403)"))
                assertTrue(failure.message.orEmpty().contains("warm=MEDIA_VALIDATION_FAILED(403)"))
            }
            assertEquals(2, metrics().size)
            for (row in metrics()) {
                assertEquals("MEDIA_VALIDATION_FAILED", row.getValue("failureCategory").jsonPrimitive.content)
                assertEquals("unexpected HTTP status", row.getValue("failureDetail").jsonPrimitive.content)
                assertEquals("403", row.getValue("validationStatus").jsonPrimitive.content)
            }
        }
    }
}

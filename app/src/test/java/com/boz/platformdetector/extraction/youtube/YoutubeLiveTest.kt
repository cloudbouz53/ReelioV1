package com.boz.platformdetector.extraction.youtube

import com.boz.platformdetector.extraction.*
import com.boz.platformdetector.extraction.live.assumeLive
import com.boz.platformdetector.extraction.live.liveProperty
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubeLiveTest {
    companion object {
        const val DEFAULT_URL = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
        const val DEFAULT_SHORTS_URL = "https://www.youtube.com/shorts/lRjM15NwCs8"
    }

    @Test fun publicVideoAndShortsColdWarm() = runBlocking {
        assumeLive()
        val failures = mutableListOf<String>()
        val urls = listOf(liveProperty("youtube.url", DEFAULT_URL)!!,
            liveProperty("youtube.shorts.url", DEFAULT_SHORTS_URL)!!)
        for ((case, input) in urls.withIndex()) {
            val http = ExtractionHttpClient()
            val extractor = YoutubeExtractor()
            val engine = ExtractionEngine(listOf(extractor), http)
            coldWarm(engine, http, input, case, failures)
            delay(1_200)
        }
        assertTrue(failures.joinToString(", "), failures.isEmpty())
    }

    /** Uses LiveTestSupport gating/properties and its metrics location/schema, adding probe bytes/itag.
     * Unlike its top-manifest-only helper, require actual media bytes from the core-ranked direct
     * candidate. HLS/DASH are separately covered by offline fixtures; no manifest traversal here.
     */
    private suspend fun coldWarm(engine: ExtractionEngine, http: ExtractionHttpClient, input: String,
        case: Int, failures: MutableList<String>) {
        for (temperature in listOf("cold", "warm")) {
            // Respect the live budget between flows; measure the production flow without delays
            // injected between its visitor bootstrap and player request (ATLAS fix1 allowance).
            delay(1_200)
            val result = engine.extract(input)
            val media = (result as? ExtractionResult.Success)?.media
            val diagnostics = when (result) {
                is ExtractionResult.Success -> result.diagnostics
                is ExtractionResult.Failure -> result.diagnostics
            }
            val stream = media?.let {
                StreamSelector.rank(it.streams.filter { s -> s.kind in setOf(StreamKind.PROGRESSIVE,
                    StreamKind.VIDEO_ONLY, StreamKind.AUDIO_ONLY) }).firstOrNull()
            }
            val validation = if (stream != null) {
                delay(1_200)
                MediaValidator().validate(stream, media.requestContext, http.session(Platform.YOUTUBE))
            } else null
            val category = (result as? ExtractionResult.Failure)?.error?.category
                ?: if (validation?.ok != true) ErrorCategory.MEDIA_VALIDATION_FAILED else null
            if (category != null) failures += "case$case-$temperature=$category"
            val row = buildJsonObject {
                put("platform", "YOUTUBE"); put("case", case); put("run", temperature)
                put("timingMode", "unpaced")
                put("timestamp", System.currentTimeMillis()); put("success", result is ExtractionResult.Success)
                put("requestCount", diagnostics.requestCount); put("redirectCount", diagnostics.redirectCount)
                put("extractionMs", diagnostics.extractionMs); put("parseMs", diagnostics.parseMs)
                put("challengeMs", diagnostics.challengeMs); put("jsMs", diagnostics.jsMs)
                put("streamCount", diagnostics.streamCount); put("validationMs", validation?.durationMs ?: 0)
                put("validationOk", validation?.ok ?: false); put("bytesRead", validation?.bytesRead ?: 0)
                validation?.status?.let { put("validationStatus", it) }
                validation?.contentType?.let { put("contentType", it) }
                stream?.let { put("kind", it.kind.name); it.url.queryParameter("itag")?.let { tag -> put("itag", tag) } }
                category?.let { put("failureCategory", it.name) }
                put("extras", buildJsonObject { diagnostics.extras.forEach { (key, value) -> put(key, value) } })
            }
            val directory = File(System.getProperty("extraction.liveMetricsDir") ?: "build/live-metrics")
            check(directory.isDirectory || directory.mkdirs())
            File(directory, "youtube.jsonl").appendText("$row\n")
            println("youtube-live $row")
            // No blind retries: one designed cold run and one designed warm run per public URL.
        }
    }
}

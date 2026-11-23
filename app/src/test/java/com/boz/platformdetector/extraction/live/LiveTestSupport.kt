package com.boz.platformdetector.extraction.live

import com.boz.platformdetector.extraction.ExtractionEngine
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.Platform
import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

/** Live tests must call this even when launched outside Gradle. Never call live URLs before it. */
fun assumeLive() { assumeTrue("Enable with -Plive=true", System.getProperty("live") == "true") }

/** Read forwarded -Plive.<key> values, or the supplied default. */
fun liveProperty(key: String, default: String? = null): String? = System.getProperty("live.$key", default)

/** Run sequential cold/warm extracts on the same engine; probe the top stream and append one
 * credential-free JSON line for each run to app/build/live-metrics/<platform>.jsonl.
 * The Gradle task supplies the absolute metrics directory, independent of JVM working directory.
 */
suspend fun runColdWarm(engine: ExtractionEngine, input: String, platform: Platform): List<ExtractionResult> {
    assumeLive()
    val results = mutableListOf<ExtractionResult>()
    val runSummaries = mutableListOf<String>()
    var probesOk = true
    for (temperature in listOf("cold", "warm")) {
        val result = engine.extract(input)
        val probe = (result as? ExtractionResult.Success)?.let { engine.validateTopStream(it.media) }
        val selectedStream = (result as? ExtractionResult.Success)?.media?.streams?.firstOrNull()
        if (result is ExtractionResult.Success && result.media.streams.isNotEmpty()) probesOk = probesOk && probe?.ok == true
        val failure = (result as? ExtractionResult.Failure)?.error
        runSummaries += when {
            failure != null -> "$temperature=${failure.category}(${failure.httpStatus ?: "unknown"}) detail=${failure.detail ?: "none"}"
            selectedStream != null && probe?.ok != true -> "$temperature=MEDIA_VALIDATION_FAILED(${probe?.status ?: "unknown"}) detail=${probe?.failureReason ?: "none"}"
            else -> "$temperature=SUCCESS"
        }
        val diagnostics = when (result) {
            is ExtractionResult.Success -> result.diagnostics
            is ExtractionResult.Failure -> result.diagnostics
        }
        val json = buildJsonObject {
            put("platform", platform.name)
            put("run", temperature)
            put("timestamp", System.currentTimeMillis())
            put("success", result is ExtractionResult.Success)
            put("requestCount", diagnostics.requestCount)
            put("redirectCount", diagnostics.redirectCount)
            put("extractionMs", diagnostics.extractionMs)
            put("parseMs", diagnostics.parseMs)
            put("challengeMs", diagnostics.challengeMs)
            put("jsMs", diagnostics.jsMs)
            put("streamCount", diagnostics.streamCount)
            put("validationMs", probe?.durationMs ?: 0L)
            put("validationOk", probe?.ok ?: false)
            if (probe != null) {
                put("bytesRead", probe.bytesRead)
                put("manifestHops", probe.manifestHops)
                put("manifestStatuses", buildJsonArray { probe.manifestStatuses.forEach { add(it) } })
                probe.mediaMagic?.let { put("mediaMagic", it) }
                selectedStream?.let { put("kind", it.kind.name) }
                probe.contentType?.let { put("contentType", it) }
            }
            (probe?.status ?: failure?.httpStatus)?.let { put("validationStatus", it) }
            diagnostics.failureCategory?.let { put("failureCategory", it.name) }
            val detail = failure?.detail ?: probe?.failureReason
            detail?.let { put("failureDetail", it) }
            if (selectedStream != null && probe?.ok != true) put("failureCategory", "MEDIA_VALIDATION_FAILED")
            put("extras", buildJsonObject {
                diagnostics.extras.forEach { (key, value) -> put(key, value) }
            })
            // No URLs, request contexts, captions, content IDs, or arbitrary extras in metrics.
        }
        val directory = File(System.getProperty("extraction.liveMetricsDir") ?: "build/live-metrics")
        synchronized(LiveMetricsLock) {
            check(directory.isDirectory || directory.mkdirs()) { "Cannot create live metrics directory" }
            File(directory, "${platform.name.lowercase()}.jsonl").appendText("$json\n")
        }
        results += result
    }
    val summary = runSummaries.joinToString(", ")
    assertTrue("Both runs must extract media: $summary", results.all { it is ExtractionResult.Success })
    assertTrue("Top streams must pass validation: $summary", probesOk)
    return results
}

private object LiveMetricsLock

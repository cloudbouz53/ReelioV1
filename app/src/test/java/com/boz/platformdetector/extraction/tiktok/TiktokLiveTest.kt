package com.boz.platformdetector.extraction.tiktok

import com.boz.platformdetector.extraction.*
import com.boz.platformdetector.extraction.live.assumeLive
import com.boz.platformdetector.extraction.live.liveProperty
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test

/** One cold/warm pair per invocation; pacing is outside engine.extract's measured interval. */
class TiktokLiveTest {
    @Test fun coldWarmSamplesAndCookieComparison(): Unit = runBlocking {
        assumeLive()
        val input = checkNotNull(liveProperty("tiktok.url", DEFAULT_PUBLIC_VIDEO))
        val observed = AtomicReference<ValidationResult?>()
        val requestCount = AtomicInteger()
        val base = OkHttpClient.Builder().addNetworkInterceptor { chain ->
            check(requestCount.incrementAndGet() <= 20) { "TikTok live request budget exceeded" }
            val request = chain.request()
            val response = chain.proceed(request)
            if (request.header("Range") != null &&
                request.header("Cookie").orEmpty().contains("tt_chain_token=") && response.code !in 300..399) {
                val names = request.header("Cookie").orEmpty().split(';').map { it.trim().substringBefore('=') }.toSet()
                // Context export is checked below. The core's matching first-party
                // cookie jar can independently populate cookies for TikTok-owned hosts.
                println("tiktok engineProbeFirstParty=${request.url.host == "tiktok.com" || request.url.host.endsWith(".tiktok.com")} " +
                    "cookieNames=${names.sorted().joinToString(",")}")
                // Observe the same bounded response used by the engine's validator. peekBody
                // retains bytes in OkHttp's buffer; it sends no extra request and consumes none.
                observed.set(ValidationResult(ok = response.isSuccessful, status = response.code,
                    contentType = response.header("Content-Type")?.substringBefore(';')?.trim(),
                    bytesRead = response.peekBody(1024).bytes().size))
            }
            response
        }.build()
        val http = ExtractionHttpClient(base)
        val engine = ExtractionEngine(listOf(TiktokExtractor()), http = http, validateTopN = 1)
        for (phase in listOf("cold", "warm")) {
            // No interceptor, extractor, or measured engine call sleeps. This delay is setup.
            delay(2_000)
            observed.set(null)
            val before = requestCount.get()
            val result = engine.extract(input)
            val proof = observed.get()
            if (result is ExtractionResult.Failure) {
                record(phase, result, proof, null, requestCount.get() - before)
                throw AssertionError("${result.error.category}: ${result.error.detail ?: "extraction-failed"}")
            }
            val media = (result as ExtractionResult.Success).media
            assertTrue("MEDIA_VALIDATION_FAILED: engine probe did not return real media bytes",
                proof?.ok == true && proof.bytesRead > 0)
            val top = media.streams.firstOrNull()
                ?: throw AssertionError("NO_USABLE_STREAMS: live video must provide a stream")
            assertTrue("Unexpected media RequestContext cookies", media.requestContext.cookies.keys ==
                TiktokExtractor.CDN_COOKIE_ALLOWLIST)
            // This comparison is outside the engine timer, on an empty core session. Its
            // headers match the engine probe; only cookies are deliberately omitted.
            val noCookies = RequestContext((top.requestContext ?: media.requestContext).headers)
            val comparison = MediaValidator().validate(top.copy(requestContext = noCookies), noCookies,
                ExtractionHttpClient(base).session(Platform.TIKTOK))
            record(phase, result, proof, comparison, requestCount.get() - before)
            if (comparison.status == 429) throw AssertionError("RATE_LIMITED: no-cookie comparison")
        }
    }

    /** Live-only facts are written after engine validation; never claim them in production extras.
     * LiveTestSupport's guards/properties are reused above. Its runColdWarm adds a second
     * validation probe and offers no outside-timer pacing hook, so this test drives the pair. */
    private fun record(phase: String, result: ExtractionResult, probe: ValidationResult?,
        comparison: ValidationResult?, networkRequests: Int) {
        val diagnostics = when (result) {
            is ExtractionResult.Success -> result.diagnostics
            is ExtractionResult.Failure -> result.diagnostics
        }
        val kind = (result as? ExtractionResult.Success)?.media?.streams?.firstOrNull()?.kind
        val passed = result is ExtractionResult.Success && probe?.ok == true && probe.bytesRead > 0
        val failure = (result as? ExtractionResult.Failure)?.error
        val json = buildJsonObject {
            put("platform", Platform.TIKTOK.name)
            put("measurement", "tiktok-fix2")
            put("run", phase)
            put("timestamp", System.currentTimeMillis())
            put("success", result is ExtractionResult.Success)
            put("extractionMs", diagnostics.extractionMs)
            put("requestCount", diagnostics.requestCount)
            put("networkRequestCount", networkRequests)
            put("redirectCount", diagnostics.redirectCount)
            put("parseMs", diagnostics.parseMs)
            put("challengeMs", diagnostics.challengeMs)
            put("streamCount", diagnostics.streamCount)
            put("validationMs", diagnostics.validationMs)
            put("validationOk", passed)
            kind?.let { put("kind", it.name) }
            probe?.status?.let { put("validationStatus", it) }
            probe?.contentType?.let { put("contentType", it) }
            put("bytesRead", probe?.bytesRead ?: 0)
            failure?.let { put("failureCategory", it.category.name) }
            put("extras", buildJsonObject {
                diagnostics.extras.forEach { (key, value) -> put(key, value) }
                put("cookieBoundValidation", if (passed) "passed" else "failed")
                comparison?.status?.let { put("noCookieStatus", it.toString()) }
            })
        }
        val directory = File(System.getProperty("extraction.liveMetricsDir") ?: "build/live-metrics")
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create live metrics directory" }
        File(directory, "tiktok.jsonl").appendText("$json\n")
        println("tiktok run=$phase category=${failure?.category ?: "SUCCESS"} ms=${diagnostics.extractionMs} " +
            "requests=${diagnostics.requestCount} networkRequests=$networkRequests redirects=${diagnostics.redirectCount} " +
            "parseMs=${diagnostics.parseMs} challengePresent=${diagnostics.extras["challengePresent"]} " +
            "powIterations=${diagnostics.extras["powIterations"]} challengeMs=${diagnostics.challengeMs} " +
            "validationMs=${diagnostics.validationMs} kind=$kind status=${probe?.status} " +
            "bytes=${probe?.bytesRead} contentType=${probe?.contentType} " +
            "cookieBoundValidation=${if (passed) "passed" else "failed"} noCookieStatus=${comparison?.status}")
    }

    companion object {
        // Verified public on 2026-10-18; tt_chain_token-only Range returned 206 MP4 bytes.
        private const val DEFAULT_PUBLIC_VIDEO = "https://www.tiktok.com/@patroxofficial/video/6742501081818877190"
    }
}

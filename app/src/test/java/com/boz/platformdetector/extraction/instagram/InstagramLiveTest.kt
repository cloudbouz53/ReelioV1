package com.boz.platformdetector.extraction.instagram

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ExtractionContext
import com.boz.platformdetector.extraction.ExtractionDiagnostics
import com.boz.platformdetector.extraction.ExtractionEngine
import com.boz.platformdetector.extraction.ExtractionError
import com.boz.platformdetector.extraction.ExtractionHttpClient
import com.boz.platformdetector.extraction.ExtractionLogger
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.MediaExtractor
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.StreamSelector
import com.boz.platformdetector.extraction.live.assumeLive
import com.boz.platformdetector.extraction.live.liveProperty
import com.boz.platformdetector.extraction.live.runColdWarm
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramLiveTest {
    @Test fun publicReelAndPostColdWarm() = runBlocking {
        assumeLive()
        val override = liveProperty("instagram.url")
        val inputs = if (override != null) listOf(override) else listOf(DEFAULT_REEL, DEFAULT_POST)
        val gate = StopOnBlockExtractor()
        val pacer = RequestPacer()
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor { chain ->
            if (gate.blocked != null) throw IOException("instagram-live-blocked")
            pacer.beforeRequest()
            val response = try {
                chain.proceed(chain.request())
            } catch (exception: IOException) {
                gate.blocked = ExtractionError(ErrorCategory.HTTP_FAILURE, "Instagram live transport failed",
                    detail = "live-transport-failure")
                appendEvidence("instagram-http.jsonl", buildJsonObject {
                    put("category", ErrorCategory.HTTP_FAILURE.name)
                    put("transport", exception.javaClass.simpleName)
                    put("cause", exception.cause?.javaClass?.simpleName.orEmpty())
                }.toString())
                throw exception
            }
            response.also {
                appendEvidence("instagram-http.jsonl", buildJsonObject {
                    put("status", response.code)
                    put("contentType", response.header("Content-Type").orEmpty().substringBefore(';').take(64))
                }.toString())
                if (response.code == 429 || response.code == 403 || response.code >= 500) {
                    gate.blocked = ExtractionError(if (response.code == 429) ErrorCategory.RATE_LIMITED else ErrorCategory.HTTP_FAILURE,
                        "Instagram live blocked", response.code, "live-http-block")
                    val excerpt = response.peekBody(512).string()
                    appendEvidence("instagram-http.jsonl", buildJsonObject {
                        put("category", gate.blocked!!.category.name)
                        put("status", response.code)
                        put("contentType", response.header("Content-Type").orEmpty().substringBefore(';').take(64))
                        put("signal", when {
                            excerpt.contains("Please wait a few minutes", true) -> "Please wait a few minutes"
                            excerpt.contains("challenge", true) -> "challenge"
                            excerpt.contains("Forbidden", true) -> "Forbidden"
                            else -> "no-safe-excerpt"
                        })
                    }.toString())
                }
            }
        }.build()
        val diagnostics = mutableListOf<ExtractionDiagnostics>()
        var foundMediaBytes = false
        // One cold/warm pair per URL per invocation; run this Gradle test three times.
        val invocation = System.currentTimeMillis()
        for ((inputIndex, input) in inputs.withIndex()) {
                val engine = ExtractionEngine(listOf(gate), http = ExtractionHttpClient(client),
                    logger = ExtractionLogger { diagnostics += it })
                val results = try {
                    runColdWarm(engine, input, Platform.INSTAGRAM)
                } catch (assertion: AssertionError) {
                    val category = gate.blocked?.category ?: diagnostics.lastOrNull()?.failureCategory
                        ?: ErrorCategory.MEDIA_VALIDATION_FAILED
                    throw AssertionError("Instagram live invocation=$invocation input=${inputIndex + 1} category=${category.name}", assertion)
                }
                for ((temperatureIndex, result) in results.withIndex()) {
                    val success = result as ExtractionResult.Success
                    val stream = StreamSelector.rank(success.media.streams).firstOrNull() ?: continue
                    // Additional small bare-context probe documents status/bytes/type absent from
                    // the shared metrics schema, and verifies CDN UA/Referer are unnecessary.
                    val probe = engine.validateTopStream(success.media)!!
                    val evidence = buildJsonObject {
                        put("invocation", invocation)
                        put("input", inputIndex + 1)
                        put("run", if (temperatureIndex == 0) "cold" else "warm")
                        put("streamKind", stream.kind.name)
                        put("status", probe.status ?: 0)
                        put("bytes", probe.bytesRead)
                        put("contentType", probe.contentType.orEmpty())
                        put("validationMs", probe.durationMs)
                        put("extractionMs", success.diagnostics.extractionMs)
                        put("requestCount", success.diagnostics.requestCount)
                        put("parseMs", success.diagnostics.parseMs)
                        put("challengeMs", success.diagnostics.challengeMs)
                        put("explicitReferer", success.media.requestContext.headers.keys.any { it.equals("Referer", true) })
                        put("explicitUserAgent", success.media.requestContext.headers.keys.any { it.equals("User-Agent", true) })
                        put("ok", probe.ok)
                    }
                    appendEvidence("instagram-probes.jsonl", evidence.toString())
                    assertTrue("Instagram CDN category=${ErrorCategory.MEDIA_VALIDATION_FAILED.name} status=${probe.status}", probe.ok)
                    foundMediaBytes = foundMediaBytes || probe.bytesRead > 0
                }
        }
        assertTrue("Instagram live category=${ErrorCategory.NO_USABLE_STREAMS.name}: no real media bytes", foundMediaBytes)
    }

    /** Prevent the helper's warm extraction from retrying a blocked cold request. */
    private inner class StopOnBlockExtractor : MediaExtractor {
        private val delegate = InstagramExtractor()
        var blocked: ExtractionError? = null
        override val platform = Platform.INSTAGRAM
        override fun supports(url: HttpUrl) = delegate.supports(url)
        override suspend fun extract(url: HttpUrl, context: ExtractionContext): ExtractionResult {
            blocked?.let { return ExtractionResult.Failure(it) }
            return try {
                delegate.extract(url, context)
            } catch (exception: com.boz.platformdetector.extraction.ExtractionException) {
                if (exception.error.category in setOf(ErrorCategory.RATE_LIMITED, ErrorCategory.LOGIN_REQUIRED,
                        ErrorCategory.CHALLENGE_REQUIRED, ErrorCategory.BOT_CHECK, ErrorCategory.HTTP_FAILURE)) {
                    blocked = exception.error
                }
                throw exception
            } catch (exception: IOException) {
                blocked = ExtractionError(ErrorCategory.HTTP_FAILURE, "Instagram live body read failed",
                    detail = "live-body-read-failure")
                appendEvidence("instagram-http.jsonl", buildJsonObject {
                    put("category", ErrorCategory.HTTP_FAILURE.name)
                    put("transport", exception.javaClass.simpleName)
                    put("cause", exception.cause?.javaClass?.simpleName.orEmpty())
                    put("phase", "page-read")
                }.toString())
                throw exception
            }
        }
    }

    /** All public-page and CDN request starts are at least 1.1 seconds apart. */
    private class RequestPacer {
        private var previous = 0L
        @Synchronized fun beforeRequest() {
            val remaining = 1_100_000_000L - (System.nanoTime() - previous)
            if (remaining > 0) Thread.sleep(remaining / 1_000_000 + 1)
            previous = System.nanoTime()
        }
    }

    private fun appendEvidence(name: String, json: String) {
        val directory = File(System.getProperty("extraction.liveMetricsDir") ?: "build/live-metrics")
        check(directory.isDirectory || directory.mkdirs())
        File(directory, name).appendText("$json\n")
    }

    companion object {
        const val DEFAULT_REEL = "https://www.instagram.com/reel/DeTUk4sDSp-/"
        const val DEFAULT_POST = "https://www.instagram.com/p/DeJ28eTxo4s/"
    }
}

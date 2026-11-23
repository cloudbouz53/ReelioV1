package com.boz.platformdetector.extraction.facebook

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ExtractionEngine
import com.boz.platformdetector.extraction.ExtractionHttpClient
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.MediaValidator
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.RedirectResolver
import com.boz.platformdetector.extraction.StreamKind
import com.boz.platformdetector.extraction.UrlSanitizer
import com.boz.platformdetector.extraction.live.assumeLive
import com.boz.platformdetector.extraction.live.liveProperty
import com.boz.platformdetector.extraction.live.runColdWarm
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Test

class FacebookLiveTest {
    @Test fun publicReelColdWarm(): Unit = runBlocking {
        assumeLive()
        // Pace page, redirects and media requests, including the helper's validation requests.
        var lastRequest = 0L
        var blocked: ErrorCategory? = null
        val pageSequence = AtomicInteger()
        val pageObservations = ConcurrentHashMap<Call, PageObservation>()
        val probeRedirects = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().header("Sec-Fetch-Mode") != "navigate") return@addInterceptor chain.proceed(chain.request())
            val observation = PageObservation(pageSequence.incrementAndGet(), System.nanoTime())
            pageObservations[chain.call()] = observation
            val response = chain.proceed(chain.request())
            val original = response.body
            var bytes = 0L
            var reported = false
            fun report() {
                if (reported) return
                reported = true
                val totalMs = (System.nanoTime() - observation.started) / 1_000_000
                println("FACEBOOK_PAGE index=${observation.index} decodedBytes=$bytes pacingMs=${observation.pacingMs} transferMs=${totalMs - observation.pacingMs} cookieCount=${observation.cookieCount}")
                pageObservations.remove(chain.call())
            }
            val source = object : ForwardingSource(original.source()) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val read = super.read(sink, byteCount)
                    if (read >= 0) bytes += read else report()
                    return read
                }
                override fun close() {
                    try { super.close() } finally { report() }
                }
            }.buffer()
            response.newBuilder().body(object : ResponseBody() {
                override fun contentType() = original.contentType()
                override fun contentLength() = original.contentLength()
                override fun source() = source
            }).build()
        }.eventListenerFactory {
            object : EventListener() {
                private var status = 0
                private var contentType = "unknown"
                override fun responseHeadersEnd(call: Call, response: Response) {
                    status = response.code
                    contentType = response.header("Content-Type")?.substringBefore(';').orEmpty()
                    if (call.request().header("Range") != null && status in 300..399) {
                        probeRedirects.incrementAndGet()
                        val target = response.header("Location")?.let(response.request.url::resolve)
                        println("FACEBOOK_PROBE_REDIRECT status=$status contentType=$contentType target=${target?.let(UrlSanitizer::safe) ?: "missing"}")
                    }
                }
                override fun responseBodyEnd(call: Call, byteCount: Long) {
                    if (call.request().header("Range") != null) {
                        val redirects = if (status in 300..399) probeRedirects.get() else probeRedirects.getAndSet(0)
                        println("FACEBOOK_PROBE status=$status bytes=$byteCount contentType=$contentType redirectCount=$redirects")
                    }
                }
            }
        }.addNetworkInterceptor { chain ->
            blocked?.let { facebookFailure(it, "live-stop-after-block") }
            val waitMs = 1050 - (System.nanoTime() - lastRequest) / 1_000_000
            val beforeWait = System.nanoTime()
            if (waitMs > 0) Thread.sleep(waitMs)
            pageObservations[chain.call()]?.let {
                it.pacingMs += (System.nanoTime() - beforeWait) / 1_000_000
                it.cookieCount = chain.request().header("Cookie")?.split(';')?.size ?: 0
            }
            lastRequest = System.nanoTime()
            val response = chain.proceed(chain.request())
            if (response.code == 429) blocked = ErrorCategory.RATE_LIMITED
            if (response.code == 403) blocked = ErrorCategory.CONTENT_UNAVAILABLE
            response
        }.build()
        val http = ExtractionHttpClient(client)
        val engine = ExtractionEngine(listOf(FacebookExtractor()), http = http)
        val input = checkNotNull(liveProperty("facebook.url", DEFAULT_REEL))
        try {
            runColdWarm(engine, input, Platform.FACEBOOK)
        } catch (failure: AssertionError) {
            // One opt-in diagnostic for an observed CDN redirect; preserve the helper's failure.
            if (blocked == null && liveProperty("facebook.inspectRedirect") == "true") {
                val extracted = engine.extract(input)
                if (extracted is ExtractionResult.Success) {
                    val media = extracted.media
                    val progressive = media.streams.firstOrNull { it.kind == StreamKind.PROGRESSIVE }
                    if (progressive != null) {
                        val session = http.session(Platform.FACEBOOK)
                        val request = media.requestContext.applyTo(Request.Builder().url(progressive.url))
                            .header("Range", "bytes=0-1023").header("Accept-Encoding", "identity").build()
                        val resolution = RedirectResolver(5).resolve(request, session)
                        val terminalStatus = resolution.response.use { it.code }
                        val probe = MediaValidator().validate(progressive.copy(url = resolution.url), media.requestContext, session)
                        println("FACEBOOK_REDIRECT_DIAGNOSTIC hops=${resolution.hopCount} terminalStatus=$terminalStatus kind=${progressive.kind} ok=${probe.ok} status=${probe.status} bytes=${probe.bytesRead} contentType=${probe.contentType}")
                    }
                }
            }
            throw failure
        }
        liveProperty("facebook.shareUrl")?.let { runColdWarm(engine, it, Platform.FACEBOOK) }
    }

    private class PageObservation(val index: Int, val started: Long) {
        var pacingMs = 0L
        var cookieCount = 0
    }

    private companion object {
        // CNN's public video is also exposed through the public Reel SSR route; verified 2026-10-18.
        const val DEFAULT_REEL = "https://www.facebook.com/reel/10155529876156509"
    }
}

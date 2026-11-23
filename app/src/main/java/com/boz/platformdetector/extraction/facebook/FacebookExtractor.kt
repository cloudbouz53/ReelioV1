package com.boz.platformdetector.extraction.facebook

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ErrorMapper
import com.boz.platformdetector.extraction.ExtractionContext
import com.boz.platformdetector.extraction.ExtractionException
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.HeaderProfiles
import com.boz.platformdetector.extraction.MediaExtractor
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.RequestContext
import com.boz.platformdetector.extraction.RedirectResolver
import com.boz.platformdetector.extraction.facebook.post.FacebookPostExtractor
import com.boz.platformdetector.extraction.facebook.post.FacebookPostUrls
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response

/** Public, server-rendered Facebook videos. The engine supplies sessions and optional validation. */
class FacebookExtractor : MediaExtractor {
    override val platform = Platform.FACEBOOK
    override fun supports(url: HttpUrl): Boolean = FacebookUrls.parse(url) != null || FacebookPostUrls.parse(url) != null

    override suspend fun extract(url: HttpUrl, context: ExtractionContext): ExtractionResult = withContext(Dispatchers.IO) {
        val input = FacebookUrls.parse(url) ?: return@withContext FacebookPostExtractor.extract(url, context)
        context.recorder.strategy("facebook-ssr")
        context.recorder.extra("client", "desktop-navigation")
        val readContext = currentCoroutineContext()
        var expectedId = input.id
        fun readBody(response: Response): String {
            val body = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            response.body.byteStream().use { source ->
                while (true) {
                    readContext.ensureActive()
                    val size = source.read(buffer, 0, minOf(buffer.size, MAX_HTML + 1 - body.size()))
                    if (size < 0) break
                    body.write(buffer, 0, size)
                    if (body.size() > MAX_HTML) facebookFailure(ErrorCategory.PARSE_DRIFT, "page-limit", response.code)
                }
            }
            readContext.ensureActive()
            return body.toString("UTF-8")
        }
        suspend fun readPage(pageUrl: HttpUrl) = RedirectResolver(5).readResolved(
            HeaderProfiles.document(USER_AGENT).applyTo(Request.Builder().url(pageUrl)).get().build(),
            context.session, context.recorder
        ) { response, finalUrl ->
            if (FacebookUrls.isLogin(finalUrl)) facebookFailure(ErrorCategory.LOGIN_REQUIRED, "login-redirect", response.code)
            if (response.code == 429) facebookFailure(ErrorCategory.RATE_LIMITED, "http-429", 429)
            val id = FacebookUrls.parse(finalUrl)?.id
                ?: facebookFailure(ErrorCategory.REDIRECT_FAILURE, "missing-canonical-id", response.code)
            if (expectedId != null && expectedId != id) facebookFailure(ErrorCategory.ID_MISMATCH, "redirect-id", response.code)
            expectedId = id
            Page(readBody(response), id, finalUrl, response.code)
        }
        fun parse(page: Page, jsonPayload: String? = null, status: Int = page.status): ExtractionResult.Success {
            val started = System.nanoTime()
            try {
                val media = FacebookPayload.parse(page.html, page.id, page.url, status,
                    RequestContext(mapOf("User-Agent" to USER_AGENT)), jsonPayload)
                context.recorder.extra("payloadSource", if (jsonPayload == null) "ssr-json" else "reel-query")
                context.recorder.extra("targetMatched", "true")
                return ExtractionResult.Success(media)
            } finally {
                context.recorder.parse((System.nanoTime() - started) / 1_000_000)
                context.recorder.challenge(0)
            }
        }
        var page = readPage(input.url)
        // One alternate document at most; a matching page-supplied query is preferred.
        repeat(2) { attempt ->
            try { return@withContext parse(page) } catch (failure: ExtractionException) {
                if (failure.error.category != ErrorCategory.PARSE_DRIFT ||
                    failure.error.detail != "missing-video-payload") throw failure
                val query = FacebookReelQuery.request(page.html, page.id, page.url)
                if (query != null) return@withContext context.session.readResponse(query) { response ->
                    if (response.code !in 200..299) throw ExtractionException(ErrorMapper.http(response.code))
                    parse(page, readBody(response), response.code)
                }
                if (attempt == 1) throw failure
                val alternate = if (page.url.pathSegments.firstOrNull() == "watch")
                    "https://www.facebook.com/reel/${page.id}/" else "https://www.facebook.com/watch/?v=${page.id}"
                page = readPage(alternate.toHttpUrl())
            }
        }
        error("Unreachable extraction state")
    }

    private class Page(val html: String, val id: String, val url: HttpUrl, val status: Int)

    internal companion object {
        private const val MAX_HTML = 6 * 1024 * 1024
        internal const val USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    }
}

internal fun facebookFailure(category: ErrorCategory, detail: String, status: Int? = null): Nothing =
    throw ExtractionException(ErrorMapper.error(category, status).copy(detail = detail))

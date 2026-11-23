package com.boz.platformdetector.extraction.instagram

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ExtractionContext
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.HeaderProfiles
import com.boz.platformdetector.extraction.MediaExtractor
import com.boz.platformdetector.extraction.Platform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Request

/** Unauthenticated server-rendered public posts. No API fallback or script execution. */
class InstagramExtractor : MediaExtractor {
    override val platform = Platform.INSTAGRAM

    // Route malformed Instagram paths here too, so their result is INVALID_URL.
    override fun supports(url: HttpUrl): Boolean = InstagramUrl.isHost(url)

    override suspend fun extract(url: HttpUrl, context: ExtractionContext): ExtractionResult = withContext(Dispatchers.IO) {
        val target = InstagramUrl.parse(url)
        context.recorder.strategy("ssr-json")
        context.recorder.extra("client", "instagram-web")
        var current = target.canonical
        val visited = mutableSetOf<HttpUrl>()
        var redirects = 0
        repeat(5) {
            if (!visited.add(current)) fail(ErrorCategory.REDIRECT_FAILURE, "redirect-loop")
            val request = HeaderProfiles.document(USER_AGENT).applyTo(Request.Builder().url(current)).get().build()
            // Keep cancellation attached until bounded body reading completes. Inspect Location before
            // following so login/challenge redirects never cause another platform request.
            val page = context.session.readResponse(request) { response ->
                if (response.code in setOf(301, 302, 303, 307, 308)) {
                    val next = response.header("Location")?.let { current.resolve(it) }
                        ?: fail(ErrorCategory.REDIRECT_FAILURE, "invalid-location", response.code)
                    if (!InstagramUrl.isHost(next) || !next.isHttps || next.port != 443 ||
                        next.username.isNotEmpty() || next.password.isNotEmpty()) {
                        fail(ErrorCategory.REDIRECT_FAILURE, "offsite-redirect", response.code)
                    }
                    if (next.encodedPath.startsWith("/accounts/login")) {
                        fail(ErrorCategory.LOGIN_REQUIRED, "login-redirect", response.code)
                    }
                    if (next.encodedPath.startsWith("/challenge/") || next.encodedPath.startsWith("/checkpoint/")) {
                        fail(ErrorCategory.CHALLENGE_REQUIRED, "challenge-redirect", response.code)
                    }
                    Page(response.code, next, null)
                } else {
                    InstagramPayload.classifyStatus(response.code, current)
                    val source = response.body.source()
                    if (source.request(MAX_HTML_BYTES + 1)) fail(ErrorCategory.PARSE_DRIFT, "page-too-large", response.code)
                    Page(response.code, null, source.readUtf8())
                }
            }
            if (page.next != null) {
                if (redirects++ >= 4) fail(ErrorCategory.REDIRECT_FAILURE, "redirect-limit", page.status)
                context.recorder.redirect()
                current = page.next
                return@repeat
            }
            val started = System.nanoTime()
            val media = try {
                val html = page.html.orEmpty()
                val discovery = InstagramPayload.discover(html, target)
                context.recorder.extra("payloadSource", if (discovery.payloadPresent) "ssr-json" else "none")
                context.recorder.extra("targetMatched", discovery.targetMatched.toString())
                InstagramPayload.parse(html, target, page.status, current, discovery)
            } finally {
                context.recorder.parse((System.nanoTime() - started) / 1_000_000)
            }
            return@withContext ExtractionResult.Success(media)
        }
        fail(ErrorCategory.REDIRECT_FAILURE, "redirect-limit")
    }

    private data class Page(val status: Int, val next: HttpUrl?, val html: String?) {
        override fun toString(): String = "Page(status=$status, next=<redacted>, html=<redacted>)"
    }

    private companion object {
        const val MAX_HTML_BYTES = 4_194_304L
        const val USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Safari/537.36"
    }
}

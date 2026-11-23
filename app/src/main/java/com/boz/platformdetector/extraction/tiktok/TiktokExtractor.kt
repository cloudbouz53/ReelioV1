package com.boz.platformdetector.extraction.tiktok

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ErrorMapper
import com.boz.platformdetector.extraction.ExtractionContext
import com.boz.platformdetector.extraction.ExtractionException
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.HeaderProfiles
import com.boz.platformdetector.extraction.MediaExtractor
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.RedirectResolver
import com.boz.platformdetector.extraction.RequestContext
import com.boz.platformdetector.extraction.StreamSelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

/** Native public web extraction. Pass one instance to ExtractionEngine to retain its session. */
class TiktokExtractor(private val solveChallenges: Boolean = true) : MediaExtractor {
    override val platform = Platform.TIKTOK
    // Route bad TikTok paths here so they become INVALID_URL rather than UNSUPPORTED_URL.
    override fun supports(url: HttpUrl) = TiktokUrl.hostSupported(url)

    override suspend fun extract(url: HttpUrl, context: ExtractionContext): ExtractionResult {
        context.recorder.strategy(STRATEGY)
        context.recorder.extra("client", "web")
        context.recorder.extra("challengePresent", "false")
        context.recorder.extra("powIterations", "0")
        val input = TiktokUrl.parse(url)
        val resolution = if (input.id == null || input.url.host == "m.tiktok.com") resolve(input.url, context) else null
        val target = resolution?.first ?: input
        val id = input.id ?: target.id ?: tiktokFailure(ErrorCategory.REDIRECT_FAILURE, "short-link-unresolved")
        if (target.id != id) tiktokFailure(ErrorCategory.ID_MISMATCH, "redirect-id-mismatch")
        var page = resolution?.second ?: getPage(target.url, context)
        val challengePresent = TiktokHtml.challengePresent(page.body)
        context.recorder.extra("challengePresent", challengePresent.toString())
        if (challengePresent) {
            if (!solveChallenges) tiktokFailure(ErrorCategory.CHALLENGE_REQUIRED, "solver-disabled")
            val started = System.nanoTime()
            try {
                val challenge = TiktokChallenge.parse(page.body)
                val answer = TiktokPowSolver().solve(challenge, context.recorder)
                val cookies = challenge.cookies(answer)
                cookies.forEach { context.session.addCookie(target.url, it) }
                page = getPage(target.url, context)
                if (TiktokHtml.challengePresent(page.body)) {
                    tiktokFailure(ErrorCategory.CHALLENGE_FAILED, "second-challenge", page.status)
                }
            } finally {
                context.recorder.challenge(millisecondsSince(started))
            }
        }
        checkPage(page)
        val headers = mapOf("User-Agent" to USER_AGENT, "Referer" to REFERER)
        // The 2026-10-18 CDN probes proved tt_chain_token sufficient: 206 with only
        // that cookie, 403 with the other page cookies but without it. Keep other
        // session/challenge cookies in the page session, never in CDN credentials.
        val requestContext = RequestContext(headers, context.session.cookiesFor(target.url)
            .filter { it.name in CDN_COOKIE_ALLOWLIST }.associate { it.name to it.value })
        val parsed = withContext(Dispatchers.Default) {
            val started = System.nanoTime()
            try { TiktokParser.parse(page.body, id, requestContext) }
            finally { context.recorder.parse(millisecondsSince(started)) }
        }
        context.recorder.extra("payloadSource", "universal-rehydration")
        context.recorder.extra("targetMatched", "true")
        val ranked = StreamSelector.rank(parsed.streams)
        if (ranked.isEmpty()) {
            if (parsed.images.isNotEmpty()) return ExtractionResult.Success(parsed.copy(streams = emptyList()))
            tiktokFailure(ErrorCategory.NO_USABLE_STREAMS, "no-current-streams")
        }
        // Validation belongs to ExtractionEngine; preserve all ranked candidates so
        // one inaccessible variant cannot reject otherwise usable alternatives.
        return ExtractionResult.Success(parsed.copy(streams = ranked,
            expiresAt = ranked.mapNotNull { it.expiresAt }.minOrNull()))
    }

    private suspend fun resolve(url: HttpUrl, context: ExtractionContext): Pair<TiktokUrl, Page> {
        val resolver = RedirectResolver(maxHops = 5, normalizeTarget = { target ->
            // Share tracking can stall the document response. Apply the same canonicalization
            // as direct inputs before fetching a recognized post, retaining other redirects.
            try { TiktokUrl.parse(target).takeIf { it.id != null }?.url ?: target }
            catch (_: ExtractionException) { target }
        })
        val resolution = resolver.resolve(documentRequest(url), context.session, context.recorder)
        return resolution.response.use { response ->
            if (resolution.url.encodedPath.startsWith("/login")) tiktokFailure(ErrorCategory.LOGIN_REQUIRED, "login-redirect")
            if (resolution.url.encodedPath.contains("captcha") || resolution.url.encodedPath.startsWith("/verify")) {
                tiktokFailure(ErrorCategory.BOT_CHECK, "verify-redirect")
            }
            if (response.code == 429) tiktokFailure(ErrorCategory.RATE_LIMITED, "page-rate-limited", 429)
            val target = try { TiktokUrl.parse(resolution.url) } catch (_: ExtractionException) {
                tiktokFailure(ErrorCategory.REDIRECT_FAILURE, "short-link-target")
            }
            if (target.id == null) tiktokFailure(ErrorCategory.REDIRECT_FAILURE, "short-link-unresolved")
            // Awaiting a child lets cancellation close the response immediately, interrupting the
            // blocking body read before coroutineScope waits for that reader to finish.
            val page = coroutineScope {
                val reader = async(Dispatchers.IO) { readPage(response) }
                try { reader.await() } finally { response.close() }
            }
            target to page
        }
    }

    private data class Page(val status: Int, val body: String, val location: String?) {
        override fun toString(): String = "Page(status=$status, body=<redacted>, location=<redacted>)"
    }
    private suspend fun getPage(url: HttpUrl, context: ExtractionContext): Page =
        context.session.readResponse(documentRequest(url), ::readPage)

    private fun readPage(response: Response): Page {
        if (response.code == 429) tiktokFailure(ErrorCategory.RATE_LIMITED, "page-rate-limited", 429)
        val source = response.body.source()
        val buffer = Buffer()
        while (buffer.size <= MAX_PAGE_BYTES) {
            if (source.read(buffer, minOf(8192L, MAX_PAGE_BYTES + 1L - buffer.size)) == -1L) break
        }
        if (buffer.size > MAX_PAGE_BYTES) tiktokFailure(ErrorCategory.PARSE_DRIFT, "page-too-large")
        return Page(response.code, buffer.readUtf8(), response.header("Location"))
    }

    private fun checkPage(page: Page) {
        val location = page.location?.let { REFERER.toHttpUrl().resolve(it) }
        if (location?.encodedPath?.startsWith("/login") == true) tiktokFailure(ErrorCategory.LOGIN_REQUIRED, "login-redirect", page.status)
        if (location?.encodedPath?.let { "captcha" in it || it.startsWith("/verify") } == true) {
            tiktokFailure(ErrorCategory.BOT_CHECK, "verify-redirect", page.status)
        }
        if ("__UNIVERSAL_DATA_FOR_REHYDRATION__" !in page.body &&
            (Regex("captcha|verify to continue|verify you are human", RegexOption.IGNORE_CASE).containsMatchIn(page.body))) {
            tiktokFailure(ErrorCategory.BOT_CHECK, "captcha-page", page.status)
        }
        if (page.status in 300..399) tiktokFailure(ErrorCategory.REDIRECT_FAILURE, "unexpected-page-redirect", page.status)
        if (page.status !in 200..299) throw ExtractionException(ErrorMapper.http(page.status))
    }

    private fun documentRequest(url: HttpUrl): Request = HeaderProfiles.document(USER_AGENT)
        .applyTo(Request.Builder().url(url)).get().build()

    companion object {
        // Evidence: fixtures/tiktok/video-pow-cookie-evidence.json (206 vs 403).
        internal val CDN_COOKIE_ALLOWLIST: Set<String> = setOf("tt_chain_token")
        internal const val STRATEGY = "tiktok-public-web"
        internal const val REFERER = "https://www.tiktok.com/"
        internal const val USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MAX_PAGE_BYTES = 4L * 1024 * 1024
        private fun millisecondsSince(start: Long) = (System.nanoTime() - start) / 1_000_000
    }
}

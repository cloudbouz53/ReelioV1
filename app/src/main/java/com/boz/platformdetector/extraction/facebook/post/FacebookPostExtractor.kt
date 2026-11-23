package com.boz.platformdetector.extraction.facebook.post

import com.boz.platformdetector.extraction.*
import com.boz.platformdetector.extraction.facebook.FacebookExtractor
import com.boz.platformdetector.extraction.facebook.FacebookUrls
import com.boz.platformdetector.extraction.facebook.facebookFailure
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

internal object FacebookPostExtractor {
    private sealed interface Resolved {
        data class Video(val url: HttpUrl) : Resolved
        data class Post(val found: FacebookSjsReader.Found, val target: FacebookPostTarget) : Resolved
    }

    suspend fun extract(url: HttpUrl, context: ExtractionContext): ExtractionResult {
        val target = FacebookPostUrls.parse(url) ?: facebookFailure(ErrorCategory.UNSUPPORTED_URL, "url-shape")
        context.recorder.strategy("facebook-post")
        context.recorder.extra("client", "desktop-navigation")
        val request = HeaderProfiles.document(FacebookExtractor.USER_AGENT).applyTo(Request.Builder().url(target.url)).get().build()
        val readContext = currentCoroutineContext()
        val result = RedirectResolver(5).readResolved(request, context.session, context.recorder) { response, finalUrl ->
            if (FacebookUrls.isLogin(finalUrl)) facebookFailure(ErrorCategory.LOGIN_REQUIRED, "login-redirect", response.code)
            if (response.code == 429) facebookFailure(ErrorCategory.RATE_LIMITED, "http-429", 429)
            if (FacebookUrls.parse(finalUrl) != null) return@readResolved Resolved.Video(finalUrl)
            val finalTarget = FacebookPostUrls.parse(finalUrl) ?: facebookFailure(ErrorCategory.REDIRECT_FAILURE, "missing-canonical-id", response.code)
            val started = System.nanoTime()
            try {
                Resolved.Post(FacebookSjsReader(finalTarget, response.code).read(response.body.source(), readContext), finalTarget)
            } finally {
                context.recorder.parse((System.nanoTime() - started) / 1_000_000)
                context.recorder.challenge(0)
            }
        }
        return when (result) {
            is Resolved.Video -> FacebookExtractor().extract(result.url, context)
            is Resolved.Post -> {
                val videoId = result.found.candidate.videoId
                if (videoId != null) FacebookExtractor().extract("https://www.facebook.com/watch/?v=$videoId".toHttpUrl(), context)
                else {
                    context.recorder.extra("payloadSource", "ssr-json")
                    context.recorder.extra("targetMatched", "true")
                    context.recorder.strategy(result.found.strategy)
                    ExtractionResult.Success(result.found.candidate.media(result.target, result.found.strategy))
                }
            }
        }
    }
}

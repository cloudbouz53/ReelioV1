package com.boz.platformdetector.extraction

import com.boz.platformdetector.extraction.facebook.FacebookExtractor
import com.boz.platformdetector.extraction.instagram.InstagramExtractor
import com.boz.platformdetector.extraction.tiktok.TiktokExtractor
import com.boz.platformdetector.extraction.youtube.YoutubeExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class ExtractionModuleTest {
    // Inspect the factory's actual registry without exposing routing publicly or making requests.
    private val registry = ExtractionEngine::class.java.getDeclaredField("registry").let { field ->
        field.isAccessible = true
        field.get(defaultExtractionEngine()) as ExtractorRegistry
    }

    @Test fun routesYoutubeWatchShortLinksShortsAndLive() {
        assertRoutes(Platform.YOUTUBE, YoutubeExtractor::class.java, listOf(
            "https://www.youtube.com/watch?v=jNQXAC9IVRw",
            "https://youtu.be/jNQXAC9IVRw",
            "https://www.youtube.com/shorts/lRjM15NwCs8",
            "https://www.youtube.com/live/jNQXAC9IVRw",
        ))
    }

    @Test fun routesInstagramReelsPostsAndTv() {
        assertRoutes(Platform.INSTAGRAM, InstagramExtractor::class.java, listOf(
            "https://www.instagram.com/reel/DeTUk4sDSp-/",
            "https://www.instagram.com/p/DeJ28eTxo4s/",
            "https://www.instagram.com/tv/DeJ28eTxo4s/",
        ))
    }

    @Test fun routesFacebookReelsSharesWatchAndVideos() {
        assertRoutes(Platform.FACEBOOK, FacebookExtractor::class.java, listOf(
            "https://www.facebook.com/reel/10155529876156509",
            "https://www.facebook.com/share/r/AbCd1234/",
            "https://www.facebook.com/share/v/AbCd1234/",
            "https://fb.watch/AbCd1234/",
            "https://www.facebook.com/watch/?v=10155529876156509",
            "https://www.facebook.com/cnn/videos/10155529876156509/",
        ))
    }

    @Test fun routesTiktokVideosAndShortLinks() {
        assertRoutes(Platform.TIKTOK, TiktokExtractor::class.java, listOf(
            "https://www.tiktok.com/@patroxofficial/video/6742501081818877190",
            "https://vm.tiktok.com/ZM123abc/",
            "https://vt.tiktok.com/ZM123abc/",
            "https://www.tiktok.com/t/ZM123abc/",
        ))
    }

    @Test fun rejectsLookalikeAndUnsupportedHosts() {
        listOf(
            "https://notyoutube.com/watch?v=jNQXAC9IVRw",
            "https://youtube.com.evil.example/watch?v=jNQXAC9IVRw",
            "https://instagram.com.evil.example/reel/DeTUk4sDSp-/",
            "https://facebook.com.evil.example/reel/10155529876156509",
            "https://fb.watch.evil.example/AbCd1234/",
            "https://tiktok.com.evil.example/@user/video/123",
            "https://evil.tiktok.com/@user/video/123",
            "https://example.com/video/123",
            "https://vimeo.com/123",
        ).forEach { assertRoutingFailure(it, ErrorCategory.UNSUPPORTED_URL) }
    }

    @Test fun rejectsGarbageAsInvalidUrl() {
        listOf("", "   ", "not a url", "https://", "://bad", "ftp://youtube.com/video")
            .forEach { assertRoutingFailure(it, ErrorCategory.INVALID_URL) }
    }

    private fun assertRoutes(platform: Platform, extractor: Class<out MediaExtractor>, inputs: List<String>) {
        inputs.forEach { input ->
            val (detected, routed) = registry.route(input)
            assertEquals(input, platform, detected.platform)
            assertEquals(input, platform, routed.platform)
            assertEquals(input, extractor, routed.javaClass)
        }
    }

    private fun assertRoutingFailure(input: String, category: ErrorCategory) {
        try {
            registry.route(input)
            fail("Expected $category for $input")
        } catch (failure: ExtractionException) {
            assertEquals(input, category, failure.error.category)
        }
    }
}

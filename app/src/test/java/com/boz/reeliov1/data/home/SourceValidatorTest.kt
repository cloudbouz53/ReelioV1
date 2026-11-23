package com.boz.reeliov1.data.home

import com.boz.reeliov1.data.library.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceValidatorTest {

    // --- 1. Valid Four Platform URLs ---

    @Test
    fun youtube_standardWatchUrl_isValidVideoRoute() {
        val result = SourceValidator.validate("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.YOUTUBE, valid.platform)
        assertTrue(valid.route is SourceRoute.YoutubeVideo)
        val route = valid.route as SourceRoute.YoutubeVideo
        assertEquals("dQw4w9WgXcQ", route.videoId)
        assertTrue(route.isVideo)
        assertFalse(route.isAmbiguous)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", valid.operationalUrl.toString())
        assertEquals("https://www.youtube.com/watch", valid.persistedInputUrl)
    }

    @Test
    fun youtube_shortUrlYoutuBe_isValidVideoRoute() {
        val result = SourceValidator.validate("https://youtu.be/dQw4w9WgXcQ")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.YOUTUBE, valid.platform)
        assertTrue(valid.route is SourceRoute.YoutubeVideo)
        assertEquals("dQw4w9WgXcQ", (valid.route as SourceRoute.YoutubeVideo).videoId)
        assertTrue(valid.route.isVideo)
    }

    @Test
    fun youtube_shortsUrl_isValidVideoRoute() {
        val result = SourceValidator.validate("https://youtube.com/shorts/dQw4w9WgXcQ")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.YOUTUBE, valid.platform)
        assertTrue(valid.route is SourceRoute.YoutubeVideo)
        assertEquals("dQw4w9WgXcQ", (valid.route as SourceRoute.YoutubeVideo).videoId)
    }

    @Test
    fun youtube_liveAndEmbedUrls_areValidVideoRoutes() {
        val liveResult = SourceValidator.validate("https://www.youtube.com/live/dQw4w9WgXcQ")
        assertTrue(liveResult is SourceValidation.Valid)
        assertEquals("dQw4w9WgXcQ", ((liveResult as SourceValidation.Valid).source.route as SourceRoute.YoutubeVideo).videoId)

        val embedResult = SourceValidator.validate("https://www.youtube.com/embed/dQw4w9WgXcQ")
        assertTrue(embedResult is SourceValidation.Valid)
        assertEquals("dQw4w9WgXcQ", ((embedResult as SourceValidation.Valid).source.route as SourceRoute.YoutubeVideo).videoId)
    }

    @Test
    fun instagram_reelUrl_isValidVideoRoute() {
        val result = SourceValidator.validate("https://www.instagram.com/reel/C8v9X123456/")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.INSTAGRAM, valid.platform)
        assertTrue(valid.route is SourceRoute.InstagramRoute)
        val route = valid.route as SourceRoute.InstagramRoute
        assertEquals("reel", route.routeName)
        assertEquals("C8v9X123456", route.shortcode)
        assertTrue(route.isVideo)
        assertFalse(route.isAmbiguous)
    }

    @Test
    fun instagram_tvAndPluralReels_normalizeToReelRoute() {
        val reelsResult = SourceValidator.validate("https://instagram.com/reels/C8v9X123456/")
        assertTrue(reelsResult is SourceValidation.Valid)
        val reelsRoute = (reelsResult as SourceValidation.Valid).source.route as SourceRoute.InstagramRoute
        assertEquals("reel", reelsRoute.routeName)
        assertEquals("C8v9X123456", reelsRoute.shortcode)
        assertTrue(reelsRoute.isVideo)

        val tvResult = SourceValidator.validate("https://www.instagram.com/tv/C8v9X123456/")
        assertTrue(tvResult is SourceValidation.Valid)
        val tvRoute = (tvResult as SourceValidation.Valid).source.route as SourceRoute.InstagramRoute
        assertEquals("tv", tvRoute.routeName)
        assertTrue(tvRoute.isVideo)
    }

    @Test
    fun instagram_userPrefixedReel_isValidVideoRoute() {
        val result = SourceValidator.validate("https://www.instagram.com/test_creator/reel/C8v9X123456/")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.INSTAGRAM, valid.platform)
        val route = valid.route as SourceRoute.InstagramRoute
        assertEquals("reel", route.routeName)
        assertEquals("C8v9X123456", route.shortcode)
    }

    @Test
    fun tiktok_standardVideoUrl_isValidVideoRoute() {
        val result = SourceValidator.validate("https://www.tiktok.com/@creator/video/7123456789012345678")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.TIKTOK, valid.platform)
        assertTrue(valid.route is SourceRoute.TiktokItem)
        val route = valid.route as SourceRoute.TiktokItem
        assertEquals("7123456789012345678", route.itemId)
        assertFalse(route.isPhoto)
        assertTrue(route.isVideo)
    }

    @Test
    fun tiktok_shortLinks_areValidVideoRoutes() {
        val vmResult = SourceValidator.validate("https://vm.tiktok.com/ZM8123456/")
        assertTrue(vmResult is SourceValidation.Valid)
        val vmRoute = (vmResult as SourceValidation.Valid).source.route as SourceRoute.TiktokLink
        assertEquals("vm.tiktok.com", vmRoute.host)
        assertEquals("ZM8123456", vmRoute.token)
        assertTrue(vmRoute.isVideo)

        val vtResult = SourceValidator.validate("https://vt.tiktok.com/ZM8123456/")
        assertTrue(vtResult is SourceValidation.Valid)
        val vtRoute = (vtResult as SourceValidation.Valid).source.route as SourceRoute.TiktokLink
        assertEquals("vt.tiktok.com", vtRoute.host)
        assertTrue(vtRoute.isVideo)
    }

    @Test
    fun facebook_reelAndWatchUrls_areValidVideoRoutes() {
        val reelResult = SourceValidator.validate("https://www.facebook.com/reel/123456789012345")
        assertTrue(reelResult is SourceValidation.Valid)
        val reelSource = (reelResult as SourceValidation.Valid).source
        assertEquals(Platform.FACEBOOK, reelSource.platform)
        assertTrue(reelSource.route is SourceRoute.FacebookVideo)
        assertEquals("123456789012345", (reelSource.route as SourceRoute.FacebookVideo).videoId)
        assertTrue(reelSource.route.isVideo)

        val watchResult = SourceValidator.validate("https://www.facebook.com/watch/?v=123456789012345")
        assertTrue(watchResult is SourceValidation.Valid)
        assertEquals("123456789012345", ((watchResult as SourceValidation.Valid).source.route as SourceRoute.FacebookVideo).videoId)

        val fbWatchResult = SourceValidator.validate("https://fb.watch/123456789/")
        assertTrue(fbWatchResult is SourceValidation.Valid)
        assertTrue((fbWatchResult as SourceValidation.Valid).source.route is SourceRoute.FacebookVideoLink)
    }

    @Test
    fun facebook_shareVideoLinks_areValidVideoRoutes() {
        val shareR = SourceValidator.validate("https://www.facebook.com/share/r/token123/")
        assertTrue(shareR is SourceValidation.Valid)
        assertTrue((shareR as SourceValidation.Valid).source.route.isVideo)

        val shareV = SourceValidator.validate("https://www.facebook.com/share/v/token123/")
        assertTrue(shareV is SourceValidation.Valid)
        assertTrue((shareV as SourceValidation.Valid).source.route.isVideo)
    }

    // --- 2. Post Unsupported vs Ambiguous Truth ---

    @Test
    fun instagram_postUrl_isAmbiguousAndMarkedEligibleWithNotice() {
        val result = SourceValidator.validate("https://www.instagram.com/p/C8v9X123456/")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.INSTAGRAM, valid.platform)
        assertTrue(valid.route is SourceRoute.InstagramRoute)
        val route = valid.route as SourceRoute.InstagramRoute
        assertEquals("p", route.routeName)
        assertEquals("C8v9X123456", route.shortcode)
        // Instagram /p/ route is ambiguous because it can contain either video or photo
        assertTrue(route.isAmbiguous)
        assertTrue(route.isVideo) // route.isVideo is true because of ambiguous truth
    }

    @Test
    fun facebook_photoUrl_isConfirmedNonVideoPostRoute() {
        val result = SourceValidator.validate("https://www.facebook.com/photo.php?fbid=123456789012")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.FACEBOOK, valid.platform)
        assertTrue(valid.route is SourceRoute.FacebookPhoto)
        val route = valid.route as SourceRoute.FacebookPhoto
        assertEquals("123456789012", route.fbid)
        assertFalse(route.isVideo)
        assertFalse(route.isAmbiguous)
    }

    @Test
    fun facebook_storyUrl_isConfirmedNonVideoPostRoute() {
        val result = SourceValidator.validate("https://www.facebook.com/story.php?story_fbid=123456789012")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.FACEBOOK, valid.platform)
        assertTrue(valid.route is SourceRoute.FacebookStory)
        assertFalse(valid.route.isVideo)
        assertFalse(valid.route.isAmbiguous)
    }

    @Test
    fun facebook_sharePostLink_isConfirmedNonVideoPostRoute() {
        val result = SourceValidator.validate("https://www.facebook.com/share/p/token123/")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.FACEBOOK, valid.platform)
        assertTrue(valid.route is SourceRoute.FacebookPostLink)
        assertFalse(valid.route.isVideo)
        assertFalse(valid.route.isAmbiguous)
    }

    @Test
    fun tiktok_photoUrl_isConfirmedNonVideoPostRoute() {
        val result = SourceValidator.validate("https://www.tiktok.com/@creator/photo/7123456789012345678")
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        assertEquals(Platform.TIKTOK, valid.platform)
        assertTrue(valid.route is SourceRoute.TiktokItem)
        val route = valid.route as SourceRoute.TiktokItem
        assertTrue(route.isPhoto)
        assertFalse(route.isVideo)
        assertFalse(route.isAmbiguous)
    }

    // --- 3. Malformed, Spoofed & Unsupported Rejections ---

    @Test
    fun rejection_emptyAndBlankInputs() {
        val emptyResult = SourceValidator.validate("")
        assertTrue(emptyResult is SourceValidation.Rejected)
        assertEquals(SourceRejection.EMPTY, (emptyResult as SourceValidation.Rejected).reason)

        val whitespaceResult = SourceValidator.validate("   \t\n  ")
        assertTrue(whitespaceResult is SourceValidation.Rejected)
        assertEquals(SourceRejection.EMPTY, (whitespaceResult as SourceValidation.Rejected).reason)
    }

    @Test
    fun rejection_unsupportedScheme() {
        val ftpResult = SourceValidator.validate("ftp://youtube.com/watch?v=dQw4w9WgXcQ")
        assertTrue(ftpResult is SourceValidation.Rejected)
        assertEquals(SourceRejection.SCHEME, (ftpResult as SourceValidation.Rejected).reason)

        val jsResult = SourceValidator.validate("javascript:alert(1)")
        assertTrue(jsResult is SourceValidation.Rejected)
        assertEquals(SourceRejection.SCHEME, (jsResult as SourceValidation.Rejected).reason)
    }

    @Test
    fun rejection_credentialsInAuthority() {
        val credsResult = SourceValidator.validate("https://user:password@www.youtube.com/watch?v=dQw4w9WgXcQ")
        assertTrue(credsResult is SourceValidation.Rejected)
        assertEquals(SourceRejection.CREDENTIALS, (credsResult as SourceValidation.Rejected).reason)
    }

    @Test
    fun rejection_nonStandardPort() {
        val portResult = SourceValidator.validate("https://www.youtube.com:8080/watch?v=dQw4w9WgXcQ")
        assertTrue(portResult is SourceValidation.Rejected)
        assertEquals(SourceRejection.PORT, (portResult as SourceValidation.Rejected).reason)
    }

    @Test
    fun rejection_unsupportedHosts() {
        val vimeo = SourceValidator.validate("https://vimeo.com/123456789")
        assertTrue(vimeo is SourceValidation.Rejected)
        assertEquals(SourceRejection.UNSUPPORTED_HOST, (vimeo as SourceValidation.Rejected).reason)

        val twitter = SourceValidator.validate("https://twitter.com/user/status/123456789")
        assertTrue(twitter is SourceValidation.Rejected)
        assertEquals(SourceRejection.UNSUPPORTED_HOST, (twitter as SourceValidation.Rejected).reason)

        val xDotCom = SourceValidator.validate("https://x.com/user/status/123456789")
        assertTrue(xDotCom is SourceValidation.Rejected)
        assertEquals(SourceRejection.UNSUPPORTED_HOST, (xDotCom as SourceValidation.Rejected).reason)
    }

    @Test
    fun rejection_hostSpoofingAndSubdomainAttacks() {
        val spoofed = SourceValidator.validate("https://youtube.com.attacker.com/watch?v=dQw4w9WgXcQ")
        assertTrue(spoofed is SourceValidation.Rejected)
        assertEquals(SourceRejection.UNSUPPORTED_HOST, (spoofed as SourceValidation.Rejected).reason)

        val prefixSpoofed = SourceValidator.validate("https://notyoutube.com/watch?v=dQw4w9WgXcQ")
        assertTrue(prefixSpoofed is SourceValidation.Rejected)
        assertEquals(SourceRejection.UNSUPPORTED_HOST, (prefixSpoofed as SourceValidation.Rejected).reason)
    }

    @Test
    fun rejection_repeatedSemanticQueryParameters() {
        val repeatedQuery = SourceValidator.validate("https://www.youtube.com/watch?v=dQw4w9WgXcQ&v=abc12345678")
        assertTrue(repeatedQuery is SourceValidation.Rejected)
        assertEquals(SourceRejection.AMBIGUOUS_QUERY, (repeatedQuery as SourceValidation.Rejected).reason)
    }

    @Test
    fun rejection_pathTraversalAttempts() {
        val traversal = SourceValidator.validate("https://www.youtube.com/watch/../../secret")
        assertTrue(traversal is SourceValidation.Rejected)
        assertTrue(
            (traversal as SourceValidation.Rejected).reason in setOf(
                SourceRejection.UNSUPPORTED_ROUTE,
                SourceRejection.ENCODED_STRUCTURE
            )
        )
    }

    @Test
    fun rejection_invalidContentIdFormat() {
        // YouTube requires 11-char ID
        val shortYt = SourceValidator.validate("https://www.youtube.com/watch?v=short")
        assertTrue(shortYt is SourceValidation.Rejected)
        assertEquals(SourceRejection.UNSUPPORTED_ROUTE, (shortYt as SourceValidation.Rejected).reason)

        // Facebook video requires numeric ID
        val nonNumericFb = SourceValidator.validate("https://www.facebook.com/reel/non_numeric_id")
        assertTrue(nonNumericFb is SourceValidation.Rejected)
        assertEquals(SourceRejection.UNSUPPORTED_ROUTE, (nonNumericFb as SourceValidation.Rejected).reason)
    }

    @Test
    fun rejection_forbiddenCharactersAndInvisibleUnicode() {
        val invisibleChar = "https://www.youtube.com/watch?v=dQw4w9WgXc\u200BQ"
        val result = SourceValidator.validate(invisibleChar)
        assertTrue(result is SourceValidation.Rejected)
        assertEquals(SourceRejection.FORBIDDEN_CHARACTER, (result as SourceValidation.Rejected).reason)
    }

    @Test
    fun rejection_excessiveLength() {
        val longUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&extra=" + "a".repeat(4100)
        val result = SourceValidator.validate(longUrl)
        assertTrue(result is SourceValidation.Rejected)
        assertEquals(SourceRejection.TOO_LONG, (result as SourceValidation.Rejected).reason)
    }

    // --- 4. Query Tracking Stripping & Canonical Normalization ---

    @Test
    fun normalization_stripsTrackingParametersWhilePreservingSemanticParams() {
        val trackingUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&utm_source=share&si=abc12345"
        val result = SourceValidator.validate(trackingUrl)
        assertTrue(result is SourceValidation.Valid)
        val valid = (result as SourceValidation.Valid).source
        // Operational URL retains only semantic 'v' parameter
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", valid.operationalUrl.toString())
        assertFalse(valid.operationalUrl.toString().contains("utm_source"))
        assertFalse(valid.operationalUrl.toString().contains("si="))
    }
}

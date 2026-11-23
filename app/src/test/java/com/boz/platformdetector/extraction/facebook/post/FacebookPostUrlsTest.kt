package com.boz.platformdetector.extraction.facebook.post

import com.boz.platformdetector.extraction.facebook.FacebookUrls
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class FacebookPostUrlsTest {
    @Test fun acceptsStoryPhotoGroupAndShareForms() {
        val paths = listOf("/science/posts/123", "/science/posts/pfbidExample", "/permalink.php?story_fbid=123&id=42",
            "/story.php?story_fbid=pfbidExample&id=42", "/groups/42/posts/123", "/groups/42/permalink/123",
            "/photo.php?fbid=123&set=a.42", "/photo?fbid=123", "/science/photos/pcb.42/123", "/share/p/token", "/share/token")
        for (host in listOf("facebook.com", "www.facebook.com", "m.facebook.com", "web.facebook.com")) for (path in paths) {
            val parsed = checkNotNull(FacebookPostUrls.parse("https://$host$path".toHttpUrl()))
            assertEquals("www.facebook.com", parsed.url.host)
        }
    }
    @Test fun videoAlwaysWins() {
        for (path in listOf("/reel/123", "/watch/?v=123", "/science/videos/123", "/share/r/token", "/share/v/token")) {
            val url = "https://facebook.com$path".toHttpUrl()
            assertNotNull(FacebookUrls.parse(url)); assertNull(FacebookPostUrls.parse(url))
        }
        assertNull(FacebookPostUrls.parse("https://fb.watch/token".toHttpUrl()))
    }
    @Test fun rejectsInvalidHostsCredentialsAndShapes() {
        for (url in listOf("https://evilfacebook.com/a/posts/123", "https://evil.facebook.com/a/posts/123", "https://facebook.com/profile",
            "https://u:p@facebook.com/a/posts/123", "https://facebook.com/a/posts/nope", "https://facebook.com/photo?fbid=nope")) assertNull(FacebookPostUrls.parse(url.toHttpUrl()))
    }
    @Test fun removesTrackingAndFragmentsKeepsSemanticQuery() {
        val target = checkNotNull(FacebookPostUrls.parse("https://m.facebook.com/permalink.php?story_fbid=123&id=42&tracking=remove#fragment".toHttpUrl()))
        assertEquals("story_fbid=123&id=42", target.url.encodedQuery); assertNull(target.url.fragment)
    }
}

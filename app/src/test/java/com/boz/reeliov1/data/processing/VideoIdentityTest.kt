package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.local.AliasKinds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The identity rule that decides whether a link may be compared with a completed reel at all.
 *
 * Every assertion here is about *not* over-matching: a wrong duplicate skips a paid pipeline and tells
 * the user their new video is an old one, which is worse than paying twice.
 */
class VideoIdentityTest {

    @Test
    fun everySpellingOfOneYouTubeVideoYieldsOneIdentity() {
        val expected = VideoIdentity.of("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        assertNotNull(expected)
        val spellings = listOf(
            "https://youtu.be/dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ?t=42",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PL123&index=4",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ#t=10",
        )
        for (url in spellings) {
            val identity = VideoIdentity.of(url)
            assertNotNull("$url must be a supported video link", identity)
            assertEquals("$url must resolve to the same content id", "YOUTUBE:dQw4w9WgXcQ", identity!!.platformId)
            assertEquals("$url must resolve to the same claim key", expected!!.key, identity.key)
            assertTrue(
                "$url must match the same platform-id alias",
                identity.aliases.any { it.first == AliasKinds.PLATFORM_ID && it.second == "YOUTUBE:dQw4w9WgXcQ" },
            )
        }
    }

    @Test
    fun differentVideosNeverShareAnIdentity() {
        val a = VideoIdentity.of("https://youtu.be/dQw4w9WgXcQ")!!
        val b = VideoIdentity.of("https://youtu.be/dQw4w9WgXcR")!!
        val c = VideoIdentity.of("https://www.instagram.com/reel/Cxxxxxxxxxx/")!!
        assertNotEquals(a.key, b.key)
        assertNotEquals(a.key, c.key)
        assertEquals("INSTAGRAM:Cxxxxxxxxxx", c.platformId)
        assertTrue("the hashed alias sets must not intersect", a.aliases.intersect(c.aliases.toSet()).isEmpty())
    }

    @Test
    fun oneInstagramVideoHasTheSameIdentityAsAReelAndAsAPost() {
        val reel = VideoIdentity.of("https://www.instagram.com/reel/Cxxxxxxxxxx/")
        val post = VideoIdentity.of("https://www.instagram.com/p/Cxxxxxxxxxx/")
        assertNotNull(reel)
        assertNotNull(post)
        assertEquals(reel!!.platformId, post!!.platformId)
    }

    @Test
    fun anUnresolvedShareTokenIsNotAnIdentity() {
        // The token only becomes a content id after the platform resolves it. Claiming it now would be a
        // guess, so the identity keeps the URL aliases and states no platform id.
        val identity = VideoIdentity.of("https://www.tiktok.com/t/ZTRabcdefg/")
        assertNotNull("the link is still processable", identity)
        assertNull("a share token must not be used as a content id", identity!!.platformId)
        assertTrue(identity.aliases.any { it.second.startsWith("https://") })
    }

    @Test
    fun aTikTokPhotoPostIsNotAVideoIdentity() {
        assertNull(VideoIdentity.of("https://www.tiktok.com/@user/photo/7300000000000000000"))
    }

    @Test
    fun unsupportedAndHostileLinksHaveNoIdentity() {
        for (url in listOf(
            "",
            "   ",
            "not a url",
            "https://example.com/watch?v=dQw4w9WgXcQ",
            "javascript:alert(1)",
            "https://www.youtube.com/watch?v=short",
            "https://www.youtube.com/watch?v=dQw4w9WgXc",
        )) {
            assertNull("$url must not produce an identity", VideoIdentity.of(url))
        }
    }

    @Test
    fun aPlainHttpLinkIsNormalisedRatherThanRefused() {
        // The validator owns this rule: it reports what the pipeline will actually fetch. The identity only
        // mirrors it, so the same video cannot be two identities depending on how it was typed.
        val http = VideoIdentity.of("http://www.youtube.com/watch?v=dQw4w9WgXcQ")
        val https = VideoIdentity.of("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        assertEquals(https!!.key, http!!.key)
    }
}

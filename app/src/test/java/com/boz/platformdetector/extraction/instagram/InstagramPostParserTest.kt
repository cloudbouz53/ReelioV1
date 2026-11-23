package com.boz.platformdetector.extraction.instagram

import com.boz.platformdetector.extraction.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class InstagramPostParserTest {
    internal fun parse(name: String, code: String): UnifiedMedia {
        val url = "https://www.instagram.com/p/$code/".toHttpUrl()
        return InstagramPayload.parse(requireNotNull(javaClass.getResource("/fixtures/instagram/$name.html")).readText(),
            checkNotNull(InstagramUrl.parse(url)), 200, url)
    }
    @Test fun singleImageKeepsCaptionCreatorPublishedAtAndFirstCandidate() {
        val media = parse("post-single-image", "PostImage01")
        assertEquals(ContentType.IMAGE, media.contentType)
        assertEquals("public_science", media.creator)
        assertEquals("A public science update with useful details for readers.", media.caption)
        assertNotNull(media.publishedAt)
        assertEquals("/media-1.jpg", media.images.first().url.encodedPath)
        assertNull(media.images.first().width); assertNull(media.images.first().height)
        // Preserve the existing standalone-image candidate contract (InstagramParserTest).
    }
    @Test fun imageCarouselOrderedItemIndexes() {
        val media = parse("post-carousel-images", "PostImages1")
        assertEquals(ContentType.CAROUSEL, media.contentType)
        assertEquals(listOf(0, 1), media.images.map { it.itemIndex }.distinct())
        assertTrue(media.streams.isEmpty()); assertTrue(media.posters.isEmpty())
        assertNull(media.images.first { it.itemIndex == 0 }.width)
        assertNull(media.images.first { it.itemIndex == 1 }.height)
    }
    @Test fun mixedCarouselCapturesVideoPostersNotImages() {
        val media = parse("post-carousel-mixed", "PostMixed01")
        assertEquals(listOf(0, 1, 4, 5, 6), media.images.map { it.itemIndex }.distinct())
        assertEquals(listOf(2, 3), media.posters.map { it.itemIndex }.distinct())
        assertEquals(listOf(2, 3), media.streams.map { it.itemIndex }.distinct())
        assertTrue(media.images.none { it.itemIndex in setOf(2, 3) })
    }
    @Test fun standaloneVideoDoesNotGainCarouselPosters() {
        val media = parse("reel", "DeTUk4sDSp-")
        assertEquals(ContentType.VIDEO, media.contentType); assertTrue(media.posters.isEmpty())
    }
}

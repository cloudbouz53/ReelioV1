package com.boz.platformdetector.extraction.facebook.post

import com.boz.platformdetector.extraction.*
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class FacebookPostParserTest {
    internal fun fixture(name: String) = requireNotNull(javaClass.getResource("/fixtures/facebook/$name.html")).readText()
    internal fun target(path: String = "/science/posts/123456789") = checkNotNull(FacebookPostUrls.parse("https://www.facebook.com$path".toHttpUrl()))
    internal fun parse(name: String, path: String = "/science/posts/123456789") = runBlocking {
        val target = target(path)
        val found = FacebookSjsReader(target).read(Buffer().writeUtf8(fixture(name)))
        found.candidate.media(target, found.strategy)
    }
    @Test fun storyNodeSinglePhoto() {
        val media = parse("post-single-photo")
        assertEquals(ContentType.IMAGE, media.contentType)
        assertEquals("123456789", media.contentId)
        assertEquals("Public Science", media.creator)
        assertNotNull(media.caption)
        assertNotNull(media.publishedAt)
        assertEquals("scontent.example.fbcdn.net", media.images.single().url.host)
        assertTrue(media.requestContext.headers.isEmpty())
    }
    @Test fun pfbidAndNumericLinksShareContentId() {
        assertEquals(parse("post-single-photo").contentId, parse("post-single-photo", "/science/posts/pfbidExampleToken").contentId)
    }
    @Test fun numericIdMismatchKeepsScanningThenIdMismatch() = runBlocking {
        val wrong = fixture("post-single-photo").replace("123456789", "999")
        val found = FacebookSjsReader(target()).read(Buffer().writeUtf8(wrong + fixture("post-single-photo")))
        assertEquals("123456789", found.candidate.postId)
        try { FacebookSjsReader(target()).read(Buffer().writeUtf8(wrong)); fail("Expected mismatch") }
        catch (e: ExtractionException) { assertEquals(ErrorCategory.ID_MISMATCH, e.error.category); assertEquals("story-id", e.error.detail) }
    }
    @Test fun photoRouteCurrMedia() {
        val media = parse("photo-page", "/photo.php?fbid=987654321")
        assertEquals(ContentType.IMAGE, media.contentType)
        assertEquals("facebook-post-photo", media.strategy)
        assertEquals(1, media.images.size)
    }
    @Test fun photoRouteContentIdPrefersContainerStoryPostId() = runBlocking {
        val t = target("/photo.php?fbid=987654321")
        val html = """<script data-sjs>{"data":{"currMedia":{"__typename":"Photo","id":"987654321","image":{"uri":"https://scontent.example.fbcdn.net/a.jpg"},"container_story":{"post_id":"111"},"creation_story":{"post_id":"222"}}}}</script>"""
        val found = FacebookSjsReader(t).read(Buffer().writeUtf8(html))
        assertEquals("111", found.candidate.media(t, found.strategy).contentId)
        val fallback = FacebookSjsReader(t).read(Buffer().writeUtf8(html.replace("\"container_story\":{\"post_id\":\"111\"},", "").replace("\"post_id\":\"222\"", "\"message\":{\"text\":\"Caption\"}")))
        assertEquals("photo_987654321", fallback.candidate.media(t, fallback.strategy).contentId)
    }
    @Test fun textOnlyStoryExperimental() { assertEquals(ContentType.TEXT, parse("post-text-only.synthetic").contentType) }
    @Test fun multiPhotoSubattachmentsExperimental() {
        val media = parse("post-multi-photo.synthetic")
        assertEquals(ContentType.CAROUSEL, media.contentType)
        assertEquals(listOf(0, 1), media.images.map { it.itemIndex })
    }
    @Test fun recommendationAndUnrelatedPhotoAreIgnored() = runBlocking {
        val html = fixture("post-single-photo").replace("\"node_v2\"", "\"feed_story\"")
        try { FacebookSjsReader(target()).read(Buffer().writeUtf8(html)); fail("Expected drift") }
        catch (e: ExtractionException) { assertEquals(ErrorCategory.PARSE_DRIFT, e.error.category) }
    }
}

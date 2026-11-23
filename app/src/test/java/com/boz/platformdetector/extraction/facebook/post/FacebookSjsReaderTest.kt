package com.boz.platformdetector.extraction.facebook.post

import com.boz.platformdetector.extraction.*
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class FacebookSjsReaderTest {
    private val parser = FacebookPostParserTest()
    private fun fixture() = parser.fixture("post-single-photo")
    @Test fun targetBeforeSixMiBInPaddedTenMiBPageIsFoundWithoutBufferingPage() = runBlocking {
        val source = Buffer().writeUtf8(" ".repeat(5 * 1024 * 1024)).writeUtf8(fixture()).writeUtf8(" ".repeat(5 * 1024 * 1024))
        val reader = FacebookSjsReader(parser.target())
        assertEquals("123456789", reader.read(source).candidate.postId)
        assertTrue(reader.bytesRead < 7 * 1024 * 1024); assertTrue(source.size > 3 * 1024 * 1024)
    }
    @Test fun targetAfterSixteenMiBYieldsPageLimit() = runBlocking {
        failure(" ".repeat(16 * 1024 * 1024) + fixture(), "page-limit")
    }
    @Test fun oversizeBlockSkippedNotFatal() = runBlocking {
        val reader = FacebookSjsReader(parser.target())
        val source = Buffer().writeUtf8("<script data-sjs>\"" + "x".repeat(3 * 1024 * 1024) + "\"</script>" + fixture())
        assertEquals("123456789", reader.read(source).candidate.postId); assertEquals(1, reader.skippedBlocks)
    }
    @Test fun stopsReadingAfterGraceWindow() = runBlocking {
        val reader = FacebookSjsReader(parser.target())
        val source = Buffer().writeUtf8(fixture()).writeUtf8(" ".repeat(10 * 1024 * 1024))
        reader.read(source)
        assertTrue(reader.bytesRead <= fixture().toByteArray().size + FacebookSjsReader.GRACE_BYTES + 65536)
        assertTrue(source.size > 8 * 1024 * 1024)
    }
    @Test fun graceWindowMergesLateSubattachmentBlock() = runBlocking {
        val later = parser.fixture("post-multi-photo.synthetic")
        val reader = FacebookSjsReader(parser.target())
        val result = reader.read(Buffer().writeUtf8(fixture() + " ".repeat(128 * 1024) + later))
        assertEquals(3, result.candidate.photos.size)
    }
    @Test fun scriptNodeDepthAndPrefixClassificationBounds() = runBlocking {
        failure("<script>{}</script>".repeat(4001), "script-limit")
        failure("<script data-sjs>" + "[".repeat(81) + "0" + "]".repeat(81) + "</script>", "json-limit")
        failure("<script data-sjs>[" + "0,".repeat(600000) + "0]</script>", "json-limit")
        for ((html, category) in listOf("<form id='login_form'></form>" to ErrorCategory.LOGIN_REQUIRED,
            "<form action='/checkpoint/'></form>" to ErrorCategory.BOT_CHECK, "This content isn&#39;t available" to ErrorCategory.CONTENT_UNAVAILABLE)) {
            try { FacebookSjsReader(parser.target()).read(Buffer().writeUtf8(html)); fail("Expected failure") }
            catch (e: ExtractionException) { assertEquals(category, e.error.category) }
        }
    }
    @Test fun splitTagsUppercaseEntitiesAndUtf8ArePreserved() = runBlocking {
        val html = fixture().replace("<script", "<SCRIPT").replace("</script>", "</SCRIPT >").replace("A public science update with useful details for readers.", "علم الفضاء < مثال >")
        val result = FacebookSjsReader(parser.target()).read(Buffer().writeUtf8(" ".repeat(65530) + html))
        assertEquals("علم الفضاء < مثال >", result.candidate.text)
        val encoded = "<script data-sjs>" + "{\"data\":{\"node_v2\":{\"__typename\":\"Story\",\"post_id\":\"123456789\",\"message\":{\"text\":\"Hello\"}}}}".replace("\"", "&quot;").replace("{", "&#123;").replace("}", "&#125;") + "</script>"
        assertEquals("Hello", FacebookSjsReader(parser.target()).read(Buffer().writeUtf8(encoded)).candidate.text)
    }
    @Test fun textBeforeLatePhotoDoesNotStartGraceWindow() = runBlocking {
        for (flag in listOf("null", "false")) {
            val early = parser.fixture("post-text-only.synthetic").replace("is_text_only_story\":true", "is_text_only_story\":$flag")
            val reader = FacebookSjsReader(parser.target())
            val result = reader.read(Buffer().writeUtf8(early + " ".repeat(2 * 1024 * 1024) + fixture()))
            assertEquals(1, result.candidate.photos.size)
            assertEquals(ContentType.IMAGE, result.candidate.media(parser.target(), result.strategy).contentType)
        }
    }
    @Test fun unconfirmedTextReadsToEofOrPageCap() = runBlocking {
        val early = parser.fixture("post-text-only.synthetic").replace("is_text_only_story\":true", "is_text_only_story\":false")
        for (padding in listOf(2 * 1024 * 1024, 17 * 1024 * 1024)) {
            val source = Buffer().writeUtf8(early + " ".repeat(padding))
            val total = source.size
            val reader = FacebookSjsReader(parser.target())
            val result = reader.read(source)
            assertEquals(ContentType.TEXT, result.candidate.media(parser.target(), result.strategy).contentType)
            assertEquals(minOf(total, FacebookSjsReader.MAX_POST_PAGE_BYTES), reader.bytesRead)
        }
    }
    @Test fun explicitTextOnlyStillStartsGraceWindow() = runBlocking {
        val source = Buffer().writeUtf8(parser.fixture("post-text-only.synthetic") + " ".repeat(3 * 1024 * 1024))
        FacebookSjsReader(parser.target()).read(source)
        assertTrue(source.size > 1024 * 1024)
    }
    @Test fun strayLessThanBeforeScriptDoesNotSwallowTag() = runBlocking {
        val result = FacebookSjsReader(parser.target()).read(Buffer().writeUtf8("stray < text " + fixture()))
        assertEquals(1, result.candidate.photos.size)
    }

    private suspend fun failure(html: String, detail: String) {
        try { FacebookSjsReader(parser.target()).read(Buffer().writeUtf8(html)); fail("Expected $detail") }
        catch (e: ExtractionException) { assertEquals(ErrorCategory.PARSE_DRIFT, e.error.category); assertEquals(detail, e.error.detail) }
    }
}

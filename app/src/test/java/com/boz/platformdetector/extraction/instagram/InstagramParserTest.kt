package com.boz.platformdetector.extraction.instagram

import com.boz.platformdetector.extraction.ContentType
import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ExtractionException
import com.boz.platformdetector.extraction.StreamKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class InstagramParserTest {
    private val reel = InstagramUrl.parse("https://www.instagram.com/reel/DeTUk4sDSp-/".toHttpUrl())
    private val post = InstagramUrl.parse("https://www.instagram.com/p/DeJ28eTxo4s/".toHttpUrl())

    @Test fun normalizesEverySupportedRouteAndPresentation() {
        for (host in listOf("instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am", "www.instagr.am")) {
            for (route in listOf("p", "reel", "reels", "tv")) {
                for (prefix in listOf("", "nasa/")) {
                    for (suffix in listOf("", "/", "/?igsh=removed&utm_source=share#ignored")) {
                        val parsed = InstagramUrl.parse("http://$host/$prefix$route/DeTUk4sDSp-$suffix".toHttpUrl())
                        assertEquals("DeTUk4sDSp-", parsed.shortcode)
                        assertEquals("https://www.instagram.com/${if (route == "reels") "reel" else route}/DeTUk4sDSp-/", parsed.canonical.toString())
                    }
                }
            }
        }
    }

    @Test fun rejectsInvalidShortcodesHostsAndPaths() {
        listOf("https://instagram.com/p/", "https://instagram.com/", "https://instagram.com/nasa/",
            "https://instagram.com/p/abcdefghijkl/", "https://instagram.com/p/abc.def/",
            "https://instagram.com/p/%44eTUk4sDSp-/", "https://instagram.com/p/a/extra/",
            "https://instagram.com/p/a//", "https://evil.instagram.com/p/a/",
            "https://instagram.com:123/p/a/", "https://user:secret@instagram.com/p/a/",
            "https://instagram.com/a/b/p/abc/", "https://instagram.com/stories/a/")
            .forEach { input -> expect(ErrorCategory.INVALID_URL) { InstagramUrl.parse(input.toHttpUrl()) } }
    }

    @Test fun convertsInstagramBase64ShortcodesWithoutOverflow() {
        assertEquals("4004634989362489982", reel.mediaPk)
        mapOf("A" to "0", "B" to "1", "-" to "62", "_" to "63", "BA" to "64",
            "___________" to "73786976294838206463").forEach { (code, pk) ->
            assertEquals(pk, InstagramUrl.parse("https://instagram.com/p/$code".toHttpUrl()).mediaPk)
        }
    }

    @Test fun syntheticReelMapsProgressiveDashMetadataCaptionAndOwner() {
        val media = InstagramPayload.parse(fixture("reel.html"), reel, 200, reel.canonical)
        assertEquals(ContentType.VIDEO, media.contentType)
        assertNull(media.title)
        assertEquals("fixture_creator", media.creator)
        assertTrue(media.caption!!.startsWith("SYNTHETIC:"))
        assertEquals(43.766666, media.durationSeconds!!, 0.000001)
        assertEquals("cdn.example.test", media.thumbnailUrl!!.host)
        val progressive = media.streams.filter { it.kind == StreamKind.PROGRESSIVE }
        assertEquals(3, progressive.size)
        assertEquals(setOf("type-101", "type-102", "type-103"), progressive.map { it.qualityLabel }.toSet())
        assertTrue(progressive.all { it.width == null && it.height == null })
        assertEquals(6, media.streams.count { it.kind == StreamKind.VIDEO_ONLY })
        val video = media.streams.first { it.kind == StreamKind.VIDEO_ONLY }
        assertEquals(718, video.width)
        assertEquals(1276, video.height)
        assertEquals(59907L, video.bitrate)
        assertEquals(30.0, video.fps!!, 0.0)
        assertTrue(video.codec!!.startsWith("vp09"))
        assertEquals(1, media.streams.count { it.kind == StreamKind.AUDIO_ONLY })
        assertTrue(media.streams.single { it.kind == StreamKind.DASH_MANIFEST }.inlineManifest!!.contains("<MPD"))
        assertEquals(2_147_483_647_000L, media.expiresAt)
        assertNotNull(media.thumbnailUrl)
        assertTrue(media.images.isEmpty())
        assertTrue(media.requestContext.headers.isEmpty())
        assertTrue(media.requestContext.cookies.isEmpty())
        assertTrue(media.streams.all { it.itemIndex == null })
    }

    @Test fun syntheticImagePostMapsAllImageQualitiesWithoutVideoStreams() {
        val media = InstagramPayload.parse(fixture("post.html"), post, 200, post.canonical)
        assertEquals(ContentType.IMAGE, media.contentType)
        assertEquals("fixture_image_creator", media.creator)
        assertTrue(media.images.size > 1)
        // Today's image candidate objects omit dimensions; do not invent a size per quality.
        assertTrue(media.images.all { it.width == null && it.height == null })
        assertTrue(media.streams.isEmpty())
        assertTrue(media.images.all { it.itemIndex == null })
    }

    @Test fun captionDecodesNumericEntitiesWithoutLosingUnicodeOrInvalidLiterals() {
        val html = """<script type="application/json">{"code":"DeTUk4sDSp-","caption":{"text":"مرحبا &#127895;️ &#x1F534; &amp; &#10;#redmi &#xD800; &#99999999;"},"video_versions":[{"url":"https://cdn.example.test/video.mp4"}]}</script>"""
        val media = InstagramPayload.parse(html, reel, 200, reel.canonical)
        assertEquals("مرحبا 🎗️ 🔴 & \n#redmi &#xD800; &#99999999;", media.caption)
    }

    @Test fun mapsExplicitCandidateDimensionsAndVersionType() {
        val video = """<script type="application/json">{"code":"DeTUk4sDSp-","video_versions":[{"url":"https://cdn.example.test/video.mp4?oe=7FFFFFFF","width":720,"height":1280,"type":101}]}</script>"""
        val stream = InstagramPayload.parse(video, reel, 200, reel.canonical).streams.single()
        assertEquals(720, stream.width)
        assertEquals(1280, stream.height)
        assertEquals("type-101", stream.qualityLabel)
        val image = """<script type="application/ld+json">{"code":"DeTUk4sDSp-","image_versions2":{"candidates":[{"url":"https://cdn.example.test/image.jpg?oe=7FFFFFFF","width":1000,"height":800}]}}</script>"""
        val mediaImage = InstagramPayload.parse(image, reel, 200, reel.canonical).images.single()
        assertEquals(1000, mediaImage.width)
        assertEquals(800, mediaImage.height)
    }

    @Test fun discoversAcrossBlocksEscapedJsonAndTargetAfterUnrelatedMedia() {
        val matching = body("reel.html", reel)
        val unrelated = JsonObject(matching + ("code" to JsonPrimitive("OtherCode")))
        for (type in listOf("application/json", "application/ld+json")) {
            val html = "<script type='$type'>{bad-json}</script>" +
                script(JsonObject(mapOf("items" to JsonArray(listOf(unrelated)))), type) +
                script(JsonObject(mapOf("encoded" to JsonPrimitive(JsonObject(mapOf("items" to JsonArray(listOf(matching)))).toString()))), type)
            val media = InstagramPayload.parse(html, reel, 200, reel.canonical)
            assertEquals(reel.shortcode, media.contentId)
            assertEquals(3, media.streams.count { it.kind == StreamKind.PROGRESSIVE })
        }
    }

    @Test fun numericPkMatchRequiresNoConflictingExplicitShortcode() {
        val media = body("reel.html", reel)
        val numeric = JsonObject(media - "code")
        assertTrue(InstagramPayload.discover(script(numeric), reel).targetMatched)
        val wrong = JsonObject(numeric + ("code" to JsonPrimitive("OtherCode")))
        assertFalse(InstagramPayload.discover(script(wrong), reel).targetMatched)
        expect(ErrorCategory.PARSE_DRIFT) { InstagramPayload.parse(script(wrong), reel, 200, reel.canonical) }
    }

    @Test fun mixedCarouselUsesEveryItemAndDeduplicatesVideoVersions() {
        val image = body("post.html", post)
        val video = body("reel.html", reel)
        val versions = video["video_versions"] as JsonArray
        val duplicate = JsonObject(video + ("video_versions" to JsonArray(versions + versions)))
        val carousel = JsonObject(mapOf("code" to JsonPrimitive(reel.shortcode), "media_type" to JsonPrimitive(8),
            "carousel_media" to JsonArray(listOf(image, duplicate))))
        val media = InstagramPayload.parse(script(carousel), reel, 200, reel.canonical)
        assertEquals(ContentType.CAROUSEL, media.contentType)
        assertEquals(3, media.streams.count { it.kind == StreamKind.PROGRESSIVE })
        assertTrue(media.streams.all { it.itemIndex == 1 })
        assertEquals(InstagramPayload.parse(fixture("post.html"), post, 200, post.canonical).images.map {
            it.copy(itemIndex = 0)
        }, media.images)
        assertNull(media.durationSeconds)
    }

    @Test fun carouselPreservesOriginalPositionsAndRepeatedUrlsAcrossItems() {
        val image = body("post.html", post)
        val video = body("reel.html", reel)
        val carousel = JsonObject(mapOf("code" to JsonPrimitive(reel.shortcode), "carousel_media" to
            JsonArray(listOf(image, video, JsonNull, video, image))))
        val media = InstagramPayload.parse(script(carousel), reel, 200, reel.canonical)
        assertEquals(setOf(1, 3), media.streams.map { it.itemIndex }.toSet())
        for (kind in listOf(StreamKind.PROGRESSIVE, StreamKind.DASH_MANIFEST, StreamKind.VIDEO_ONLY, StreamKind.AUDIO_ONLY)) {
            assertEquals(media.streams.filter { it.itemIndex == 1 && it.kind == kind }.map { it.url },
                media.streams.filter { it.itemIndex == 3 && it.kind == kind }.map { it.url })
            assertTrue(media.streams.any { it.itemIndex == 1 && it.kind == kind })
        }
        assertEquals(6, media.streams.count { it.kind == StreamKind.PROGRESSIVE })
        assertEquals(setOf(0, 4), media.images.map { it.itemIndex }.toSet())
        assertEquals(media.images.filter { it.itemIndex == 0 }.map { it.url },
            media.images.filter { it.itemIndex == 4 }.map { it.url })
    }

    @Test fun classifiesHttpErrorsLoginShellPrivateAndUnknownPayloads() {
        for ((status, category) in mapOf(404 to ErrorCategory.CONTENT_NOT_FOUND, 429 to ErrorCategory.RATE_LIMITED,
            401 to ErrorCategory.LOGIN_REQUIRED, 503 to ErrorCategory.HTTP_FAILURE)) {
            expect(category) { InstagramPayload.parse("", reel, status, reel.canonical) }
        }
        expect(ErrorCategory.LOGIN_REQUIRED) { InstagramPayload.parse("", reel, 200, "https://instagram.com/accounts/login/".toHttpUrl()) }
        mapOf("<p>Please wait a few minutes before you try again.</p>" to ErrorCategory.RATE_LIMITED,
            "<h2>Sorry, this page isn't available.</h2>" to ErrorCategory.CONTENT_NOT_FOUND,
            "<input name='username'><input name='password'>" to ErrorCategory.LOGIN_REQUIRED,
            "<h1>Log in to continue</h1>" to ErrorCategory.LOGIN_REQUIRED,
            "<p>This account is private</p>" to ErrorCategory.PRIVATE_CONTENT,
            "<p>Confirm you're human</p>" to ErrorCategory.CHALLENGE_REQUIRED,
            "<html><body><div id='root'></div></body></html>" to ErrorCategory.NO_MEDIA).forEach { (html, category) ->
            expect(category) { InstagramPayload.parse(html, reel, 200, reel.canonical) }
        }
        expect(ErrorCategory.NO_MEDIA) {
            InstagramPayload.parse("<script type='application/json'>{\"translations\":[\"Please wait a few minutes\",\"login_required\"]}</script><a href='/accounts/login/'>Log in</a>", reel, 200, reel.canonical)
        }
        expect(ErrorCategory.PRIVATE_CONTENT) {
            val private = JsonObject(body("reel.html", reel) + ("user" to JsonObject(mapOf("is_private" to JsonPrimitive(true)))))
            InstagramPayload.parse(script(private), reel, 200, reel.canonical)
        }
        expect(ErrorCategory.LOGIN_REQUIRED) {
            InstagramPayload.parse(script(JsonObject(mapOf("code" to JsonPrimitive(reel.shortcode),
                "__typename" to JsonPrimitive("XIGPolarisVideoMedia"), "gating_ruling" to JsonPrimitive("LOGIN_REQUIRED")))), reel, 200, reel.canonical)
        }
        expect(ErrorCategory.PARSE_DRIFT) {
            InstagramPayload.parse(script(JsonObject(mapOf("code" to JsonPrimitive(reel.shortcode),
                "__typename" to JsonPrimitive("XIGPolarisNewMedia"), "new_format" to JsonPrimitive(true)))), reel, 200, reel.canonical)
        }
    }

    @Test fun discoveryStopsAtDepthBound() {
        var value = body("reel.html", reel)
        repeat(70) { value = JsonObject(mapOf("nested" to value)) }
        assertNull(InstagramPayload.discover(script(value), reel).media)
    }

    @Test fun dashResolvesRelativeBaseUrlsInheritsMetadataAndRejectsEntities() {
        val xml = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" mediaPresentationDuration="PT1M2.5S"><BaseURL>https://cdn.example.test/root/</BaseURL><Period><AdaptationSet mimeType="video/mp4" codecs="avc1" width="640" height="360"><BaseURL>video/</BaseURL><Representation bandwidth="100000" frameRate="30000/1001"><BaseURL>file.mp4?oe=7fffffff&amp;q=1</BaseURL></Representation></AdaptationSet></Period></MPD>"""
        val parsed = InstagramDash.parse(xml, reel.canonical)
        assertEquals(62.5, parsed.durationSeconds!!, 0.0)
        val stream = parsed.streams.single()
        assertEquals("https://cdn.example.test/root/video/file.mp4?oe=7fffffff&q=1", stream.url.toString())
        assertEquals("avc1", stream.codec)
        assertEquals(640, stream.width)
        assertEquals(360, stream.height)
        assertEquals(29.97002997, stream.fps!!, 0.0000001)
        assertTrue(InstagramDash.parse("<!DOCTYPE MPD [<!ENTITY x SYSTEM 'https://example.test/'>]>$xml", reel.canonical).streams.isEmpty())
        assertTrue(InstagramDash.parse("<MPD><broken>", reel.canonical).streams.isEmpty())
        assertTrue(InstagramDash.parse(" ".repeat(262_145), reel.canonical).streams.isEmpty())
    }

    @Test fun parsesHexExpiryWithoutOverflowOrMisreadingOtherParameters() {
        assertEquals(2_147_483_647_000L, instagramExpiry("https://cdn.example.test/x?oe=7fFfFfFf".toHttpUrl()))
        for (query in listOf("", "?oe=", "?oe=-1", "?oe=garbage", "?oe=FFFFFFFFFFFFFFFF", "?oe=7FFFFFFFFFFFFFFF", "?oe=0", "?oh=7fffffff")) {
            assertNull(instagramExpiry("https://cdn.example.test/x$query".toHttpUrl()))
        }
    }

    @Test fun dashSegmentAssemblyIsInheritedAndOnlyTheManifestIsEmitted() {
        val template = "<MPD>ROOT<BaseURL>https://cdn.example.test/root/</BaseURL><Period>PERIOD<AdaptationSet mimeType=\"MIME\">ADAPTATION<Representation>REPRESENTATION<BaseURL>track.mp4</BaseURL></Representation></AdaptationSet></Period></MPD>"
        for (mime in listOf("video/mp4", "audio/mp4")) {
            for (level in listOf("ROOT", "PERIOD", "ADAPTATION", "REPRESENTATION")) {
                for (segment in listOf("SegmentTemplate", "SegmentList")) {
                    val xml = template.replace("MIME", mime).replace(level, "<$segment/>")
                        .replace("ROOT", "").replace("PERIOD", "").replace("ADAPTATION", "").replace("REPRESENTATION", "")
                    assertTrue(InstagramDash.parse(xml, reel.canonical).streams.isEmpty())
                    val body = JsonObject(mapOf("code" to JsonPrimitive(reel.shortcode),
                        "video_dash_manifest" to JsonPrimitive(xml)))
                    val media = InstagramPayload.parse(script(body), reel, 200, reel.canonical)
                    assertEquals(StreamKind.DASH_MANIFEST, media.streams.single().kind)
                    assertEquals(xml, media.streams.single().inlineManifest)
                }
            }
        }
    }

    private fun body(name: String, target: InstagramUrl): JsonObject = InstagramPayload.discover(fixture(name), target).media!!
    private fun script(value: JsonObject, type: String = "application/json") = "<script type='$type' data-sjs>$value</script>"
    private fun fixture(name: String): String = requireNotNull(javaClass.getResource("/fixtures/instagram/$name")).readText()
    private fun expect(category: ErrorCategory, action: () -> Unit) {
        try { action(); fail("Expected $category") }
        catch (exception: ExtractionException) { assertEquals(category, exception.error.category) }
    }
}

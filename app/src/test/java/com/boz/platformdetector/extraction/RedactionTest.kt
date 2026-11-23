package com.boz.platformdetector.extraction

import com.boz.platformdetector.extraction.facebook.FacebookUrl
import com.boz.platformdetector.extraction.instagram.InstagramDash
import com.boz.platformdetector.extraction.instagram.InstagramPayload
import com.boz.platformdetector.extraction.instagram.InstagramUrl
import com.boz.platformdetector.extraction.tiktok.TiktokChallenge
import com.boz.platformdetector.extraction.tiktok.TiktokUrl
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class RedactionTest {
    private val url = "https://user-secret:password-secret@cdn.example.com/path-secret/file?sig=query-secret#fragment-secret".toHttpUrl()
    private val context = RequestContext(mapOf("Authorization" to "auth-secret"), mapOf("sid" to "cookie-secret"))
    private val stream = MediaStream(url, StreamKind.DASH_MANIFEST, codec = "codec-secret",
        qualityLabel = "quality-secret", requestContext = context, inlineManifest = "<MPD>manifest-secret</MPD>")
    private val payload = JsonObject(mapOf("opaque" to JsonPrimitive("payload-secret")))
    private val secrets = listOf("user-secret", "password-secret", "path-secret", "query-secret", "fragment-secret",
        "auth-secret", "cookie-secret", "codec-secret", "quality-secret", "manifest-secret", "payload-secret",
        "caption-secret", "creator-secret", "title-secret", "id-secret", "client-secret", "strategy-secret")

    private fun assertRedacted(value: Any) {
        val summary = value.toString()
        for (secret in secrets) assertFalse("Summary leaks a populated value", summary.contains(secret))
    }

    @Test fun populatedSuccessAndEveryMediaModelRedactAllFetchAndPostValues() {
        val image = MediaImage(url, width = 640, height = 480)
        val media = UnifiedMedia(Platform.INSTAGRAM, "id-secret", ContentType.CAROUSEL,
            title = "title-secret", caption = "caption-secret", creator = "creator-secret", thumbnailUrl = url,
            streams = listOf(stream), images = listOf(image), requestContext = context,
            sourceClient = "client-secret", strategy = "strategy-secret")
        val diagnostics = ExtractionDiagnostics(selectedStream = url.toString(), strategy = "strategy-secret",
            extras = mapOf("client" to "client-secret"))
        for (value in listOf(context, stream, image, media, diagnostics,
            ExtractionResult.Success(media, diagnostics), AdaptivePair(stream, stream))) assertRedacted(value)
        assertTrue(stream.toString().contains("DASH_MANIFEST"))
        assertTrue(stream.toString().contains("https://cdn.example.com/"))
        assertTrue(media.toString().contains("streams=1"))
        // Redaction is observational; callers still receive the original fetch data.
        assertEquals(url, stream.url)
        assertEquals("caption-secret", media.caption)
    }

    @Test fun platformUrlChallengeAndPayloadHoldersRedactOpaqueValues() {
        for (value in listOf(
            DetectedUrl(Platform.TIKTOK, url), FacebookUrl(url, "id-secret"),
            TiktokUrl(url, "id-secret"), InstagramUrl("id-secret", url),
            TiktokChallenge(payload, "payload-secret".toByteArray(), ByteArray(32), "cookie-secret", "sid" to "cookie-secret"),
            InstagramPayload.Discovery(payload, true, true), InstagramDash.Parsed(listOf(stream), 1.0),
        )) assertRedacted(value)
        Response.Builder().request(Request.Builder().url(url).build()).protocol(Protocol.HTTP_1_1)
            .code(200).message("OK").header("Set-Cookie", "sid=cookie-secret").body("payload-secret".toResponseBody())
            .build().use { assertRedacted(RedirectResolution(it, url, 1)) }
    }

    @Test fun privatePageHoldersNeverPrintBodiesOrRedirectLocations() {
        val instagram = Class.forName("com.boz.platformdetector.extraction.instagram.InstagramExtractor\$Page")
            .declaredConstructors.single().apply { isAccessible = true }.newInstance(200, url, "payload-secret")
        val tiktok = Class.forName("com.boz.platformdetector.extraction.tiktok.TiktokExtractor\$Page")
            .declaredConstructors.single().apply { isAccessible = true }.newInstance(200, "payload-secret", url.toString())
        assertRedacted(instagram)
        assertRedacted(tiktok)
    }
}

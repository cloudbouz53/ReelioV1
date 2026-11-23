package com.boz.platformdetector.extraction

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ExtractionEnginePostShapeTest {
    private fun image() = MediaImage("https://scontent.example.fbcdn.net/i.jpg".toHttpUrl(), itemIndex = 0)
    private fun stream() = MediaStream("https://scontent.example.fbcdn.net/v.mp4".toHttpUrl(), StreamKind.PROGRESSIVE, itemIndex = 1)
    private suspend fun extract(media: UnifiedMedia): Pair<ExtractionResult, Int> {
        var probes = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            probes++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                .header("Content-Type", "video/mp4").header("Content-Range", "bytes 0-15/100000")
                .body((byteArrayOf(0,0,0,16) + "ftypisom0000".toByteArray()).toResponseBody()).build()
        }.build()
        val extractor = object : MediaExtractor {
            override val platform = media.platform
            override fun supports(url: HttpUrl) = true
            override suspend fun extract(url: HttpUrl, context: ExtractionContext) = ExtractionResult.Success(media)
        }
        val host = when (media.platform) { Platform.FACEBOOK -> "facebook.com"; Platform.INSTAGRAM -> "instagram.com"; Platform.TIKTOK -> "tiktok.com"; Platform.YOUTUBE -> "youtube.com" }
        return ExtractionEngine(listOf(extractor), ExtractionHttpClient(client), validateTopN = 1).extract("https://$host/p/test") to probes
    }
    @Test fun mixedCarouselIsNotProbed() = runBlocking {
        for (platform in listOf(Platform.INSTAGRAM, Platform.FACEBOOK)) {
            val result = extract(UnifiedMedia(platform, "id", ContentType.CAROUSEL, images = listOf(image()), streams = listOf(stream())))
            assertTrue(result.first is ExtractionResult.Success); assertEquals(0, result.second)
        }
    }
    @Test fun videoPathStillProbesTopStream() = runBlocking {
        val result = extract(UnifiedMedia(Platform.INSTAGRAM, "id", ContentType.VIDEO, streams = listOf(stream())))
        assertTrue(result.first is ExtractionResult.Success); assertEquals(1, result.second)
    }
    @Test fun textIsNotFailedAndImageOnlyUnchanged() = runBlocking {
        for (type in listOf(ContentType.TEXT, ContentType.IMAGE)) {
            val result = extract(UnifiedMedia(Platform.FACEBOOK, "id", type, caption = "Text", images = if (type == ContentType.IMAGE) listOf(image()) else emptyList()))
            assertTrue(result.first is ExtractionResult.Success); assertEquals(0, result.second)
        }
    }
    @Test fun onlyIgFbCarouselsWithImagesSkipProbing() = runBlocking {
        for (platform in Platform.entries) {
            val result = extract(UnifiedMedia(platform, "id", ContentType.CAROUSEL, images = listOf(image()), streams = listOf(stream())))
            assertTrue(result.first is ExtractionResult.Success)
            assertEquals(if (platform in setOf(Platform.INSTAGRAM, Platform.FACEBOOK)) 0 else 1, result.second)
        }
        assertEquals(1, extract(UnifiedMedia(Platform.FACEBOOK, "id", ContentType.CAROUSEL, streams = listOf(stream()))).second)
    }
}

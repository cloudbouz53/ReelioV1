package com.boz.reeliov1.data.library

import com.boz.reeliov1.data.AppLanguage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** `ReelDto` is the on-disk shape of legacy reels, which the importer still reads. */
class ReelDtoTest {
    private val fixture: String get() = javaClass.classLoader!!.getResource("reel-response.json")!!.readText()

    @Test fun bilingualTitlesRoundTripAndLegacyFallbackPreserveContent() {
        val json = JSONObject(fixture)
        json.getJSONObject("processing").getJSONObject("ar").put("title", "فهم محتوى الفيديو")
        json.getJSONObject("processing").getJSONObject("en").put("title", "Understanding video content")
        val reel = ReelDto(json).toModel()
        val restored = ReelDto(ReelDto.fromModel(reel).put("revision", reel.revision)
            .put("created_at", reel.createdAt).put("updated_at", reel.updatedAt)).toModel()
        assertEquals(reel.processing, restored.processing)
        assertEquals("فهم محتوى الفيديو", reel.displayTitle(AppLanguage.ARABIC))
        assertEquals("Understanding video content", reel.displayTitle(AppLanguage.ENGLISH))
        val legacy = ReelDto(JSONObject(fixture)).toModel()
        assertEquals(legacy.metadata.title, legacy.displayTitle(AppLanguage.ARABIC))
        assertEquals(legacy.metadata.title, legacy.displayTitle(AppLanguage.ENGLISH))
    }

    @Test fun reelDtoMapsEveryFieldAndUnicodeInOrder() {
        val reel = ReelDto(JSONObject(fixture)).toModel()
        assertEquals("YOUTUBE:validation123", reel.identity.canonicalIdentity)
        assertEquals(Platform.YOUTUBE, reel.identity.platform)
        assertEquals(12345L, reel.metadata.durationMs)
        assertEquals("Reelio Test", reel.metadata.creator)
        assertEquals("https://youtu.be/validation123?si=test", reel.identity.originalUrl)
        assertEquals("reelio/validation/video.mp4", reel.media.video!!.persistent!!.objectKey)
        assertEquals("image/png", reel.media.thumbnail!!.persistent!!.mimeType)
        assertEquals(68L, reel.media.thumbnail.persistent.sizeBytes)
        assertEquals("Hello world. مرحباً بالعالم", reel.transcript!!.text)
        assertEquals("ar", reel.transcript.language)
        assertEquals(1000L, reel.transcript.segments[0].endMs)
        assertEquals(listOf("النقطة الأولى", "النقطة الثانية", "النقطة الثالثة"), reel.processing.ar!!.keyPoints)
        assertEquals(listOf("First point", "Second point", "Third point"), reel.processing.en!!.keyPoints)
        val encoded = ReelDto.fromModel(reel).apply {
            put("revision", reel.revision); put("created_at", reel.createdAt); put("updated_at", reel.updatedAt)
        }
        assertEquals(reel, ReelDto(encoded).toModel())
    }

    @Test fun appLanguageSelectsPersistedResultWithoutMutation() {
        val reel = ReelDto(JSONObject(fixture)).toModel()
        val before = ReelDto.fromModel(reel).toString()
        val ar = reel.processing.forLanguage(AppLanguage.ARABIC)
        val en = reel.processing.forLanguage(AppLanguage.ENGLISH)
        assertEquals("شرح عربي كامل", ar!!.explanation)
        assertEquals("ملخص عربي", ar.summary)
        assertEquals(3, ar.keyPoints.size)
        assertEquals("Complete English explanation", en!!.explanation)
        assertEquals("English summary", en.summary)
        assertEquals(3, en.keyPoints.size)
        assertSame(ar, reel.processing.ar)
        assertSame(en, reel.processing.en)
        assertEquals(before, ReelDto.fromModel(reel).toString())
    }
}

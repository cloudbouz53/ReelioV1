package com.boz.platformdetector.download

import com.boz.platformdetector.extraction.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class DownloadSelectionTest {
    private fun choose(streams: List<MediaStream>) = DownloadSelection.choose(streams, 29)
    private fun chooseSources(sources: List<TrackSource>) = DownloadSelection.chooseSources(sources, 29)
    private fun pairContainer(video: String?, audio: String?) = DownloadSelection.pairContainer(video, audio, 29)
    private fun stream(kind: StreamKind, height: Int? = null, codec: String? = null, item: Int? = null) =
        MediaStream("https://example.com/media".toHttpUrl(), kind, height = height, codec = codec,
            mimeType = "video/mp4", itemIndex = item)
    private val progressive = stream(StreamKind.PROGRESSIVE, 720, "avc1.64001f,mp4a.40.2")
    private val video = stream(StreamKind.VIDEO_ONLY, 1080, "avc1.640028")
    private val audio = stream(StreamKind.AUDIO_ONLY, codec = "mp4a.40.2")

    @Test fun pairOnlyWinsWhenHigherThanProgressive() {
        assertNotNull(choose(listOf(progressive, video, audio))!!.audio)
        assertNull(choose(listOf(progressive, video.copy(height = 720), audio))!!.audio)
        assertNull(choose(listOf(progressive, video.copy(height = 480), audio))!!.audio)
    }

    @Test fun directProgressiveWinsEqualHeightOverHigherBitrateHls() {
        val segmented = progressive.copy(url = "https://example.com/hls".toHttpUrl(), bitrate = 8000)
        val sources = listOf(TrackSource(segmented, listOf(SegmentResource(segmented.url))), TrackSource(progressive))
        assertEquals(progressive, chooseSources(sources)!!.video)
        assertEquals(segmented.copy(height = 1080), chooseSources(listOf(
            TrackSource(segmented.copy(height = 1080), sources.first().resources), TrackSource(progressive)))!!.video)
    }

    @Test fun directPairWinsEqualHeightOverSegmentedPairAndProgressiveStillWinsPairTie() {
        val family = SourceFamily()
        val segmentedVideo = video.copy(url = "https://example.com/hls-video".toHttpUrl(), bitrate = 8000)
        val segmentedAudio = audio.copy(url = "https://example.com/hls-audio".toHttpUrl(), bitrate = 8000)
        val sources = listOf(
            TrackSource(segmentedVideo, listOf(SegmentResource(segmentedVideo.url)), family),
            TrackSource(segmentedAudio, listOf(SegmentResource(segmentedAudio.url)), family), TrackSource(video), TrackSource(audio))
        val choice = chooseSources(sources)!!
        assertEquals(video, choice.video)
        assertEquals(audio, choice.audio)
        val hlsProgressive = progressive.copy(height = 1080)
        assertEquals(hlsProgressive, chooseSources(sources +
            TrackSource(hlsProgressive, listOf(SegmentResource(hlsProgressive.url))))!!.video)
    }

    @Test fun opusRequiresApi29ButVorbisRemainsAvailable() {
        val webVideo = video.copy(codec = "vp9")
        val opus = audio.copy(codec = "opus")
        for (sdk in 24..28) {
            assertNull(DownloadSelection.pairContainer("vp9", "opus", sdk))
            assertEquals(progressive, DownloadSelection.choose(listOf(progressive, webVideo, opus), sdk)!!.video)
        }
        assertEquals(webVideo, DownloadSelection.choose(listOf(progressive, webVideo, opus), 29)!!.video)
        assertEquals(Container.WEBM, DownloadSelection.pairContainer("vp8", "vorbis", 24))
        assertEquals(Container.WEBM, DownloadSelection.pairContainer("vp9", "vorbis", 28))
    }

    @Test fun api24PrefersDirectProgressiveToHigherPairOrSegmentedSource() {
        val highProgressive = progressive.copy(height = 2160)
        val sources = listOf(TrackSource(video), TrackSource(audio),
            TrackSource(highProgressive, listOf(SegmentResource(highProgressive.url))), TrackSource(progressive))
        assertEquals(progressive, DownloadSelection.chooseSources(sources, 24)!!.video)
        assertEquals(video, DownloadSelection.choose(listOf(progressive, video, audio), 25)!!.video)
        assertEquals(highProgressive, DownloadSelection.chooseSources(sources, 25)!!.video)
        assertEquals(video, DownloadSelection.choose(listOf(video, audio), 24)!!.video)
    }

    @Test fun pairsStayWithinTheirOriginalManifestTimeline() {
        val hlsFamily = SourceFamily()
        val dashFamily = SourceFamily()
        val otherHlsFamily = SourceFamily()
        val hlsVideo = TrackSource(video, listOf(SegmentResource(video.url)), hlsFamily)
        val hlsAudio = TrackSource(audio.copy(bitrate = 100), listOf(SegmentResource(audio.url)), hlsFamily)
        val otherHlsAudio = TrackSource(audio.copy(bitrate = 9000), listOf(SegmentResource(audio.url)), otherHlsFamily)
        val dashAudio = TrackSource(audio.copy(bitrate = 8000), family = dashFamily)
        val directAudio = TrackSource(audio.copy(bitrate = 7000))
        assertNull(chooseSources(listOf(hlsVideo, directAudio, dashAudio, otherHlsAudio)))
        val choice = chooseSources(listOf(hlsVideo, directAudio, dashAudio, otherHlsAudio, hlsAudio))!!
        assertSame(hlsAudio, choice.audioSource)
        assertNull(chooseSources(listOf(TrackSource(video), hlsAudio, dashAudio)))
        assertSame(directAudio, chooseSources(listOf(TrackSource(video), directAudio, hlsAudio))!!.audioSource)
        val dashVideo = TrackSource(video, family = dashFamily)
        assertSame(dashAudio, chooseSources(listOf(dashVideo, directAudio, dashAudio, hlsAudio))!!.audioSource)
    }

    @Test fun qualityUsesShorterDimensionForPortraitAndLandscape() {
        assertEquals(1080, DownloadSelection.qualityLabel(1080, 1920))
        assertEquals(1080, DownloadSelection.qualityLabel(1920, 1080))
        assertEquals(720, DownloadSelection.qualityLabel(null, 720))
        assertEquals(0, DownloadSelection.qualityLabel(0, null))
    }

    @Test fun incompatibleCodecsAndAv1AreSkipped() {
        assertEquals(progressive, choose(listOf(progressive, video.copy(codec = "av01.0.12M"), audio))!!.video)
        assertNull(choose(listOf(video, audio.copy(codec = "opus"))))
        assertEquals(Container.MP4, pairContainer("hvc1.1.6", "mp4a.40.2"))
        assertEquals(Container.MP4, pairContainer("hev1.1.6", "aac"))
        assertEquals(Container.WEBM, pairContainer("vp09.00.51", "opus"))
        assertEquals(Container.WEBM, pairContainer("vp8", "vorbis"))
        assertNull(pairContainer("av01", "mp4a"))
    }

    @Test fun webmMustGiveMeaningfullyMoreHeight() {
        val webAudio = audio.copy(codec = "opus")
        val webVideo = video.copy(codec = "vp9", height = 800)
        assertEquals(Container.MP4, choose(listOf(progressive, webVideo, webAudio))!!.container)
        assertEquals(Container.WEBM, choose(listOf(progressive, webVideo.copy(height = 1080), webAudio))!!.container)
    }

    @Test fun skipWatermarkedEquivalentEvenIfItHasHigherBitrate() {
        val clean = progressive.copy(isWatermarked = false, bitrate = 100)
        val marked = progressive.copy(isWatermarked = true, bitrate = 2000)
        assertEquals(clean, choose(listOf(marked, clean))!!.video)
        assertEquals(progressive, choose(listOf(marked, progressive))!!.video)
    }

    @Test fun carouselUsesFirstVideoItemAndDoesNotBorrowAudio() {
        val firstVideo = video.copy(itemIndex = 1)
        val laterAudio = audio.copy(itemIndex = 2)
        val media = UnifiedMedia(Platform.INSTAGRAM, "post", ContentType.CAROUSEL,
            streams = listOf(firstVideo, laterAudio, progressive.copy(itemIndex = 2)),
            images = listOf(MediaImage("https://example.com/image".toHttpUrl(), itemIndex = 0)))
        assertEquals(listOf(firstVideo), DownloadSelection.firstItem(media))
        assertNull(choose(DownloadSelection.firstItem(media)))
        assertNull(choose(listOf(firstVideo, laterAudio)))
    }

    @Test fun expiredFirstItemNeverFallsThroughToLaterItem() {
        val media = UnifiedMedia(Platform.INSTAGRAM, "post", ContentType.CAROUSEL,
            streams = listOf(progressive.copy(itemIndex = 0, expiresAt = 100), progressive.copy(itemIndex = 1)))
        assertTrue(DownloadSelection.firstItem(media, 200).isEmpty())
    }

    @Test fun imageOnlyWithMusicFailsNoMedia() {
        val media = UnifiedMedia(Platform.TIKTOK, "post", ContentType.IMAGE, streams = listOf(audio))
        assertEquals("NO_MEDIA", assertThrows(DownloadFailure::class.java) { DownloadSelection.firstItem(media) }.code)
    }

    @Test fun filenamesAreBoundedAndDoNotContainUrlsOrQueryTokens() {
        assertEquals("youtube_abc-_12_final.mp4", DownloadNames.fileName("YOUTUBE", "abc-_12", "final", "mp4"))
        val sanitized = DownloadNames.fileName("FACEBOOK", "a b.🔥", "audio", "m4a")
        assertTrue(sanitized.matches(Regex("[A-Za-z0-9_-]+\\.m4a")))
        assertTrue(DownloadNames.fileName("TIKTOK", "a".repeat(1000), "video", "webm").length < 120)
        assertEquals("tiktok_media_final.mp4", DownloadNames.fileName("TIKTOK", "https://example.com/?token=fixture", "final", "mp4"))
    }
}

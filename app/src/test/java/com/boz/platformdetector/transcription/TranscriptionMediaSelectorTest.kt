package com.boz.platformdetector.transcription

import com.boz.platformdetector.download.SegmentResource
import com.boz.platformdetector.download.TrackSource
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.Platform
import com.boz.platformdetector.extraction.StreamKind
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class TranscriptionMediaSelectorTest {
    private fun source(kind: StreamKind = StreamKind.AUDIO_ONLY, mime: String? = "audio/mp4",
        codec: String? = null, bitrate: Long? = null, size: Long? = null, height: Int? = null,
        marked: Boolean? = null, expiry: Long? = null, segmented: Boolean = false, tags: String? = null): TrackSource {
        val url = "https://example.com/media".toHttpUrl().newBuilder()
            .apply { if (tags != null) addQueryParameter("xtags", tags) }.build()
        return TrackSource(MediaStream(url, kind, mimeType = mime, codec = codec, bitrate = bitrate,
            contentLength = size, height = height, isWatermarked = marked, expiresAt = expiry),
            resources = if (segmented) listOf(SegmentResource(url)) else null,
            credentialOrigin = "https://example.com/manifest".toHttpUrl())
    }

    private fun progressive(mime: String? = "video/mp4", codec: String? = null, bitrate: Long? = null,
        size: Long? = null, height: Int? = null, marked: Boolean? = null, segmented: Boolean = false) =
        source(StreamKind.PROGRESSIVE, mime, codec, bitrate, size, height, marked, segmented = segmented)

    private fun select(vararg sources: TrackSource, platform: Platform = Platform.YOUTUBE,
        allowProgressive: Boolean = true) = TranscriptionMediaSelector.select(platform, sources.toList(), allowProgressive, now = 100)

    /** Differing keys must pick the same object regardless of input order. */
    private fun wins(winner: TrackSource, loser: TrackSource, platform: Platform = Platform.YOUTUBE) {
        assertSame(winner, select(loser, winner, platform = platform)!!.track)
        assertSame(winner, select(winner, loser, platform = platform)!!.track)
    }

    @Test fun audioOnlyAlwaysWinsEvenWhenSegmentedAndLarger() {
        val audio = source(bitrate = 130_000, size = 5000, segmented = true)
        wins(audio, progressive(size = 1))
        assertTrue(select(audio)!!.audioOnly)
    }

    @Test fun youtubeM4aAndWebmAreReturnedAsIs() {
        for ((track, mime, extension) in listOf(
            Triple(source(codec = "mp4a.40.2"), "audio/mp4", "m4a"),
            Triple(source(mime = "audio/webm", codec = "opus"), "audio/webm", "webm"))) {
            val selected = select(track)!!
            assertSame(track, selected.track)
            assertSame(track.resources, selected.track.resources)
            assertEquals(track.credentialOrigin, selected.track.credentialOrigin)
            assertEquals(mime, selected.mimeType)
            assertEquals(extension, selected.extension)
            assertTrue(selected.audioOnly)
        }
    }

    @Test fun progressiveFallbackCanBeDisabled() {
        val video = progressive()
        assertSame(video, select(video)!!.track)
        assertFalse(select(video)!!.audioOnly)
        assertNull(select(video, allowProgressive = false))
        val audio = source()
        assertSame(audio, select(video, audio, allowProgressive = false)!!.track)
    }

    @Test fun tikTokMusicIsNeverUsedEvenWithRecognizedAudioMime() {
        val video = progressive()
        for (music in listOf(source(mime = null), source(mime = "audio/mp4"))) {
            assertSame(video, select(music, video, platform = Platform.TIKTOK)!!.track)
            assertNull(select(music, platform = Platform.TIKTOK))
            assertNull(select(music, video, platform = Platform.TIKTOK, allowProgressive = false))
        }
    }

    @Test fun tikTokPrefersUnwatermarkedEvenWhenLargerAndSegmented() {
        wins(progressive(size = 5000, marked = false, segmented = true),
            progressive(size = 1, marked = true), Platform.TIKTOK)
        wins(progressive(marked = null), progressive(marked = true), Platform.TIKTOK)
    }

    @Test fun smallestAdequateSpeechStreamBeatsContainerPreference() {
        assertEquals(48_000L, TranscriptionMediaSelector.SPEECH_MIN_BITRATE)
        wins(source(mime = "audio/webm", codec = "opus", bitrate = 50_000), source(bitrate = 130_000))
        wins(source(bitrate = 48_000), source(bitrate = 50_000))
        wins(source(bitrate = 48_000), source(bitrate = 47_999))
    }

    @Test fun unknownBitrateFollowsAdequateButPrecedesTooLow() {
        wins(source(bitrate = 48_000), source())
        wins(source(), source(bitrate = 32_000))
        wins(source(bitrate = 32_000), source(bitrate = 16_000))
        val low = source(bitrate = 32_000)
        assertSame(low, select(low)!!.track)
    }

    @Test fun youtubeOriginalThenNeutralThenDubbedBeforeBitrate() {
        val original = source(bitrate = 130_000, tags = "lang=en:acont=original")
        val neutral = source(bitrate = 50_000)
        wins(original, neutral)
        for (dubbed in listOf("dubbed", "dubbed-auto", "dubbed-future")) {
            val dub = source(bitrate = 48_000, tags = "lang=en:acont=$dubbed")
            wins(original, dub)
            wins(neutral, dub)
        }
    }

    @Test fun youtubeNonDrcWinsWithinLanguageRank() {
        wins(source(bitrate = 130_000, tags = "acont=original"),
            source(bitrate = 48_000, tags = "acont=original:drc=1"))
        wins(source(), source(tags = "drc"))
        wins(source(tags = "acont=original:drc=1"), source())
    }

    @Test fun tagsAreDecodedOnlyFromXtagsQueryAndIgnoredForOtherPlatforms() {
        val original = source(bitrate = 130_000, tags = "acont=original")
        val dubbed = source(bitrate = 50_000, tags = "acont=dubbed-auto")
        wins(dubbed, original, Platform.INSTAGRAM)
        wins(dubbed, original, Platform.FACEBOOK)
        val unrelated = TrackSource(source(bitrate = 50_000).stream.copy(
            url = "https://example.com/acont=original?other=acont%3Doriginal".toHttpUrl()))
        wins(original, unrelated)
    }

    @Test fun directAudioWinsBeforeLanguageAndBitrate() {
        wins(source(bitrate = 130_000, tags = "acont=dubbed-auto"),
            source(bitrate = 48_000, segmented = true, tags = "acont=original"))
        val segmented = source(segmented = true)
        val result = select(segmented)!!
        assertSame(segmented, result.track)
        assertSame(segmented.resources, result.track.resources)
    }

    @Test fun audioLengthThenContainerBreakTies() {
        wins(source(size = 1), source(size = 2))
        wins(source(size = 1), source())
        wins(source(mime = "audio/webm", size = 1), source(size = 2))
        wins(source(), source(mime = "audio/webm"))
        wins(source(mime = "audio/webm"), source(mime = "audio/ogg"))
    }

    @Test fun progressiveRanksDirectLengthBitrateThenHeightWithoutCodecPreference() {
        wins(progressive(size = 1000), progressive(size = 1, segmented = true))
        wins(progressive(size = 1, bitrate = 1000, height = 1080), progressive(size = 2, bitrate = 1, height = 1))
        wins(progressive(size = 1), progressive())
        wins(progressive(bitrate = 1, height = 1080), progressive(bitrate = 2, height = 1))
        wins(progressive(bitrate = 1), progressive())
        wins(progressive(height = 360), progressive(height = 720))
        wins(progressive(height = 360), progressive())
        wins(progressive(mime = "video/webm", codec = "vp9,opus", size = 1), progressive(size = 2))
    }

    @Test fun expiryUsesInclusiveBoundaryForAudioAndProgressive() {
        for (kind in listOf(StreamKind.AUDIO_ONLY, StreamKind.PROGRESSIVE)) {
            val mime = if (kind == StreamKind.AUDIO_ONLY) "audio/mp4" else "video/mp4"
            assertNull(select(source(kind, mime, expiry = 99)))
            assertNull(select(source(kind, mime, expiry = 100)))
            assertNotNull(select(source(kind, mime, expiry = 101)))
        }
        val video = progressive()
        assertSame(video, select(source(expiry = 100), video)!!.track)
    }

    @Test fun unsupportedKindsAndExplicitMimesAreNeverGuessedFromCodecs() {
        for (kind in listOf(StreamKind.HLS, StreamKind.DASH_MANIFEST, StreamKind.VIDEO_ONLY)) {
            assertNull(select(source(kind, "video/mp4", "avc1,mp4a")))
            assertNull(select(source(kind, "audio/mp4", "mp4a")))
        }
        for (mime in listOf("video/mp2t", "application/mp2t", "audio/mp2t", "application/vnd.apple.mpegurl",
            "application/x-mpegURL", "application/octet-stream", "unknown/type", "audio/opus")) {
            assertNull(select(source(mime = mime, codec = "mp4a")))
            assertNull(select(progressive(mime = mime, codec = "avc1,mp4a")))
        }
        assertNull(select(source(mime = null)))
        assertNull(select(progressive(mime = null)))
        assertNull(select(progressive(mime = null, codec = "av01")))
    }

    @Test fun documentedAudioMappingsAndStrictCodecFallbacks() {
        val cases = listOf(
            Triple(source(mime = "audio/x-m4a"), "audio/mp4", "m4a"),
            Triple(source(mime = null, codec = "mp4a.40.2"), "audio/mp4", "m4a"),
            Triple(source(mime = " ", codec = "AAC"), "audio/mp4", "m4a"),
            Triple(source(mime = null, codec = "opus"), "audio/webm", "webm"),
            Triple(source(mime = null, codec = "vorbis"), "audio/webm", "webm"),
            Triple(source(mime = "audio/ogg"), "audio/ogg", "ogg"),
            Triple(source(mime = "audio/aac"), "audio/aac", "aac"))
        for ((track, mime, extension) in cases) {
            val selected = select(track)!!
            assertSame(track, selected.track)
            assertEquals(mime, selected.mimeType)
            assertEquals(extension, selected.extension)
        }
        assertNull(select(source(mime = "", codec = "opus")))
        assertNull(select(source(mime = "video/mp4", codec = "aac")))
    }

    @Test fun progressiveMappingAcceptsKnownContainerOrSupportedCodecWithNullMime() {
        for ((track, mime, extension) in listOf(
            Triple(progressive(), "video/mp4", "mp4"),
            Triple(progressive(mime = "video/webm"), "video/webm", "webm"),
            Triple(progressive(mime = null, codec = "hvc1,mp4a"), "video/mp4", "mp4"),
            Triple(progressive(mime = null, codec = "vp09,opus"), "video/webm", "webm"))) {
            val selected = select(track)!!
            assertEquals(mime, selected.mimeType)
            assertEquals(extension, selected.extension)
            assertFalse(selected.audioOnly)
        }
        assertNull(select(progressive(mime = "", codec = "avc1")))
    }

    @Test fun exactTiesKeepInputOrderForBothKinds() {
        for (kind in listOf(StreamKind.AUDIO_ONLY, StreamKind.PROGRESSIVE)) {
            val mime = if (kind == StreamKind.AUDIO_ONLY) "audio/mp4" else "video/mp4"
            val first = source(kind, mime)
            val second = source(kind, mime)
            assertSame(first, select(first, second)!!.track)
            assertSame(second, select(second, first)!!.track)
        }
    }

    @Test fun emptyInputHasNoSource() {
        assertNull(select())
        assertNull(select(allowProgressive = false))
    }
}

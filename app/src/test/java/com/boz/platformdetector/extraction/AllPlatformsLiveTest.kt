package com.boz.platformdetector.extraction

import com.boz.platformdetector.extraction.live.assumeLive
import com.boz.platformdetector.extraction.live.liveProperty
import com.boz.platformdetector.extraction.live.runColdWarm
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** Opt-in integration smoke tests; defaults match each platform's individual live test. */
class AllPlatformsLiveTest {
    @Test fun youtubeColdWarm(): Unit = runBlocking {
        assumeLive()
        runColdWarm(defaultExtractionEngine(), checkNotNull(liveProperty("youtube.url",
            "https://www.youtube.com/watch?v=jNQXAC9IVRw")), Platform.YOUTUBE)
    }

    @Test fun instagramColdWarm(): Unit = runBlocking {
        assumeLive()
        runColdWarm(defaultExtractionEngine(), checkNotNull(liveProperty("instagram.url",
            "https://www.instagram.com/reel/DeTUk4sDSp-/")), Platform.INSTAGRAM)
    }

    @Test fun facebookColdWarm(): Unit = runBlocking {
        assumeLive()
        runColdWarm(defaultExtractionEngine(), checkNotNull(liveProperty("facebook.url",
            "https://www.facebook.com/reel/10155529876156509")), Platform.FACEBOOK)
    }

    @Test fun tiktokColdWarm(): Unit = runBlocking {
        assumeLive()
        runColdWarm(defaultExtractionEngine(), checkNotNull(liveProperty("tiktok.url",
            "https://www.tiktok.com/@patroxofficial/video/6742501081818877190")), Platform.TIKTOK)
    }
}

package com.boz.platformdetector.extraction

import com.boz.platformdetector.extraction.live.assumeLive
import com.boz.platformdetector.extraction.live.liveProperty
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Property plumbing smoke test only; no live platform requests. */
class CoreLiveTest {
    @Test fun propertiesReachJvm() {
        assumeLive()
        assertEquals("true", System.getProperty("live"))
        assertEquals("plumbing-ok", liveProperty("coreProbe", "plumbing-ok"))
    }

    @Test fun optionalPropertyIsForwarded() {
        assumeLive()
        assumeTrue("Supply -Plive.coreProbe=plumbing-ok", liveProperty("coreProbe") != null)
        assertEquals("plumbing-ok", liveProperty("coreProbe"))
    }
}

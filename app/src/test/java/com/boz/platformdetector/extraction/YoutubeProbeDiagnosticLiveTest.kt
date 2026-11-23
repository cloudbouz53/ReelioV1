package com.boz.platformdetector.extraction

import com.boz.platformdetector.extraction.live.assumeLive
import com.boz.platformdetector.extraction.live.liveProperty
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** One explicitly enabled probe, reporting only static metadata and no fetch URLs. */
class YoutubeProbeDiagnosticLiveTest {
    @Test fun topRankedProbe(): Unit = runBlocking {
        assumeLive()
        assumeTrue(liveProperty("youtube.diagnoseTop") == "true")
        withTimeout(45_000) {
            val engine = defaultExtractionEngine(validateTopN = 0)
            val extracted = engine.extract(checkNotNull(liveProperty("youtube.url",
                "https://www.youtube.com/watch?v=jNQXAC9IVRw")))
            val media = (extracted as? ExtractionResult.Success)?.media
                ?: throw AssertionError("Extraction failed: ${(extracted as ExtractionResult.Failure).error.category}")
            val top = StreamSelector.rank(media.streams).firstOrNull()
                ?: throw AssertionError("No ranked streams")
            val probe = engine.validateTopStream(media)
            println("YOUTUBE_TOP_PROBE kind=${top.kind} status=${probe?.status} contentType=${probe?.contentType} " +
                "ok=${probe?.ok} reason=${probe?.failureReason} bytes=${probe?.bytesRead} rangeIgnored=${probe?.rangeIgnored}")
        }
    }
}

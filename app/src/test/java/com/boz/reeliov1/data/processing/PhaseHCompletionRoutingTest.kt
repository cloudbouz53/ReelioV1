package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.data.sync.MediaChannels
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase H: the three behaviours that decide whether the app can complete a video with only the device.
 *
 * These tests need no device, no emulator and no network: the OpenRouter host is a local mock
 * server, so "zero paid calls" is a *counted* fact rather than an inference.
 */
class PhaseHCompletionRoutingTest {

    private lateinit var openRouter: MockWebServer
    private lateinit var storeRoot: File
    private lateinit var mediaRoot: File
    private val logs = CopyOnWriteArrayList<String>()
    private var acquisitions = 0
    private var owner = CompletionOwner("owner-a", "generation-a", UUID.randomUUID().toString(), "")

    private val transcriptions = ConcurrentLinkedQueue<() -> MockResponse>()
    private val generations = ConcurrentLinkedQueue<() -> MockResponse>()
    private val transcriptionRequests = CopyOnWriteArrayList<RecordedRequest>()
    private val generationRequests = CopyOnWriteArrayList<RecordedRequest>()

    @Before
    fun setup() {
        openRouter = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    TRANSCRIPTIONS -> { transcriptionRequests += request; transcriptions.poll()?.invoke() ?: MockResponse(code = 500) }
                    COMPLETIONS -> { generationRequests += request; generations.poll()?.invoke() ?: MockResponse(code = 500) }
                    else -> MockResponse(code = 404)
                }
            }
            start()
        }
        storeRoot = Files.createTempDirectory("phase-h-completed-").toFile()
        mediaRoot = Files.createTempDirectory("phase-h-media-").toFile()
    }

    @After
    fun teardown() {
        openRouter.close()
        storeRoot.deleteRecursively()
        mediaRoot.deleteRecursively()
    }

    private fun repository(
        handoff: CompletionHandoff = RecordingHandoff(),
        sink: CompletionSink = RoomCompletionSink(handoff),
        continuation: CompletionContinuation? = null,
        duplicateIndex: DuplicateIndex? = null,
        acquisition: MediaAcquisition? = null,
    ) = RemoteProcessingRepository(
        acquisition = acquisition ?: MediaAcquisition { url, onStage ->
            acquisitions++
            AcquisitionStage.entries.forEach(onStage)
            fakeMedia(url)
        },
        completed = CompletedReelStore(storeRoot),
        transcriber = OpenRouterTranscriber(endpoint = openRouter.url(TRANSCRIPTIONS).toString()),
        generator = OpenRouterGenerator(endpoint = openRouter.url(COMPLETIONS).toString()),
        log = { logs += it },
        credentialStore = null,
        completionHandoff = handoff,
        mediaChannels = MediaChannels(mediaRoot),
        completionSink = sink,
        completionContinuation = continuation,
        duplicateIndex = duplicateIndex,
    )

    private fun fakeMedia(url: String): AcquiredMedia {
        val id = url.substringAfterLast('/')
        val directory = Files.createTempDirectory("phase-h-acquired-").toFile()
        return AcquiredMedia(
            identityJson = """{"platform":"YOUTUBE","platform_content_id":"$id","original_url":"$url","canonical_url":"https://www.youtube.com/watch?v=$id","aliases":[]}""",
            metadataJson = """{"title":"Title $id","duration_ms":5000}""",
            video = File(directory, "video.mp4").apply { writeText("video-$id") },
            videoMime = "video/mp4",
            audio = File(directory, "media.m4a").apply { writeText("audio-$id") },
            audioMime = "audio/mp4",
            thumbnailSourceUrl = null,
            videoSourceUrl = null,
            directory = directory,
            thumbnail = File(directory, "thumbnail").apply { writeText("thumbnail-$id") },
            thumbnailMime = "image/png",
        )
    }

    private fun transcriptResponse() = MockResponse(code = 200, body = JSONObject()
        .put("text", "Hello world transcript")
        .put("usage", JSONObject().put("seconds", 5.0).put("cost", 0.0003)).toString())

    private fun bilingual() = JSONObject()
        .put("ar", JSONObject().put("title", "فهم محتوى الفيديو").put("explanation", "شرح مفصل للمحتوى")
            .put("summary", "ملخص المحتوى").put("key_points", JSONArray().put("النقطة الأولى").put("النقطة الثانية"))
            .put("tags", JSONArray().put("سامسونج").put("Galaxy A24").put("إعادة ضبط المصنع")))
        .put("en", JSONObject().put("title", "Understanding the reel content").put("explanation", "Detailed explanation")
            .put("summary", "Summary").put("key_points", JSONArray().put("First point").put("Second point"))
            .put("tags", JSONArray().put("Samsung").put("Galaxy A24").put("Factory Reset")))

    private fun generationResponse(usage: JSONObject? = null) =
        MockResponse(code = 200, body = JSONObject()
            .put("id", "gen-phase-h").put("model", OpenRouterGenerator.MODEL)
            .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("role", "assistant").put("content", bilingual().toString()))))
            .apply { usage?.let { put("usage", it) } }
            .toString())

    /** Records what the commit path was told, and with which acknowledgement. */
    private inner class RecordingHandoff : CompletionHandoff {
        var commits = 0
        var acknowledgement: ProcessingJob? = null
        var committedReel: CompletedReel? = null
        override suspend fun begin(requestId: String, url: String) = DataResult.Success(
            owner.copy(requestId = requestId, url = url).also { owner = it })

        override suspend fun authorize(owner: CompletionOwner) = owner.uid == this@PhaseHCompletionRoutingTest.owner.uid
        override suspend fun stage(owner: CompletionOwner, entry: CompletedReel) = DataResult.Success(Unit)
        override suspend fun completed(owner: CompletionOwner): DataResult<ProcessingJob?> = DataResult.Success(null)
        override suspend fun commit(
            owner: CompletionOwner,
            entry: CompletedReel,
            acknowledgement: ProcessingJob,
        ): DataResult<ProcessingJob> {
            commits++
            this.acknowledgement = acknowledgement
            committedReel = entry
            return DataResult.Success(acknowledgement.copy(reelId = entry.requestId))
        }
    }

    // ------------------------------------------------------------------ B-G1: the device owns the completion

    @Test
    fun roomCompletionPostsNothingAndPublishesOnlyAfterTheBytesAreAdopted() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val handoff = RecordingHandoff()
        val order = CopyOnWriteArrayList<String>()
        val bytesVisibleAtPublish = CompletableDeferred<Boolean>()
        val continuation = CompletionContinuation { published ->
            order += "publish"
            assertEquals("the continuation is fenced to the committing owner", owner.uid, published.uid)
            // The media channel is the durable copy that outlives the staging directory; CloudSync.pass()
            // uploads bytes before knowledge, so publishing before adoption would invert its invariant.
            bytesVisibleAtPublish.complete(mediaRoot.walkTopDown().any { it.name == published.requestId })
            true
        }
        val sink = RoomCompletionSink(object : CompletionHandoff by handoff {
            override suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob): DataResult<ProcessingJob> {
                order += "commit"
                return handoff.commit(owner, entry, acknowledgement)
            }
        })

        val result = repository(handoff = handoff, sink = sink, continuation = continuation)
            .submitProcessing("https://www.youtube.com/watch?v=phaseH1", UUID.randomUUID().toString(), "synthetic-key")

        assertTrue("completion must succeed with only the device: $result logs=$logs", result is DataResult.Success)
        assertEquals(listOf("commit", "publish"), order.toList())
        assertTrue("media bytes must be adopted before the cloud pass", withTimeout(5_000) { bytesVisibleAtPublish.await() })
        assertEquals(1, handoff.commits)
        assertEquals("the reel is committed under the attempt id", owner.requestId, handoff.acknowledgement?.reelId)
        assertEquals(ProcessingStatus.COMPLETED, handoff.acknowledgement?.processing?.status)
        assertNull("staging is cleaned up after adoption", CompletedReelStore(storeRoot).find(owner.requestId))
    }
    @Test
    fun roomCompletionLeavesADeferredPassRetryableInsteadOfFailingTheReel() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val handoff = RecordingHandoff()
        val result = repository(
            handoff = handoff,
            sink = RoomCompletionSink(handoff),
            continuation = CompletionContinuation { false },
        ).submitProcessing("https://www.youtube.com/watch?v=phaseH2", UUID.randomUUID().toString(), "synthetic-key")

        assertTrue("a deferred cloud pass is not a failed completion", result is DataResult.Success)
        assertTrue("the deferral is logged for the operator", logs.any { it.contains("cloud_pass=deferred") })
    }

    // ------------------------------------------------------------------ B-G2: duplicate before paying

    @Test
    fun alreadyCompletedVideoMakesZeroPaidCalls() = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val existing = ProcessingJob(
            jobId = reelId, reelId = reelId,
            processing = ReelProcessing(status = ProcessingStatus.COMPLETED, groqModel = "qwen/qwen3.8-27b"),
            alreadyExisted = true,
        )
        val asked = CopyOnWriteArrayList<VideoIdentity>()
        val index = DuplicateIndex { identity -> asked += identity; DataResult.Success(existing) }

        val result = repository(duplicateIndex = index)
            .submitProcessing("https://youtu.be/phaseH3abcd", UUID.randomUUID().toString(), "synthetic-key")

        assertEquals(DataResult.Success(existing), result)
        assertEquals("the existing reel must be reached without acquiring media", 0, acquisitions)
        assertEquals("no transcription may be paid for", 0, transcriptionRequests.size)
        assertEquals("no generation may be paid for", 0, generationRequests.size)
        assertEquals("the lookup uses the reliable identity, not the raw text", "YOUTUBE:phaseH3abcd", asked.single().platformId)
        assertTrue(logs.any { it.contains("duplicate=early") && it.contains("paid_calls=0") })
    }

    @Test
    fun aSecondLinkForTheSameVideoIsRecognisedAsTheSameVideo() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        // A share link and a watch link resolve to one identity; the index sees the same keys either way.
        val identities = CopyOnWriteArrayList<VideoIdentity>()
        val handoff = RecordingHandoff()
        val result = repository(
            handoff = handoff,
            sink = RoomCompletionSink(handoff),
            duplicateIndex = DuplicateIndex { identity ->
                identities += identity
                DataResult.Success(null)
            },
        ).submitProcessing("https://youtu.be/phaseH4abcd?t=30", UUID.randomUUID().toString(), "synthetic-key")
        assertTrue(identities.single().aliases.any { it.second == "YOUTUBE:phaseH4abcd" })
        // The first link misses the index, so the existing pipeline still runs exactly once.
        assertTrue(result is DataResult.Success)
        assertEquals(1, acquisitions)
    }

    @Test
    fun concurrentSubmissionOfTheSameVideoIsRefusedWhileTheFirstIsStillPaying() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val acquired = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val index = DuplicateIndex { DataResult.Success(null) }
        val handoff = RecordingHandoff()
        val repository = repository(
            handoff = handoff,
            sink = RoomCompletionSink(handoff),
            duplicateIndex = index,
            acquisition = MediaAcquisition { url, onStage ->
                acquisitions++
                acquired.complete(Unit)
                withTimeout(10_000) { release.await() }
                AcquisitionStage.entries.forEach(onStage)
                fakeMedia(url)
            },
        )

        val first = async { repository.submitProcessing("https://youtu.be/phaseH5abcd", UUID.randomUUID().toString(), "synthetic-key") }
        withTimeout(10_000) { acquired.await() }
        val second = repository.submitProcessing("https://www.youtube.com/watch?v=phaseH5abcd", UUID.randomUUID().toString(), "synthetic-key")

        assertEquals(DataResult.Failure(DataFailure.CONFLICT, retryable = true), second)
        assertEquals("the duplicate attempt must not start acquiring", 1, acquisitions)
        release.complete(Unit)
        assertTrue(first.await() is DataResult.Success)
        assertEquals("one transcription, one generation, for two links", 1, transcriptionRequests.size)
        assertEquals(1, generationRequests.size)
    }

    @Test
    fun anUnanswerableIndexDoesNotBlockANewAttempt() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val sinkHandoff = RecordingHandoff()
        val result = repository(
            handoff = sinkHandoff,
            sink = RoomCompletionSink(sinkHandoff),
            duplicateIndex = DuplicateIndex { DataResult.Failure(DataFailure.PERSISTENCE, retryable = true) },
        ).submitProcessing("https://youtu.be/phaseH6abcd", UUID.randomUUID().toString(), "synthetic-key")

        assertTrue("an unreadable index is not evidence of a duplicate: $result", result is DataResult.Success)
        assertEquals(1, acquisitions)
        assertEquals(1, transcriptionRequests.size)
    }

    @Test
    fun anUnsupportedLinkIsNeitherIndexedNorRefused() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val asked = CopyOnWriteArrayList<VideoIdentity>()
        val handoff = RecordingHandoff()
        // A path that does not validate as a supported video source still reaches the pre-existing
        // pipeline: no identity means no duplicate claim, and the pipeline's own validation decides.
        val result = repository(
            handoff = handoff,
            sink = RoomCompletionSink(handoff),
            duplicateIndex = DuplicateIndex { identity -> asked += identity; DataResult.Success(null) },
        ).submitProcessing("https://example.invalid/not-a-video", UUID.randomUUID().toString(), "synthetic-key")

        assertTrue(asked.isEmpty())
        assertNotNull(result)
    }
    // ------------------------------------------------------------------ B-G3: usage and cost

    @Test
    fun providerReportedCostIsPreservedAndAnEstimateIsNeverPassedOffAsMeasured() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse(JSONObject().put("prompt_tokens", 100).put("completion_tokens", 50)) }
        val handoff = RecordingHandoff()
        repository(handoff = handoff, sink = RoomCompletionSink(handoff))
            .submitProcessing("https://youtu.be/phaseH7abcd", UUID.randomUUID().toString(), "synthetic-key")

        val transcription = logs.single { it.contains("openrouter_usage transcription") }
        assertTrue(transcription, transcription.contains("reported_cost_usd=0.00030000"))
        assertTrue(transcription, transcription.contains("cost_source=provider"))
        assertTrue(transcription, transcription.contains("seconds=5.000"))

        // The chat response carried no cost, so the published qwen rate is used — labelled as an estimate.
        val generation = logs.single { it.contains("openrouter_usage generation") }
        assertTrue(generation, generation.contains("reported_cost_usd=-"))
        assertTrue(generation, generation.contains("estimated_cost_usd=0.00010875"))
        assertTrue(generation, generation.contains("cost_source=estimated"))
        assertTrue(generation, generation.contains("generation=gen-phase-h"))
    }

    @Test
    fun usageTelemetryCarriesNoUserContentAndNoCredential() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse(JSONObject().put("cost", 0.00002).put("total_tokens", 150)) }
        val handoff = RecordingHandoff()
        repository(handoff = handoff, sink = RoomCompletionSink(handoff))
            .submitProcessing("https://youtu.be/phaseH8abcd", UUID.randomUUID().toString(), "synthetic-key")

        val usageLines = logs.filter { it.contains("openrouter_usage") }
        assertEquals(2, usageLines.size)
        for (line in usageLines) {
            assertFalse("transcript text must never be logged: $line", line.contains("Hello world"))
            assertFalse("the API key must never be logged: $line", line.contains("synthetic-key"))
            assertFalse("generated content must never be logged: $line", line.contains("Detailed explanation"))
        }
    }

    private companion object {
        const val TRANSCRIPTIONS = "/audio/transcriptions"
        const val COMPLETIONS = "/chat/completions"
    }
}

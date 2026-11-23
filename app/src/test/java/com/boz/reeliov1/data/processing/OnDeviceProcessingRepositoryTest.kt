package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.ProcessingStatus
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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

class OnDeviceProcessingRepositoryTest {

    /** One OpenRouter host serving both endpoints, as in production. */
    private lateinit var openRouter: MockWebServer
    /** The Room handoff every repository commits into unless a test passes its own. */
    private var handoff = RecordingHandoff()
    private lateinit var storeRoot: File
    private val acquiredDirectories = mutableListOf<File>()
    private val pipelineLogs = CopyOnWriteArrayList<String>()
    private var acquisitions = 0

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
        handoff = RecordingHandoff()
        storeRoot = Files.createTempDirectory("reelio-completed-").toFile()
    }

    @After
    fun teardown() {
        openRouter.close()
        storeRoot.deleteRecursively()
    }

    private fun repository(credentialStore: com.boz.reeliov1.data.CredentialStore? = null, handoff: CompletionHandoff = this.handoff, acquisition: MediaAcquisition = MediaAcquisition { url, onStage ->
        acquisitions++
        AcquisitionStage.entries.forEach(onStage)
        fakeMedia(url)
    }): RemoteProcessingRepository = RemoteProcessingRepository(
        acquisition = acquisition,
        completed = CompletedReelStore(storeRoot),
        transcriber = OpenRouterTranscriber(endpoint = openRouter.url(TRANSCRIPTIONS).toString()),
        generator = OpenRouterGenerator(endpoint = openRouter.url(COMPLETIONS).toString()),
        log = { pipelineLogs += it },
        credentialStore = credentialStore,
        completionHandoff = handoff,
        completionSink = RoomCompletionSink(handoff),
    )

    private fun fakeMedia(url: String): AcquiredMedia {
        val id = url.substringAfterLast('/')
        val directory = Files.createTempDirectory("reelio-acquired-").toFile().also { acquiredDirectories += it }
        val video = File(directory, "video.mp4").apply { writeText("video-$id") }
        val audio = File(directory, "media.m4a").apply { writeText("audio-$id") }
        return AcquiredMedia(
            identityJson = """{"platform":"YOUTUBE","platform_content_id":"$id","original_url":"$url","canonical_url":"https://www.youtube.com/watch?v=$id","aliases":[]}""",
            metadataJson = """{"title":"Title $id","duration_ms":5000}""",
            video = video, videoMime = "video/mp4", audio = audio, audioMime = "audio/mp4",
            thumbnailSourceUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg", videoSourceUrl = null, directory = directory,
            thumbnail = File(directory, "thumbnail").apply { writeText("thumbnail-$id") }, thumbnailMime = "image/png",
        )
    }

    private fun transcriptResponse(text: String = "Hello world") = MockResponse(code = 200, body = JSONObject()
        .put("text", text).put("usage", JSONObject().put("seconds", 5.0).put("cost", 0.0003)).toString())

    private fun bilingual() = JSONObject()
        .put("ar", JSONObject().put("title", "فهم محتوى الفيديو").put("explanation", "شرح مفصل للمحتوى").put("summary", "ملخص المحتوى")
            .put("key_points", JSONArray().put("النقطة الأولى"))
            .put("tags", JSONArray().put("سامسونج").put("Galaxy A24").put("إعادة ضبط المصنع")))
        .put("en", JSONObject().put("title", "Understanding the reel content").put("explanation", "Detailed explanation").put("summary", "Summary")
            .put("key_points", JSONArray().put("First point"))
            .put("tags", JSONArray().put("Samsung").put("Galaxy A24").put("Factory Reset")))

    private fun generationResponse(content: String = bilingual().toString(), finish: String = "stop") =
        MockResponse(code = 200, body = JSONObject()
            .put("id", "gen-1").put("model", OpenRouterGenerator.MODEL)
            .put("choices", JSONArray().put(JSONObject().put("finish_reason", finish)
                .put("message", JSONObject().put("role", "assistant").put("content", content))))
            .toString())

    private fun openRouterError(code: Int, message: String = "upstream said: sk-or-v1-leaked", metadata: JSONObject? = null) =
        MockResponse(code = code, body = JSONObject().put("error", JSONObject().put("code", code).put("message", message)
            .apply { metadata?.let { put("metadata", it) } }).toString())

    private class RecordingHandoff : CompletionHandoff {
        var owner: CompletionOwner? = null
        var localJob: ProcessingJob? = null
        var commitFails = false
        var authorized = true
        var commits = 0
        var candidate: String? = null
        var committedEntry: CompletedReel? = null
        override suspend fun begin(requestId: String, url: String) = DataResult.Success(
            owner ?: CompletionOwner("owner", "original-session", requestId, url).also { owner = it })
        override suspend fun authorize(owner: CompletionOwner) = authorized && this.owner == owner
        override suspend fun stage(owner: CompletionOwner, entry: CompletedReel): DataResult<Unit> {
            val value = entry.localCandidate()
            check(candidate == null || candidate == value)
            candidate = value
            return DataResult.Success(Unit)
        }
        override suspend fun completed(owner: CompletionOwner) = DataResult.Success(localJob)
        override suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob): DataResult<ProcessingJob> {
            commits++
            committedEntry = entry
            if (commitFails) return DataResult.Failure(DataFailure.PERSISTENCE, true)
            return DataResult.Success(acknowledgement.copy(reelId = entry.requestId).also { localJob = it })
        }
    }

    @Test
    fun roomCommitFailureRetainsCandidateAndNewRepositoryBackgroundRetryDoesNotRerunAi() = runBlocking {
        transcriptions += { transcriptResponse() }; generations += { generationResponse() }
        val request = UUID.randomUUID().toString(); val url = "https://youtube.com/shorts/retry"
        val handoff = RecordingHandoff().apply { commitFails = true }
        assertTrue(repository(handoff = handoff).submitProcessing(url, request, "synthetic") is DataResult.Failure)
        val before = handoff.candidate
        assertNotNull(CompletedReelStore(storeRoot).find(request))
        handoff.commitFails = false
        repository(handoff = handoff).syncPending()
        assertNull(CompletedReelStore(storeRoot).find(request))
        assertEquals(before, handoff.candidate)
        assertEquals(1, acquisitions)
        assertEquals(1, transcriptionRequests.size)
        assertEquals(1, generationRequests.size)
        assertEquals(2, handoff.commits)
        assertEquals(request, repository(handoff = handoff).submitProcessing(url, request).let { (it as DataResult.Success).value.reelId })
        assertEquals(2, handoff.commits)
    }

    @Test
    fun concurrentRoomRepositoryInstancesShareAttemptAndNeverRepeatCompletedAi() = runBlocking {
        transcriptions += { transcriptResponse() }; generations += { generationResponse() }
        val request = UUID.randomUUID().toString(); val url = "https://youtube.com/shorts/concurrent"
        val handoff = RecordingHandoff()
        val first = async { repository(handoff = handoff).submitProcessing(url, request, "synthetic") }
        val second = async { repository(handoff = handoff).submitProcessing(url, request, "synthetic") }
        assertTrue(first.await() is DataResult.Success)
        assertTrue(second.await() is DataResult.Success)
        assertEquals(1, acquisitions)
        assertEquals(1, handoff.commits)
        assertEquals(1, handoff.commits)
    }

    @Test
    fun roomWrongOwnerCannotRetryOrUploadStagedData() = runBlocking {
        transcriptions += { transcriptResponse() }; generations += { generationResponse() }
        val request = UUID.randomUUID().toString(); val url = "https://youtube.com/shorts/locked"
        val handoff = RecordingHandoff().apply { commitFails = true }
        repository(handoff = handoff).submitProcessing(url, request, "synthetic")
        handoff.authorized = false
        repository(handoff = handoff).syncPending()
        assertTrue(repository(handoff = handoff).submitProcessing(url, request) is DataResult.Failure)
        assertEquals(1, handoff.commits)
        assertEquals(1, acquisitions)
        assertNotNull(CompletedReelStore(storeRoot).find(request))
        assertEquals("owner", CompletedReelStore(storeRoot).readOwner(request)!!.uid)
    }

    @Test
    fun corruptOwnedStagingIsRetainedWithoutRerunningAcquisitionOrAi() = runBlocking {
        val request = UUID.randomUUID().toString(); val url = "https://youtube.com/shorts/corrupt"
        val handoff = RecordingHandoff()
        val owner = handoff.begin(request, url).value
        CompletedReelStore(storeRoot).bindOwner(owner)
        val evidence = File(storeRoot, "$request/completed.json").apply { requireNotNull(parentFile).mkdirs(); writeText("synthetic incomplete manifest") }
        val result = repository(handoff = handoff).submitProcessing(url, request, "synthetic")
        assertTrue(result is DataResult.Failure)
        assertEquals(0, acquisitions)
        assertEquals(0, handoff.commits)
        assertEquals("synthetic incomplete manifest", evidence.readText())
    }

    @Test
    fun roomAcknowledgementCannotDeleteStagingBeforeLocalCommit() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val request = UUID.randomUUID().toString()
        var commits = 0
        val handoff = object : CompletionHandoff {
            override suspend fun begin(requestId: String, url: String) =
                DataResult.Success(CompletionOwner("original-owner", "original-session", requestId, url))
            override suspend fun authorize(owner: CompletionOwner) = true
            override suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob): DataResult<ProcessingJob> {
                commits++
                return DataResult.Failure(DataFailure.PERSISTENCE, retryable = true)
            }
        }
        val result = repository(handoff = handoff).submitProcessing("https://youtube.com/shorts/owned", request, "synthetic-key")
        assertEquals("a finished attempt must reach the Room handoff", 1, commits)
        assertTrue(result is DataResult.Failure)
        assertNotNull("Room failure must retain the complete result", CompletedReelStore(storeRoot).find(request))
        assertEquals(1, acquisitions)
    }

    @Test
    fun fullPipeline_usesOneOpenRouterKeyForScribeThenQwen_thenSyncsOnce() = runBlocking {
        transcriptions += { transcriptResponse("Hello world from the reel") }
        generations += { generationResponse() }
        val phases = mutableListOf<SubmitPhase>()
        val requestId = UUID.randomUUID().toString()

        val credentials = com.boz.reeliov1.data.InMemoryCredentialStore(com.boz.reeliov1.data.FakeCredentialOwner("A")).apply { setOpenRouterApiKey("sk-or-secret", "A") }
        val result = repository(credentialStore = credentials).submitProcessing("https://youtube.com/shorts/abc", requestId, "synthetic-stale-caller-key") { phases += it }

        assertTrue(result.toString(), result is DataResult.Success)
        val job = (result as DataResult.Success).value
        assertEquals(requestId, job.reelId)
        assertEquals(ProcessingStatus.COMPLETED, job.processing.status)
        assertEquals(OpenRouterGenerator.MODEL, job.processing.groqModel)
        assertEquals(listOf("First point"), job.processing.en?.keyPoints)
        assertEquals(listOf("النقطة الأولى"), job.processing.ar?.keyPoints)
        assertEquals(listOf("Samsung", "Galaxy A24", "Factory Reset"), job.processing.en?.tags)
        assertEquals(listOf("سامسونج", "Galaxy A24", "إعادة ضبط المصنع"), job.processing.ar?.tags)
        assertEquals(SubmitPhase.entries.toList(), phases)

        assertEquals("extraction/download once", 1, acquisitions)
        assertEquals("transcription once", 1, transcriptionRequests.size)
        assertEquals("generation once", 1, generationRequests.size)

        val stt = transcriptionRequests.single()
        assertEquals("Bearer sk-or-secret", stt.headers["Authorization"])
        val sttBody = stt.body!!.utf8()
        assertTrue(stt.headers["Content-Type"]!!.startsWith("multipart/form-data"))
        assertTrue(sttBody.contains("name=\"model\"") && sttBody.contains("elevenlabs/scribe-v2"))
        assertTrue("the prepared audio artifact is uploaded, not the URL", sttBody.contains("audio-abc"))
        assertTrue(sttBody.contains("filename=\"audio.m4a\""))
        assertFalse("the social URL is never sent to OpenRouter", sttBody.contains("youtube.com/shorts"))

        val gen = generationRequests.single()
        assertEquals("the same credential authenticates both stages", "Bearer sk-or-secret", gen.headers["Authorization"])
        val payload = JSONObject(gen.body!!.utf8())
        assertEquals("qwen/qwen3.8-27b", payload.getString("model"))
        assertEquals("json_schema", payload.getJSONObject("response_format").getString("type"))
        assertTrue(payload.getJSONObject("response_format").getJSONObject("json_schema").getBoolean("strict"))
        assertTrue(payload.getJSONObject("response_format").getJSONObject("json_schema")
            .getJSONObject("schema").getJSONObject("properties").getJSONObject("ar").getJSONArray("required").toString().contains("title"))
        val schema = payload.getJSONObject("response_format").getJSONObject("json_schema").getJSONObject("schema")
        assertTrue(schema.getJSONObject("properties").getJSONObject("ar").getJSONArray("required").toString().contains("tags"))
        assertTrue(schema.getJSONObject("properties").getJSONObject("en").getJSONArray("required").toString().contains("tags"))
        assertEquals("none", payload.getJSONObject("reasoning").getString("effort"))
        assertTrue(payload.getJSONObject("provider").getBoolean("require_parameters"))
        assertEquals("throughput", payload.getJSONObject("provider").getString("sort"))
        val messages = payload.getJSONArray("messages")
        assertEquals(OpenRouterGenerator.SYSTEM_PROMPT, messages.getJSONObject(0).getString("content"))
        assertTrue("the transcript reaches Qwen", messages.getJSONObject(1).getString("content")
            .contains("<transcript>\nHello world from the reel\n</transcript>"))

        assertEquals("the local commit happens once", 1, handoff.commits)
        val committed = requireNotNull(handoff.committedEntry)
        assertEquals(requestId, committed.requestId)
        assertEquals("image/png", committed.thumbnailMime)
        val committedResult = committed.resultJson()
        assertEquals("فهم محتوى الفيديو", committedResult.getJSONObject("ar").getString("title"))
        assertEquals("Understanding the reel content", committedResult.getJSONObject("en").getString("title"))
        val transcript = committedResult.getJSONObject("transcript")
        assertEquals("openrouter", transcript.getString("provider"))
        assertEquals("elevenlabs/scribe-v2", transcript.getString("provider_model"))
        val candidate = requireNotNull(handoff.candidate)
        assertTrue(candidate.contains("Hello world from the reel") && candidate.contains("Factory Reset"))
        assertFalse("provider keys are never stored", candidate.contains("sk-or"))
        assertFalse("the transcription-only audio is not committed", candidate.contains("audio-abc"))
        assertTrue("committed results are not kept in staging", CompletedReelStore(storeRoot).pending().isEmpty())
        assertTrue("on-device scratch files are deleted", acquiredDirectories.none(File::exists))
        assertTrue("the API key never appears in logs", pipelineLogs.none { it.contains("sk-or-secret") })
        assertTrue(pipelineLogs.any { it.contains("transcription_ms=") && it.contains("generation_ms=") })
    }

    @Test
    fun transcriptionStartsBeforeVideoAcquisitionFinishes() = runBlocking {
        val transcriptionStarted = CompletableDeferred<Unit>()
        transcriptions += { transcriptionStarted.complete(Unit); transcriptResponse("Audio ready early") }
        generations += { generationResponse() }
        val acquisition = object : MediaAcquisition {
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit): AcquiredMedia =
                error("Must use early audio callback")
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit,
                                         onAudioReady: (File, String) -> Unit): AcquiredMedia {
                val media = fakeMedia(url)
                onAudioReady(media.audio, media.audioMime)
                // This barrier only opens when the HTTP upload arrives, before acquisition returns.
                withTimeout(5000) { transcriptionStarted.await() }
                assertTrue(media.audio.isFile)
                return media
            }
        }
        val result = repository(acquisition = acquisition).submitProcessing(
            "https://youtube.com/shorts/overlap", UUID.randomUUID().toString(), "sk-or-test")
        assertTrue(result.toString(), result is DataResult.Success)
        assertEquals(1, transcriptionRequests.size)
        assertEquals(1, generationRequests.size)
        assertTrue(acquiredDirectories.none(File::exists))
    }

    @Test
    fun sourceDescriptionReachesGenerationAndItsLinkIsKept() = runBlocking {
        transcriptions += { transcriptResponse("Audio ready early") }
        generations += { generationResponse() }
        val description = "Code is here: github.com/acme/widget"
        val acquisition = object : MediaAcquisition {
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit): AcquiredMedia =
                error("Must use the early audio callback")
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit,
                                         onAudioReady: (File, String, String?) -> Unit): AcquiredMedia {
                val media = fakeMedia(url)
                onAudioReady(media.audio, media.audioMime, description)
                return media.copy(metadataJson = JSONObject(media.metadataJson).put("description", description).toString())
            }
        }
        val request = UUID.randomUUID().toString()
        val handoff = RecordingHandoff()
        val result = repository(handoff = handoff, acquisition = acquisition).submitProcessing("https://youtube.com/shorts/links", request, "sk-or-test")
        assertTrue(result.toString(), result is DataResult.Success)
        val prompt = JSONObject(generationRequests.single().body!!.utf8()).getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue(prompt.contains("<description>\n$description\n</description>"))
        val kept = handoff.committedEntry?.result?.links
        assertEquals(listOf("https://github.com/acme/widget"), kept?.map { it.url })
    }

    @Test
    fun generationStartsBeforeVideoAcquisitionFinishes() = runBlocking {
        val generationStarted = CompletableDeferred<Unit>()
        transcriptions += { transcriptResponse("Transcript ready early") }
        generations += { generationStarted.complete(Unit); generationResponse() }
        val acquisition = object : MediaAcquisition {
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit): AcquiredMedia =
                error("Must use early audio callback")
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit,
                                         onAudioReady: (File, String) -> Unit): AcquiredMedia {
                val media = fakeMedia(url)
                onAudioReady(media.audio, media.audioMime)
                // Opens only when Qwen's request arrives while the "video" is still being acquired.
                withTimeout(5000) { generationStarted.await() }
                return media
            }
        }
        val result = repository(acquisition = acquisition).submitProcessing(
            "https://youtube.com/shorts/overlap2", UUID.randomUUID().toString(), "sk-or-test")
        assertTrue(result.toString(), result is DataResult.Success)
        assertEquals(1, transcriptionRequests.size)
        assertEquals(1, generationRequests.size)
    }

    @Test
    fun acquisitionFailureCancelsEarlyTranscriptionAndNeverGeneratesOrSyncs() = runBlocking {
        val transcriptionStarted = CompletableDeferred<Unit>()
        val releaseTranscription = java.util.concurrent.CountDownLatch(1)
        transcriptions += {
            transcriptionStarted.complete(Unit)
            // Keep the response pending so this tests cancellation of in-flight STT.
            // An immediate response could legitimately start generation before acquisition throws.
            check(releaseTranscription.await(5, java.util.concurrent.TimeUnit.SECONDS))
            transcriptResponse("Unused")
        }
        val acquisition = object : MediaAcquisition {
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit): AcquiredMedia = error("callback")
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit,
                                         onAudioReady: (File, String) -> Unit): AcquiredMedia {
                fakeMedia(url).use { media ->
                    onAudioReady(media.audio, media.audioMime)
                    withTimeout(5000) { transcriptionStarted.await() }
                    throw AcquisitionFailure("NETWORK", AcquisitionStage.VIDEO, true)
                }
            }
        }
        val repo = repository(acquisition = acquisition)
        val result = try {
            repo.submitProcessing("https://youtube.com/shorts/fail", UUID.randomUUID().toString(), "sk-or-test")
        } finally { releaseTranscription.countDown() }
        assertTrue(result is DataResult.Failure)
        assertEquals("network", repo.lastError?.code)
        assertTrue(generationRequests.isEmpty())
        assertEquals(0, handoff.commits)
        assertTrue(CompletedReelStore(storeRoot).pending().isEmpty())
        assertTrue(acquiredDirectories.none(File::exists))
    }

    @Test
    fun earlyTranscriptionFailureStopsAcquisitionAndKeepsProviderError() = runBlocking {
        transcriptions += { openRouterError(401) }
        val acquisition = object : MediaAcquisition {
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit): AcquiredMedia = error("callback")
            override suspend fun acquire(url: String, onStage: (AcquisitionStage) -> Unit,
                                         onAudioReady: (File, String) -> Unit): AcquiredMedia {
                fakeMedia(url).use { media ->
                    onAudioReady(media.audio, media.audioMime)
                    kotlinx.coroutines.awaitCancellation()
                }
            }
        }
        val repo = repository(acquisition = acquisition)
        val result = withTimeout(5000) { repo.submitProcessing(
            "https://youtube.com/shorts/early-failure", UUID.randomUUID().toString(), "sk-or-test") }
        assertTrue(result is DataResult.Failure)
        assertEquals(ProcessingErrorCodes.AUTH_FAILED, repo.lastError?.code)
        assertTrue(generationRequests.isEmpty())
        assertEquals(0, handoff.commits)
        assertTrue(acquiredDirectories.none(File::exists))
    }

    @Test
    fun unreadableAuthoritativeStoreIsNotReportedAsMissingKey() = runBlocking {
        val unreadable = com.boz.reeliov1.data.EncryptedCredentialStore(com.boz.reeliov1.data.FakeCredentialOwner("A")) {
            throw IllegalStateException("Synthetic storage failure")
        }
        val repo = repository(credentialStore = unreadable)
        val result = repo.submitProcessing("https://youtube.com/shorts/abc", UUID.randomUUID().toString(), "synthetic-stale-key")
        assertTrue(result is DataResult.Failure && result.reason == DataFailure.PERSISTENCE)
        assertEquals(ProcessingErrorCodes.CREDENTIAL_STORAGE, repo.lastError?.code)
        assertEquals(0, acquisitions)
        assertTrue(transcriptionRequests.isEmpty())
    }

    @Test
    fun missingOpenRouterKey_failsBeforeAnyWork() = runBlocking {
        var acquired = false
        val repo = repository(acquisition = MediaAcquisition { url, _ -> acquired = true; fakeMedia(url) })

        val result = repo.submitProcessing("https://youtube.com/shorts/k", UUID.randomUUID().toString(), "  ")

        assertEquals(DataResult.Failure(DataFailure.CONFIGURATION, retryable = false), result)
        assertEquals(ProcessingErrorCodes.KEY_MISSING, repo.lastError?.code)
        assertFalse(acquired)
        assertEquals(0, openRouter.requestCount)
        assertEquals(0, handoff.commits)
    }

    @Test
    fun rateLimit_failsOnceWithoutAnyRetry() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { openRouterError(429) }
        val repo = repository()

        val result = repo.submitProcessing("https://youtube.com/shorts/rl", UUID.randomUUID().toString(), "sk-or-k")

        assertEquals(DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE, retryable = true), result)
        assertEquals(ProcessingErrorCodes.RATE_LIMITED, repo.lastError?.code)
        assertEquals(OpenRouterGenerator.STAGE, repo.lastError?.stage)
        assertEquals("no automatic retry", 1, generationRequests.size)
        assertEquals(1, transcriptionRequests.size)
        assertEquals(0, handoff.commits)
    }

    @Test
    fun providerErrors_mapToNeutralCodes_withoutLeakingProviderText() = runBlocking {
        val cases = listOf(
            Triple(openRouterError(401), OpenRouterTranscriber.STAGE, ProcessingErrorCodes.AUTH_FAILED),
            Triple(openRouterError(402), OpenRouterTranscriber.STAGE, ProcessingErrorCodes.INSUFFICIENT_CREDITS),
            Triple(openRouterError(403, metadata = JSONObject().put("limit_source", "openrouter_key_limit")),
                OpenRouterTranscriber.STAGE, ProcessingErrorCodes.INSUFFICIENT_CREDITS),
            Triple(openRouterError(400), OpenRouterTranscriber.STAGE, ProcessingErrorCodes.INVALID_TRANSCRIPTION_INPUT),
            Triple(openRouterError(404), OpenRouterTranscriber.STAGE, ProcessingErrorCodes.MODEL_UNAVAILABLE),
            Triple(openRouterError(503), OpenRouterTranscriber.STAGE, ProcessingErrorCodes.MODEL_UNAVAILABLE),
            Triple(openRouterError(408), OpenRouterTranscriber.STAGE, ProcessingErrorCodes.TIMEOUT),
            Triple(openRouterError(500), OpenRouterTranscriber.STAGE, ProcessingErrorCodes.TRANSCRIPTION_FAILED),
            Triple(transcriptResponse("   "), OpenRouterTranscriber.STAGE, ProcessingErrorCodes.TRANSCRIPTION_FAILED),
            Triple(MockResponse(code = 200, body = "<html>"), OpenRouterTranscriber.STAGE, ProcessingErrorCodes.INVALID_MODEL_RESPONSE),
        )
        for ((reply, stage, code) in cases) {
            transcriptions += { reply }
            val repo = repository()
            repo.submitProcessing("https://youtube.com/shorts/e", UUID.randomUUID().toString(), "sk-or-k")
            assertEquals("$code", code, repo.lastError?.code)
            assertEquals(stage, repo.lastError?.stage)
            assertEquals("the UI never receives provider text", "", repo.lastError?.message)
        }
        assertEquals("generation never runs after a transcription failure", 0, generationRequests.size)
        assertTrue(pipelineLogs.none { it.contains("leaked") })
        assertEquals(0, handoff.commits)
    }

    @Test
    fun invalidGenerationOutputs_areRejected_andNothingIsSaved() = runBlocking {
        val missingEnglishSummary = bilingual().apply { getJSONObject("en").remove("summary") }
        val emptyArabicPoints = bilingual().apply { getJSONObject("ar").put("key_points", JSONArray()) }
        val englishInArabic = bilingual().apply { getJSONObject("ar").put("explanation", "English only").put("summary", "Nope")
            .put("key_points", JSONArray().put("Point")) }
        val missingTags = bilingual().apply { getJSONObject("en").remove("tags") }
        val blankTag = bilingual().apply { getJSONObject("en").put("tags", JSONArray().put("Samsung").put(" ").put("Android")) }
        val duplicateTags = bilingual().apply { getJSONObject("en").put("tags", JSONArray().put("Samsung").put(" samsung ").put("Android")) }
        val tooManyTags = bilingual().apply { getJSONObject("en").put("tags", JSONArray((1..8).map { "Tag $it" })) }
        val malformedTags = bilingual().apply { getJSONObject("en").put("tags", "Samsung") }
        val bad = listOf(
            generationResponse(bilingual().apply { getJSONObject("ar").remove("title") }.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(bilingual().apply { getJSONObject("en").put("title", " ") }.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(bilingual().apply { getJSONObject("en").put("title", "x".repeat(101)) }.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(bilingual().apply { getJSONObject("en").put("title", "Two\nlines") }.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(bilingual().apply { getJSONObject("ar").put("title", "English only title") }.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(bilingual().apply { getJSONObject("en").put("title", "عنوان عربي") }.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(missingEnglishSummary.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(emptyArabicPoints.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(englishInArabic.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(missingTags.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(blankTag.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(duplicateTags.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(tooManyTags.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(malformedTags.toString()) to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse(finish = "length") to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            generationResponse("not json") to ProcessingErrorCodes.INVALID_MODEL_RESPONSE,
            openRouterError(402) to ProcessingErrorCodes.INSUFFICIENT_CREDITS,
            openRouterError(400) to ProcessingErrorCodes.GENERATION_FAILED,
        )
        for ((reply, code) in bad) {
            transcriptions += { transcriptResponse() }
            generations += { reply }
            val requestId = UUID.randomUUID().toString()
            val repo = repository()
            val result = repo.submitProcessing("https://youtube.com/shorts/v", requestId, "sk-or-k")
            assertTrue(result is DataResult.Failure)
            assertEquals(code, repo.lastError?.code)
            assertEquals(OpenRouterGenerator.STAGE, repo.lastError?.stage)
            assertNull(CompletedReelStore(storeRoot).find(requestId))
        }
        assertEquals(0, handoff.commits)
    }

    @Test
    fun failedCommit_keepsCompletedResult_andRetryCommitsWithoutRerunningOpenRouter() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val failing = RecordingHandoff().apply { commitFails = true }
        val repo = repository(handoff = failing)
        val requestId = UUID.randomUUID().toString()
        val url = "https://youtube.com/shorts/s"

        val failed = repo.submitProcessing(url, requestId, "sk-or-k")
        assertEquals(DataResult.Failure(DataFailure.PERSISTENCE, retryable = true), failed)
        assertEquals("sync", repo.lastError?.stage)
        assertNotNull("the completed result survives the failed commit", CompletedReelStore(storeRoot).find(requestId, url))
        assertEquals("thumbnail-s", CompletedReelStore(storeRoot).find(requestId)!!.thumbnail!!.readText())
        assertEquals("فهم محتوى الفيديو", CompletedReelStore(storeRoot).find(requestId)!!.result.ar.title)
        assertEquals("Understanding the reel content", CompletedReelStore(storeRoot).find(requestId)!!.result.en.title)

        assertEquals("Understanding the reel content",
            JSONObject(CompletedReelStore(storeRoot).find(requestId)!!.metadataJson).getString("title"))
        assertEquals(listOf("Samsung", "Galaxy A24", "Factory Reset"), CompletedReelStore(storeRoot).find(requestId)!!.result.en.tags)
        failing.commitFails = false
        val phases = mutableListOf<SubmitPhase>()
        val retried = repo.submitProcessing(url, requestId, "sk-or-k") { phases += it }

        assertTrue(retried is DataResult.Success)
        assertEquals(listOf(SubmitPhase.SYNCING), phases)
        assertEquals("extraction/download not rerun", 1, acquisitions)
        assertEquals("transcription not rerun", 1, transcriptionRequests.size)
        assertEquals("generation not rerun", 1, generationRequests.size)
        assertEquals("both attempts commit under the same request id", 2, failing.commits)
        assertEquals(requestId, failing.committedEntry?.requestId)
        assertTrue(requireNotNull(failing.candidate).contains("Understanding the reel content"))
        assertNull(CompletedReelStore(storeRoot).find(requestId))
    }

    @Test
    fun commitRetry_worksEvenWithoutAKey() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val failing = RecordingHandoff().apply { commitFails = true }
        val requestId = UUID.randomUUID().toString()
        val url = "https://youtube.com/shorts/nk"
        val repo = repository(handoff = failing)
        repo.submitProcessing(url, requestId, "sk-or-k")
        failing.commitFails = false

        val retried = repo.submitProcessing(url, requestId, "")

        assertTrue("a completed result only needs the local commit", retried is DataResult.Success)
        assertEquals("OpenRouter is not called again", 2, openRouter.requestCount)
    }

    @Test
    fun completedButUncommittedResult_isCommittedAfterAppRestart() = runBlocking {
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val failing = RecordingHandoff().apply { commitFails = true }
        val requestId = UUID.randomUUID().toString()
        repository(handoff = failing).submitProcessing("https://youtube.com/shorts/r", requestId, "sk-or-k")
        assertNotNull(CompletedReelStore(storeRoot).find(requestId))

        failing.commitFails = false
        repository(handoff = failing).syncPending() // a fresh instance, as after a process restart

        assertEquals(2, failing.commits)
        assertEquals(requestId, failing.committedEntry?.requestId)
        assertEquals(1, transcriptionRequests.size)
        assertEquals(1, generationRequests.size)
        assertTrue(CompletedReelStore(storeRoot).pending().isEmpty())
    }

    @Test
    fun cancellationDuringTranscription_cancelsRequest_andKeepsNothing() =
        cancelsDuring(TRANSCRIPTIONS)

    @Test
    fun cancellationDuringGeneration_cancelsRequest_andKeepsNothing() =
        cancelsDuring(COMPLETIONS)

    private fun cancelsDuring(path: String) = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val blocking = {
            started.complete(Unit)
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            if (path == TRANSCRIPTIONS) transcriptResponse() else generationResponse()
        }
        if (path == TRANSCRIPTIONS) transcriptions += blocking else { transcriptions += { transcriptResponse() }; generations += blocking }
        val requestId = UUID.randomUUID().toString()
        val work = async { repository().submitProcessing("https://youtube.com/shorts/c", requestId, "sk-or-k") }
        started.await()
        work.cancelAndJoin()
        release.countDown()

        assertTrue(work.isCancelled)
        if (path == TRANSCRIPTIONS) assertEquals(0, generationRequests.size)
        assertNull(CompletedReelStore(storeRoot).find(requestId))
        assertTrue(acquiredDirectories.none(File::exists))
        assertEquals(0, handoff.commits)
    }

    @Test
    fun cancellationDuringAcquisition_stopsBeforeOpenRouter() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val repo = repository(acquisition = MediaAcquisition { _, _ -> started.complete(Unit); kotlinx.coroutines.awaitCancellation() })
        val work = async { repo.submitProcessing("https://youtube.com/shorts/a", UUID.randomUUID().toString(), "sk-or-k") }
        started.await()
        work.cancelAndJoin()

        assertTrue(work.isCancelled)
        assertEquals(0, openRouter.requestCount)
        assertEquals(0, handoff.commits)
    }

    @Test
    fun unsupportedOrOversizedAudio_isRejectedLocally() = runBlocking {
        val transcriber = OpenRouterTranscriber(endpoint = openRouter.url(TRANSCRIPTIONS).toString())
        val dir = Files.createTempDirectory("reelio-audio-").toFile()
        try {
            val video = File(dir, "v.mp4").apply { writeText("x") }
            val big = File(dir, "big.m4a").apply { java.io.RandomAccessFile(this, "rw").use { it.setLength(OpenRouterTranscriber.MAX_UPLOAD_BYTES + 1) } }
            for ((file, mime) in listOf(video to "video/mp4", big to "audio/mp4", File(dir, "missing.m4a") to "audio/mp4")) {
                val failure = runCatching { transcriber.transcribe(file, mime, "sk-or-k") }.exceptionOrNull() as ProviderFailure
                assertEquals(ProcessingErrorCodes.INVALID_TRANSCRIPTION_INPUT, failure.code)
            }
            assertEquals(0, openRouter.requestCount)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun noGroqOrElevenLabsRuntimeRemains() {
        val gone = listOf("GroqSummarizer", "ElevenLabsTranscriber", "GroqRetryExperiment", "GroqRetryCountdown",
            "GroqRateLimited", "GroqAttemptDiagnostics")
        for (name in gone) {
            assertNull(name, runCatching { Class.forName("com.boz.reeliov1.data.processing.$name") }.getOrNull())
        }
        assertNull(runCatching { Class.forName("com.boz.reeliov1.data.ServiceConnectionChecker") }.getOrNull())
        assertTrue(ProcessingRepository::class.java.methods.none { "groq" in it.name.lowercase() })
    }

    /**
     * Tags and per-language titles are part of the durable local candidate. They must survive a
     * manifest reload and be present in the candidate that Room commits, while a manifest written
     * before the fix (no tags/title) still loads with empty optional values.
     */
    @Test
    fun stagedTagsAndTitlesSurviveReloadAndCandidateAndOldPayloadStillLoads() = runBlocking {
        transcriptions += { transcriptResponse() }; generations += { generationResponse() }
        val request = UUID.randomUUID().toString()
        val url = "https://youtube.com/shorts/tagreload"
        // The commit is made to fail so the staging directory is retained for the reload assertion.
        val handoff = RecordingHandoff().apply { commitFails = true }
        val result = repository(handoff = handoff).submitProcessing(url, request, "synthetic")
        assertTrue(result is DataResult.Failure)

        val reloaded = requireNotNull(CompletedReelStore(storeRoot).find(request))
        assertEquals(listOf("Samsung", "Galaxy A24", "Factory Reset"), reloaded.result.en.tags)
        assertEquals(listOf("سامسونج", "Galaxy A24", "إعادة ضبط المصنع"), reloaded.result.ar.tags)
        assertEquals("Understanding the reel content", reloaded.result.en.title)
        assertEquals("فهم محتوى الفيديو", reloaded.result.ar.title)

        val processing = JSONObject(reloaded.localCandidate()).getJSONObject("processing")
        assertEquals("Factory Reset",
            processing.getJSONObject("en").getJSONArray("tags").getString(2))
        assertEquals("فهم محتوى الفيديو", processing.getJSONObject("ar").getString("title"))

        // A pre-fix manifest has no tags/title anywhere; it still loads rather than being discarded.
        val manifest = File(storeRoot, "$request/completed.json")
        val json = JSONObject(manifest.readText())
        listOf("ar", "en").forEach {
            json.getJSONObject("result").getJSONObject(it).remove("tags")
            json.getJSONObject("result").getJSONObject(it).remove("title")
        }
        manifest.writeText(json.toString())
        val old = requireNotNull(CompletedReelStore(storeRoot).find(request))
        assertTrue(old.result.en.tags.isEmpty())
        assertNull(old.result.en.title)
    }

    private fun keyedStore(owner: com.boz.reeliov1.data.FakeCredentialOwner) =
        com.boz.reeliov1.data.InMemoryCredentialStore(owner).apply { setOpenRouterApiKey("sk-or-KA", "A") }

    @Test
    fun uidChangeDuringTranscriptionCancelsAndNeverGeneratesOrCompletes() = runBlocking {
        val owner = com.boz.reeliov1.data.FakeCredentialOwner("A")
        val started = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        transcriptions += {
            started.complete(Unit)
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            transcriptResponse()
        }
        val repo = repository(credentialStore = keyedStore(owner))
        val result = try {
            val pending = async { repo.submitProcessing("https://youtube.com/shorts/switch", UUID.randomUUID().toString(), "") }
            withTimeout(5000) { started.await() }
            owner.uid = "B"
            withTimeout(5000) { pending.await() }
        } finally { release.countDown() }
        assertTrue(result is DataResult.Failure)
        assertEquals(ProcessingErrorCodes.ACCOUNT_CHANGED, repo.lastError?.code)
        assertFalse(repo.lastError?.retryable ?: true)
        assertTrue("generator never called", generationRequests.isEmpty())
        assertEquals("no completion is written", 0, handoff.commits)
        assertTrue(CompletedReelStore(storeRoot).pending().isEmpty())
    }

    @Test
    fun uidChangeAfterTranscriptionStopsGenerationEvenWithoutAnEvent() = runBlocking {
        // The flow never delivers: only the synchronous guard before each provider call can stop this.
        val owner = com.boz.reeliov1.data.FakeCredentialOwner("A", emitChanges = false)
        transcriptions += { owner.uid = "B"; transcriptResponse() }
        val repo = repository(credentialStore = keyedStore(owner))
        val result = withTimeout(5000) { repo.submitProcessing("https://youtube.com/shorts/guard", UUID.randomUUID().toString(), "") }
        assertTrue(result is DataResult.Failure)
        assertEquals(ProcessingErrorCodes.ACCOUNT_CHANGED, repo.lastError?.code)
        assertTrue("no generate call with KA or anything else", generationRequests.isEmpty())
    }

    @Test
    fun signedOutStartReportsMissingKeyAndDoesNoWork() = runBlocking {
        val owner = com.boz.reeliov1.data.FakeCredentialOwner("A")
        val store = keyedStore(owner).also { owner.uid = null }
        val repo = repository(credentialStore = store)
        val result = repo.submitProcessing("https://youtube.com/shorts/out", UUID.randomUUID().toString(), "stale-caller-key")
        assertTrue(result is DataResult.Failure)
        assertEquals(ProcessingErrorCodes.KEY_MISSING, repo.lastError?.code)
        assertEquals(0, acquisitions)
        assertTrue(transcriptionRequests.isEmpty())
    }

    @Test
    fun providerReceivesOnlyTheStartingAccountsKey() = runBlocking {
        val owner = com.boz.reeliov1.data.FakeCredentialOwner("A")
        val store = keyedStore(owner).also { owner.uid = "B"; it.setOpenRouterApiKey("sk-or-KB", "B"); owner.uid = "A" }
        transcriptions += { transcriptResponse() }
        generations += { generationResponse() }
        val result = repository(credentialStore = store).submitProcessing("https://youtube.com/shorts/own", UUID.randomUUID().toString(), "")
        assertTrue(result.toString(), result is DataResult.Success)
        assertEquals("Bearer sk-or-KA", transcriptionRequests.single().headers["Authorization"])
        assertEquals("Bearer sk-or-KA", generationRequests.single().headers["Authorization"])
    }

    private companion object {
        const val TRANSCRIPTIONS = "/api/v1/audio/transcriptions"
        const val COMPLETIONS = "/api/v1/chat/completions"
    }
}

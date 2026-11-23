package com.boz.reeliov1.data.library

import com.boz.reeliov1.testutil.waitUntil
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryDetailsViewModelTest {

    private val testDispatcher: TestDispatcher = StandardTestDispatcher()
    private lateinit var library: InMemoryLibraryRepository
    private lateinit var viewModel: LibraryViewModel

    private val testReelId = "00000000-0000-4000-8000-000000000001"
    private val reelA = "00000000-0000-4000-8000-000000000001"
    private val reelB = "00000000-0000-4000-8000-000000000002"
    private val noteId = "00000000-0000-4000-8000-0000000000aa"

    private fun sampleReelJson(id: String = testReelId, title: String = "Details Test Video"): String = """
    {
      "id": "$id",
      "schema_version": 1,
      "identity": {
        "platform": "YOUTUBE",
        "platform_content_id": "validation123",
        "canonical_identity": "YOUTUBE:validation123",
        "content_type": "video",
        "original_url": "https://youtu.be/validation123?si=test",
        "canonical_url": "https://www.youtube.com/watch?v=validation123",
        "aliases": [
          "https://youtube.com/watch?v=validation123"
        ]
      },
      "metadata": {
        "title": "$title",
        "description": "Representative caption",
        "creator": "Test Channel",
        "creator_id": "test_creator",
        "duration_ms": 60000,
        "published_at": "2026-10-20T12:00:00Z"
      },
      "media": {
        "thumbnail": {
          "source_url": "https://images.example.test/thumbnail.jpg",
          "source_expires_at": null,
          "persistent": {
            "storage": "r2",
            "bucket": "primary",
            "object_key": "reelio/validation/thumbnail.png",
            "mime_type": "image/png",
            "size_bytes": 68,
            "sha256": null,
            "persisted_at": "2026-10-25T12:00:00Z"
          },
          "state": "persisted"
        },
        "video": {
          "source_url": "https://media.example.test/video.mp4?expires=123&signature=temporary",
          "source_expires_at": "2026-10-25T12:05:00Z",
          "persistent": {
            "storage": "r2",
            "bucket": "primary",
            "object_key": "reelio/validation/video.mp4",
            "mime_type": "video/mp4",
            "size_bytes": 1024,
            "sha256": null,
            "persisted_at": "2026-10-25T12:00:00Z"
          },
          "state": "persisted"
        }
      },
      "transcript": {
        "text": "Hello world. مرحباً بالعالم",
        "language": "ar",
        "provider": "elevenlabs",
        "provider_model": "scribe",
        "started_at": "2026-10-25T12:00:00Z",
        "completed_at": "2026-10-25T12:00:01Z",
        "segments": [
          {
            "text": "مرحباً بالعالم",
            "start_ms": 0,
            "end_ms": 1000
          }
        ]
      },
      "processing": {
        "status": "completed",
        "version": 1,
        "stage": null,
        "groq_model": "test-model",
        "started_at": "2026-10-25T12:00:01Z",
        "completed_at": "2026-10-25T12:00:02Z",
        "failure_code": null,
        "ar": {
          "explanation": "شرح عربي كامل",
          "summary": "ملخص عربي",
          "key_points": [
            "النقطة الأولى",
            "النقطة الثانية",
            "النقطة الثالثة"
          ]
        },
        "en": {
          "explanation": "Complete English explanation",
          "summary": "English summary",
          "key_points": [
            "First point",
            "Second point",
            "Third point"
          ]
        }
      },
      "revision": 1,
      "created_at": "2026-10-25T12:00:00Z",
      "updated_at": "2026-10-25T12:00:00Z"
    }
    """.trimIndent()


    private fun reel(id: String = testReelId, title: String = "Details Test Video"): Reel =
        ReelDto(JSONObject(sampleReelJson(id, title))).toModel()

    private fun seed(vararg reels: Reel) {
        library.snapshot = LocalLibrarySnapshot(reels = reels.toList())
    }

    private fun media(url: String = "https://storage.reelio.test/video.mp4?token=abc") =
        DataResult.Success(ResolvedMedia(url, false, null, null, "video/mp4"))

    private fun isCall(call: InMemoryLibraryRepository.Call, operation: String, id: String) =
        call.operation == operation && call.args.firstOrNull() == id

    /** A call that parks until [release] completes; [received] shows the call reached the repository. */
    private class Hold {
        val received = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        suspend fun park() { received.complete(Unit); release.await() }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        library = InMemoryLibraryRepository()
        viewModel = LibraryViewModel(library)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun loadReelDetails_whenSuccess_updatesReelDetailsStateWithReel() = runTest {
        seed(reel())

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }

        val details = viewModel.reelDetails.value
        assertEquals(testReelId, details.reelId)
        assertFalse(details.isLoading)
        assertNull(details.failure)
        assertNotNull(details.reel)
        assertEquals("Details Test Video", details.reel?.metadata?.title)
    }

    @Test
    fun loadReelDetails_whenNotFound_updatesFailureState() = runTest {
        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.failure != null }

        val details = viewModel.reelDetails.value
        assertEquals(testReelId, details.reelId)
        assertFalse(details.isLoading)
        assertNull(details.reel)
        assertEquals(DataFailure.NOT_FOUND, details.failure)
    }

    @Test
    fun resolveVideoPlayback_whenSuccess_updatesResolvedVideoUrl() = runTest {
        library.queue(media())

        viewModel.resolveVideoPlayback(testReelId)
        waitUntil { viewModel.reelDetails.value.resolvedVideoUrl != null }

        val details = viewModel.reelDetails.value
        assertFalse(details.isResolvingVideo)
        assertNull(details.videoResolveFailure)
        assertEquals("https://storage.reelio.test/video.mp4?token=abc", details.resolvedVideoUrl)
    }

    @Test
    fun resolveVideoPlayback_whenUnavailable_updatesVideoResolveFailure() = runTest {
        library.queue(DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true))

        viewModel.resolveVideoPlayback(testReelId)
        waitUntil { viewModel.reelDetails.value.videoResolveFailure != null }

        val details = viewModel.reelDetails.value
        assertFalse(details.isResolvingVideo)
        assertNull(details.resolvedVideoUrl)
        assertEquals(DataFailure.BACKEND_UNAVAILABLE, details.videoResolveFailure)
    }

    @Test
    fun clearReelDetails_resetsToDefaultEmptyState() = runTest {
        seed(reel())
        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }

        assertNotNull(viewModel.reelDetails.value.reel)

        viewModel.clearReelDetails()
        val cleared = viewModel.reelDetails.value
        assertNull(cleared.reelId)
        assertNull(cleared.reel)
        assertFalse(cleared.isLoading)
        assertNull(cleared.resolvedVideoUrl)
    }

    @Test
    fun loadReelDetails_switchingFromReelAToReelB_discardsStaleReelAMetadata() = runTest {
        seed(reel(reelA, "Reel A Video"), reel(reelB, "Reel B Video"))
        val hold = Hold()
        library.handler = { call -> if (isCall(call, "loadReel", reelA)) hold.park().let { null } else null }

        // Start loading Reel A (held in the repository)
        viewModel.loadReelDetails(reelA)
        runCurrent()
        assertTrue(hold.received.isCompleted)
        assertTrue(viewModel.reelDetails.value.isLoading)

        // Switch to Reel B while Reel A is still in flight
        viewModel.loadReelDetails(reelB)
        waitUntil { viewModel.reelDetails.value.reel?.metadata?.title == "Reel B Video" }
        assertEquals(reelB, viewModel.reelDetails.value.reelId)
        assertFalse(viewModel.reelDetails.value.isLoading)

        // The late response for Reel A is released
        hold.release.complete(Unit)
        advanceUntilIdle()

        // State must still reflect Reel B
        assertEquals(reelB, viewModel.reelDetails.value.reelId)
        assertEquals("Reel B Video", viewModel.reelDetails.value.reel?.metadata?.title)
        assertFalse(viewModel.reelDetails.value.isLoading)
    }

    @Test
    fun resolveVideoPlayback_switchingFromReelAToReelB_discardsStaleReelAPlaybackUrl() = runTest {
        seed(reel(reelA, "Reel A Video"), reel(reelB, "Reel B Video"))
        val playbackUrlA = "https://storage.reelio.test/video-a.mp4"
        val playbackUrlB = "https://storage.reelio.test/video-b.mp4"
        val hold = Hold()
        library.handler = { call ->
            when {
                isCall(call, "resolveMedia", reelA) -> { hold.park(); media(playbackUrlA) }
                isCall(call, "resolveMedia", reelB) -> media(playbackUrlB)
                else -> null
            }
        }

        viewModel.loadReelDetails(reelA)
        waitUntil { viewModel.reelDetails.value.reelId == reelA && viewModel.reelDetails.value.reel != null }

        // User taps play on Reel A (held)
        viewModel.resolveVideoPlayback(reelA)
        runCurrent()
        assertTrue(hold.received.isCompleted)
        assertTrue(viewModel.reelDetails.value.isResolvingVideo)

        // User navigates to Reel B
        viewModel.loadReelDetails(reelB)
        waitUntil { viewModel.reelDetails.value.reelId == reelB && viewModel.reelDetails.value.reel != null }
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)

        // Reel A's delayed playback response arrives
        hold.release.complete(Unit)
        advanceUntilIdle()

        assertEquals(reelB, viewModel.reelDetails.value.reelId)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)

        // Playback on Reel B works normally
        viewModel.resolveVideoPlayback(reelB)
        waitUntil { viewModel.reelDetails.value.resolvedVideoUrl != null }
        assertEquals(playbackUrlB, viewModel.reelDetails.value.resolvedVideoUrl)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
    }

    @Test
    fun clearReelDetails_whilePlaybackInFlight_discardsLatePlaybackResponse() = runTest {
        seed(reel())
        val hold = Hold()
        library.handler = { call ->
            if (isCall(call, "resolveMedia", testReelId)) { hold.park(); media("https://storage.reelio.test/video-cleared.mp4") } else null
        }

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }

        viewModel.resolveVideoPlayback(testReelId)
        runCurrent()
        assertTrue(hold.received.isCompleted)
        assertTrue(viewModel.reelDetails.value.isResolvingVideo)

        // Details are cleared (user navigated away)
        viewModel.clearReelDetails()
        assertNull(viewModel.reelDetails.value.reelId)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)

        hold.release.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.reelDetails.value.reelId)
        assertNull(viewModel.reelDetails.value.reel)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)
    }

    @Test
    fun clearReelDetails_whileDetailsInFlight_discardsLateDetailsResponse() = runTest {
        seed(reel())
        val hold = Hold()
        library.handler = { call -> if (isCall(call, "loadReel", testReelId)) hold.park().let { null } else null }

        viewModel.loadReelDetails(testReelId)
        runCurrent()
        assertTrue(hold.received.isCompleted)
        assertTrue(viewModel.reelDetails.value.isLoading)

        viewModel.clearReelDetails()
        assertNull(viewModel.reelDetails.value.reelId)
        assertFalse(viewModel.reelDetails.value.isLoading)

        hold.release.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.reelDetails.value.reelId)
        assertNull(viewModel.reelDetails.value.reel)
        assertFalse(viewModel.reelDetails.value.isLoading)
    }

    @Test
    fun resolveVideoPlayback_sameIdRetry_outOfOrder_preservesLatestSuccessfulResult() = runTest {
        seed(reel())
        val hold = Hold()
        val attempts = AtomicInteger(0)
        val retryUrl = "https://storage.reelio.test/video-retry-success.mp4"
        library.handler = { call ->
            if (isCall(call, "resolveMedia", testReelId)) {
                if (attempts.incrementAndGet() == 1) { hold.park(); DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true) }
                else media(retryUrl)
            } else null
        }

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }

        // Attempt 1: stalled request
        viewModel.resolveVideoPlayback(testReelId)
        runCurrent()
        assertTrue(hold.received.isCompleted)
        assertTrue(viewModel.reelDetails.value.isResolvingVideo)

        // Attempt 2: user retries the same id
        viewModel.resolveVideoPlayback(testReelId)
        waitUntil { viewModel.reelDetails.value.resolvedVideoUrl == retryUrl }
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
        assertNull(viewModel.reelDetails.value.videoResolveFailure)

        // The delayed attempt 1 finishes with an error
        hold.release.complete(Unit)
        advanceUntilIdle()

        assertEquals(retryUrl, viewModel.reelDetails.value.resolvedVideoUrl)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
        assertNull(viewModel.reelDetails.value.videoResolveFailure)
    }

    @Test
    fun loadReelDetails_sameIdRetry_outOfOrder_preservesLatestSuccessfulResult() = runTest {
        val hold = Hold()
        val attempts = AtomicInteger(0)
        library.handler = { call ->
            if (isCall(call, "loadReel", testReelId)) {
                if (attempts.incrementAndGet() == 1) { hold.park(); DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true) }
                else DataResult.Success(reel(testReelId, "Retry Success Title"))
            } else null
        }

        // Attempt 1: stalled load
        viewModel.loadReelDetails(testReelId)
        runCurrent()
        assertTrue(hold.received.isCompleted)
        assertTrue(viewModel.reelDetails.value.isLoading)

        // Attempt 2: user reopens the reel after clearing while attempt 1 is in flight
        viewModel.clearReelDetails()
        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel?.metadata?.title == "Retry Success Title" }
        assertFalse(viewModel.reelDetails.value.isLoading)
        assertNull(viewModel.reelDetails.value.failure)

        hold.release.complete(Unit)
        advanceUntilIdle()

        assertEquals("Retry Success Title", viewModel.reelDetails.value.reel?.metadata?.title)
        assertFalse(viewModel.reelDetails.value.isLoading)
        assertNull(viewModel.reelDetails.value.failure)
    }

    @Test
    fun resolveVideoPlayback_whenCalledForDifferentReelThanActiveDetails_isRejected() = runTest {
        seed(reel())

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }
        assertEquals(testReelId, viewModel.reelDetails.value.reelId)

        viewModel.resolveVideoPlayback(reelB)
        advanceUntilIdle()

        assertEquals(testReelId, viewModel.reelDetails.value.reelId)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)
        assertNull(viewModel.reelDetails.value.videoResolveFailure)
        // No media request was made for the wrong reel
        assertEquals(1, library.calls.size)
    }

    @Test
    fun consumeResolvedVideoPlayback_clearsUrlWhilePreservingAuthoritativeReel() = runTest {
        val testUrl = "https://storage.reelio.test/video-consume.mp4"
        seed(reel(testReelId, "Authoritative Reel"))
        library.queue(DataResult.Success(reel(testReelId, "Authoritative Reel")), media(testUrl))

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }

        assertNotNull(viewModel.reelDetails.value.reel)
        assertEquals("Authoritative Reel", viewModel.reelDetails.value.reel?.metadata?.title)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)

        viewModel.resolveVideoPlayback(testReelId)
        waitUntil { viewModel.reelDetails.value.resolvedVideoUrl != null }
        assertEquals(testUrl, viewModel.reelDetails.value.resolvedVideoUrl)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)

        // A mismatched or stale URL does not clear the newer event
        viewModel.consumeResolvedVideoPlayback("https://storage.reelio.test/stale-other.mp4")
        assertEquals(testUrl, viewModel.reelDetails.value.resolvedVideoUrl)

        viewModel.consumeResolvedVideoPlayback(testUrl)

        val state = viewModel.reelDetails.value
        assertNull(state.resolvedVideoUrl)
        assertFalse(state.isResolvingVideo)
        assertNull(state.videoResolveFailure)
        assertEquals(testReelId, state.reelId)
        assertNotNull(state.reel)
        assertEquals("Authoritative Reel", state.reel?.metadata?.title)
        assertFalse(state.isLoading)
        assertNull(state.failure)
    }

    @Test
    fun clearPlaybackState_onDisposal_cancelsPlaybackAndIgnoresLateResponseWhilePreservingReel() = runTest {
        seed(reel(testReelId, "Disposal Test Reel"))
        val hold = Hold()
        library.handler = { call ->
            if (isCall(call, "resolveMedia", testReelId)) { hold.park(); media("https://storage.reelio.test/video-delayed.mp4") } else null
        }

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }
        assertEquals("Disposal Test Reel", viewModel.reelDetails.value.reel?.metadata?.title)

        viewModel.resolveVideoPlayback(testReelId)
        runCurrent()
        assertTrue(hold.received.isCompleted)
        assertTrue(viewModel.reelDetails.value.isResolvingVideo)

        // Screen disposal: transient playback state cleared, authoritative reel preserved
        viewModel.clearPlaybackState(testReelId)
        val stateOnDisposal = viewModel.reelDetails.value
        assertEquals(testReelId, stateOnDisposal.reelId)
        assertNotNull(stateOnDisposal.reel)
        assertEquals("Disposal Test Reel", stateOnDisposal.reel?.metadata?.title)
        assertFalse(stateOnDisposal.isResolvingVideo)
        assertNull(stateOnDisposal.resolvedVideoUrl)
        assertNull(stateOnDisposal.videoResolveFailure)

        hold.release.complete(Unit)
        advanceUntilIdle()

        val stateAfterLateResponse = viewModel.reelDetails.value
        assertEquals(testReelId, stateAfterLateResponse.reelId)
        assertNotNull(stateAfterLateResponse.reel)
        assertEquals("Disposal Test Reel", stateAfterLateResponse.reel?.metadata?.title)
        assertFalse(stateAfterLateResponse.isResolvingVideo)
        assertNull(stateAfterLateResponse.resolvedVideoUrl)
        assertNull(stateAfterLateResponse.videoResolveFailure)
    }

    @Test
    fun reopenReel_hasNoAutomaticPlaybackEvent_andExplicitLaterPlayWorks() = runTest {
        val firstPlaybackUrl = "https://storage.reelio.test/video-first.mp4"
        val secondPlaybackUrl = "https://storage.reelio.test/video-second.mp4"
        seed(reel(testReelId, "Reopen Test Reel"))
        library.queue(DataResult.Success(reel(testReelId, "Reopen Test Reel")), media(firstPlaybackUrl), media(secondPlaybackUrl))

        // 1. Visit the details screen and load the reel
        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }
        assertEquals(1, library.calls.size)
        assertEquals("Reopen Test Reel", viewModel.reelDetails.value.reel?.metadata?.title)

        // 2. Explicit play resolves and is consumed on launch
        viewModel.resolveVideoPlayback(testReelId)
        waitUntil { viewModel.reelDetails.value.resolvedVideoUrl != null }
        assertEquals(2, library.calls.size)
        assertEquals(firstPlaybackUrl, viewModel.reelDetails.value.resolvedVideoUrl)

        viewModel.consumeResolvedVideoPlayback(firstPlaybackUrl)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)

        // 3. The user navigates away: disposal clears transient playback state
        viewModel.clearPlaybackState(testReelId)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
        assertNotNull(viewModel.reelDetails.value.reel)

        // 4. The user reopens the same reel: no additional details call, no automatic playback
        viewModel.loadReelDetails(testReelId)
        advanceUntilIdle()
        assertEquals(2, library.calls.size)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)
        assertEquals("Reopen Test Reel", viewModel.reelDetails.value.reel?.metadata?.title)

        // 5. Explicit play on the reopened screen
        viewModel.resolveVideoPlayback(testReelId)
        waitUntil { viewModel.reelDetails.value.resolvedVideoUrl != null }
        assertEquals(3, library.calls.size)
        assertEquals(secondPlaybackUrl, viewModel.reelDetails.value.resolvedVideoUrl)
        assertFalse(viewModel.reelDetails.value.isResolvingVideo)

        viewModel.consumeResolvedVideoPlayback(secondPlaybackUrl)
        assertNull(viewModel.reelDetails.value.resolvedVideoUrl)
    }

    @Test
    fun clearPlaybackState_whenCalledForDifferentReel_isIgnored() = runTest {
        seed(reel())
        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }

        viewModel.clearPlaybackState(reelB)
        assertEquals(testReelId, viewModel.reelDetails.value.reelId)
        assertNotNull(viewModel.reelDetails.value.reel)
    }

    @Test
    fun loadReelDetails_sameIdWhileInFlight_joinsExistingLoad_singleRequest() = runTest {
        seed(reel(testReelId, "Joined Reel Title"))
        val hold = Hold()
        library.handler = { call -> if (isCall(call, "loadReel", testReelId)) hold.park().let { null } else null }

        viewModel.loadReelDetails(testReelId)
        runCurrent()
        assertTrue(hold.received.isCompleted)
        assertTrue(viewModel.reelDetails.value.isLoading)
        assertEquals(testReelId, viewModel.reelDetails.value.reelId)
        assertEquals(1, library.calls.size)

        // A second call with the same id while in flight joins the existing load
        viewModel.loadReelDetails(testReelId)
        runCurrent()
        assertTrue(viewModel.reelDetails.value.isLoading)
        assertEquals(1, library.calls.size)

        hold.release.complete(Unit)
        waitUntil { !viewModel.reelDetails.value.isLoading && viewModel.reelDetails.value.reel != null }

        assertEquals(1, library.calls.size)
        assertFalse(viewModel.reelDetails.value.isLoading)
        assertNull(viewModel.reelDetails.value.failure)
        assertEquals(testReelId, viewModel.reelDetails.value.reelId)
        assertEquals("Joined Reel Title", viewModel.reelDetails.value.reel?.metadata?.title)
    }

    @Test
    fun loadReelDetails_sameIdAfterFailure_retries() = runTest {
        seed(reel(testReelId, "Retried Reel Title"))
        library.queue(DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true))

        // 1. The first call fails
        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.failure != null }

        val failedState = viewModel.reelDetails.value
        assertEquals(testReelId, failedState.reelId)
        assertFalse(failedState.isLoading)
        assertNull(failedState.reel)
        assertEquals(DataFailure.BACKEND_UNAVAILABLE, failedState.failure)
        assertEquals(1, library.calls.size)

        // 2. A second call after the failure retries
        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }

        val successState = viewModel.reelDetails.value
        assertEquals(2, library.calls.size)
        assertEquals(testReelId, successState.reelId)
        assertFalse(successState.isLoading)
        assertNull(successState.failure)
        assertEquals("Retried Reel Title", successState.reel?.metadata?.title)
    }

    @Test
    fun loadReelDetails_differentIdWhileInFlight_stillSwitches() = runTest {
        seed(reel(reelA, "Reel A Video"), reel(reelB, "Reel B Video"))
        val hold = Hold()
        library.handler = { call -> if (isCall(call, "loadReel", reelA)) hold.park().let { null } else null }

        viewModel.loadReelDetails(reelA)
        runCurrent()
        assertTrue(hold.received.isCompleted)
        assertTrue(viewModel.reelDetails.value.isLoading)

        viewModel.loadReelDetails(reelB)
        waitUntil { viewModel.reelDetails.value.reel?.metadata?.title == "Reel B Video" }
        assertEquals(reelB, viewModel.reelDetails.value.reelId)
        assertFalse(viewModel.reelDetails.value.isLoading)

        hold.release.complete(Unit)
        advanceUntilIdle()

        assertEquals(reelB, viewModel.reelDetails.value.reelId)
        assertEquals("Reel B Video", viewModel.reelDetails.value.reel?.metadata?.title)
        assertFalse(viewModel.reelDetails.value.isLoading)
    }

    // ---------------------------------------------------------------- notes

    @Test
    fun saveNote_whenStorageFails_keepsShownNotesAndReportsFailure() = runTest {
        seed(reel())
        library.handler = { call ->
            if (call.operation == "saveNote") DataResult.Failure(DataFailure.PERSISTENCE, retryable = true) else null
        }

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }
        val done = java.util.concurrent.atomic.AtomicBoolean(true)

        viewModel.saveNote(testReelId, noteId, "Draft that cannot be saved") { done.set(it) }
        waitUntil { viewModel.reelDetails.value.noteFailure != null }

        assertEquals(false, done.get())
        assertTrue(viewModel.reelDetails.value.reel?.notes.orEmpty().isEmpty())
        assertNotNull(viewModel.reelDetails.value.noteFailure)
        assertFalse(viewModel.reelDetails.value.isSavingNote)
    }

    @Test
    fun saveNote_whenStorageSucceeds_returnsPersistedNotes() = runTest {
        seed(reel())

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }
        val done = java.util.concurrent.atomic.AtomicBoolean(false)

        viewModel.saveNote(testReelId, noteId, "Saved body") { done.set(it) }
        waitUntil { viewModel.reelDetails.value.reel?.notes?.isNotEmpty() == true }

        assertEquals(true, done.get())
        assertEquals(listOf("Saved body"), viewModel.reelDetails.value.reel?.notes?.map { it.text })
        assertNull(viewModel.reelDetails.value.noteFailure)
    }

    @Test
    fun saveNote_retryAfterFailure_reusesTheSameCallerProvidedId() = runTest {
        seed(reel())
        var attempts = 0
        library.handler = { call ->
            if (call.operation == "saveNote" && ++attempts == 1) DataResult.Failure(DataFailure.PERSISTENCE, retryable = true) else null
        }

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }

        viewModel.saveNote(testReelId, noteId, "First attempt")
        waitUntil { viewModel.reelDetails.value.noteFailure != null }
        viewModel.saveNote(testReelId, noteId, "Retried body")
        waitUntil { viewModel.reelDetails.value.reel?.notes?.isNotEmpty() == true }

        val saves = library.callsTo("saveNote")
        assertEquals(2, saves.size)
        assertTrue("the stable editor id must be reused across retries: $saves", saves.all { it.args[1] == noteId })
    }

    // ------------------------------------------------------- R05: details is not a delete surface

    @Test
    fun videoDetailsExposeNoPermanentReelDeleteAction() = runTest {
        seed(reel())

        viewModel.loadReelDetails(testReelId)
        waitUntil { viewModel.reelDetails.value.reel != null }

        // (a) ReelDetailsState is the entire details-level action surface: it must advertise no
        // permanent-Reel delete affordance. A future `deleteReel` property fails this at compile-run.
        val stateSurface = ReelDetailsState::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isPublic(it.modifiers) }
            .map { it.name }
        assertTrue("details state accessors must exist: $stateSurface", stateSurface.isNotEmpty())
        assertTrue("details state must expose no reel-delete affordance, found $stateSurface",
            stateSurface.none { it.contains("delete", true) || it.contains("remove", true) })

        // (b) deleteNote is the only details-level destructive API and succeeds for a note.
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        viewModel.deleteNote(testReelId, noteId) { done.set(it) }
        waitUntil { done.get() }
        assertTrue("the note delete must be issued: ${library.calls}",
            library.callsTo("deleteNote").any { it.args == listOf(testReelId, noteId) })
        assertNull(viewModel.reelDetails.value.noteFailure)

        // (c) Reel deletion is category-scoped only. No single-Reel delete may be reachable from the
        // ViewModel that backs details, and details never issued a reel-level delete.
        val deleteMethods = LibraryViewModel::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isPublic(it.modifiers) && it.name.startsWith("delete") }
        assertTrue("the category-scoped batch must exist: ${deleteMethods.map { it.name }}",
            deleteMethods.any { it.name == "deleteReels" })
        assertTrue("no single-Reel delete may exist: ${deleteMethods.map { it.name }}",
            deleteMethods.none { it.name == "deleteReel" })
        val batch = deleteMethods.single { it.name == "deleteReels" }
        assertEquals("deleteReels must stay category-scoped (categoryId, ids)",
            listOf(String::class.java, Set::class.java), batch.parameterTypes.toList())
        assertTrue("details must never delete a Reel: ${library.calls}",
            library.callsTo("libraryBatch").none { it.args.firstOrNull() == "delete_reels" })
    }
}

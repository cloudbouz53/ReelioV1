package com.boz.reeliov1.data.home

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.InMemoryCredentialStore
import com.boz.reeliov1.data.library.ContentType
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.Category
import com.boz.reeliov1.data.library.CategoryPage
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.InMemoryLibraryRepository
import com.boz.reeliov1.data.library.LibraryCategory
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelIdentity
import com.boz.reeliov1.data.library.ReelMetadata
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.data.processing.ProcessingJob
import com.boz.reeliov1.data.processing.ProcessingJobError
import com.boz.reeliov1.data.processing.ProcessingRepository
import com.boz.reeliov1.data.processing.SubmitPhase
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import com.boz.reeliov1.testutil.waitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FakeProcessingRepository : ProcessingRepository {
    override var lastError: ProcessingJobError? = null
    var submitResult: DataResult<ProcessingJob>? = null
    var submitBlock: (suspend () -> DataResult<ProcessingJob>)? = null
    /** What a restart finds committed for a restored attempt; the default is "nothing". */
    var restoreResult: DataResult<ProcessingJob?> = DataResult.Success(null)

    val submittedRequests = mutableListOf<Triple<String, String, String>>()
    /** Phases reported by the phase-aware overload before [submitBlock]/[submitResult] (empty: none, as before). */
    var phases: List<SubmitPhase> = emptyList()

    override suspend fun restoreCompleted(requestId: String): DataResult<ProcessingJob?> = restoreResult

    override suspend fun submitProcessing(
        url: String,
        requestId: String,
        openRouterApiKey: String,
        onPhase: (SubmitPhase) -> Unit,
    ): DataResult<ProcessingJob> {
        phases.forEach(onPhase)
        return submitProcessing(url, requestId, openRouterApiKey)
    }

    override suspend fun submitProcessing(
        url: String,
        requestId: String,
        openRouterApiKey: String,
    ): DataResult<ProcessingJob> {
        submittedRequests.add(Triple(url, requestId, openRouterApiKey))
        submitBlock?.let { return it.invoke() }
        return submitResult ?: error("submitResult not set")
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {

    private val testDispatcher: TestDispatcher = StandardTestDispatcher()
    private val owner = com.boz.reeliov1.data.FakeCredentialOwner("A")
    private lateinit var credentialStore: InMemoryCredentialStore
    private lateinit var processingRepo: FakeProcessingRepository
    private lateinit var savedStateHandle: SavedStateHandle
    private lateinit var library: InMemoryLibraryRepository
    private lateinit var mockApp: Application
    private lateinit var viewModel: HomeViewModel

    @Test fun librarySessionChangeClearsCategoryStateWithoutCancellingProcessing() = runTest {
        val sessions = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val repository = object : com.boz.reeliov1.data.library.LibraryDetailsRepository by library {
            override val sessionChanges = sessions
        }
        val submit = CompletableDeferred<DataResult<ProcessingJob>>()
        processingRepo.submitBlock = { submit.await() }
        val vm = HomeViewModel(mockApp, SavedStateHandle(), credentialStore, processingRepo, repository)
        val owner = androidx.lifecycle.ViewModelStore().also { it.put("session-home", vm) }
        try {
            vm.setUrl("https://youtube.com/watch?v=abc1234defg"); vm.startProcessing()
            testScheduler.runCurrent()
            val stage = vm.uiState.value.stage
            val requests = processingRepo.submittedRequests.size
            assertEquals(1, requests)
            vm.selectCategory("old-account-category"); vm.openCreateCategoryDialog(true)
            sessions.emit(Unit); testScheduler.runCurrent()
            assertNull(vm.uiState.value.selectedCategoryId)
            assertFalse(vm.uiState.value.isCreateCategoryOpen)
            assertEquals(stage, vm.uiState.value.stage)
            assertEquals(requests, processingRepo.submittedRequests.size)
        } finally { owner.clear() }
    }

    private var fakeReelLoaderResult: DataResult<Reel>? = null
    private var customReelLoader: (suspend (String) -> DataResult<Reel>)? = null
    private val testJobId = "c1f7b029-79dd-48cf-8bc1-6f414f6b0f1a"
    private val testReelId = "00000000-0000-4000-8000-000000000001"
    private val catFavoritesId = "00000000-0000-4000-8000-0000000000c1"
    private val catLearningId = "00000000-0000-4000-8000-0000000000c2"
    private val catOldId = "00000000-0000-4000-8000-0000000000c3"
    private val catScienceId = "00000000-0000-4000-8000-0000000000c4"

    private fun sampleReel(id: String = testReelId, status: ProcessingStatus = ProcessingStatus.COMPLETED): Reel {
        return Reel(
            id = id,
            identity = ReelIdentity(
                platform = Platform.YOUTUBE,
                platformContentId = "abc1234",
                canonicalIdentity = "YOUTUBE:abc1234",
                contentType = ContentType.VIDEO,
                originalUrl = "https://youtube.com/watch?v=abc1234defg",
                canonicalUrl = "https://youtube.com/watch?v=abc1234defg"
            ),
            metadata = ReelMetadata(title = "Test Reel", creator = "Test Creator"),
            processing = ReelProcessing(
                status = status,
                completedAt = if (status == ProcessingStatus.COMPLETED) "2026-10-26T00:00:00Z" else null,
                ar = if (status == ProcessingStatus.COMPLETED) LanguageResult("شرح كامل", "ملخص سريع", listOf("النقطة 1", "النقطة 2")) else null,
                en = if (status == ProcessingStatus.COMPLETED) LanguageResult("Full Explanation", "Quick Summary", listOf("Point 1", "Point 2")) else null
            )
        )
    }

    private fun sampleJob(
        status: ProcessingStatus = ProcessingStatus.PROCESSING,
        stage: String? = "extraction",
        reelId: String? = null,
        error: ProcessingJobError? = null,
        alreadyExisted: Boolean = false,
        failureCode: String? = null
    ): ProcessingJob {
        return ProcessingJob(
            jobId = testJobId,
            reelId = reelId,
            processing = ReelProcessing(
                status = status,
                stage = stage,
                completedAt = if (status == ProcessingStatus.COMPLETED) "2026-10-26T00:00:00Z" else null,
                failureCode = failureCode,
                ar = if (status == ProcessingStatus.COMPLETED) LanguageResult("شرح", "ملخص", listOf("نقطة")) else null,
                en = if (status == ProcessingStatus.COMPLETED) LanguageResult("Exp", "Sum", listOf("Point")) else null
            ),
            error = error,
            alreadyExisted = alreadyExisted
        )
    }

    /** Holds every library call until the returned deferred completes (an in-flight request when the user acts). */
    private fun holdLibraryCalls(): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { release -> library.gate = { release.await() } }

    private fun newHome(handle: SavedStateHandle = savedStateHandle) = HomeViewModel(
        application = mockApp, savedStateHandle = handle, credentialStore = credentialStore,
        processingRepository = processingRepo, reelioRepository = library,
        reelLoader = { fakeReelLoaderResult ?: DataResult.Success(sampleReel()) },
    )

    @Test
    fun uidChangeDuringRunCancelsItClearsSavedRunAndGoesIdleWithoutFailure() = runTest {
        val blocked = CompletableDeferred<DataResult<ProcessingJob>>()
        processingRepo.submitBlock = { blocked.await() }
        val vm = newHome()
        vm.setUrl("https://youtube.com/watch?v=abc1234defg"); vm.startProcessing()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.stage.isBusy())
        assertEquals("A", savedStateHandle.get<String>("home_job_owner"))

        owner.uid = "B"
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.IDLE, vm.uiState.value.stage)
        assertNull(vm.uiState.value.failureCode)
        listOf("home_request_id", "home_job_id", "home_on_device", "home_is_cancelling", "home_job_owner")
            .forEach { assertNull(it, savedStateHandle.get<Any>(it)) }
        assertFalse("B has no key", vm.uiState.value.isConfigured)
    }

    @Test
    fun accountChangedFailureResetsToIdleWithoutShowingFailure() = runTest {
        processingRepo.submitResult = DataResult.Failure(com.boz.reeliov1.data.library.DataFailure.UNAUTHORIZED, retryable = false)
        processingRepo.lastError = ProcessingJobError(
            com.boz.reeliov1.data.processing.ProcessingErrorCodes.ACCOUNT_CHANGED, "", false, "validation")
        val vm = newHome()
        vm.setUrl("https://youtube.com/watch?v=abc1234defg"); vm.startProcessing()
        advanceUntilIdle()
        assertEquals(HomeProcessingStage.IDLE, vm.uiState.value.stage)
        assertNull(vm.uiState.value.failureCode)
    }

    @Test
    fun configuredStatusFollowsTheAccount() = runTest {
        val vm = newHome()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isConfigured)
        owner.uid = "B"; advanceUntilIdle()
        assertFalse(vm.uiState.value.isConfigured)
        owner.uid = "A"; advanceUntilIdle()
        assertTrue(vm.uiState.value.isConfigured)
    }

    @Test
    fun restoredRunOfAnotherAccountIsDiscardedWithoutTouchingTheProvider() = runTest {
        owner.uid = "B"
        val handle = SavedStateHandle(mapOf(
            "home_job_id" to testJobId, "home_job_owner" to "A",
            "home_input_url" to "https://youtube.com/watch?v=abc1234defg", "home_request_id" to UUID.randomUUID().toString()))
        val vm = newHome(handle)
        advanceUntilIdle()
        assertEquals(HomeProcessingStage.IDLE, vm.uiState.value.stage)
        assertNull(vm.uiState.value.activeJobId)
        assertNull(handle.get<String>("home_job_id"))
        assertTrue(processingRepo.submittedRequests.isEmpty())
    }

    @Test
    fun restoredCancellingRunWithoutOwnerIsDiscarded() = runTest {
        val handle = SavedStateHandle(mapOf(
            "home_input_url" to "https://youtube.com/watch?v=abc1234defg",
            "home_request_id" to UUID.randomUUID().toString(), "home_is_cancelling" to true))
        val vm = newHome(handle)
        advanceUntilIdle()
        assertEquals(HomeProcessingStage.IDLE, vm.uiState.value.stage)
        assertTrue(processingRepo.submittedRequests.isEmpty())
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        credentialStore = InMemoryCredentialStore(owner).apply {
            setOpenRouterApiKey("or-test-key", "A")
        }
        processingRepo = FakeProcessingRepository()
        savedStateHandle = SavedStateHandle()
        library = InMemoryLibraryRepository()

        fakeReelLoaderResult = DataResult.Success(sampleReel())
        customReelLoader = null

        mockApp = object : Application() {}
        viewModel = HomeViewModel(
            application = mockApp,
            savedStateHandle = savedStateHandle,
            credentialStore = credentialStore,
            processingRepository = processingRepo,
            reelioRepository = library,
            reelLoader = { customReelLoader?.invoke(it) ?: fakeReelLoaderResult ?: error("fakeReelLoaderResult not set") }
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // =========================================================================
    // PRESERVED EXISTING HOME VIEW MODEL TESTS
    // =========================================================================

    @Test
    fun validUrlSubmission_completes_andLoadsAuthoritativeReel() = runTest {
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()

        assertEquals(HomeProcessingStage.PREPARING, viewModel.uiState.value.stage)
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)
        assertNotNull(viewModel.uiState.value.completedReel)
        assertEquals("Test Reel", viewModel.uiState.value.completedReel?.metadata?.title)
        assertEquals(testReelId, viewModel.uiState.value.completedReel?.id)
        assertEquals(1, processingRepo.submittedRequests.size)
    }

    @Test
    fun cancelDuringGeneration_stopsOnDeviceWork_withoutRetryState() = runTest {
        val waiting = CompletableDeferred<DataResult<ProcessingJob>>()
        processingRepo.phases = listOf(SubmitPhase.TRANSCRIBING, SubmitPhase.GENERATING)
        processingRepo.submitBlock = { waiting.await() }

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.GENERATING, viewModel.uiState.value.stage)
        assertEquals("generating", viewModel.uiState.value.stageDetail)
        assertEquals("the stored OpenRouter key is the one credential sent", "or-test-key",
            processingRepo.submittedRequests.single().third)

        viewModel.cancelProcessing()
        advanceUntilIdle()

        assertEquals("processing_cancelled", viewModel.uiState.value.failureCode)
        assertEquals(1, processingRepo.submittedRequests.size)
    }

    @Test
    fun invalidUrl_rejectedLocallyWithoutSubmission() = runTest {
        viewModel.setUrl("http://insecure-url.com")
        viewModel.startProcessing()

        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
        assertEquals("unsupported_platform", viewModel.uiState.value.urlError)
        assertEquals(0, processingRepo.submittedRequests.size)
    }

    @Test
    fun wellFormedHttpsUrl_onUnsupportedHost_isRejectedBeforeProcessing() = runTest {
        viewModel.setUrl("https://unsupported-video-site.com/watch")
        assertFalse(viewModel.validateUrl())
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
        assertEquals("unsupported_platform", viewModel.uiState.value.urlError)
        assertEquals(0, processingRepo.submittedRequests.size)
    }

    // Home Continue gate: SourceValidator decides, and only its operational URL reaches processing.
    // The fake repository is the sole path to AndroidMediaAcquisition, so zero submissions means
    // rejected input never reached acquisition.

    private fun continueWith(input: String): Boolean {
        viewModel.setUrl(input)
        val accepted = viewModel.validateUrl()
        if (accepted) viewModel.startProcessing()
        return accepted
    }

    private fun assertRejected(input: String, expectedError: String) = runTest {
        assertFalse(continueWith(input))
        viewModel.startProcessing() // even a direct call must not bypass the validator
        advanceUntilIdle()
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
        assertEquals(expectedError, viewModel.uiState.value.urlError)
        assertEquals(0, processingRepo.submittedRequests.size)
    }

    @Test
    fun continue_cleanTiktokCanonicalUrl_submitsValidatorUrl() = runTest {
        processingRepo.submitBlock = { CompletableDeferred<DataResult<ProcessingJob>>().await() }
        assertTrue(continueWith("https://www.tiktok.com/@creator/video/7123456789012345678"))
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.urlError)
        assertEquals(
            listOf("https://www.tiktok.com/@creator/video/7123456789012345678"),
            processingRepo.submittedRequests.map { it.first }
        )
    }

    @Test
    fun continue_tiktokUrlWithTrackingQuery_submitsCleanedUrlNotRawInput() = runTest {
        processingRepo.submitBlock = { CompletableDeferred<DataResult<ProcessingJob>>().await() }
        val raw = "  https://tiktok.com/@creator/video/7123456789012345678?is_from_webapp=1&sender_device=pc#x  "
        assertTrue(continueWith(raw))
        advanceUntilIdle()
        assertEquals(
            listOf("https://www.tiktok.com/@creator/video/7123456789012345678"),
            processingRepo.submittedRequests.map { it.first }
        )
    }

    @Test
    fun continue_cleanVtTiktokShortUrl_submitsValidatorUrl() = runTest {
        processingRepo.submitBlock = { CompletableDeferred<DataResult<ProcessingJob>>().await() }
        assertTrue(continueWith("https://vt.tiktok.com/ZM8123456/"))
        advanceUntilIdle()
        assertEquals(listOf("https://vt.tiktok.com/ZM8123456/"), processingRepo.submittedRequests.map { it.first })
    }

    @Test
    fun continue_urlSurroundedByPastedText_isRejected() =
        // SourceValidator does not extract URLs from prose (spaces are forbidden), so this stays on Home.
        assertRejected("Check this out https://vt.tiktok.com/ZM8123456/ so funny", "invalid_url")

    @Test
    fun continue_twoConcatenatedUrls_isRejected() =
        assertRejected(
            "https://www.tiktok.com/@creator/video/7123456789012345678https://vt.tiktok.com/ZM8123456/",
            "unsupported_route"
        )

    @Test
    fun continue_unsupportedTiktokRoute_isRejected() =
        assertRejected("https://www.tiktok.com/@creator", "unsupported_route")

    @Test
    fun continue_instagramReelVariants_submitCanonicalReelUrl() = runTest {
        processingRepo.submitBlock = { CompletableDeferred<DataResult<ProcessingJob>>().await() }
        assertTrue(continueWith("  https://instagram.com/reels/DeTUk4sDSp-/?igsh=abc123#x  "))
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.urlError)
        assertEquals(
            listOf("https://www.instagram.com/reel/DeTUk4sDSp-/"),
            processingRepo.submittedRequests.map { it.first }
        )
    }

    @Test
    fun continue_concatenatedInstagramUrls_isRejected() =
        assertRejected("https://www.instagram.com/reel/DeTUk4sDSp-/https://www.instagram.com/reel/C8v9X123456/", "unsupported_route")

    @Test
    fun continue_unsupportedInstagramRoute_isRejected() =
        assertRejected("https://www.instagram.com/stories/creator/", "unsupported_route")

    @Test
    fun continue_malformedHttpsInput_isRejected() =
        assertRejected("https://", "invalid_url")

    @Test
    fun missingCredentials_doesNotBlockDuplicateSubmission_fastPathCompleted() = runTest {
        credentialStore.clearOpenRouterApiKey("A") // Explicitly clear the OpenRouter key

        processingRepo.submitResult = DataResult.Success(
            sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId, alreadyExisted = true)
        )

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        // Fast path succeeds without credentials
        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)
        assertEquals(1, processingRepo.submittedRequests.size)
        assertEquals("", processingRepo.submittedRequests[0].third)
    }

    @Test
    fun repeatedStart_whenBusy_isIgnored() = runTest {
        processingRepo.submitBlock = { CompletableDeferred<DataResult<ProcessingJob>>().await() }

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()

        advanceTimeBy(500)
        assertTrue(viewModel.uiState.value.stage.isBusy())

        // Second start while busy
        viewModel.startProcessing()
        assertEquals(1, processingRepo.submittedRequests.size)
        viewModel.reset()
    }

    @Test
    fun completion_reelLoadFailure_transitionsToFailedWithRetry_reloadsSameReel() = runTest {
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        fakeReelLoaderResult = DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true)

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals(DataFailure.BACKEND_UNAVAILABLE, viewModel.uiState.value.failureReason)
        assertTrue(viewModel.uiState.value.canRetry)

        // Retry reloads the same Reel without submitting pipeline
        fakeReelLoaderResult = DataResult.Success(sampleReel())
        viewModel.retry()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)
        assertEquals(1, processingRepo.submittedRequests.size) // No re-submission!
    }

    @Test
    fun jobFailure_displaysErrorCodeAndStage_andDoesNotUnconditionallyClaimRetryable() = runTest {
        val error = ProcessingJobError(code = "transcription_failed", message = "No speech detected", stage = "transcription", retryable = false)
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.FAILED, error = error))

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals("transcription_failed", viewModel.uiState.value.failureCode)
        assertEquals("No speech detected", viewModel.uiState.value.failureMessage)
        assertEquals("transcription", viewModel.uiState.value.failureStage)
        assertFalse(viewModel.uiState.value.canRetry) // retryable=false respected!
    }

    @Test
    fun retry_afterUncertainPostFailure_reusesSameRequestId() = runTest {
        processingRepo.submitResult = DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true)

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(1, processingRepo.submittedRequests.size)
        val firstRequestId = processingRepo.submittedRequests[0].second

        // Now retry uncertain POST
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        viewModel.retry()
        advanceUntilIdle()

        assertEquals(2, processingRepo.submittedRequests.size)
        val secondRequestId = processingRepo.submittedRequests[1].second
        assertEquals(firstRequestId, secondRequestId)
    }

    @Test
    fun retry_afterConfirmedTerminalFailed_generatesFreshRequestId() = runTest {
        val error = ProcessingJobError(code = "extraction_failed", message = "Video private", retryable = true)
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.FAILED, error = error))

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        val firstRequestId = processingRepo.submittedRequests[0].second

        // Explicit user retry after confirmed failure generates fresh request ID
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        viewModel.retry()
        advanceUntilIdle()

        assertEquals(2, processingRepo.submittedRequests.size)
        val secondRequestId = processingRepo.submittedRequests[1].second
        assertNotEquals(firstRequestId, secondRequestId)
    }

    @Test
    fun retry_afterAnInterruptedRestore_startsAFreshAttempt() = runTest {
        val restoredHandle = SavedStateHandle(mapOf(
            "home_job_id" to testJobId, "home_job_owner" to "A",
            "home_input_url" to "https://youtube.com/watch?v=abc1234defg",
            "home_request_id" to UUID.randomUUID().toString()))
        val vm = newHome(restoredHandle)
        advanceUntilIdle()

        // Nothing was committed for the restored attempt: an explicit, retryable failure, never a poll.
        assertEquals(HomeProcessingStage.FAILED, vm.uiState.value.stage)
        assertEquals("processing_interrupted", vm.uiState.value.failureCode)
        assertTrue(vm.uiState.value.canRetry)
        assertNull(vm.uiState.value.activeJobId)
        assertEquals(0, processingRepo.submittedRequests.size)

        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        vm.retry()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, vm.uiState.value.stage)
        assertEquals(1, processingRepo.submittedRequests.size)
    }

    @Test
    fun changingUrl_generatesNewRequestId() = runTest {
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))

        viewModel.setUrl("https://youtube.com/watch?v=url10000000")
        viewModel.startProcessing()
        advanceUntilIdle()
        val firstRequestId = processingRepo.submittedRequests[0].second

        viewModel.setUrl("https://youtube.com/watch?v=url20000000")
        viewModel.startProcessing()
        advanceUntilIdle()
        val secondRequestId = processingRepo.submittedRequests[1].second

        assertNotEquals(firstRequestId, secondRequestId)
    }

    @Test
    fun cancelProcessing_afterTheCompletionIsCommitted_isIgnored_andCompletionWins() = runTest {
        val loading = CompletableDeferred<DataResult<Reel>>()
        customReelLoader = { loading.await() }
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceTimeBy(500)
        // The attempt returned a committed job and the reel is loading: it can no longer be cancelled.
        assertEquals(testJobId, viewModel.uiState.value.activeJobId)

        viewModel.cancelProcessing()
        assertFalse(viewModel.uiState.value.isCancelling)

        loading.complete(DataResult.Success(sampleReel()))
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)
        assertNotNull(viewModel.uiState.value.completedReel)
    }




    @Test
    fun cancelProcessing_whenNothingIsRunning_doesNothing() = runTest {
        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.cancelProcessing()

        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
        assertFalse(viewModel.uiState.value.isCancelling)
        assertEquals(0, processingRepo.submittedRequests.size)
    }

    @Test
    fun loadAuthoritativeReel_mismatchedReelId_failsPersistence() = runTest {
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        // Returns reel with different ID
        fakeReelLoaderResult = DataResult.Success(sampleReel(id = "99999999-9999-4999-8999-999999999999"))

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals(DataFailure.PERSISTENCE, viewModel.uiState.value.failureReason)
    }

    @Test
    fun loadAuthoritativeReel_incompleteStatus_failsPersistence() = runTest {
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        fakeReelLoaderResult = DataResult.Success(sampleReel(status = ProcessingStatus.PROCESSING))

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals(DataFailure.PERSISTENCE, viewModel.uiState.value.failureReason)
    }

    @Test
    fun loadAuthoritativeReel_staleResponseAfterReset_isGuardedAndIgnored() = runTest {
        val gate = CompletableDeferred<DataResult<Reel>>()
        customReelLoader = { gate.await() }
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceTimeBy(100)

        assertEquals(HomeProcessingStage.SAVING, viewModel.uiState.value.stage)

        // User resets
        viewModel.reset()
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)

        // Late response arrives
        gate.complete(DataResult.Success(sampleReel()))
        advanceUntilIdle()

        // Stale response ignored
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.completedReel)
    }

    @Test
    fun appLanguageSwitching_preservesReelIdAndKeyPointsOrder_withZeroProcessingCalls() = runTest {
        val reel = sampleReel()
        val arabic = reel.processing.forLanguage(AppLanguage.ARABIC)
        val english = reel.processing.forLanguage(AppLanguage.ENGLISH)

        assertNotNull(arabic)
        assertNotNull(english)
        assertEquals("شرح كامل", arabic?.explanation)
        assertEquals("ملخص سريع", arabic?.summary)
        assertEquals(listOf("النقطة 1", "النقطة 2"), arabic?.keyPoints)

        assertEquals("Full Explanation", english?.explanation)
        assertEquals("Quick Summary", english?.summary)
        assertEquals(listOf("Point 1", "Point 2"), english?.keyPoints)

        // Key points order preserved
        assertEquals("النقطة 1", arabic?.keyPoints?.get(0))
        assertEquals("Point 1", english?.keyPoints?.get(0))

        // Same ID
        assertEquals(testReelId, reel.id)

        // Zero network / repository calls
        assertEquals(0, processingRepo.submittedRequests.size)
    }

    @Test
    fun submitFailure_openRouterKeyMissing_setsFailureCodeAndDisplaysActionableCredentialState() = runTest {
        processingRepo.submitResult = DataResult.Failure(DataFailure.CONFIGURATION, retryable = false)
        processingRepo.lastError = ProcessingJobError(
            code = "openrouter_key_missing",
            message = "openrouter_key_missing",
            retryable = false,
            stage = "validation"
        )

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals(DataFailure.CONFIGURATION, viewModel.uiState.value.failureReason)
        assertEquals("openrouter_key_missing", viewModel.uiState.value.failureCode)
        assertEquals("validation", viewModel.uiState.value.failureStage)
        assertFalse(viewModel.uiState.value.canRetry)
    }

    @Test
    fun submitFailure_backendConfigurationFailure_preservesDistinctionFromMissingCredentials() = runTest {
        processingRepo.submitResult = DataResult.Failure(DataFailure.CONFIGURATION, retryable = false)
        processingRepo.lastError = ProcessingJobError(
            code = "configuration_failure",
            message = "storage_not_configured",
            retryable = false,
            stage = "media_persistence"
        )

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals(DataFailure.CONFIGURATION, viewModel.uiState.value.failureReason)
        assertEquals("configuration_failure", viewModel.uiState.value.failureCode)
        assertEquals("media_persistence", viewModel.uiState.value.failureStage)
    }

    // =========================================================================
    // NEW FOCUSED REGRESSION TESTS (DETECTION, DUPLICATES, CATEGORIES, SAVEDSTATE)
    // =========================================================================

    @Test
    fun prepareDetectedReel_validVideoUrl_setsReadyStateWithVideoPreview() = runTest {
        viewModel.setUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        viewModel.prepareDetectedReel()

        val state = viewModel.uiState.value
        assertTrue("Expected Ready state", state.detectionState is DetectedVideoLoadState.Ready)
        val preview = (state.detectionState as DetectedVideoLoadState.Ready).preview
        assertTrue("Expected NativePreview.Video", preview is NativePreview.Video)
        val video = preview as NativePreview.Video
        assertEquals(Platform.YOUTUBE, video.platform)
        assertEquals("dQw4w9WgXcQ", video.displayId)
        assertTrue("Video preview must be eligible for processing", video.isEligibleForProcessing)
        assertFalse("Standard watch URL is not ambiguous", video.isAmbiguous)
    }

    @Test
    fun prepareDetectedReel_ambiguousInstagramUrl_setsReadyWithAmbiguousFlag() = runTest {
        viewModel.setUrl("https://www.instagram.com/p/C8v9X123456/")
        viewModel.prepareDetectedReel()

        val state = viewModel.uiState.value
        assertTrue("Expected Ready state", state.detectionState is DetectedVideoLoadState.Ready)
        val preview = (state.detectionState as DetectedVideoLoadState.Ready).preview
        assertTrue("Expected NativePreview.Video for ambiguous /p/ route", preview is NativePreview.Video)
        val video = preview as NativePreview.Video
        assertEquals(Platform.INSTAGRAM, video.platform)
        assertTrue("Ambiguous flag must be true for /p/ route", video.isAmbiguous)
        assertTrue("Ambiguous video route remains eligible for user continuation", video.isEligibleForProcessing)
    }

    @Test
    fun prepareDetectedReel_unsupportedPostRoute_setsReadyPostPreview_withIneligibleProcessing() = runTest {
        viewModel.setUrl("https://www.facebook.com/photo.php?fbid=123456789012")
        viewModel.prepareDetectedReel()

        val state = viewModel.uiState.value
        assertTrue("Expected Ready state", state.detectionState is DetectedVideoLoadState.Ready)
        val preview = (state.detectionState as DetectedVideoLoadState.Ready).preview
        assertTrue("Expected NativePreview.Post", preview is NativePreview.Post)
        val post = preview as NativePreview.Post
        assertEquals(Platform.FACEBOOK, post.platform)
        assertFalse("Static post preview must NOT be eligible for processing", post.isEligibleForProcessing)
        assertNotNull(post.notice)
    }

    @Test
    fun prepareDetectedReel_malformedUrl_setsErrorDetectionState() = runTest {
        viewModel.setUrl("https://unsupported-host.com/some/video")
        viewModel.prepareDetectedReel()

        val state = viewModel.uiState.value
        assertTrue("Expected Error state", state.detectionState is DetectedVideoLoadState.Error)
        val err = state.detectionState as DetectedVideoLoadState.Error
        assertEquals(DataFailure.VALIDATION, err.reason)
    }

    @Test
    fun startProcessing_doesNotUseDetectionPreviewAsLocalGate() = runTest {
        processingRepo.submitResult = DataResult.Failure(DataFailure.VALIDATION, retryable = false)
        viewModel.setUrl("https://www.facebook.com/photo.php?fbid=123456789012")
        viewModel.prepareDetectedReel()

        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(1, processingRepo.submittedRequests.size)
    }

    @Test
    fun duplicateCheck_whenFoundInBackend_setsDuplicateMatchAndReturnsDuplicate() = runTest {
        viewModel.setUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        library.queue(DataResult.Success(listOf("$testReelId")))
        library.queue(DataResult.Success<String?>(null))
        fakeReelLoaderResult = DataResult.Success(sampleReel(testReelId))

        val result = viewModel.checkIsDuplicate()

        assertEquals(DuplicateCheckResult.Duplicate, result)
        assertTrue(viewModel.uiState.value.isDuplicate)
        assertNotNull(viewModel.uiState.value.duplicateMatch)
        assertEquals(testReelId, viewModel.uiState.value.duplicateMatch?.reel?.id)
    }

    @Test
    fun duplicateCheck_whenCategorized_loadsCategoryForExistingReelCard() = runTest {
        viewModel.setUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        library.queue(DataResult.Success(listOf("$testReelId")))
        library.queue(DataResult.Success<String?>("$catLearningId"))
        library.queue(DataResult.Success(Category("$catLearningId", "Learning", "2026-10-26T00:00:00Z", "2026-10-26T00:00:00Z")))

        assertEquals(DuplicateCheckResult.Duplicate, viewModel.checkIsDuplicate())
        assertEquals("Learning", viewModel.uiState.value.duplicateMatch?.categoryName)
    }

    @Test
    fun duplicateCheck_whenNotFound_setsNotDuplicateAndReturnsNotDuplicate() = runTest {
        viewModel.setUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        library.queue(DataResult.Success(emptyList<String>()))

        val result = viewModel.checkIsDuplicate()

        assertEquals(DuplicateCheckResult.NotDuplicate, result)
        assertFalse(viewModel.uiState.value.isDuplicate)
        assertNull(viewModel.uiState.value.duplicateMatch)
    }

    @Test
    fun duplicateCheck_urlVariation_usesExistingCanonicalSourceAliases() = runTest {
        val raw = "https://youtu.be/dQw4w9WgXcQ?si=tracking"
        viewModel.setUrl(raw)
        library.queue(DataResult.Success(listOf("$testReelId")))
        library.queue(DataResult.Success<String?>(null))

        assertEquals(DuplicateCheckResult.Duplicate, viewModel.checkIsDuplicate())
        val body = library.callsTo("lookupAliases").first().args.toString()
        assertTrue(body.contains("https://youtu.be/dQw4w9WgXcQ"))
        assertTrue(body.contains(raw))
        assertEquals(testReelId, viewModel.uiState.value.duplicateMatch?.reel?.id)
    }

    @Test
    fun matchingExistingReel_continueAndDirectStart_bypassProcessing() = runTest {
        viewModel.setUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        library.queue(DataResult.Success(listOf("$testReelId")))
        library.queue(DataResult.Success<String?>(null))
        assertEquals(DuplicateCheckResult.Duplicate, viewModel.checkIsDuplicate())

        var openedReelId: String? = null
        viewModel.continueFromHome { openedReelId = it }
        viewModel.startProcessing()
        advanceUntilIdle()

        assertNull(openedReelId)
        assertFalse(viewModel.uiState.value.canContinue)
        assertEquals(0, processingRepo.submittedRequests.size)
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
    }

    @Test
    fun genuinelyNewUrl_continueFromHome_retainsProcessingPath() = runTest {
        processingRepo.submitBlock = { CompletableDeferred<DataResult<ProcessingJob>>().await() }
        viewModel.setUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        library.queue(DataResult.Success(emptyList<String>()))
        assertEquals(DuplicateCheckResult.NotDuplicate, viewModel.checkIsDuplicate())

        viewModel.continueFromHome { error("A new URL must not open an existing Reel") }
        advanceUntilIdle()
        waitUntil { processingRepo.submittedRequests.size == 1 }

        assertEquals(1, processingRepo.submittedRequests.size)
        assertEquals(HomeProcessingStage.PREPARING, viewModel.uiState.value.stage)
        viewModel.reset()
    }

    @Test
    fun duplicateCheck_whenBackendFails_returnsUnavailableWithoutCrashing() = runTest {
        viewModel.setUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        library.queue(DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true))

        val result = viewModel.checkIsDuplicate()

        assertEquals(DuplicateCheckResult.Unavailable, result)
        assertFalse(viewModel.uiState.value.isDuplicate)
    }

    @Test
    fun duplicateCheck_whenUrlChangesDuringLookup_returnsStaleAndGuardsState() = runTest {
        viewModel.setUrl("https://www.youtube.com/watch?v=url11111111")
        val gate = CompletableDeferred<DataResult<Reel>>()
        customReelLoader = { gate.await() }
        library.queue(DataResult.Success(listOf("$testReelId")))
        library.queue(DataResult.Success<String?>(null))

        // Start duplicate check in coroutine
        var duplicateResult: DuplicateCheckResult? = null
        val lookupJob = launch {
            duplicateResult = viewModel.checkIsDuplicate()
        }
        advanceTimeBy(100)

        // URL changes before duplicate lookup finishes
        viewModel.setUrl("https://www.youtube.com/watch?v=url22222222")
        gate.complete(DataResult.Success(sampleReel()))
        advanceUntilIdle()
        lookupJob.join()

        assertEquals(DuplicateCheckResult.Stale, duplicateResult)
        assertFalse(viewModel.uiState.value.isDuplicate)
        assertNull(viewModel.uiState.value.duplicateMatch)
    }

    @Test
    fun canContinue_requiresMatchingResolvedLookupAndNonBusyStage() {
        val url = "https://youtu.be/dQw4w9WgXcQ"
        val states = listOf(
            DuplicateLookupState.Idle,
            DuplicateLookupState.Checking(url),
            DuplicateLookupState.Error(url),
            DuplicateLookupState.NotFound(url),
            DuplicateLookupState.ExistingReel(url, DuplicateMatch(sampleReel()))
        )
        for (lookup in states) {
            for (stage in HomeProcessingStage.entries) {
                val state = HomeUiState(urlInput = url, duplicateLookupState = lookup, stage = stage)
                val resolved = lookup is DuplicateLookupState.NotFound
                assertEquals("$lookup at $stage", resolved && !stage.isBusy(), state.canContinue)
                assertFalse(state.copy(urlInput = "https://youtu.be/aaaaaaaaaaa").canContinue)
            }
        }
    }

    @Test
    fun clearingOrInvalidatingInput_cancelsDebounceAndDisablesContinue() = runTest {
        viewModel.setUrl("https://youtu.be/dQw4w9WgXcQ")
        viewModel.scheduleDuplicateLookup()
        advanceTimeBy(100)
        viewModel.clearUrl()
        advanceUntilIdle()
        assertEquals(DuplicateLookupState.Idle, viewModel.uiState.value.duplicateLookupState)
        assertFalse(viewModel.uiState.value.canContinue)
        viewModel.setUrl("not a video URL")
        viewModel.scheduleDuplicateLookup()
        advanceUntilIdle()
        assertEquals(DuplicateLookupState.Idle, viewModel.uiState.value.duplicateLookupState)
        assertFalse(viewModel.uiState.value.canContinue)
        assertEquals(0, library.calls.size)
        assertTrue(processingRepo.submittedRequests.isEmpty())
    }

    @Test
    fun continue_whileCheckingOrAfterLookupFailure_doesNothing() = runTest {
        viewModel.setUrl("https://youtu.be/dQw4w9WgXcQ")
        repeat(3) { viewModel.continueFromHome { error("Lookup is unresolved") } }
        assertFalse(viewModel.uiState.value.canContinue)
        assertTrue(viewModel.uiState.value.duplicateLookupState is DuplicateLookupState.Checking)
        library.queue(DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true))
        assertEquals(DuplicateCheckResult.Unavailable, viewModel.checkIsDuplicate())
        repeat(3) { viewModel.continueFromHome { error("Lookup failed") } }
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.duplicateLookupState is DuplicateLookupState.Error)
        assertFalse(viewModel.uiState.value.canContinue)
        assertTrue(processingRepo.submittedRequests.isEmpty())
    }

    @Test
    fun sameTrimmedUrl_preservesResolvedLookupAndRequestId() = runTest {
        val url = "https://youtu.be/dQw4w9WgXcQ"
        viewModel.setUrl(url)
        library.queue(DataResult.Success(emptyList<String>()))
        assertEquals(DuplicateCheckResult.NotDuplicate, viewModel.checkIsDuplicate())
        val state = viewModel.uiState.value
        val requestId = savedStateHandle.get<String>("home_request_id")
        assertNotNull(requestId)
        viewModel.setUrl("  $url  ")
        assertEquals(state, viewModel.uiState.value)
        assertEquals(requestId, savedStateHandle.get<String>("home_request_id"))
        assertTrue(viewModel.uiState.value.canContinue)
    }

    @Test
    fun scheduledLookup_debouncesEditsAndDoesNotRepeatResolvedLookup() = runTest {
        viewModel.setUrl("https://youtu.be/aaaaaaaaaaa")
        viewModel.scheduleDuplicateLookup()
        advanceTimeBy(200)
        viewModel.setUrl("https://youtu.be/bbbbbbbbbbb")
        viewModel.scheduleDuplicateLookup()
        advanceTimeBy(299)
        assertEquals(0, library.calls.size)
        assertFalse(viewModel.uiState.value.canContinue)
        library.queue(DataResult.Success(emptyList<String>()))
        waitUntil { viewModel.uiState.value.canContinue }
        assertEquals(1, library.callsTo("lookupAliases").size)
        assertTrue(library.callsTo("lookupAliases").first().args.toString().contains("bbbbbbbbbbb"))
        viewModel.scheduleDuplicateLookup()
        advanceUntilIdle()
        assertEquals(1, library.callsTo("lookupAliases").size)
    }

    @Test
    fun overlappingLookups_sameUrl_newestResultWins() = runTest {
        viewModel.setUrl("https://youtu.be/dQw4w9WgXcQ")
        val gate = CompletableDeferred<DataResult<Reel>>()
        var loading = false
        customReelLoader = { loading = true; gate.await() }
        library.queue(DataResult.Success(listOf("$testReelId")))
        var olderResult: DuplicateCheckResult? = null
        val older = launch { olderResult = viewModel.checkIsDuplicate() }
        waitUntil { loading }
        library.queue(DataResult.Success(emptyList<String>()))
        assertEquals(DuplicateCheckResult.NotDuplicate, viewModel.checkIsDuplicate())
        library.queue(DataResult.Success<String?>(null))
        gate.complete(DataResult.Success(sampleReel()))
        waitUntil { older.isCompleted }
        assertEquals(DuplicateCheckResult.Stale, olderResult)
        assertTrue(viewModel.uiState.value.duplicateLookupState is DuplicateLookupState.NotFound)
        assertTrue(viewModel.uiState.value.canContinue)
    }

    @Test
    fun previewDuringLookup_doesNotInvalidateDuplicateResult() = runTest {
        viewModel.setUrl("https://youtu.be/dQw4w9WgXcQ")
        val gate = CompletableDeferred<DataResult<Reel>>()
        var loading = false
        customReelLoader = { loading = true; gate.await() }
        library.queue(DataResult.Success(listOf("$testReelId")))
        var result: DuplicateCheckResult? = null
        val lookup = launch { result = viewModel.checkIsDuplicate() }
        waitUntil { loading }
        viewModel.prepareDetectedReel()
        library.queue(DataResult.Success<String?>(null))
        gate.complete(DataResult.Success(sampleReel()))
        waitUntil { lookup.isCompleted }
        assertEquals(DuplicateCheckResult.Duplicate, result)
        assertFalse(viewModel.uiState.value.canContinue)
    }

    @Test
    fun oldLookup_afterResetAndSameUrl_cannotPublishResult() = runTest {
        val url = "https://youtu.be/dQw4w9WgXcQ"
        viewModel.setUrl(url)
        val gate = CompletableDeferred<DataResult<Reel>>()
        var loading = false
        customReelLoader = { loading = true; gate.await() }
        library.queue(DataResult.Success(listOf("$testReelId")))
        var result: DuplicateCheckResult? = null
        val lookup = launch { result = viewModel.checkIsDuplicate() }
        waitUntil { loading }
        viewModel.reset()
        viewModel.setUrl(url)
        library.queue(DataResult.Success<String?>(null))
        gate.complete(DataResult.Success(sampleReel()))
        waitUntil { lookup.isCompleted }
        assertEquals(DuplicateCheckResult.Stale, result)
        assertTrue(viewModel.uiState.value.duplicateLookupState is DuplicateLookupState.Checking)
        assertFalse(viewModel.uiState.value.canContinue)
    }

    @Test
    fun categorySelection_loadCategories_populatesCategoryOptions() = runTest {
        // Legitimate completed Reel precondition (stale-guard requirement)
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()
        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)

        library.queue(DataResult.Success(CategoryPage(listOf(LibraryCategory("$catFavoritesId", "Favorites", 2, "2026-10-26T00:00:00Z", "2026-10-26T00:00:00Z")), null, 1, 2, 0, null)))

        viewModel.loadCategoriesForSelection()
        waitUntil { !viewModel.uiState.value.categoriesLoading }

        assertFalse(viewModel.uiState.value.categoriesLoading)
        assertFalse(viewModel.uiState.value.categoriesFailed)
        assertEquals(1, viewModel.uiState.value.categories.size)
        assertEquals("Favorites", viewModel.uiState.value.categories[0].name)
        assertEquals(catFavoritesId, viewModel.uiState.value.categories[0].id)
    }

    @Test
    fun categorySelection_createAndSelectCategory_addsOptionAndSelects() = runTest {
        // Legitimate completed Reel precondition (stale-guard requirement)
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()
        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)

        library.queue(DataResult.Success(Category("$catLearningId", "Learning", "2026-10-26T00:00:00Z", "2026-10-26T00:00:00Z")))

        var createdId: String? = null
        viewModel.createAndSelectCategory("Learning") { createdId = it }
        advanceUntilIdle()

        assertEquals(catLearningId, createdId)
        assertEquals(catLearningId, viewModel.uiState.value.selectedCategoryId)
        assertTrue(viewModel.uiState.value.categories.any { it.id == catLearningId && it.name == "Learning" })
    }

    @Test
    fun categorySelection_saveReelToSelectedCategory_callsSetCategoryWithoutReprocessing() = runTest {
        // Complete a reel
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)

        // Select category and save
        viewModel.selectCategory(catFavoritesId)
        library.queue(DataResult.Success<String?>("$catFavoritesId"))

        var callbackFired = false
        viewModel.saveReelToSelectedCategory { callbackFired = true }
        waitUntil { callbackFired }

        assertTrue(callbackFired)
        assertFalse(viewModel.uiState.value.isSavingCategory)
        assertEquals(1, processingRepo.submittedRequests.size) // No extra processing pipeline calls!
    }

    @Test
    fun savedStateHandle_initReopensTheCommittedCompletion_whenJobIdRestored() = runTest {
        val restoredHandle = SavedStateHandle().apply {
            set("home_job_id", testJobId)
            set("home_job_owner", "A")
        }
        processingRepo.restoreResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))

        val vmRestored = HomeViewModel(
            application = mockApp,
            savedStateHandle = restoredHandle,
            credentialStore = credentialStore,
            processingRepository = processingRepo,
            reelioRepository = library,
            reelLoader = { fakeReelLoaderResult!! }
        )
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, vmRestored.uiState.value.stage)
        assertNotNull(vmRestored.uiState.value.completedReel)
        assertEquals(testReelId, vmRestored.uiState.value.completedReel?.id)
        assertEquals("nothing is resubmitted", 0, processingRepo.submittedRequests.size)
    }

    @Test
    fun savedStateHandle_initRestoresCompletedReel_whenCompletedReelIdRestored() = runTest {
        val restoredHandle = SavedStateHandle().apply {
            set("home_completed_reel_id", testReelId)
        }

        val vmRestored = HomeViewModel(
            application = mockApp,
            savedStateHandle = restoredHandle,
            credentialStore = credentialStore,
            processingRepository = processingRepo,
            reelioRepository = library,
            reelLoader = { fakeReelLoaderResult!! }
        )
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, vmRestored.uiState.value.stage)
        assertEquals(testReelId, vmRestored.uiState.value.completedReel?.id)
    }

    @Test
    fun clearUrlAndReset_cleanlyCleansAllStateAndSavedStateHandle() = runTest {
        viewModel.setUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        assertNotNull(savedStateHandle.get<String>("home_input_url"))
        assertNotNull(savedStateHandle.get<String>("home_request_id"))

        viewModel.clearUrl()
        assertEquals("", viewModel.uiState.value.urlInput)
        assertNull(savedStateHandle.get<String>("home_input_url"))
        assertNull(savedStateHandle.get<String>("home_request_id"))

        viewModel.reset()
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
        assertNull(viewModel.uiState.value.completedReel)
        assertNull(savedStateHandle.get<String>("home_job_id"))
        assertNull(savedStateHandle.get<String>("home_completed_reel_id"))
    }

    @Test
    fun cancelProcessing_whileSubmitInFlight_retainsIntent_andSettlesWhenTheSubmitReturnsNoResult() = runTest {
        val gate = CompletableDeferred<DataResult<ProcessingJob>>()
        processingRepo.submitBlock = { gate.await() }

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceTimeBy(100)

        // Submit in flight: no job id yet, stage is busy
        assertTrue(viewModel.uiState.value.stage.isBusy())
        assertNull(viewModel.uiState.value.activeJobId)
        assertFalse(viewModel.uiState.value.isCancelling)

        // The user cancels while the submit is in flight: the intent is kept
        viewModel.cancelProcessing()
        assertTrue(viewModel.uiState.value.isCancelling)

        // The submit returns a job that is not a finished result: the cancel intent is honoured locally
        gate.complete(DataResult.Success(sampleJob(status = ProcessingStatus.PROCESSING)))
        advanceUntilIdle()

        assertEquals(1, processingRepo.submittedRequests.size) // no duplicate submit / provider spend
        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals("processing_cancelled", viewModel.uiState.value.failureCode)
        assertTrue(viewModel.uiState.value.canRetry)
        assertFalse(viewModel.uiState.value.isCancelling)
    }

    @Test
    fun cancelProcessing_whileSubmitInFlight_completionWins_loadsAuthoritativeReel() = runTest {
        val gate = CompletableDeferred<DataResult<ProcessingJob>>()
        processingRepo.submitBlock = { gate.await() }
        fakeReelLoaderResult = DataResult.Success(sampleReel())

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceTimeBy(100)

        viewModel.cancelProcessing()
        assertTrue(viewModel.uiState.value.isCancelling)

        // Submit finishes with COMPLETED: completion wins!
        gate.complete(DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId)))
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)
        assertNotNull(viewModel.uiState.value.completedReel)
        assertFalse(viewModel.uiState.value.isCancelling)
    }

    @Test
    fun cancelProcessing_whileSubmitInFlight_uncertainSubmitFailure_preservesRequestIdForRetry() = runTest {
        val gate = CompletableDeferred<DataResult<ProcessingJob>>()
        processingRepo.submitBlock = { gate.await() }
        processingRepo.lastError = ProcessingJobError(code = "network_timeout", message = "Timeout", retryable = true)

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceTimeBy(100)

        viewModel.cancelProcessing()
        assertTrue(viewModel.uiState.value.isCancelling)

        gate.complete(DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true))
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertTrue(viewModel.uiState.value.canRetry)
        assertFalse(viewModel.uiState.value.isCancelling)

        // Retry reuses same requestId without generating a new one
        val firstReqId = processingRepo.submittedRequests.first().second
        processingRepo.submitBlock = null
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        fakeReelLoaderResult = DataResult.Success(sampleReel())

        viewModel.retry()
        advanceUntilIdle()

        val secondReqId = processingRepo.submittedRequests[1].second
        assertEquals(firstReqId, secondReqId)
        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)
    }

    @Test
    fun recreation_withActiveJobId_andCancellationIntent_settlesTheCancelLocally() = runTest {
        val restoredHandle = SavedStateHandle(
            mapOf(
                "home_job_id" to testJobId,
                "home_job_owner" to "A",
                "home_is_cancelling" to true
            )
        )

        val vmRestored = HomeViewModel(
            application = mockApp,
            savedStateHandle = restoredHandle,
            credentialStore = credentialStore,
            processingRepository = processingRepo,
            reelioRepository = library,
            reelLoader = { fakeReelLoaderResult ?: DataResult.Success(sampleReel()) }
        )
        advanceUntilIdle()

        assertEquals(0, processingRepo.submittedRequests.size)
        assertEquals(HomeProcessingStage.FAILED, vmRestored.uiState.value.stage)
        assertEquals("processing_cancelled", vmRestored.uiState.value.failureCode)
        assertTrue(vmRestored.uiState.value.canRetry)
    }

    @Test
    fun onDevicePhases_areShownAsRealProcessingStages() = runTest {
        val gate = CompletableDeferred<DataResult<ProcessingJob>>()
        processingRepo.phases = listOf(SubmitPhase.DETECTING, SubmitPhase.EXTRACTING, SubmitPhase.DOWNLOADING_TRANSCRIPTION_MEDIA)
        processingRepo.submitBlock = { gate.await() }

        viewModel.setUrl("https://youtube.com/shorts/9Ohl-mjtBZU")
        viewModel.startProcessing()
        advanceTimeBy(100)

        assertEquals(HomeProcessingStage.EXTRACTING, viewModel.uiState.value.stage)
        assertEquals("downloading_transcription_media", viewModel.uiState.value.stageDetail)
        gate.cancel()
    }

    @Test
    fun cancelProcessing_duringOnDeviceAcquisition_cancelsLocalWork_withoutBackendCalls() = runTest {
        val started = CompletableDeferred<Unit>()
        var acquisitionCancelled = false
        processingRepo.phases = listOf(SubmitPhase.DETECTING, SubmitPhase.EXTRACTING)
        processingRepo.submitBlock = {
            started.complete(Unit)
            try { CompletableDeferred<DataResult<ProcessingJob>>().await() }
            catch (e: kotlinx.coroutines.CancellationException) { acquisitionCancelled = true; throw e }
        }

        viewModel.setUrl("https://www.instagram.com/reel/DOq3xzwFIrv/")
        viewModel.startProcessing()
        advanceTimeBy(100)
        assertTrue(started.isCompleted)

        viewModel.cancelProcessing()
        advanceUntilIdle()

        assertTrue("the real on-device work is cancelled", acquisitionCancelled)
        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals("processing_cancelled", viewModel.uiState.value.failureCode)
        assertFalse(viewModel.uiState.value.isCancelling)
    }

    @Test
    fun onDeviceCancellation_stopsActiveJob_settlesState_andAllowsFreshRetry() = runTest {
        val started = CompletableDeferred<Unit>()
        var activeJobCancelled = false
        processingRepo.phases = listOf(SubmitPhase.DETECTING, SubmitPhase.EXTRACTING)
        processingRepo.submitBlock = {
            started.complete(Unit)
            try { CompletableDeferred<DataResult<ProcessingJob>>().await() }
            catch (e: kotlinx.coroutines.CancellationException) { activeJobCancelled = true; throw e }
        }

        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceTimeBy(100)
        assertTrue(started.isCompleted)
        val firstRequestId = processingRepo.submittedRequests.single().second

        viewModel.cancelProcessing()
        advanceUntilIdle()

        // The active coroutine is cancelled and the UI settles into a retryable, non-busy state.
        assertTrue(activeJobCancelled)
        val settled = viewModel.uiState.value
        assertEquals(HomeProcessingStage.FAILED, settled.stage)
        assertEquals("processing_cancelled", settled.failureCode)
        assertTrue(settled.canRetry)
        assertFalse(settled.isCancelling)
        assertNull(settled.activeJobId)

        // Retry (the explicit action) starts a fresh attempt with a new request id.
        processingRepo.submitBlock = null
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        viewModel.retry()
        advanceUntilIdle()
        assertEquals(2, processingRepo.submittedRequests.size)
        assertNotEquals(firstRequestId, processingRepo.submittedRequests.last().second)
        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)
    }

    @Test
    fun cancelProcessing_duringSync_keepsCompletedResultForRetry() = runTest {
        val gate = CompletableDeferred<DataResult<ProcessingJob>>()
        processingRepo.phases = listOf(SubmitPhase.EXTRACTING, SubmitPhase.TRANSCRIBING, SubmitPhase.GENERATING, SubmitPhase.SYNCING)
        processingRepo.submitBlock = { gate.await() }

        viewModel.setUrl("https://youtube.com/shorts/9Ohl-mjtBZU")
        viewModel.startProcessing()
        advanceTimeBy(100)
        assertEquals(HomeProcessingStage.SAVING, viewModel.uiState.value.stage)
        viewModel.cancelProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals("sync_cancelled", viewModel.uiState.value.failureCode)
        assertEquals("sync", viewModel.uiState.value.failureStage)
        assertTrue(viewModel.uiState.value.canRetry)

        // Retrying reuses the same request id, so the repository only re-syncs the saved result.
        val firstRequestId = processingRepo.submittedRequests.last().second
        processingRepo.submitBlock = null
        processingRepo.submitResult = DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true)
        viewModel.retry()
        advanceUntilIdle()
        assertEquals(2, processingRepo.submittedRequests.size)
        assertEquals(firstRequestId, processingRepo.submittedRequests.last().second)
    }

    @Test
    fun recreation_duringOnDeviceAcquisition_withCancellationIntent_doesNotResubmit() = runTest {
        val restoredHandle = SavedStateHandle(mapOf(
            "home_input_url" to "https://vt.tiktok.com/ZSgQykUV2/",
            "home_request_id" to UUID.randomUUID().toString(),
            "home_is_cancelling" to true,
            "home_job_owner" to "A",
            "home_on_device" to true,
        ))
        val vmRestored = HomeViewModel(
            application = mockApp,
            savedStateHandle = restoredHandle,
            credentialStore = credentialStore,
            processingRepository = processingRepo,
            reelioRepository = library,
            reelLoader = { DataResult.Success(sampleReel()) }
        )
        advanceUntilIdle()

        assertEquals(0, processingRepo.submittedRequests.size)
        assertEquals(HomeProcessingStage.FAILED, vmRestored.uiState.value.stage)
        assertEquals("processing_cancelled", vmRestored.uiState.value.failureCode)
    }

    @Test
    fun recreation_withoutJobId_andCancellationIntent_settlesTheCancelLocallyWithoutResubmitting() = runTest {
        val restoredHandle = SavedStateHandle(
            mapOf(
                "home_input_url" to "https://youtube.com/watch?v=abc1234defg",
                "home_request_id" to UUID.randomUUID().toString(),
                "home_job_owner" to "A",
                "home_is_cancelling" to true
            )
        )

        val vmRestored = HomeViewModel(
            application = mockApp,
            savedStateHandle = restoredHandle,
            credentialStore = credentialStore,
            processingRepository = processingRepo,
            reelioRepository = library,
            reelLoader = { fakeReelLoaderResult ?: DataResult.Success(sampleReel()) }
        )
        advanceUntilIdle()

        // The attempt died with the process: nothing is resubmitted and nothing can still be running.
        assertEquals(0, processingRepo.submittedRequests.size)
        assertEquals(HomeProcessingStage.FAILED, vmRestored.uiState.value.stage)
        assertEquals("processing_cancelled", vmRestored.uiState.value.failureCode)
        assertTrue(vmRestored.uiState.value.canRetry)
    }

    @Test
    fun categoryLoading_staleResponseAfterReset_isGuardedAndIgnored() = runTest {
        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        val release = holdLibraryCalls()
        viewModel.loadCategoriesForSelection()
        assertTrue(viewModel.uiState.value.categoriesLoading)

        // User resets Home while category fetch is in flight
        viewModel.reset()
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)

        // Late library response
        library.queue(DataResult.Success(CategoryPage(listOf(LibraryCategory("$catOldId", "Old Category", 1, "2026-10-26T00:00:00Z", "2026-10-26T00:00:00Z")), null, 1, 1, 0, null)))
        release.complete(Unit)
        advanceUntilIdle()

        // Stale response did not overwrite reset state
        assertTrue(viewModel.uiState.value.categories.isEmpty())
        assertFalse(viewModel.uiState.value.categoriesLoading)
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
    }

    @Test
    fun categoryLoading_staleResponseAfterUrlChange_isGuardedAndIgnored() = runTest {
        viewModel.setUrl("https://youtube.com/watch?v=firstUrl000")
        val release = holdLibraryCalls()
        viewModel.loadCategoriesForSelection()

        // URL changes before categories return
        viewModel.setUrl("https://youtube.com/watch?v=secondUrl00")

        library.queue(DataResult.Success(CategoryPage(listOf(LibraryCategory("$catOldId", "Old Category", 1, "2026-10-26T00:00:00Z", "2026-10-26T00:00:00Z")), null, 1, 1, 0, null)))
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.categories.isEmpty())
    }

    @Test
    fun createCategory_staleResponseAfterReset_doesNotMutateUiOrTriggerCallback() = runTest {
        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        val release = holdLibraryCalls()
        var callbackFired = false
        viewModel.createAndSelectCategory("Science") { callbackFired = true }

        viewModel.reset()

        library.queue(DataResult.Success(Category("$catScienceId", "Science", "2026-10-26T00:00:00Z", "2026-10-26T00:00:00Z")))
        release.complete(Unit)
        advanceUntilIdle()

        assertFalse(callbackFired)
        assertTrue(viewModel.uiState.value.categories.isEmpty())
        assertNull(viewModel.uiState.value.selectedCategoryId)
    }

    @Test
    fun saveCategory_staleResponseAfterReset_doesNotMutateUiOrTriggerSuccess() = runTest {
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        fakeReelLoaderResult = DataResult.Success(sampleReel())
        viewModel.setUrl("https://youtube.com/watch?v=abc1234defg")
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)

        val release = holdLibraryCalls()
        var successFired = false
        viewModel.saveReelToCategory(catFavoritesId) { successFired = true }
        assertTrue(viewModel.uiState.value.isSavingCategory)

        viewModel.reset()

        library.queue(DataResult.Success<String?>("$catFavoritesId"))
        release.complete(Unit)
        advanceUntilIdle()

        assertFalse(successFired)
        assertFalse(viewModel.uiState.value.isSavingCategory)
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
    }

    @Test
    fun saveCategory_staleResponseAfterCompletedReelChange_doesNotTriggerCallback() = runTest {
        processingRepo.submitResult = DataResult.Success(sampleJob(status = ProcessingStatus.COMPLETED, reelId = testReelId))
        fakeReelLoaderResult = DataResult.Success(sampleReel(id = testReelId))
        viewModel.setUrl("https://youtube.com/watch?v=reel1000000")
        viewModel.startProcessing()
        advanceUntilIdle()

        val release = holdLibraryCalls()
        var reel1SuccessFired = false
        viewModel.saveReelToCategory(catFavoritesId) { reel1SuccessFired = true }

        // Authoritative reel changes to reel 2 before reel 1 save completes
        val reel2Id = "00000000-0000-4000-8000-000000000002"
        fakeReelLoaderResult = DataResult.Success(sampleReel(id = reel2Id))
        viewModel.setUrl("https://youtube.com/watch?v=reel2000000")
        viewModel.startProcessing()
        advanceUntilIdle()

        library.queue(DataResult.Success<String?>("$catFavoritesId"))
        release.complete(Unit)
        advanceUntilIdle()

        assertFalse(reel1SuccessFired)
    }
}

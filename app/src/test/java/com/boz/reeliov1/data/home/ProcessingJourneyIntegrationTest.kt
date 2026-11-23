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
import com.boz.reeliov1.data.processing.SubmitPhase
import com.boz.reeliov1.data.processing.ProcessingJobError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import com.boz.reeliov1.testutil.waitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProcessingJourneyIntegrationTest {

    private val testDispatcher: TestDispatcher = StandardTestDispatcher()
    private lateinit var credentialStore: InMemoryCredentialStore
    private lateinit var processingRepo: FakeProcessingRepository
    private lateinit var library: InMemoryLibraryRepository
    private lateinit var savedStateHandle: SavedStateHandle
    private lateinit var viewModel: HomeViewModel

    private val testJobId = "e2e-job-uuid-12345"
    private val testReelId = "00000000-0000-4000-8000-000000000099"
    private val catFavoritesId = "00000000-0000-4000-8000-0000000000c1"
    private val sampleVideoUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"

    private fun sampleAuthoritativeReel(id: String = testReelId): Reel {
        return Reel(
            id = id,
            identity = ReelIdentity(
                platform = Platform.YOUTUBE,
                platformContentId = "dQw4w9WgXcQ",
                canonicalIdentity = "YOUTUBE:dQw4w9WgXcQ",
                contentType = ContentType.VIDEO,
                originalUrl = sampleVideoUrl,
                canonicalUrl = sampleVideoUrl
            ),
            metadata = ReelMetadata(
                title = "Integrated Journey Video",
                creator = "Authoritative Channel",
                durationMs = 212000L
            ),
            processing = ReelProcessing(
                status = ProcessingStatus.COMPLETED,
                completedAt = "2026-10-26T12:00:00Z",
                ar = LanguageResult("شرح تحليلي متكامل", "ملخص شامل", listOf("النقطة الأولى", "النقطة الثانية")),
                en = LanguageResult("Integrated Full Explanation", "Comprehensive Summary", listOf("First Key Point", "Second Key Point"))
            )
        )
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        credentialStore = InMemoryCredentialStore(com.boz.reeliov1.data.FakeCredentialOwner("A")).apply {
            setOpenRouterApiKey("or-secure-key-123", "A")
        }
        processingRepo = FakeProcessingRepository()
        savedStateHandle = SavedStateHandle()
        library = InMemoryLibraryRepository()

        val app = object : Application() {}
        viewModel = HomeViewModel(
            application = app,
            savedStateHandle = savedStateHandle,
            credentialStore = credentialStore,
            processingRepository = processingRepo,
            reelioRepository = library,
            reelLoader = { DataResult.Success(sampleAuthoritativeReel()) }
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // --- 1. Happy Path: Integrated Real-Processing Journey ---

    @Test
    fun fullProcessingJourney_fromInput_directlyToProcessing_toCompletion_toCategorySave() = runTest {
        // Step 1: Input URL and Validate
        viewModel.setUrl(sampleVideoUrl)
        assertTrue("URL must be valid", viewModel.validateUrl())
        assertNull(viewModel.uiState.value.urlError)

        // Step 2: Home runs the whole pipeline on the device and gets a finished job back.
        processingRepo.submitResult = DataResult.Success(
            ProcessingJob(
                jobId = testJobId,
                reelId = testReelId,
                processing = ReelProcessing(status = ProcessingStatus.COMPLETED)
            )
        )

        viewModel.startProcessing()
        assertEquals(HomeProcessingStage.PREPARING, viewModel.uiState.value.stage)
        runCurrent()
        assertEquals(1, processingRepo.submittedRequests.size)
        val recordedSubmit = processingRepo.submittedRequests[0]
        assertEquals(sampleVideoUrl, recordedSubmit.first)
        assertEquals("or-secure-key-123", recordedSubmit.third)

        // Step 3: Advance the coroutine scheduler to let the completion load
        advanceUntilIdle()

        // Step 4: Verify Authoritative Completion Invariants
        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)
        assertNotNull(viewModel.uiState.value.completedReel)
        val completed = viewModel.uiState.value.completedReel!!
        assertEquals(testReelId, completed.id)
        assertEquals("Integrated Journey Video", completed.metadata.title)
        assertEquals(212000L, completed.metadata.durationMs)
        assertEquals(2, completed.processing.en?.keyPoints?.size)
        assertEquals(2, completed.processing.ar?.keyPoints?.size)

        // Step 7: Category Selection & Assignment
        library.queue(DataResult.Success(CategoryPage(listOf(LibraryCategory("$catFavoritesId", "Favorites", 0, "2026-10-26T00:00:00Z", "2026-10-26T00:00:00Z")), null, 1, 0, 0, null)))
        viewModel.loadCategoriesForSelection()
        waitUntil { !viewModel.uiState.value.categoriesLoading }

        assertEquals(1, viewModel.uiState.value.categories.size)
        viewModel.selectCategory(catFavoritesId)
        assertEquals(catFavoritesId, viewModel.uiState.value.selectedCategoryId)

        library.queue(DataResult.Success<String?>("$catFavoritesId"))
        var categorySavedFired = false
        viewModel.saveReelToSelectedCategory { categorySavedFired = true }
        waitUntil { categorySavedFired }
        assertTrue(categorySavedFired)

        // Verification: Category mutation does NOT re-invoke processing pipeline
        assertEquals(1, processingRepo.submittedRequests.size)

        // Step 8: Reset Home cleanly for next video
        viewModel.resetHome()
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
        assertEquals("", viewModel.uiState.value.urlInput)
        assertNull(viewModel.uiState.value.completedReel)
    }

    // --- 2. Duplicate Journey ---

    @Test
    fun duplicateDetection_loadsExistingReel_andDoesNotSubmitProcessing() = runTest {
        viewModel.setUrl(sampleVideoUrl)
        assertTrue(viewModel.validateUrl())
        viewModel.prepareDetectedReel()

        // Remote duplicate lookup finds the alias in the library
        library.queue(DataResult.Success(listOf("$testReelId")))
        val duplicateCheck = viewModel.checkIsDuplicate()

        assertEquals(DuplicateCheckResult.Duplicate, duplicateCheck)
        assertTrue(viewModel.uiState.value.isDuplicate)
        assertNotNull(viewModel.uiState.value.duplicateMatch)
        assertEquals(testReelId, viewModel.uiState.value.duplicateMatch?.reel?.id)

        // Crucial invariant: zero processing pipeline calls triggered
        assertEquals(0, processingRepo.submittedRequests.size)
    }

    // --- 3. Backend-Authoritative Content Detection ---

    @Test
    fun locallyDetectedPost_stillDelegatesProcessingDecisionToBackend() = runTest {
        processingRepo.submitResult = DataResult.Failure(DataFailure.VALIDATION, retryable = false)
        val postUrl = "https://www.facebook.com/photo.php?fbid=123456789012"
        viewModel.setUrl(postUrl)
        assertTrue(viewModel.validateUrl())
        viewModel.prepareDetectedReel()

        val state = viewModel.uiState.value
        assertTrue(state.detectionState is DetectedVideoLoadState.Ready)
        val preview = (state.detectionState as DetectedVideoLoadState.Ready).preview
        assertTrue(preview is NativePreview.Post)
        assertFalse((preview as NativePreview.Post).isEligibleForProcessing)

        viewModel.startProcessing()
        advanceUntilIdle()
        assertEquals(1, processingRepo.submittedRequests.size)
    }

    // --- 4. Ambiguous Route User Continuation ---

    @Test
    fun ambiguousInstagramPost_allowsSubmission_withHonestAmbiguousFlag() = runTest {
        val ambiguousUrl = "https://www.instagram.com/p/C8v9X123456/"
        viewModel.setUrl(ambiguousUrl)
        assertTrue(viewModel.validateUrl())
        viewModel.prepareDetectedReel()

        val preview = (viewModel.uiState.value.detectionState as DetectedVideoLoadState.Ready).preview
        assertTrue(preview is NativePreview.Video)
        val videoPreview = preview as NativePreview.Video
        assertTrue("Instagram /p/ route must be marked ambiguous", videoPreview.isAmbiguous)
        assertTrue("Ambiguous route is eligible for processing", videoPreview.isEligibleForProcessing)

        // User can proceed to processing
        processingRepo.submitResult = DataResult.Success(
            ProcessingJob(
                jobId = testJobId,
                reelId = testReelId,
                processing = ReelProcessing(status = ProcessingStatus.COMPLETED)
            )
        )
        viewModel.startProcessing()
        advanceUntilIdle()

        assertEquals(HomeProcessingStage.COMPLETED, viewModel.uiState.value.stage)
        assertEquals(1, processingRepo.submittedRequests.size)
    }

    // --- 5. Mid-Flight Cancellation ---

    @Test
    fun cancellationMidFlight_stopsTheOnDeviceWork_transitionsToCancelledFailed_andCanReset() = runTest {
        var workCancelled = false
        processingRepo.phases = listOf(SubmitPhase.DETECTING, SubmitPhase.EXTRACTING)
        processingRepo.submitBlock = {
            try { kotlinx.coroutines.CompletableDeferred<DataResult<ProcessingJob>>().await() }
            catch (e: kotlinx.coroutines.CancellationException) { workCancelled = true; throw e }
        }

        viewModel.setUrl(sampleVideoUrl)
        viewModel.startProcessing()
        advanceTimeBy(500)

        // User initiates cancellation
        viewModel.cancelProcessing()
        advanceUntilIdle()

        assertTrue("the on-device work is cancelled", workCancelled)
        assertEquals(HomeProcessingStage.FAILED, viewModel.uiState.value.stage)
        assertEquals("processing_cancelled", viewModel.uiState.value.failureCode)
        assertTrue("Cancelled job allows retry or reset", viewModel.uiState.value.canRetry)

        // Reset cleanly
        viewModel.reset()
        assertEquals(HomeProcessingStage.IDLE, viewModel.uiState.value.stage)
    }


    // --- 7. Language Switching Preserves Content with Zero Provider Spend ---

    @Test
    fun languageSwitching_preservesContentAndKeyPoints_withZeroProcessingCalls() {
        val completedReel = sampleAuthoritativeReel()
        val en = completedReel.processing.forLanguage(AppLanguage.ENGLISH)
        val ar = completedReel.processing.forLanguage(AppLanguage.ARABIC)

        assertNotNull(en)
        assertNotNull(ar)
        assertEquals("Integrated Full Explanation", en?.explanation)
        assertEquals("Comprehensive Summary", en?.summary)
        assertEquals(listOf("First Key Point", "Second Key Point"), en?.keyPoints)

        assertEquals("شرح تحليلي متكامل", ar?.explanation)
        assertEquals("ملخص شامل", ar?.summary)
        assertEquals(listOf("النقطة الأولى", "النقطة الثانية"), ar?.keyPoints)

        // Zero repository calls
        assertEquals(0, processingRepo.submittedRequests.size)
    }
}

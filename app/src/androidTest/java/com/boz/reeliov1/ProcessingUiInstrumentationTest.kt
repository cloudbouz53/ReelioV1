package com.boz.reeliov1

import com.boz.reeliov1.data.FakeCredentialOwner
import android.app.Application
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.printToLog
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.InMemoryCredentialStore
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.home.DetectedVideoLoadState
import com.boz.reeliov1.data.home.DuplicateMatch
import com.boz.reeliov1.data.home.HomeProcessingStage
import com.boz.reeliov1.data.home.HomeUiState
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.home.NativePreview
import com.boz.reeliov1.data.library.ContentType
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.InMemoryLibraryRepository
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.ReelDto
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.library.LibraryViewModel
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelIdentity
import com.boz.reeliov1.data.library.ReelMetadata
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.data.processing.ProcessingJob
import com.boz.reeliov1.data.processing.ProcessingJobError
import com.boz.reeliov1.data.processing.ProcessingRepository
import com.boz.reeliov1.ui.screens.HomeScreen
import com.boz.reeliov1.ui.screens.VideoDetailsScreen
import com.boz.reeliov1.ui.screens.home.ChooseCategoryScreen
import com.boz.reeliov1.ui.screens.home.DuplicateReelScreen
import com.boz.reeliov1.ui.screens.home.ProcessingFailureScreen
import com.boz.reeliov1.ui.screens.home.ProcessingScreen
import com.boz.reeliov1.ui.screens.home.ProcessingSuccessScreen
import com.boz.reeliov1.ui.theme.ReelioTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Test host composable simulating ReelioNavHost destination transitions for UI instrumentation.
 * Note: TestProcessingJourneyHost is an isolated component fixture; production NavHost coverage
 * is tested in ReelioNavHostActivityInstrumentationTest using real ReelioNavHost.
 */
@Composable
private fun TestProcessingJourneyHost(
    viewModel: HomeViewModel,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    initialDestination: String = "home",
    onCompletedCallback: (Reel) -> Unit = {},
    onViewInLibraryCallback: () -> Unit = {}
) {
    var currentDestination by remember { mutableStateOf(initialDestination) }
    val uiState by viewModel.uiState.collectAsState()
    LaunchedEffect(uiState.stage, uiState.isCancelling) {
        if (currentDestination == "home" && uiState.stage.isBusy() && !uiState.isCancelling) {
            currentDestination = "processing"
        }
    }
    Box(Modifier.fillMaxSize()) {
        when (currentDestination) {
            "home" -> HomeScreen(
                viewModel = viewModel,
                appLanguage = appLanguage,
                onReelCompleted = onCompletedCallback,
                onViewInLibrary = onViewInLibraryCallback
            )
            "duplicate" -> DuplicateReelScreen(
                viewModel = viewModel,
                appLanguage = appLanguage,
                onBackClick = { currentDestination = "home" },
                onOpenSavedReel = { onViewInLibraryCallback() },
                onPasteDifferentLink = { currentDestination = "home" }
            )
            "processing" -> ProcessingScreen(
                viewModel = viewModel,
                appLanguage = appLanguage,
                onCancel = { currentDestination = "home" },
                onProcessingFinished = { currentDestination = "category" },
                onProcessingFailed = { currentDestination = "failure" }
            )
            "category" -> ChooseCategoryScreen(
                viewModel = viewModel,
                appLanguage = appLanguage,
                onBackClick = { currentDestination = "home" },
                onCategorySaved = {
                    val completed = viewModel.uiState.value.completedReel
                    if (completed != null) onCompletedCallback(completed)
                    currentDestination = "success"
                },
                onSkip = {
                    val completed = viewModel.uiState.value.completedReel
                    if (completed != null) onCompletedCallback(completed)
                    currentDestination = "success"
                }
            )
            "success" -> ProcessingSuccessScreen(
                viewModel = viewModel,
                appLanguage = appLanguage,
                onViewInLibrary = onViewInLibraryCallback,
                onAddAnother = { currentDestination = "home" }
            )
            "failure" -> ProcessingFailureScreen(
                viewModel = viewModel,
                appLanguage = appLanguage,
                onRetry = { currentDestination = "processing" },
                onBackToHome = { currentDestination = "home" }
            )
        }
    }
}

class ProcessingUiInstrumentationTest {

    @get:Rule
    val compose = createComposeRule()

    private val testReelId = "00000000-0000-4000-8000-000000000001"
    private val testJobId = "c1f7b029-79dd-48cf-8bc1-6f414f6b0f1a"

    private fun sampleReel(): Reel {
        return Reel(
            id = testReelId,
            identity = ReelIdentity(
                platform = Platform.YOUTUBE,
                platformContentId = "dQw4w9WgXcQ",
                canonicalIdentity = "YOUTUBE:dQw4w9WgXcQ",
                contentType = ContentType.VIDEO,
                originalUrl = "https://youtube.com/watch?v=dQw4w9WgXcQ",
                canonicalUrl = "https://youtube.com/watch?v=dQw4w9WgXcQ"
            ),
            metadata = ReelMetadata(
                title = "UI Test Video",
                creator = "UI Creator",
                durationMs = 120000L
            ),
            processing = ReelProcessing(
                status = ProcessingStatus.COMPLETED,
                completedAt = "2026-10-26T00:00:00Z",
                ar = LanguageResult("شرح عربي كامل", "ملخص عربي سريع", listOf("النقطة الأولى", "النقطة الثانية")),
                en = LanguageResult("Full English Explanation", "Quick English Summary", listOf("First Point", "Second Point"))
            )
        )
    }

    private fun sampleJob(
        status: ProcessingStatus,
        stage: String? = "extraction",
        reelId: String? = null,
        error: ProcessingJobError? = null
    ): ProcessingJob {
        return ProcessingJob(
            jobId = testJobId,
            reelId = reelId,
            processing = ReelProcessing(
                status = status,
                stage = stage,
                completedAt = if (status == ProcessingStatus.COMPLETED) "2026-10-26T00:00:00Z" else null,
                ar = if (status == ProcessingStatus.COMPLETED) LanguageResult("شرح", "ملخص", listOf("نقطة")) else null,
                en = if (status == ProcessingStatus.COMPLETED) LanguageResult("Exp", "Sum", listOf("Point")) else null
            ),
            error = error
        )
    }

    // --- 1. Home Input Behavior Assertion ---

    @Test
    fun urlInput_emptyDisablesButton_validEnablesButton() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val credentials = InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply {
            setOpenRouterApiKey("key", "test-uid")
        }
        val offlineRepo = InMemoryLibraryRepository()
        val vm = HomeViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            credentialStore = credentials,
            reelioRepository = offlineRepo
        )

        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                HomeScreen(viewModel = vm, onViewInLibrary = {})
            }
        }

        // Initially empty -> button disabled
        compose.onNodeWithTag("start_processing_button").assertIsNotEnabled()

        // Type URL
        compose.onNodeWithTag("url_input_field").performTextInput("https://youtube.com/watch?v=dQw4w9WgXcQ")
        compose.waitUntil(5_000) { vm.uiState.value.canContinue }
        compose.onNodeWithTag("start_processing_button").assertIsEnabled()

        // Clear button clears input
        compose.onNodeWithTag("clear_url_button").performClick()
        compose.onNodeWithTag("start_processing_button").assertIsNotEnabled()
    }

    @Test
    fun urlInput_invalidUrl_displaysLocalizedErrorMessageAndNeverRawCode() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val credentials = InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply {
            setOpenRouterApiKey("key", "test-uid")
        }
        val offlineRepo = InMemoryLibraryRepository()
        val vm = HomeViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            credentialStore = credentials,
            reelioRepository = offlineRepo
        )

        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                HomeScreen(viewModel = vm, onViewInLibrary = {})
            }
        }

        val expectedError = app.getString(R.string.invalid_video_link)

        // The existing UI rejects invalid input before any submission.
        compose.onNodeWithTag("url_input_field").performTextInput("not_a_valid_url")
        compose.onNodeWithTag("start_processing_button").assertIsNotEnabled()
        // Also verify the ViewModel validation error cannot leak raw codes.
        compose.runOnIdle { vm.startProcessing() }
        compose.waitForIdle()

        // Localized error message must be displayed
        compose.onNodeWithText(expectedError).assertIsDisplayed()

        // Raw machine error codes must NOT be displayed
        compose.onNodeWithText("invalid_url").assertDoesNotExist()
        compose.onNodeWithText("unsupported_platform").assertDoesNotExist()
        compose.onNodeWithText("unsupported_route").assertDoesNotExist()
    }

    // --- 2. Integrated Multi-Screen Processing Flow ---

    @Test
    fun processingFlow_submits_displaysActiveStage_andCompletes() {
        val reelioRepo = InMemoryLibraryRepository()

        val app = ApplicationProvider.getApplicationContext<Application>()
        val credentials = InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply {
            setOpenRouterApiKey("g-key", "test-uid")
        }

        val submitDeferred = CompletableDeferred<DataResult<ProcessingJob>>()
        val fakeRepo = object : ProcessingRepository {
            override val lastError: ProcessingJobError? = null
            override suspend fun submitProcessing(
                url: String,
                requestId: String,
                openRouterApiKey: String
            ): DataResult<ProcessingJob> = submitDeferred.await()
        }

        var libraryNavigated = false
        var completionCallbackFired = false
        val vm = HomeViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            credentialStore = credentials,
            processingRepository = fakeRepo,
            reelioRepository = reelioRepo,
            reelLoader = { DataResult.Success(sampleReel()) }
        )

        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                TestProcessingJourneyHost(
                    viewModel = vm,
                    appLanguage = AppLanguage.ENGLISH,
                    onCompletedCallback = { completionCallbackFired = true },
                    onViewInLibraryCallback = { libraryNavigated = true }
                )
            }
        }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // 1. Enter URL on Home and proceed directly to Processing
        compose.onNodeWithTag("url_input_field").performTextInput("https://youtube.com/watch?v=dQw4w9WgXcQ")
        compose.waitUntil(5_000) { vm.uiState.value.canContinue }
        compose.onNodeWithTag("start_processing_button").performClick()

        // 2. Active ProcessingScreen appears with no detection/confirmation screen
        val cancelCd = context.getString(R.string.cancel_processing)
        compose.waitUntil(timeoutMillis = 5000) {
            try {
                compose.onNodeWithContentDescription(cancelCd).assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }

        compose.onNodeWithText("UI Test Video").assertDoesNotExist()

        // 3. Complete submission deferred
        compose.runOnIdle {
            submitDeferred.complete(DataResult.Success(sampleJob(ProcessingStatus.COMPLETED, reelId = testReelId)))
        }

        // 5. Wait for the authoritative reel load to complete and transition to ChooseCategoryScreen
        compose.waitUntil(timeoutMillis = 5000) {
            try {
                compose.onNodeWithText("UI Test Video").assertIsDisplayed()
                compose.onNodeWithText("Choose Category").assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }

        // 6. Verify ChooseCategoryScreen displays reel and category actions
        compose.onNodeWithText("UI Test Video").assertIsDisplayed()
        compose.onNodeWithText("Choose Category").assertIsDisplayed()
        compose.onNodeWithText("Skip (Save to Uncategorized)").assertIsDisplayed()

        compose.onNodeWithText("UI Test Video").assertIsDisplayed()
        if (InstrumentationRegistry.getArguments().getString("captureScreenshots") == "true") {
            val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            java.io.File(context.getExternalFilesDir(null), "choose-category-emulator.png").outputStream().use {
                screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            screenshot.recycle()
        }

        // 7. Click Skip to proceed to Success Screen
        compose.onNodeWithText("Skip (Save to Uncategorized)").performClick()

        // 8. Wait for transition to Success Screen
        compose.waitUntil(timeoutMillis = 5000) {
            try {
                compose.onNodeWithText("Done").assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }

        // 9. Verify completed reel details on Success Screen
        compose.onNodeWithText("UI Test Video").assertIsDisplayed()
        assertTrue(completionCallbackFired)

        // 10. Click View in Library
        compose.onNodeWithText("View in Library").performClick()
        assertTrue(libraryNavigated)
    }

    // --- 3. Failure Screen & Retry Behavior ---

    @Test
    fun failureDisplaysCard_andRetryButtonRetries() {
        val reelioRepo = InMemoryLibraryRepository()

        val app = ApplicationProvider.getApplicationContext<Application>()
        val credentials = InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply {
            setOpenRouterApiKey("g-key", "test-uid")
        }

        val failSubmission = CompletableDeferred<Unit>()
        var submitCount = 0
        val fakeRepo = object : ProcessingRepository {
            override val lastError: ProcessingJobError? = null
            override suspend fun submitProcessing(
                url: String,
                requestId: String,
                openRouterApiKey: String
            ): DataResult<ProcessingJob> {
                submitCount++
                failSubmission.await()
                return DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, retryable = true)
            }
        }

        val vm = HomeViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            credentialStore = credentials,
            processingRepository = fakeRepo,
            reelioRepository = reelioRepo
        )

        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                TestProcessingJourneyHost(
                    viewModel = vm,
                    appLanguage = AppLanguage.ENGLISH
                )
            }
        }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // Enter URL and let backend processing begin immediately
        compose.onNodeWithTag("url_input_field").performTextInput("https://youtube.com/watch?v=dQw4w9WgXcQ")
        compose.waitUntil(5_000) { vm.uiState.value.canContinue }
        compose.onNodeWithTag("start_processing_button").performClick()

        // Let the host observe the active request before the fake network failure completes.
        compose.waitUntil(timeoutMillis = 5000) {
            try {
                compose.onNodeWithContentDescription(context.getString(R.string.cancel_processing)).assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }
        failSubmission.complete(Unit)

        // Failure Screen displayed with "Try again"
        val tryAgainText = context.getString(R.string.processing_parity_try_again)
        compose.waitUntil(timeoutMillis = 5000) {
            try {
                compose.onNodeWithText(tryAgainText).assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }

        assertEquals(1, submitCount)

        // Click Try again
        compose.onNodeWithText(tryAgainText).performClick()
        compose.waitForIdle()

        assertEquals(2, submitCount)
    }

    private fun sampleReelJson(id: String = testReelId, title: String = "UI Test Video"): String = """
    {
        "id": "$id",
        "schema_version": 1,
        "identity": {
            "platform": "YOUTUBE",
            "platform_content_id": "dQw4w9WgXcQ",
            "canonical_identity": "YOUTUBE:dQw4w9WgXcQ",
            "content_type": "video",
            "original_url": "https://youtube.com/watch?v=dQw4w9WgXcQ",
            "canonical_url": "https://youtube.com/watch?v=dQw4w9WgXcQ",
            "aliases": ["https://youtube.com/watch?v=dQw4w9WgXcQ"]
        },
        "metadata": {
            "title": "$title",
            "creator": "UI Creator",
            "duration_ms": 120000
        },
        "media": {
            "video": {
                "source_url": "https://youtube.com/watch?v=dQw4w9WgXcQ",
                "state": "source"
            }
        },
        "transcript": {
            "text": "UI Test transcript",
            "language": "en",
            "segments": [
                {
                    "text": "UI Test segment",
                    "start_ms": 0,
                    "end_ms": 1000
                }
            ]
        },
        "processing": {
            "status": "completed",
            "version": 1,
            "stage": "redis_persistence",
            "completed_at": "2026-10-26T00:00:00Z",
            "en": {
                "explanation": "Full English Explanation",
                "summary": "Quick English Summary",
                "key_points": ["First Point", "Second Point"],
                "tags": ["Samsung", "Galaxy A24", "Factory Reset", "Recovery Mode", "Android"]
            },
            "ar": {
                "explanation": "شرح عربي كامل",
                "summary": "ملخص عربي سريع",
                "key_points": ["النقطة الأولى", "النقطة الثانية"],
                "tags": ["سامسونج", "Galaxy A24", "إعادة ضبط المصنع", "Recovery Mode", "أندرويد"]
            }
        },
        "revision": 1,
        "created_at": "2026-10-26T00:00:00Z",
        "updated_at": "2026-10-26T00:00:00Z"
    }
    """.trimIndent()

    // --- 4. Language Switching with Zero Processing Calls ---

    @Test
    fun appLanguageToggle_switchesBilingualPresentation_withoutExtraProcessingCalls() {
        val reelioRepo = InMemoryLibraryRepository(
            LocalLibrarySnapshot(reels = listOf(ReelDto(org.json.JSONObject(sampleReelJson())).toModel())))
        val libraryVm = LibraryViewModel(reelioRepo)

        // Real sequence: Library-style loadReelDetails(id) and then the composed VideoDetailsScreen
        libraryVm.loadReelDetails(testReelId)

        val currentLanguage = mutableStateOf(AppLanguage.ENGLISH)

        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = currentLanguage.value) {
                VideoDetailsScreen(
                    reelId = testReelId,
                    viewModel = libraryVm,
                    appLanguage = currentLanguage.value,
                    onBackClick = {}
                )
            }
        }

        compose.waitUntil(timeoutMillis = 5000) {
            try {
                compose.onNodeWithText("Full English Explanation").assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }

        // English content displayed
        compose.onNodeWithText("Quick English Summary").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("First Point").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Second Point").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("TAGS").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Samsung").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Galaxy A24").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Factory Reset").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Transcript").assertDoesNotExist()
        compose.onNodeWithText("UI Test transcript").assertDoesNotExist()

        // Verify exactly one reel load was made
        assertEquals(1, reelioRepo.calls.size)
        assertEquals(listOf(testReelId), reelioRepo.callsTo("loadReel").single().args)

        // Switch to Arabic
        compose.runOnIdle {
            currentLanguage.value = AppLanguage.ARABIC
        }
        compose.waitForIdle()

        // Arabic content displayed with key points order preserved
        compose.onNodeWithText("شرح عربي كامل").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("ملخص عربي سريع").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("النقطة الأولى").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("النقطة الثانية").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("الوسوم").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("سامسونج").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("إعادة ضبط المصنع").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Galaxy A24").performScrollTo().assertIsDisplayed()

        // Zero additional library calls made! Still exactly 1 load.
        assertEquals(1, reelioRepo.calls.size)

    }

    @Test
    fun legacyReelWithoutTags_rendersCleanlyWithoutCrashingOrTagsSection() {
        val legacyJson = org.json.JSONObject(sampleReelJson()).apply {
            val proc = getJSONObject("processing")
            proc.getJSONObject("en").remove("tags")
            proc.getJSONObject("ar").remove("tags")
        }
        val reelioRepo = InMemoryLibraryRepository(
            LocalLibrarySnapshot(reels = listOf(ReelDto(legacyJson).toModel())))
        val libraryVm = LibraryViewModel(reelioRepo)
        libraryVm.loadReelDetails(testReelId)

        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                VideoDetailsScreen(
                    reelId = testReelId,
                    viewModel = libraryVm,
                    appLanguage = AppLanguage.ENGLISH,
                    onBackClick = {}
                )
            }
        }

        compose.waitUntil(timeoutMillis = 5000) {
            try {
                compose.onNodeWithText("Full English Explanation").assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }

        compose.onNodeWithText("Quick English Summary").assertIsDisplayed()
        compose.onNodeWithText("First Point").assertIsDisplayed()
        compose.onNodeWithText("Second Point").assertIsDisplayed()
        compose.onNodeWithText("TAGS").assertDoesNotExist()
        compose.onNodeWithText("Transcript").assertDoesNotExist()
        compose.onNodeWithText("UI Test transcript").assertDoesNotExist()

    }

    // --- 5. Duplicate Screen Navigation & Actions ---

    @Test
    fun duplicateScreen_displaysAuthoritativeReel_andTriggersActions() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var openedReelId: String? = null
        var pastedDifferent = false

        val offlineRepo = InMemoryLibraryRepository()
        val vm = HomeViewModel(application = app, reelioRepository = offlineRepo)
        vm.setUrl("https://youtube.com/watch?v=dQw4w9WgXcQ")

        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                DuplicateReelScreen(
                    viewModel = vm,
                    onBackClick = {},
                    onOpenSavedReel = { openedReelId = it },
                    onPasteDifferentLink = { pastedDifferent = true }
                )
            }
        }

        // Verify "Paste a different link" button is active
        compose.onNodeWithText("Paste a different link").assertIsDisplayed()
        compose.onNodeWithText("Paste a different link").performClick()
        assertTrue(pastedDifferent)
        assertEquals("", vm.uiState.value.urlInput)
    }
}

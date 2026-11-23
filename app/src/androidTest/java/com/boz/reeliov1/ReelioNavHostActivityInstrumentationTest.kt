package com.boz.reeliov1

import com.boz.reeliov1.data.FakeCredentialOwner
import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick as immediateClick
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.InMemoryCredentialStore
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.ContentType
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
import com.boz.reeliov1.navigation.ReelioDestinations
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumentation test validating real production ReelioNavHost navigation topology
 * and real ActivityScenario.recreate lifecycle behavior (resolving R0 Finding 8).
 *
 * Covers:
 * 1. Active processing: ActivityScenario.recreate does NOT trigger extra submitProcessing.
 * 2. Completed category & details: state restored across recreation, allows saving/skipping.
 * 3. Result bilingual presentation: switching language and recreating retains persisted data with zero reprocessing.
 * 4. Real navigation away/back: navigating away and returning to Home resumes processing without launching a second job.
 * 5. Cancellation pending: cancelling pending processing cleanly returns to Home without infinite navigation loop.
 * 6. System back behavior: navigating back from category screen operates cleanly without backstack corruption.
 */
@RunWith(AndroidJUnit4::class)
class ReelioNavHostActivityInstrumentationTest {

    @get:Rule
    val composeTestRule = createEmptyComposeRule()

    // Home performs an asynchronous duplicate check before enabling Start. Do not send a tap
    // to a disabled node and then mistake the ignored tap for a navigation/persistence failure.
    private fun SemanticsNodeInteraction.performClick(): SemanticsNodeInteraction {
        composeTestRule.waitUntil(5_000) { runCatching { assertIsEnabled() }.isSuccess }
        return immediateClick()
    }

    private val testReelId = "00000000-0000-4000-8000-000000000001"
    private val testJobId = "c1f7b029-79dd-48cf-8bc1-6f414f6b0f1a"

    @After
    fun tearDown() {
        TestReelioActivity.reset()
        TestReelioActivity.resetLibraryRepository()
    }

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
                "key_points": ["First Point", "Second Point"]
            },
            "ar": {
                "explanation": "شرح عربي كامل",
                "summary": "ملخص عربي سريع",
                "key_points": ["النقطة الأولى", "النقطة الثانية"]
            }
        },
        "revision": 1,
        "created_at": "2026-10-26T00:00:00Z",
        "updated_at": "2026-10-26T00:00:00Z"
    }
    """.trimIndent()

    /** A library holding the sample reel and no categories; also installed as the nav-host fixture library. */
    private fun createLibrary(): InMemoryLibraryRepository {
        val library = InMemoryLibraryRepository(
            LocalLibrarySnapshot(reels = listOf(ReelDto(org.json.JSONObject(sampleReelJson())).toModel())))
        // The typed URL is the sample reel's own alias; as before, the duplicate lookup must find nothing
        // so that submitting starts processing instead of opening the existing reel.
        library.handler = { call -> if (call.operation == "lookupAliases") DataResult.Success(emptyList<String>()) else null }
        TestReelioActivity.libraryRepository = library
        return library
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

    // --- 1. Active Processing: ActivityScenario.recreate No Extra Submit ---

    @Test
    fun activeProcessing_onActivityScenarioRecreate_doesNotTriggerExtraSubmit() {
        val reelioRepo = createLibrary()

        val app = ApplicationProvider.getApplicationContext<Application>()
        var submitCount = 0
        val submitDeferred = CompletableDeferred<DataResult<ProcessingJob>>()

        val fakeRepo = object : ProcessingRepository {
            override val lastError: ProcessingJobError? = null
            override suspend fun submitProcessing(
                url: String,
                requestId: String,
                openRouterApiKey: String
            ): DataResult<ProcessingJob> {
                submitCount++
                return submitDeferred.await()
            }
        }

        val credentials = InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply {
            setOpenRouterApiKey("test-openrouter", "test-uid")
        }

        val vm = HomeViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            credentialStore = credentials,
            processingRepository = fakeRepo,
            reelioRepository = reelioRepo,
            reelLoader = { DataResult.Success(sampleReel()) }
        )

        TestReelioActivity.reset()
        TestReelioActivity.homeViewModelProvider = { vm }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cancelCd = context.getString(R.string.cancel_processing)

        val scenario = ActivityScenario.launch(TestReelioActivity::class.java)
        try {
            // 1. Enter valid video URL on Home; processing starts immediately
            composeTestRule.onNodeWithTag("url_input_field").performTextInput("https://youtube.com/watch?v=dQw4w9WgXcQ")
            composeTestRule.onNodeWithTag("start_processing_button").performClick()

            // 3. Verify in-flight processing screen is displayed
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithContentDescription(cancelCd).assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
            composeTestRule.onNodeWithText(context.getString(R.string.screen_add_content)).assertDoesNotExist()
            assertEquals("Exactly one submit call should have been made initially", 1, submitCount)

            // 4. REAL ActivityScenario.recreate while processing submit is in-flight
            scenario.recreate()
            composeTestRule.waitForIdle()

            // 5. Verify NO extra submit was triggered across recreation
            assertEquals("Activity recreation must not trigger a duplicate submitProcessing call", 1, submitCount)
            composeTestRule.onNodeWithContentDescription(cancelCd).assertIsDisplayed()

            // 6. Complete the deferred submission to verify pipeline can finish cleanly
            submitDeferred.complete(DataResult.Success(sampleJob(ProcessingStatus.COMPLETED, reelId = testReelId)))
            composeTestRule.waitForIdle()

            // 7. Transition reaches ChooseCategoryScreen
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithText("Choose Category").assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
            composeTestRule.onNodeWithText("UI Test Video").assertIsDisplayed()
        } finally {
            if (!submitDeferred.isCompleted) {
                submitDeferred.complete(DataResult.Success(sampleJob(ProcessingStatus.PROCESSING)))
            }
            scenario.close()
            TestReelioActivity.reset()
        }
    }

    // --- 2. Completed Category & Success: ActivityScenario.recreate Restoration ---

    @Test
    fun completedCategoryAndSuccess_onActivityScenarioRecreate_restoresStateAndAllowsSaving() {
        val reelioRepo = createLibrary()

        val app = ApplicationProvider.getApplicationContext<Application>()
        val credentials = InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply {
            setOpenRouterApiKey("test-openrouter", "test-uid")
        }

        val fakeRepo = object : ProcessingRepository {
            override val lastError: ProcessingJobError? = null
            override suspend fun submitProcessing(
                url: String,
                requestId: String,
                openRouterApiKey: String
            ): DataResult<ProcessingJob> {
                kotlinx.coroutines.delay(50)
                return DataResult.Success(sampleJob(ProcessingStatus.COMPLETED, reelId = testReelId))
            }
        }

        val vm = HomeViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            credentialStore = credentials,
            processingRepository = fakeRepo,
            reelioRepository = reelioRepo,
            reelLoader = { DataResult.Success(sampleReel()) }
        )

        TestReelioActivity.reset()
        TestReelioActivity.homeViewModelProvider = { vm }

        val context = InstrumentationRegistry.getInstrumentation().targetContext

        val scenario = ActivityScenario.launch(TestReelioActivity::class.java)
        try {
            // 1. Enter URL and proceed directly to processing
            composeTestRule.onNodeWithTag("url_input_field").performTextInput("https://youtube.com/watch?v=dQw4w9WgXcQ")
            composeTestRule.onNodeWithTag("start_processing_button").performClick()

            // 2. Wait until processing completes and navigates to ChooseCategoryScreen
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithText("Choose Category").assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }

            composeTestRule.onNodeWithText("UI Test Video").assertIsDisplayed()
            composeTestRule.onNodeWithText("Skip (Save to Uncategorized)").assertIsDisplayed()

            // 3. REAL ActivityScenario.recreate while on ChooseCategoryScreen
            scenario.recreate()
            composeTestRule.waitForIdle()

            // 4. Verify ChooseCategoryScreen state is restored across recreation
            composeTestRule.onNodeWithText("UI Test Video").assertIsDisplayed()
            composeTestRule.onNodeWithText("Choose Category").assertIsDisplayed()
            composeTestRule.onNodeWithText("Skip (Save to Uncategorized)").assertIsDisplayed()

            // 5. Tap Skip (Save to Uncategorized) to transition to VideoDetailsScreen
            composeTestRule.onNodeWithText("Skip (Save to Uncategorized)").performClick()
            composeTestRule.waitForIdle()

            // 6. Verify transition to VideoDetailsScreen
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithText("Video Details").assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
            composeTestRule.onAllNodesWithText("UI Test Video").onFirst().assertIsDisplayed()

            // 7. REAL ActivityScenario.recreate while on VideoDetailsScreen
            scenario.recreate()
            composeTestRule.waitForIdle()

            // 8. Verify VideoDetailsScreen state is restored across recreation
            composeTestRule.onNodeWithText("Video Details").assertIsDisplayed()
            composeTestRule.onAllNodesWithText("UI Test Video").onFirst().assertIsDisplayed()
        } finally {
            scenario.close()
            TestReelioActivity.reset()
        }
    }

    // --- 3. Result Bilingual Presentation: No Reprocessing on Language Change & Recreation ---

    @Test
    fun resultBilingual_onLanguageChangeAndRecreate_displaysArabicAndEnglishWithoutReprocessing() {
        val reelioRepo = createLibrary()
        val libraryVm = LibraryViewModel(reelioRepo)

        TestReelioActivity.reset()
        TestReelioActivity.libraryViewModelProvider = { libraryVm }
        TestReelioActivity.startDestination = ReelioDestinations.videoDetailsRoute(testReelId)
        TestReelioActivity.currentLanguage = AppLanguage.ENGLISH

        val scenario = ActivityScenario.launch(TestReelioActivity::class.java)
        try {
            // 1. English content displayed initially
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithText("Full English Explanation").assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
            composeTestRule.onNodeWithText("Quick English Summary").assertIsDisplayed()
            composeTestRule.onNodeWithText("First Point").assertIsDisplayed()
            composeTestRule.onNodeWithText("Second Point").assertIsDisplayed()

            val requestCountBefore = reelioRepo.calls.size

            // 2. Change language to Arabic and REAL ActivityScenario.recreate
            TestReelioActivity.currentLanguage = AppLanguage.ARABIC
            scenario.recreate()
            composeTestRule.waitForIdle()

            // 3. Arabic content displayed from persisted model
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithText("شرح عربي كامل").assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
            composeTestRule.onNodeWithText("ملخص عربي سريع").assertIsDisplayed()
            composeTestRule.onNodeWithText("النقطة الأولى").assertIsDisplayed()
            composeTestRule.onNodeWithText("النقطة الثانية").assertIsDisplayed()

            // 4. Assert ZERO extra network requests made!
            assertEquals("Language change and recreation must not trigger additional network calls", requestCountBefore, reelioRepo.calls.size)
        } finally {
            scenario.close()
            TestReelioActivity.reset()
        }
    }

    // --- 4. Navigation Away and Back During Active Job: No Second Job ---

    @Test
    fun navigationAwayAndBack_duringActiveProcessing_doesNotLaunchSecondJob() {
        val reelioRepo = createLibrary()

        val app = ApplicationProvider.getApplicationContext<Application>()
        var submitCount = 0
        val submitDeferred = CompletableDeferred<DataResult<ProcessingJob>>()

        val fakeRepo = object : ProcessingRepository {
            override val lastError: ProcessingJobError? = null
            override suspend fun submitProcessing(
                url: String,
                requestId: String,
                openRouterApiKey: String
            ): DataResult<ProcessingJob> {
                submitCount++
                return submitDeferred.await()
            }
        }

        val credentials = InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply {
            setOpenRouterApiKey("test-openrouter", "test-uid")
        }

        val vm = HomeViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            credentialStore = credentials,
            processingRepository = fakeRepo,
            reelioRepository = reelioRepo,
            reelLoader = { DataResult.Success(sampleReel()) }
        )

        TestReelioActivity.reset()
        TestReelioActivity.homeViewModelProvider = { vm }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cancelCd = context.getString(R.string.cancel_processing)

        val scenario = ActivityScenario.launch(TestReelioActivity::class.java)
        try {
            // 1. Enter URL on Home and proceed directly to Processing
            composeTestRule.onNodeWithTag("url_input_field").performTextInput("https://youtube.com/watch?v=dQw4w9WgXcQ")
            composeTestRule.onNodeWithTag("start_processing_button").performClick()

            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithContentDescription(cancelCd).assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
            assertEquals("Initial submit count should be 1", 1, submitCount)

            // 2. Real navigation away to Settings destination
            scenario.onActivity { act ->
                act.navController?.navigate(ReelioDestinations.SETTINGS)
            }
            composeTestRule.waitForIdle()

            // Verify Settings is displayed
            composeTestRule.onNodeWithText("GENERAL").assertIsDisplayed()

            // 3. Real navigation back to Home
            scenario.onActivity { act ->
                act.navController?.popBackStack(ReelioDestinations.HOME, false)
            }
            composeTestRule.waitForIdle()

            // 4. In ReelioNavHost, LaunchedEffect(stage) sees stage.isBusy() and automatically redirects to PROCESSING
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithContentDescription(cancelCd).assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }

            // 5. Verify NO SECOND JOB was launched
            assertEquals("Navigating away and back must not launch a second processing job", 1, submitCount)
        } finally {
            if (!submitDeferred.isCompleted) {
                submitDeferred.complete(DataResult.Success(sampleJob(ProcessingStatus.PROCESSING)))
            }
            scenario.close()
            TestReelioActivity.reset()
        }
    }

    // --- 5. Cancellation Pending: No Infinite Navigation Loop ---

    @Test
    fun cancelPending_returnsToHome_withoutInfiniteNavigationLoop() {
        val reelioRepo = createLibrary()

        val app = ApplicationProvider.getApplicationContext<Application>()
        val submitDeferred = CompletableDeferred<DataResult<ProcessingJob>>()

        val fakeRepo = object : ProcessingRepository {
            override val lastError: ProcessingJobError? = null
            override suspend fun submitProcessing(
                url: String,
                requestId: String,
                openRouterApiKey: String
            ): DataResult<ProcessingJob> = submitDeferred.await()
        }

        val credentials = InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply {
            setOpenRouterApiKey("test-openrouter", "test-uid")
        }

        val vm = HomeViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            credentialStore = credentials,
            processingRepository = fakeRepo,
            reelioRepository = reelioRepo,
            reelLoader = { DataResult.Success(sampleReel()) }
        )

        TestReelioActivity.reset()
        TestReelioActivity.homeViewModelProvider = { vm }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cancelCd = context.getString(R.string.cancel_processing)

        val scenario = ActivityScenario.launch(TestReelioActivity::class.java)
        try {
            // 1. Enter URL on Home and proceed directly to Processing
            composeTestRule.onNodeWithTag("url_input_field").performTextInput("https://youtube.com/watch?v=dQw4w9WgXcQ")
            composeTestRule.onNodeWithTag("start_processing_button").performClick()

            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithContentDescription(cancelCd).assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }

            // 2. Click Cancel processing
            composeTestRule.onNodeWithContentDescription(cancelCd).performClick()
            submitDeferred.complete(DataResult.Success(sampleJob(ProcessingStatus.PROCESSING)))
            composeTestRule.waitForIdle()

            // 3. Verify clean return to Home screen (no infinite loop between Home and Processing)
            val homeSubtitle = context.getString(R.string.home_subtitle)
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithText(homeSubtitle).assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }

            // 4. Verify Home is idle and interactive for new input
            composeTestRule.onNodeWithTag("url_input_field").assertIsDisplayed()
        } finally {
            if (!submitDeferred.isCompleted) {
                submitDeferred.complete(DataResult.Success(sampleJob(ProcessingStatus.PROCESSING)))
            }
            scenario.close()
            TestReelioActivity.reset()
        }
    }

    // --- 6. Back Navigation Behavior from Category Screen ---

    @Test
    fun systemBack_fromChooseCategoryScreen_navigatesSafely() {
        val reelioRepo = createLibrary()

        val app = ApplicationProvider.getApplicationContext<Application>()
        val credentials = InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply {
            setOpenRouterApiKey("test-openrouter", "test-uid")
        }

        val fakeRepo = object : ProcessingRepository {
            override val lastError: ProcessingJobError? = null
            override suspend fun submitProcessing(
                url: String,
                requestId: String,
                openRouterApiKey: String
            ): DataResult<ProcessingJob> {
                kotlinx.coroutines.delay(50)
                return DataResult.Success(sampleJob(ProcessingStatus.COMPLETED, reelId = testReelId))
            }
        }

        val vm = HomeViewModel(
            application = app,
            savedStateHandle = SavedStateHandle(),
            credentialStore = credentials,
            processingRepository = fakeRepo,
            reelioRepository = reelioRepo,
            reelLoader = { DataResult.Success(sampleReel()) }
        )

        TestReelioActivity.reset()
        TestReelioActivity.homeViewModelProvider = { vm }

        val context = InstrumentationRegistry.getInstrumentation().targetContext

        val scenario = ActivityScenario.launch(TestReelioActivity::class.java)
        try {
            // 1. Enter URL and proceed directly to processing
            composeTestRule.onNodeWithTag("url_input_field").performTextInput("https://youtube.com/watch?v=dQw4w9WgXcQ")
            composeTestRule.onNodeWithTag("start_processing_button").performClick()

            // 2. Wait until processing completes and navigates to ChooseCategoryScreen
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithText("Choose Category").assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }

            // 3. Perform back click from ChooseCategoryScreen
            composeTestRule.onNodeWithContentDescription("Back").performClick()
            composeTestRule.waitForIdle()

            // 4. Verify app navigated back cleanly without crashing or loop
            val homeSubtitle = context.getString(R.string.home_subtitle)
            composeTestRule.waitUntil(timeoutMillis = 5000) {
                try {
                    composeTestRule.onNodeWithText(homeSubtitle).assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
        } finally {
            scenario.close()
            TestReelioActivity.reset()
        }
    }
}

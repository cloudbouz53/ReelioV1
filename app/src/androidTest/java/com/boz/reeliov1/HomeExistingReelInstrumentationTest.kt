package com.boz.reeliov1

import com.boz.reeliov1.data.FakeCredentialOwner
import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.InMemoryCredentialStore
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.Category
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.InMemoryLibraryRepository
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.ReelDto
import com.boz.reeliov1.data.library.LibraryViewModel
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.data.processing.ProcessingJob
import com.boz.reeliov1.data.processing.ProcessingJobError
import com.boz.reeliov1.data.processing.ProcessingRepository
import com.boz.reeliov1.navigation.ReelioDestinations
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HomeExistingReelInstrumentationTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val reelId = "00000000-0000-4000-8000-000000000001"

    @After
    fun tearDown() {
        TestReelioActivity.reset()
    }

    @Test
    fun tappingHomeSuggestion_routesToExistingVideoDetailsWithoutProcessing() {
        val categoryId = "00000000-0000-4000-8000-0000000000c1"
        val stamp = "2026-10-26T00:00:00Z"
        val repository = InMemoryLibraryRepository(LocalLibrarySnapshot(
            categories = listOf(Category(categoryId, "Learning", stamp, stamp)),
            reels = listOf(ReelDto(JSONObject(reelJson())).toModel()),
            memberships = mapOf(reelId to categoryId),
        ))
        repository.handler = { call ->
            if (call.operation == "lookupAliases") DataResult.Success(listOf(reelId)) else null
        }
        var submitCount = 0
        val processing = object : ProcessingRepository {
            override val lastError: ProcessingJobError? = null
            override suspend fun submitProcessing(
                url: String,
                requestId: String,
                openRouterApiKey: String
            ): DataResult<ProcessingJob> {
                submitCount++
                return DataResult.Failure(com.boz.reeliov1.data.library.DataFailure.VALIDATION)
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val home = HomeViewModel(
            application = app,
            credentialStore = InMemoryCredentialStore(FakeCredentialOwner("test-uid")),
            processingRepository = processing,
            reelioRepository = repository
        )
        val library = LibraryViewModel(repository)
        TestReelioActivity.homeViewModelProvider = { home }
        TestReelioActivity.libraryViewModelProvider = { library }

        val scenario = ActivityScenario.launch(TestReelioActivity::class.java)
        try {
            compose.onNodeWithTag("url_input_field")
                .performTextInput("https://youtu.be/dQw4w9WgXcQ?si=tracking")
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithTag("home_existing_reel").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Learning · 01:12").assertIsDisplayed()
            compose.onNodeWithTag("home_existing_reel").performClick()

            compose.waitUntil(timeoutMillis = 5_000) {
                TestReelioActivity.activeNavController?.currentBackStackEntry?.destination?.route ==
                    ReelioDestinations.VIDEO_DETAILS
            }
            val openedId = TestReelioActivity.activeNavController
                ?.currentBackStackEntry?.arguments?.getString("reelId")
            assertEquals(reelId, openedId)
            assertEquals(0, submitCount)
            compose.onNodeWithText("Video Details").assertIsDisplayed()
            compose.onNodeWithText("Existing Reel").assertIsDisplayed()
        } finally {
            scenario.close()
            TestReelioActivity.reset()
        }
    }

    private fun reelJson(): String = """
        {
          "id":"$reelId",
          "schema_version":1,
          "identity":{
            "platform":"YOUTUBE",
            "platform_content_id":"dQw4w9WgXcQ",
            "canonical_identity":"YOUTUBE:dQw4w9WgXcQ",
            "content_type":"video",
            "original_url":"https://youtu.be/dQw4w9WgXcQ",
            "canonical_url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "aliases":["https://youtu.be/dQw4w9WgXcQ"]
          },
          "metadata":{"title":"Existing Reel","creator":"Saved Creator","duration_ms":72000},
          "media":{},
          "transcript":{"text":"Transcript","language":"en","segments":[]},
          "processing":{
            "status":"completed",
            "version":1,
            "completed_at":"2026-10-26T00:00:00Z",
            "en":{"explanation":"Explanation","summary":"Summary","key_points":["Point"],"tags":[]},
            "ar":{"explanation":"شرح","summary":"ملخص","key_points":["نقطة"],"tags":[]}
          },
          "revision":1,
          "created_at":"2026-10-26T00:00:00Z",
          "updated_at":"2026-10-26T00:00:00Z"
        }
    """.trimIndent()
}

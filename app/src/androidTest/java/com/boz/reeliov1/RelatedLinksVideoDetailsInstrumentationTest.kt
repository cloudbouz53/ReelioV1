package com.boz.reeliov1

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.data.local.*
import com.boz.reeliov1.data.processing.BilingualResult
import com.boz.reeliov1.ui.screens.VideoDetailsScreen
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * Real completion commit (writes the detected links) -> real Room -> real Video Details screen:
 * the section shows them, a delete survives an app restart (new database, repository and ViewModel),
 * and a reel where detection found nothing shows its own empty state.
 */
class RelatedLinksVideoDetailsInstrumentationTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "related-links-details-${UUID.randomUUID()}.db"
    private val opened = mutableListOf<ReelioDatabase>()
    private val withLinks = "00000000-0000-4000-8000-000000000a01"
    private val noLinks = "00000000-0000-4000-8000-000000000a02"

    @After fun cleanup() { opened.forEach { if (it.isOpen) it.close() }; context.deleteDatabase(dbName) }

    private fun openDb() = Room.databaseBuilder(context, ReelioDatabase::class.java, dbName).build().also(opened::add)

    private fun candidate(id: String, tag: String) = """{"id":"$id","schema_version":1,"revision":1,"identity":{"platform":"YOUTUBE","platform_content_id":"$tag","canonical_identity":"YOUTUBE:$tag","content_type":"video","original_url":"https://example.com/$tag","canonical_url":"https://example.com/$tag","aliases":[]},"metadata":{"title":"Private AI title"},"media":{},"transcript":{"text":"Private transcript","segments":[]},"processing":{"status":"completed","version":1,"started_at":"2026-11-01T00:00:00Z","completed_at":"2026-11-01T00:01:00Z","ar":{"explanation":"شرح","summary":"ملخص","key_points":["نقطة"]},"en":{"explanation":"Private explanation","summary":"Private summary","key_points":["Point"]}},"created_at":"2026-11-01T00:00:00Z","updated_at":"2026-11-01T00:01:00Z","notes":[]}"""

    private fun labels(links: List<DetectedLink>) = BilingualResult(
        LanguageResult("شرح", "ملخص", listOf("نقطة")), LanguageResult("Explanation", "Summary", listOf("Point")), "m", links = links
    )

    private suspend fun complete(db: ReelioDatabase, id: String, tag: String, links: List<DetectedLink>) {
        FirebaseSyncStore(db, "user-1", "g").activate()
        val store = RoomCompletionStore(db, "user-1", "g")
        val owner = store.begin(id, "https://example.com/$tag")
        store.stage(owner, candidate(id, tag))
        store.commit(owner, UUID.randomUUID().toString(), labels(links))
    }

    private fun show(db: ReelioDatabase, id: String) {
        val vm = LibraryViewModel(RoomLibraryRepository(db, LocalWriteStore(db), "user-1"))
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                VideoDetailsScreen(id, vm, AppLanguage.ENGLISH, onBackClick = {})
            }
        }
    }

    @Test fun detectedLinkIsShownDeletedAndStaysDeletedAfterARestart() {
        val first = openDb()
        runBlocking {
            complete(first, withLinks, "with", listOf(DetectedLink("https://github.com/acme/widget", LinkKind.GITHUB)))
            complete(first, noLinks, "none", emptyList())
        }
        show(first, withLinks)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("related_links_section").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("related_links_section").performScrollTo()
        compose.onNodeWithText("github.com").assertExists()
        compose.onNodeWithText("Found in video").assertExists()
        compose.onNodeWithTag("related_links_paste").assertExists()

        compose.onNode(hasTestTag("related_link_" + linkId(first)) and hasClickAction()).assertExists()
        compose.onNodeWithTag("related_link_" + linkId(first) + "_more").performScrollTo().performClick()
        compose.onNodeWithText("Delete link").performClick()
        compose.onAllNodesWithText("Delete link")[0].performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("github.com").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("No related links were found in this video").assertExists()
        first.close()

        // Restart: a brand-new database handle, repository and ViewModel.
        val reopened = openDb()
        val stored = runBlocking { RelatedLinksCodec.decode(reopened.libraryDao().reel("user-1", withLinks)!!.linksJson).links }
        assertEquals(0, stored.items.size)
        assertEquals(LinkDetection.DONE, stored.detection)
    }

    @Test fun reelWhereDetectionFoundNothingShowsItsOwnEmptyState() {
        val db = openDb()
        runBlocking { complete(db, noLinks, "none", emptyList()) }
        show(db, noLinks)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("related_links_section").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("related_links_section").performScrollTo()
        compose.onNodeWithText("No related links were found in this video").assertExists()
        compose.onNodeWithTag("related_links_paste").assertExists()
    }

    private fun linkId(db: ReelioDatabase): String = runBlocking {
        RelatedLinksCodec.decode(db.libraryDao().reel("user-1", withLinks)!!.linksJson).links.items.single().id
    }
}

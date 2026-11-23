package com.boz.reeliov1

import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.library.BatchResult
import com.boz.reeliov1.data.library.Category
import com.boz.reeliov1.data.library.CategoryPage
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.library.LibraryDetailsRepository
import com.boz.reeliov1.data.library.LibraryPage
import com.boz.reeliov1.data.library.LibraryViewModel
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.MediaKind
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelIdentity
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.data.library.ReelMetadata
import com.boz.reeliov1.data.library.ReelNote
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.data.library.ResolvedMedia
import com.boz.reeliov1.ui.screens.VideoDetailsScreen
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Video Details content-language switcher (openspec change video-details-language-switcher). */
class VideoDetailsLanguageSwitcherInstrumentationTest {
    @get:Rule val compose = createComposeRule()

    private val en = LanguageResult(
        explanation = "English explanation body",
        summary = "English summary body",
        keyPoints = listOf("English key point"),
        tags = listOf("english-tag"),
        title = "English AI title"
    )
    private val ar = LanguageResult(
        explanation = "الشرح العربي للمقطع",
        summary = "الملخص العربي للمقطع",
        keyPoints = listOf("نقطة رئيسية عربية"),
        tags = listOf("وسم-عربي"),
        title = "العنوان العربي"
    )

    private fun reel(id: String = REEL_A, arabic: LanguageResult? = ar, english: LanguageResult? = en) = Reel(
        id = id,
        identity = ReelIdentity(Platform.YOUTUBE, id, "YOUTUBE:$id",
            originalUrl = "https://youtu.be/$id", canonicalUrl = "https://youtu.be/$id"),
        metadata = ReelMetadata(title = "Source video title"),
        processing = ReelProcessing(status = ProcessingStatus.COMPLETED,
            completedAt = "2026-10-29T00:00:00Z", ar = arabic, en = english),
        revision = 1, createdAt = "2026-10-29T00:00:00Z", updatedAt = "2026-10-29T00:00:00Z"
    )

    private lateinit var context: Context

    private fun launch(
        fake: FakeDetailsRepository,
        appLanguage: AppLanguage,
        theme: ThemeMode = ThemeMode.LIGHT,
        reelId: () -> String = { REEL_A },
        restoration: StateRestorationTester? = null
    ) {
        val vm = LibraryViewModel(fake)
        val content: @androidx.compose.runtime.Composable () -> Unit = {
            val config = Configuration(LocalConfiguration.current).apply {
                setLocale(Locale.forLanguageTag(if (appLanguage == AppLanguage.ARABIC) "ar" else "en"))
            }
            context = LocalContext.current.createConfigurationContext(config)
            CompositionLocalProvider(LocalConfiguration provides config, LocalContext provides context) {
                ReelioTheme(themeMode = theme, language = appLanguage) {
                    VideoDetailsScreen(reelId(), vm, appLanguage, onBackClick = {})
                }
            }
        }
        if (restoration != null) restoration.setContent(content) else compose.setContent(content)
    }

    private fun waitForText(text: String) = compose.waitUntil(5_000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun option(label: String) = compose.onNode(isSelectable() and hasText(label))

    private fun assertDisplaying(language: LanguageResult) {
        listOf(language.title!!, language.explanation, language.summary,
            language.keyPoints.first(), language.tags.first()).forEach {
            compose.onNodeWithText(it).assertExists()
        }
    }

    private fun assertNotDisplaying(language: LanguageResult) {
        listOf(language.title!!, language.explanation, language.summary,
            language.keyPoints.first(), language.tags.first()).forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
    }

    @Test fun switcherIsShownWhenBothLanguagesExist() {
        launch(FakeDetailsRepository(reel()), AppLanguage.ENGLISH)
        waitForText(en.explanation)
        option(AR_LABEL).assertExists()
        option(EN_LABEL).assertExists()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab) and hasText(AR_LABEL))
            .assertExists()
    }

    @Test fun switcherIsHiddenWhenOnlyArabicExistsAndArabicIsShown() {
        launch(FakeDetailsRepository(reel(english = null)), AppLanguage.ENGLISH)
        waitForText(ar.explanation)
        compose.onAllNodes(isSelectable()).assertCountEquals(0)
        assertDisplaying(ar)
    }

    @Test fun switcherIsHiddenWhenOnlyEnglishExistsInArabicApp() {
        launch(FakeDetailsRepository(reel(arabic = null)), AppLanguage.ARABIC)
        waitForText(en.explanation)
        compose.onAllNodes(isSelectable()).assertCountEquals(0)
        assertDisplaying(en)
    }

    @Test fun blankVersionDoesNotCountAsAvailable() {
        val blank = LanguageResult(explanation = "", summary = " ", keyPoints = emptyList())
        launch(FakeDetailsRepository(reel(english = blank)), AppLanguage.ENGLISH)
        waitForText(ar.explanation)
        compose.onAllNodes(isSelectable()).assertCountEquals(0)
    }

    @Test fun initialSelectionFollowsEnglishAppLanguage() {
        launch(FakeDetailsRepository(reel()), AppLanguage.ENGLISH)
        waitForText(en.explanation)
        option(EN_LABEL).assertIsSelected()
        option(AR_LABEL).assertIsNotSelected()
        assertNotDisplaying(ar)
    }

    @Test fun initialSelectionFollowsArabicAppLanguage() {
        launch(FakeDetailsRepository(reel()), AppLanguage.ARABIC)
        waitForText(ar.explanation)
        option(AR_LABEL).assertIsSelected()
        option(EN_LABEL).assertIsNotSelected()
        assertNotDisplaying(en)
    }

    @Test fun selectingArabicSwitchesEveryFieldInLightTheme() = switchesEveryField(ThemeMode.LIGHT)
    @Test fun selectingArabicSwitchesEveryFieldInDarkTheme() = switchesEveryField(ThemeMode.DARK)

    private fun switchesEveryField(theme: ThemeMode) {
        launch(FakeDetailsRepository(reel()), AppLanguage.ENGLISH, theme)
        waitForText(en.explanation)
        assertDisplaying(en)
        option(AR_LABEL).performClick()
        assertDisplaying(ar)
        assertNotDisplaying(en)
        option(AR_LABEL).assertIsSelected()
        option(EN_LABEL).assertIsNotSelected()
        option(EN_LABEL).performClick()
        assertDisplaying(en)
        assertNotDisplaying(ar)
    }

    @Test fun fieldBlankInSelectedLanguageIsHiddenNotTakenFromOtherLanguage() {
        val arabicWithoutSummary = ar.copy(summary = "", title = null)
        launch(FakeDetailsRepository(reel(arabic = arabicWithoutSummary)), AppLanguage.ENGLISH)
        waitForText(en.explanation)
        option(AR_LABEL).performClick()
        compose.onNodeWithText(ar.explanation).assertExists()
        compose.onNodeWithText(en.summary).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.processing_parity_summary)).assertDoesNotExist()
        // A blank Arabic AI title falls back to the source title, never the English AI title.
        compose.onNodeWithText("Source video title").assertExists()
        compose.onNodeWithText(en.title!!).assertDoesNotExist()
    }

    @Test fun titleFollowsSelectedLanguageNotDeviceLocale() {
        launch(FakeDetailsRepository(reel()), AppLanguage.ENGLISH)
        waitForText(en.title!!)
        option(AR_LABEL).performClick()
        compose.onNodeWithText(ar.title!!).assertExists()
    }

    @Test fun switchingDoesNotReloadOrWriteAnything() {
        val fake = FakeDetailsRepository(reel())
        launch(fake, AppLanguage.ENGLISH)
        waitForText(en.explanation)
        val loads = fake.loadReelCalls.get()
        val media = fake.mediaCalls.get()
        option(AR_LABEL).performClick()
        option(EN_LABEL).performClick()
        option(AR_LABEL).performClick()
        compose.waitForIdle()
        assertEquals(loads, fake.loadReelCalls.get())
        assertEquals(media, fake.mediaCalls.get())
        assertEquals(0, fake.mutationCalls.get())
    }

    @Test fun arabicContentInEnglishAppLaysOutRightToLeftWhileChromeStaysLeftToRight() {
        launch(FakeDetailsRepository(reel()), AppLanguage.ENGLISH)
        waitForText(en.explanation)
        val rootWidth = compose.onRoot().getBoundsInRoot().right
        assertTrue(compose.onNodeWithContentDescription("Back").getBoundsInRoot().left < rootWidth / 2)
        assertContentDirection(en, expectRtl = false)
        option(AR_LABEL).performClick()
        assertContentDirection(ar, expectRtl = true)
        assertTrue(compose.onNodeWithContentDescription("Back").getBoundsInRoot().left < rootWidth / 2)
    }

    @Test fun englishContentInArabicAppLaysOutLeftToRightWhileChromeStaysRightToLeft() {
        launch(FakeDetailsRepository(reel()), AppLanguage.ARABIC)
        waitForText(ar.explanation)
        val rootWidth = compose.onRoot().getBoundsInRoot().right
        assertTrue(compose.onNodeWithContentDescription("رجوع").getBoundsInRoot().left > rootWidth / 2)
        assertContentDirection(ar, expectRtl = true)
        option(EN_LABEL).performClick()
        assertContentDirection(en, expectRtl = false)
        assertTrue(compose.onNodeWithContentDescription("رجوع").getBoundsInRoot().left > rootWidth / 2)
    }

    @Test fun copyUsesDisplayedLanguage() {
        launch(FakeDetailsRepository(reel()), AppLanguage.ENGLISH)
        waitForText(en.explanation)
        option(AR_LABEL).performClick()
        compose.onNodeWithText(ar.explanation).performScrollTo().performTouchInput { longClick() }
        // The copy menu belongs to the area below the header, so it follows the selected (Arabic) language.
        compose.onNodeWithText("نسخ").performClick()
        compose.runOnIdle {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(ar.explanation, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }

    @Test fun explicitChoiceSurvivesSavedStateRestoration() {
        val restoration = StateRestorationTester(compose)
        launch(FakeDetailsRepository(reel()), AppLanguage.ENGLISH, restoration = restoration)
        waitForText(en.explanation)
        option(AR_LABEL).performClick()
        assertDisplaying(ar)
        restoration.emulateSavedInstanceStateRestore()
        assertDisplaying(ar)
        option(AR_LABEL).assertIsSelected()
        assertNotDisplaying(en)
    }

    @Test fun choiceDoesNotCarryOverToAnotherReel() {
        val fake = FakeDetailsRepository(reel(REEL_A), reel(REEL_B))
        var current by mutableStateOf(REEL_A)
        launch(fake, AppLanguage.ENGLISH, reelId = { current })
        waitForText(en.explanation)
        option(AR_LABEL).performClick()
        assertDisplaying(ar)
        compose.runOnIdle { current = REEL_B }
        waitForText(en.explanation)
        option(EN_LABEL).assertIsSelected()
        assertNotDisplaying(ar)
    }

    /** Key-point text sits after a 17dp icon: LTR shifts it right of the explanation's start, RTL aligns starts and shortens the end. */
    private fun assertContentDirection(language: LanguageResult, expectRtl: Boolean) {
        val explanation = compose.onNodeWithText(language.explanation).performScrollTo()
            .let { compose.onNodeWithText(language.explanation, useUnmergedTree = true) }.getBoundsInRoot()
        val point = compose.onNodeWithText(language.keyPoints.first()).performScrollTo()
            .let { compose.onNodeWithText(language.keyPoints.first(), useUnmergedTree = true) }.getBoundsInRoot()
        if (expectRtl) {
            assertTrue("RTL key point should end before explanation end", point.right < explanation.right)
            assertTrue("RTL key point should start where the explanation starts",
                kotlin.math.abs(point.left.value - explanation.left.value) < 1f)
        } else {
            assertTrue("LTR key point should start after explanation start", point.left > explanation.left)
        }
    }

    private companion object {
        const val REEL_A = "00000000-0000-4000-8000-00000000000a"
        const val REEL_B = "00000000-0000-4000-8000-00000000000b"
        const val AR_LABEL = "العربية"
        const val EN_LABEL = "English"
    }
}

/** Hand-written fake; counts every call that would touch the network or storage. */
private class FakeDetailsRepository(vararg reels: Reel) : LibraryDetailsRepository {
    private val byId = reels.associateBy { it.id }
    val loadReelCalls = AtomicInteger()
    val mediaCalls = AtomicInteger()
    val mutationCalls = AtomicInteger()

    override val mirrorsRemote = false
    override suspend fun localSnapshot(): LocalLibrarySnapshot? = null
    override suspend fun clearLocal() = Unit
    override suspend fun synchronizeLocal(): DataResult<LocalLibrarySnapshot> =
        DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE)
    override suspend fun loadReel(id: String): DataResult<Reel> {
        loadReelCalls.incrementAndGet()
        return byId[id]?.let { DataResult.Success(it) } ?: DataResult.Failure(DataFailure.NOT_FOUND)
    }
    override suspend fun lookupAliases(aliases: List<String>): DataResult<List<String>> = DataResult.Success(emptyList())
    override suspend fun saveNote(reelId: String, noteId: String, text: String): DataResult<List<ReelNote>> {
        mutationCalls.incrementAndGet(); return DataResult.Failure(DataFailure.PERSISTENCE)
    }
    override suspend fun deleteNote(reelId: String, noteId: String): DataResult<List<ReelNote>> {
        mutationCalls.incrementAndGet(); return DataResult.Failure(DataFailure.PERSISTENCE)
    }
    override suspend fun libraryCategories(query: String, recent: Boolean, cursor: String?): DataResult<CategoryPage> =
        DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun libraryReels(categoryId: String, query: String, newest: Boolean, cursor: String?):
        DataResult<LibraryPage<ReelItem>> = DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun searchLibrary(query: String): DataResult<List<ReelItem>> = DataResult.Success(emptyList())
    override suspend fun createCategory(id: String, name: String): DataResult<Category> {
        mutationCalls.incrementAndGet(); return DataResult.Failure(DataFailure.PERSISTENCE)
    }
    override suspend fun renameCategory(id: String, name: String): DataResult<Category> {
        mutationCalls.incrementAndGet(); return DataResult.Failure(DataFailure.PERSISTENCE)
    }
    override suspend fun loadCategory(id: String): DataResult<Category> = DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun setCategory(reelId: String, categoryId: String?): DataResult<String?> {
        mutationCalls.incrementAndGet(); return DataResult.Failure(DataFailure.PERSISTENCE)
    }
    override suspend fun loadMembership(reelId: String): DataResult<String?> = DataResult.Success(null)
    override suspend fun libraryBatch(operation: String, ids: Set<String>, sourceId: String?, destinationId: String?):
        DataResult<BatchResult> {
        mutationCalls.incrementAndGet(); return DataResult.Failure(DataFailure.PERSISTENCE)
    }
    override suspend fun resolveMedia(reelId: String, kind: MediaKind): DataResult<ResolvedMedia> {
        mediaCalls.incrementAndGet(); return DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
    }
}

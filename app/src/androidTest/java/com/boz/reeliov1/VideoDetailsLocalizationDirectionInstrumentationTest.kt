package com.boz.reeliov1

import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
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
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Video Details localization and direction invariants (openspec changes video-details-localization-direction-fix
 * and video-details-selected-language-ui-scope). The App Language owns only the header; for a reel with both
 * languages the selected language owns everything below it (see VideoDetailsSelectedLanguageScopeInstrumentationTest).
 */
class VideoDetailsLocalizationDirectionInstrumentationTest {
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
    private val arabicNote = "ملاحظة عربية قصيرة."
    private val englishNote = "A short English note."

    private fun contentOf(language: AppLanguage) = if (language == AppLanguage.ARABIC) ar else en

    private fun reel(
        arabic: LanguageResult? = ar,
        english: LanguageResult? = en,
        sourceTitle: String = "Source video title",
        creator: String = "Creator",
        notes: List<ReelNote> = emptyList()
    ) = Reel(
        id = REEL,
        identity = ReelIdentity(Platform.YOUTUBE, REEL, "YOUTUBE:$REEL",
            originalUrl = "https://youtu.be/$REEL", canonicalUrl = "https://youtu.be/$REEL"),
        metadata = ReelMetadata(title = sourceTitle, creator = creator, durationMs = 61_000),
        processing = ReelProcessing(status = ProcessingStatus.COMPLETED,
            completedAt = "2026-10-29T00:00:00Z", ar = arabic, en = english),
        revision = 1, createdAt = "2026-10-29T00:00:00Z", updatedAt = "2026-10-29T00:00:00Z",
        notes = notes
    )

    private fun notes() = listOf(
        ReelNote("n-ar", arabicNote, "2026-10-29T00:00:00Z", "2026-10-29T00:00:00Z"),
        ReelNote("n-en", englishNote, "2026-10-29T00:00:00Z", "2026-10-29T00:00:00Z")
    )

    private lateinit var context: Context

    private fun launch(
        reel: Reel,
        app: AppLanguage,
        theme: ThemeMode = ThemeMode.LIGHT,
        restoration: StateRestorationTester? = null
    ) {
        val vm = LibraryViewModel(LocalizationFakeRepository(reel))
        val content: @Composable () -> Unit = {
            val config = Configuration(LocalConfiguration.current).apply {
                setLocale(Locale.forLanguageTag(app.code))
            }
            context = LocalContext.current.createConfigurationContext(config)
            CompositionLocalProvider(LocalConfiguration provides config, LocalContext provides context) {
                ReelioTheme(themeMode = theme, language = app) {
                    VideoDetailsScreen(REEL, vm, app, onBackClick = {})
                }
            }
        }
        if (restoration != null) restoration.setContent(content) else compose.setContent(content)
    }

    private fun waitForText(text: String) = compose.waitUntil(5_000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun option(language: AppLanguage) =
        compose.onNode(isSelectable() and hasText(if (language == AppLanguage.ARABIC) AR_LABEL else EN_LABEL))

    private fun selectContent(app: AppLanguage, content: AppLanguage) {
        if (content != app) option(content).performClick()
    }

    private fun str(id: Int) = context.getString(id)

    private fun strIn(language: AppLanguage, id: Int): String {
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language.code)) }
        return context.createConfigurationContext(config).getString(id)
    }

    private fun other(language: AppLanguage) =
        if (language == AppLanguage.ARABIC) AppLanguage.ENGLISH else AppLanguage.ARABIC

    private fun unmerged(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)

    private fun SemanticsNodeInteraction.horizontal(): Pair<Float, Float> =
        getBoundsInRoot().let { it.left.value to it.right.value }

    private fun SemanticsNodeInteraction.layout(): TextLayoutResult {
        val out = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(out)
        return out.first()
    }

    private fun rootWidth() = compose.onRoot().getBoundsInRoot().right.value

    private fun back(app: AppLanguage) =
        compose.onNodeWithContentDescription(strIn(app, R.string.back)).horizontal()

    // ---- 1.2 app scope, all four combinations, both themes ----

    @Test fun appScopeArabicAppArabicContentLight() = assertAppScope(AppLanguage.ARABIC, AppLanguage.ARABIC, ThemeMode.LIGHT)
    @Test fun appScopeArabicAppEnglishContentLight() = assertAppScope(AppLanguage.ARABIC, AppLanguage.ENGLISH, ThemeMode.LIGHT)
    @Test fun appScopeEnglishAppEnglishContentLight() = assertAppScope(AppLanguage.ENGLISH, AppLanguage.ENGLISH, ThemeMode.LIGHT)
    @Test fun appScopeEnglishAppArabicContentLight() = assertAppScope(AppLanguage.ENGLISH, AppLanguage.ARABIC, ThemeMode.LIGHT)
    @Test fun appScopeArabicAppArabicContentDark() = assertAppScope(AppLanguage.ARABIC, AppLanguage.ARABIC, ThemeMode.DARK)
    @Test fun appScopeArabicAppEnglishContentDark() = assertAppScope(AppLanguage.ARABIC, AppLanguage.ENGLISH, ThemeMode.DARK)
    @Test fun appScopeEnglishAppEnglishContentDark() = assertAppScope(AppLanguage.ENGLISH, AppLanguage.ENGLISH, ThemeMode.DARK)
    @Test fun appScopeEnglishAppArabicContentDark() = assertAppScope(AppLanguage.ENGLISH, AppLanguage.ARABIC, ThemeMode.DARK)

    private fun assertAppScope(app: AppLanguage, content: AppLanguage, theme: ThemeMode) {
        launch(reel(), app, theme)
        waitForText(contentOf(app).explanation)
        val appRtl = app == AppLanguage.ARABIC
        val width = rootWidth()

        fun assertHeader() {
            compose.onNodeWithText(strIn(app, R.string.processing_parity_video_details)).assertExists()
            assertEquals("back button side", appRtl, back(app).first > width / 2)
        }

        fun assertBelowHeader(scope: AppLanguage) {
            val scopeRtl = scope == AppLanguage.ARABIC
            listOf(R.string.processing_parity_explanation, R.string.processing_parity_summary,
                R.string.processing_parity_key_points, R.string.processing_parity_tags,
                R.string.notes_title, R.string.notes_add, R.string.notes_empty).forEach { id ->
                assertTrue("missing ${strIn(scope, id)} in $scope",
                    compose.onAllNodesWithText(strIn(scope, id)).fetchSemanticsNodes().isNotEmpty())
                if (scope != app) compose.onAllNodesWithText(strIn(app, id)).assertCountEquals(0)
            }
            compose.onNode(hasText(strIn(scope, R.string.saved_on).substringBefore("%"), substring = true)).assertExists()
            val notesTitle = unmerged(strIn(scope, R.string.notes_title)).horizontal()
            val addNote = unmerged(strIn(scope, R.string.notes_add)).horizontal()
            assertEquals("notes order", scopeRtl, notesTitle.first > addNote.first)
            val creator = unmerged("Creator").horizontal()
            val platform = unmerged("YOUTUBE").horizontal()
            assertEquals("metadata order", scopeRtl, creator.first > platform.first)
        }

        assertHeader()
        assertBelowHeader(app)
        val headerBefore = back(app)

        selectContent(app, content)
        waitForText(contentOf(content).explanation)

        assertHeader()
        assertBelowHeader(content)
        assertEquals("app locale unchanged", app.code, context.resources.configuration.locales[0].language)
        val headerAfter = back(app)
        assertTrue("header moved: $headerBefore -> $headerAfter",
            abs(headerBefore.first - headerAfter.first) < 1f && abs(headerBefore.second - headerAfter.second) < 1f)
    }

    // ---- 1.3 switcher order, locale, copy ----

    @Test fun switcherOrderFollowsEnglishAppAndSelectionKeepsLocale() = assertSwitcher(AppLanguage.ENGLISH)
    @Test fun switcherOrderFollowsArabicAppAndSelectionKeepsLocale() = assertSwitcher(AppLanguage.ARABIC)

    private fun assertSwitcher(app: AppLanguage) {
        launch(reel(), app)
        waitForText(contentOf(app).explanation)
        // The switcher keeps the app language: its order never depends on the selection.
        fun assertOrder(selected: AppLanguage) {
            val arabicLeft = option(AppLanguage.ARABIC).getBoundsInRoot().left.value
            val englishLeft = option(AppLanguage.ENGLISH).getBoundsInRoot().left.value
            assertEquals("Arabic option side for $selected", app == AppLanguage.ENGLISH, arabicLeft < englishLeft)
        }
        assertOrder(app)
        option(app).assertIsSelected()
        option(other(app)).assertIsNotSelected()

        val backBefore = back(app)
        option(other(app)).performClick()
        option(other(app)).assertIsSelected()
        option(app).assertIsNotSelected()
        assertOrder(other(app))
        assertEquals(backBefore, back(app))
        assertEquals(app.code, context.resources.configuration.locales[0].language)
    }

    @Test fun copyKeepsContentTextWithEnglishAppMenu() = assertCopy(AppLanguage.ENGLISH, AppLanguage.ARABIC)
    @Test fun copyKeepsContentTextWithArabicAppMenu() = assertCopy(AppLanguage.ARABIC, AppLanguage.ENGLISH)

    private fun assertCopy(app: AppLanguage, content: AppLanguage) {
        launch(reel(), app)
        waitForText(contentOf(app).explanation)
        selectContent(app, content)
        val text = contentOf(content).explanation
        compose.onNodeWithText(text).performScrollTo().performTouchInput { longClick() }
        // The menu lives below the header, so it uses the selected language.
        compose.onNodeWithText(strIn(content, R.string.details_copy)).assertExists()
        compose.onAllNodesWithText(strIn(other(content), R.string.details_copy)).assertCountEquals(0)
        compose.onNodeWithText(strIn(content, R.string.details_copy)).performClick()
        compose.runOnIdle {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(text, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }

    // ---- 1.4 Notes UI ----

    @Test fun notesUiFollowsEnglishApp() = assertNotesUi(AppLanguage.ENGLISH)
    @Test fun notesUiFollowsArabicApp() = assertNotesUi(AppLanguage.ARABIC)

    private fun assertNotesUi(app: AppLanguage) {
        launch(reel(notes = notes()), app)
        waitForText(contentOf(app).explanation)
        val isRtl = app == AppLanguage.ARABIC
        val width = rootWidth()
        val actionLeft = compose.onAllNodesWithTag("note_copy")[0].getBoundsInRoot().left.value
        assertEquals("note actions start at the app start edge", isRtl, actionLeft > width / 2)

        compose.onNodeWithTag("notes_add").performScrollTo().performClick()
        compose.onNodeWithTag("note_editor").assertExists()
        val inEditor = hasAnyAncestor(hasTestTag("note_editor"))
        val editor = compose.onNodeWithTag("note_editor").getBoundsInRoot()
        val title = compose.onNode(hasText(strIn(app, R.string.notes_add)) and inEditor, useUnmergedTree = true)
            .getBoundsInRoot()
        if (isRtl) assertTrue("dialog title starts at the right", abs(editor.right.value - title.right.value) < 40f)
        else assertTrue("dialog title starts at the left", abs(title.left.value - editor.left.value) < 40f)
        listOf(R.string.notes_placeholder, R.string.notes_save, R.string.cancel).forEach { id ->
            compose.onNode(hasText(strIn(app, id)) and inEditor, useUnmergedTree = true).assertExists()
            compose.onAllNodes(hasText(strIn(other(app), id)) and inEditor, useUnmergedTree = true).assertCountEquals(0)
        }
        compose.onNode(hasText(strIn(app, R.string.cancel)) and inEditor, useUnmergedTree = true).performClick()
        compose.onAllNodesWithTag("note_editor").assertCountEquals(0)

        compose.onAllNodesWithTag("note_delete")[0].performScrollTo().performClick()
        compose.onNodeWithText(strIn(app, R.string.notes_delete_title)).assertExists()
        compose.onNodeWithText(strIn(app, R.string.notes_delete_confirmation)).assertExists()
        compose.onNodeWithText(strIn(app, R.string.cancel)).performClick()
        compose.onAllNodesWithText(strIn(app, R.string.notes_delete_title)).assertCountEquals(0)
    }

    // ---- 1.5 state restoration keeps the scopes ----

    @Test fun restorationKeepsContentChoiceAndAppScopeInArabicApp() {
        val restoration = StateRestorationTester(compose)
        launch(reel(), AppLanguage.ARABIC, restoration = restoration)
        waitForText(ar.explanation)
        option(AppLanguage.ENGLISH).performClick()
        waitForText(en.explanation)
        val chrome = back(AppLanguage.ARABIC)
        restoration.emulateSavedInstanceStateRestore()
        waitForText(en.explanation)
        option(AppLanguage.ENGLISH).assertIsSelected()
        assertEquals(chrome, back(AppLanguage.ARABIC))
        assertTrue(back(AppLanguage.ARABIC).first > rootWidth() / 2)
        compose.onNodeWithText(ar.explanation).assertDoesNotExist()
    }

    // ---- 2.1 D1: title direction follows the origin of the title ----

    /** The paragraph is [rtl] and sits at its own start edge (right for RTL, left for LTR). */
    private fun assertParagraph(node: SemanticsNodeInteraction, rtl: Boolean, aligned: Boolean = true) {
        val layout = node.layout()
        assertEquals("paragraph direction", if (rtl) ResolvedTextDirection.Rtl else ResolvedTextDirection.Ltr,
            layout.getParagraphDirection(0))
        if (!aligned) return
        val width = layout.size.width.toFloat()
        if (rtl) assertTrue("RTL text should end at the right edge", layout.getLineRight(0) >= width - 2f)
        else assertTrue("LTR text should start at the left edge", layout.getLineLeft(0) <= 2f)
    }

    @Test fun aiTitleFollowsContentDirectionInEnglishApp() {
        launch(reel(), AppLanguage.ENGLISH)
        waitForText(en.title!!)
        assertParagraph(unmerged(en.title!!), rtl = false)
        selectContent(AppLanguage.ENGLISH, AppLanguage.ARABIC)
        waitForText(ar.title!!)
        assertParagraph(unmerged(ar.title!!), rtl = true)
    }

    @Test fun aiTitleFollowsContentDirectionInArabicApp() {
        launch(reel(), AppLanguage.ARABIC)
        waitForText(ar.title!!)
        assertParagraph(unmerged(ar.title!!), rtl = true)
        selectContent(AppLanguage.ARABIC, AppLanguage.ENGLISH)
        waitForText(en.title!!)
        assertParagraph(unmerged(en.title!!), rtl = false)
    }

    @Test fun englishFallbackTitleUnderArabicContentTakesItsOwnLeftToRightDirection() {
        launch(reel(arabic = ar.copy(title = null), sourceTitle = "Source video title"), AppLanguage.ENGLISH)
        waitForText(en.title!!)
        selectContent(AppLanguage.ENGLISH, AppLanguage.ARABIC)
        waitForText("Source video title")
        assertParagraph(unmerged("Source video title"), rtl = false)
        compose.onNodeWithText(en.title!!).assertDoesNotExist()
    }

    @Test fun arabicFallbackTitleUnderEnglishContentTakesItsOwnRightToLeftDirection() {
        val sourceTitle = "عنوان المصدر الأصلي"
        launch(reel(english = en.copy(title = null), sourceTitle = sourceTitle), AppLanguage.ARABIC)
        waitForText(ar.title!!)
        selectContent(AppLanguage.ARABIC, AppLanguage.ENGLISH)
        waitForText(sourceTitle)
        assertParagraph(unmerged(sourceTitle), rtl = true)
        compose.onNodeWithText(ar.title!!).assertDoesNotExist()
    }

    // ---- 3.1 D2: user-authored text takes its own direction, surroundings keep the app direction ----

    @Test fun notesTakeOwnDirectionInEnglishApp() = assertNoteDirections(AppLanguage.ENGLISH)
    @Test fun notesTakeOwnDirectionInArabicApp() = assertNoteDirections(AppLanguage.ARABIC)

    private fun assertNoteDirections(app: AppLanguage) {
        launch(reel(notes = notes()), app)
        waitForText(contentOf(app).explanation)
        compose.onNodeWithText(arabicNote, useUnmergedTree = true).performScrollTo()
        assertParagraph(unmerged(arabicNote), rtl = true)
        compose.onNodeWithText(englishNote, useUnmergedTree = true).performScrollTo()
        assertParagraph(unmerged(englishNote), rtl = false)
        // Labels and actions around the notes keep the app language and direction.
        val appRtl = app == AppLanguage.ARABIC
        listOf(R.string.notes_copy, R.string.notes_edit, R.string.notes_delete, R.string.notes_empty).forEach { id ->
            compose.onAllNodesWithText(strIn(app, id), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty().let { present ->
                if (id != R.string.notes_empty) {
                    assertTrue(present)
                    assertParagraph(compose.onAllNodesWithText(strIn(app, id), useUnmergedTree = true)[0], rtl = appRtl, aligned = false)
                }
            }
        }
        assertParagraph(unmerged(strIn(app, R.string.notes_title)), rtl = appRtl, aligned = false)
        assertEquals(appRtl, compose.onAllNodesWithTag("note_copy")[0].getBoundsInRoot().left.value > rootWidth() / 2)
    }

    @Test fun englishChannelNameInArabicAppTakesItsOwnDirection() {
        launch(reel(creator = "Creator Channel"), AppLanguage.ARABIC)
        waitForText(ar.explanation)
        assertParagraph(unmerged("Creator Channel"), rtl = false, aligned = false)
        assertParagraph(unmerged("YOUTUBE"), rtl = true, aligned = false)
    }

    @Test fun arabicChannelNameInEnglishAppTakesItsOwnDirection() {
        launch(reel(creator = "قناة عربية"), AppLanguage.ENGLISH)
        waitForText(en.explanation)
        assertParagraph(unmerged("قناة عربية"), rtl = true, aligned = false)
        assertParagraph(unmerged("YOUTUBE"), rtl = false, aligned = false)
    }

    // ---- 4.1 D3: content carries its own language hint, interface text does not ----

    @Test fun contentLocaleHintEnglishAppEnglishContent() = assertLocaleHints(AppLanguage.ENGLISH, AppLanguage.ENGLISH)
    @Test fun contentLocaleHintEnglishAppArabicContent() = assertLocaleHints(AppLanguage.ENGLISH, AppLanguage.ARABIC)
    @Test fun contentLocaleHintArabicAppEnglishContent() = assertLocaleHints(AppLanguage.ARABIC, AppLanguage.ENGLISH)
    @Test fun contentLocaleHintArabicAppArabicContent() = assertLocaleHints(AppLanguage.ARABIC, AppLanguage.ARABIC)

    private fun hintOf(text: String) =
        unmerged(text).layout().layoutInput.style.localeList?.localeList?.firstOrNull()?.language

    private fun assertLocaleHints(app: AppLanguage, content: AppLanguage) {
        launch(reel(), app)
        waitForText(contentOf(app).explanation)
        selectContent(app, content)
        val shown = contentOf(content)
        waitForText(shown.explanation)
        listOf(shown.title!!, shown.explanation, shown.summary, shown.keyPoints.first(), shown.tags.first())
            .forEach { assertEquals("locale hint of $it", content.code, hintOf(it)) }
        // Interface text is not tagged with the content language when it differs from the app language.
        if (content != app) {
            // Labels are in the selected language through the scope's resources, not tagged as content.
            listOf(R.string.processing_parity_explanation, R.string.notes_title).forEach { id ->
                assertTrue(hintOf(strIn(content, id)) != content.code)
            }
        }
    }

    private companion object {
        const val REEL = "00000000-0000-4000-8000-00000000000a"
        const val AR_LABEL = "العربية"
        const val EN_LABEL = "English"
    }
}

/** Hand-written fake; no network or storage. */
private class LocalizationFakeRepository(private val reel: Reel) : LibraryDetailsRepository {
    override val mirrorsRemote = false
    override suspend fun localSnapshot(): LocalLibrarySnapshot? = null
    override suspend fun clearLocal() = Unit
    override suspend fun synchronizeLocal(): DataResult<LocalLibrarySnapshot> =
        DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE)
    override suspend fun loadReel(id: String): DataResult<Reel> = DataResult.Success(reel)
    override suspend fun lookupAliases(aliases: List<String>): DataResult<List<String>> = DataResult.Success(emptyList())
    override suspend fun saveNote(reelId: String, noteId: String, text: String): DataResult<List<ReelNote>> =
        DataResult.Failure(DataFailure.PERSISTENCE)
    override suspend fun deleteNote(reelId: String, noteId: String): DataResult<List<ReelNote>> =
        DataResult.Failure(DataFailure.PERSISTENCE)
    override suspend fun libraryCategories(query: String, recent: Boolean, cursor: String?): DataResult<CategoryPage> =
        DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun libraryReels(categoryId: String, query: String, newest: Boolean, cursor: String?):
        DataResult<LibraryPage<ReelItem>> = DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun searchLibrary(query: String): DataResult<List<ReelItem>> = DataResult.Success(emptyList())
    override suspend fun createCategory(id: String, name: String): DataResult<Category> =
        DataResult.Failure(DataFailure.PERSISTENCE)
    override suspend fun renameCategory(id: String, name: String): DataResult<Category> =
        DataResult.Failure(DataFailure.PERSISTENCE)
    override suspend fun loadCategory(id: String): DataResult<Category> = DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun setCategory(reelId: String, categoryId: String?): DataResult<String?> =
        DataResult.Failure(DataFailure.PERSISTENCE)
    override suspend fun loadMembership(reelId: String): DataResult<String?> = DataResult.Success(null)
    override suspend fun libraryBatch(operation: String, ids: Set<String>, sourceId: String?, destinationId: String?):
        DataResult<BatchResult> = DataResult.Failure(DataFailure.PERSISTENCE)
    override suspend fun resolveMedia(reelId: String, kind: MediaKind): DataResult<ResolvedMedia> =
        DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
}

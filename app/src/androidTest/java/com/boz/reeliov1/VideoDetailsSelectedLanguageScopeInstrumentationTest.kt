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
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Selected-language scope (openspec change video-details-selected-language-ui-scope).
 * Header follows the App Language; for bilingual reels everything below it, including
 * dialogs and menus, follows the selected content language.
 */
class VideoDetailsSelectedLanguageScopeInstrumentationTest {
    @get:Rule val compose = createComposeRule()

    private val en = LanguageResult(
        explanation = "English explanation body", summary = "English summary body",
        keyPoints = listOf("English key point"), tags = listOf("english-tag"), title = "English AI title"
    )
    private val ar = LanguageResult(
        explanation = "الشرح العربي للمقطع", summary = "الملخص العربي للمقطع",
        keyPoints = listOf("نقطة رئيسية عربية"), tags = listOf("وسم-عربي"), title = "العنوان العربي"
    )
    private val arabicNote = "ملاحظة عربية قصيرة."
    private val englishNote = "A short English note."

    private fun contentOf(language: AppLanguage) = if (language == AppLanguage.ARABIC) ar else en
    private fun other(language: AppLanguage) =
        if (language == AppLanguage.ARABIC) AppLanguage.ENGLISH else AppLanguage.ARABIC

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
    private lateinit var repository: ScopeFakeRepository

    private fun launch(
        reel: Reel,
        app: AppLanguage,
        theme: ThemeMode = ThemeMode.LIGHT,
        failLoad: Boolean = false,
        restoration: StateRestorationTester? = null
    ) {
        repository = ScopeFakeRepository(reel, failLoad)
        val vm = LibraryViewModel(repository)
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

    private fun strIn(language: AppLanguage, id: Int): String {
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language.code)) }
        return context.createConfigurationContext(config).getString(id)
    }

    private fun option(language: AppLanguage) =
        compose.onNode(isSelectable() and hasText(if (language == AppLanguage.ARABIC) AR_LABEL else EN_LABEL))

    /** Opens the screen in [app] and switches the content to [selected]. */
    private fun launchSelected(
        app: AppLanguage,
        selected: AppLanguage,
        reel: Reel = reel(notes = notes()),
        theme: ThemeMode = ThemeMode.LIGHT
    ) {
        launch(reel, app, theme)
        waitForText(contentOf(app).explanation)
        if (selected != app) option(selected).performClick()
        waitForText(contentOf(selected).explanation)
    }

    private fun unmerged(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)
    private fun SemanticsNodeInteraction.left() = getBoundsInRoot().left.value
    private fun rootWidth() = compose.onRoot().getBoundsInRoot().right.value

    // ---- 1.2 core: labels, Notes and date below the header follow the selected language ----

    @Test fun englishAppArabicSelectedLabelsNotesAndDateAreArabicRtlHeaderStaysEnglish() =
        assertCoreScope(AppLanguage.ENGLISH, AppLanguage.ARABIC)

    @Test fun arabicAppEnglishSelectedLabelsNotesAndDateAreEnglishLtrHeaderStaysArabic() =
        assertCoreScope(AppLanguage.ARABIC, AppLanguage.ENGLISH)

    @Test fun englishAppEnglishSelectedKeepsEverythingEnglish() = assertCoreScope(AppLanguage.ENGLISH, AppLanguage.ENGLISH)
    @Test fun arabicAppArabicSelectedKeepsEverythingArabic() = assertCoreScope(AppLanguage.ARABIC, AppLanguage.ARABIC)

    private fun assertCoreScope(app: AppLanguage, selected: AppLanguage, theme: ThemeMode = ThemeMode.LIGHT) {
        launchSelected(app, selected, theme = theme)
        val scopeRtl = selected == AppLanguage.ARABIC
        val appRtl = app == AppLanguage.ARABIC

        // Header: app language and direction, unaffected by the selection.
        compose.onNodeWithText(strIn(app, R.string.processing_parity_video_details)).assertExists()
        assertEquals("back button side", appRtl,
            compose.onNodeWithContentDescription(strIn(app, R.string.back)).left() > rootWidth() / 2)

        // Below the header: selected language, and no app-language leftovers when they differ.
        listOf(R.string.processing_parity_explanation, R.string.processing_parity_summary,
            R.string.processing_parity_key_points, R.string.processing_parity_tags,
            R.string.notes_title, R.string.notes_add).forEach { id ->
            compose.onAllNodesWithText(strIn(selected, id)).fetchSemanticsNodes().let {
                assertTrue("missing '${strIn(selected, id)}' for $app/$selected", it.isNotEmpty())
            }
            if (selected != app) compose.onAllNodesWithText(strIn(app, id)).assertCountEquals(0)
        }
        val savedPrefix = strIn(selected, R.string.saved_on).substringBefore("%")
        compose.onNode(hasText(savedPrefix, substring = true)).assertExists()

        // Direction: notes title vs add button order and note action side follow the scope.
        assertEquals("notes order", scopeRtl,
            unmerged(strIn(selected, R.string.notes_title)).left() > unmerged(strIn(selected, R.string.notes_add)).left())
        assertEquals("note actions side", scopeRtl,
            compose.onAllNodesWithTag("note_copy")[0].left() > rootWidth() / 2)
        assertEquals(app.code, context.resources.configuration.locales[0].language)
    }

    // ---- 1.3 subwindows: Add Note dialog, delete confirmation, copy menu ----

    @Test fun addNoteDialogEnglishAppArabic() = assertAddNoteDialog(AppLanguage.ENGLISH, AppLanguage.ARABIC)
    @Test fun addNoteDialogArabicAppEnglish() = assertAddNoteDialog(AppLanguage.ARABIC, AppLanguage.ENGLISH)
    @Test fun addNoteDialogEnglishAppEnglish() = assertAddNoteDialog(AppLanguage.ENGLISH, AppLanguage.ENGLISH)
    @Test fun addNoteDialogArabicAppArabic() = assertAddNoteDialog(AppLanguage.ARABIC, AppLanguage.ARABIC)

    private fun assertAddNoteDialog(app: AppLanguage, selected: AppLanguage) {
        launchSelected(app, selected)
        compose.onNodeWithTag("notes_add").performScrollTo().performClick()
        compose.onNodeWithTag("note_editor").assertExists()
        val inEditor = hasAnyAncestor(hasTestTag("note_editor"))
        listOf(R.string.notes_add, R.string.notes_placeholder, R.string.notes_save, R.string.cancel).forEach { id ->
            compose.onNode(hasText(strIn(selected, id)) and inEditor, useUnmergedTree = true).assertExists()
            if (selected != app) {
                compose.onAllNodes(hasText(strIn(app, id)) and inEditor, useUnmergedTree = true).assertCountEquals(0)
            }
        }
        val editor = compose.onNodeWithTag("note_editor").getBoundsInRoot()
        val title = compose.onNode(hasText(strIn(selected, R.string.notes_add)) and inEditor, useUnmergedTree = true)
            .getBoundsInRoot()
        if (selected == AppLanguage.ARABIC) {
            assertTrue("dialog title starts at the right", kotlin.math.abs(editor.right.value - title.right.value) < 40f)
        } else {
            assertTrue("dialog title starts at the left", kotlin.math.abs(title.left.value - editor.left.value) < 40f)
        }
    }

    @Test fun deleteConfirmationEnglishAppArabic() = assertDeleteConfirmation(AppLanguage.ENGLISH, AppLanguage.ARABIC)
    @Test fun deleteConfirmationArabicAppEnglish() = assertDeleteConfirmation(AppLanguage.ARABIC, AppLanguage.ENGLISH)
    @Test fun deleteConfirmationEnglishAppEnglish() = assertDeleteConfirmation(AppLanguage.ENGLISH, AppLanguage.ENGLISH)
    @Test fun deleteConfirmationArabicAppArabic() = assertDeleteConfirmation(AppLanguage.ARABIC, AppLanguage.ARABIC)

    private fun assertDeleteConfirmation(app: AppLanguage, selected: AppLanguage) {
        launchSelected(app, selected)
        compose.onAllNodesWithTag("note_delete")[0].performScrollTo().performClick()
        listOf(R.string.notes_delete_title, R.string.notes_delete_confirmation).forEach { id ->
            compose.onNodeWithText(strIn(selected, id)).assertExists()
            if (selected != app) compose.onAllNodesWithText(strIn(app, id)).assertCountEquals(0)
        }
        compose.onNodeWithText(strIn(selected, R.string.cancel)).assertExists()
    }

    @Test fun copyMenuEnglishAppArabic() = assertCopyMenu(AppLanguage.ENGLISH, AppLanguage.ARABIC)
    @Test fun copyMenuArabicAppEnglish() = assertCopyMenu(AppLanguage.ARABIC, AppLanguage.ENGLISH)
    @Test fun copyMenuEnglishAppEnglish() = assertCopyMenu(AppLanguage.ENGLISH, AppLanguage.ENGLISH)
    @Test fun copyMenuArabicAppArabic() = assertCopyMenu(AppLanguage.ARABIC, AppLanguage.ARABIC)

    private fun assertCopyMenu(app: AppLanguage, selected: AppLanguage) {
        launchSelected(app, selected)
        val text = contentOf(selected).explanation
        compose.onNodeWithText(text).performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithText(strIn(selected, R.string.details_copy)).assertExists()
        if (selected != app) compose.onAllNodesWithText(strIn(app, R.string.details_copy)).assertCountEquals(0)
        compose.onNodeWithText(strIn(selected, R.string.details_copy)).performClick()
        compose.runOnIdle {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(text, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }


    // ---- 2.3 / 3.x helpers ----

    private fun SemanticsNodeInteraction.layout(): TextLayoutResult {
        val out = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(out)
        return out.first()
    }

    private fun assertParagraph(node: SemanticsNodeInteraction, rtl: Boolean) = assertEquals(
        "paragraph direction", if (rtl) ResolvedTextDirection.Rtl else ResolvedTextDirection.Ltr,
        node.layout().getParagraphDirection(0)
    )

    private val combos = listOf(
        AppLanguage.ENGLISH to AppLanguage.ENGLISH, AppLanguage.ENGLISH to AppLanguage.ARABIC,
        AppLanguage.ARABIC to AppLanguage.ENGLISH, AppLanguage.ARABIC to AppLanguage.ARABIC
    )

    // ---- 2.3 user-written text and fallback titles keep their own direction inside the scope ----

    @Test fun userTextKeepsOwnDirectionUnderArabicScopeInEnglishApp() = assertUserText(AppLanguage.ENGLISH, AppLanguage.ARABIC)
    @Test fun userTextKeepsOwnDirectionUnderEnglishScopeInArabicApp() = assertUserText(AppLanguage.ARABIC, AppLanguage.ENGLISH)

    private fun assertUserText(app: AppLanguage, selected: AppLanguage) {
        launchSelected(app, selected, reel(creator = if (selected == AppLanguage.ARABIC) "Creator Channel" else "قناة عربية", notes = notes()))
        compose.onNodeWithText(arabicNote, useUnmergedTree = true).performScrollTo()
        assertParagraph(unmerged(arabicNote), rtl = true)
        compose.onNodeWithText(englishNote, useUnmergedTree = true).performScrollTo()
        assertParagraph(unmerged(englishNote), rtl = false)
        val channel = if (selected == AppLanguage.ARABIC) "Creator Channel" else "قناة عربية"
        assertParagraph(unmerged(channel), rtl = selected != AppLanguage.ARABIC)
        // The note actions around the text follow the scope, not the note's own direction.
        assertEquals(selected == AppLanguage.ARABIC, compose.onAllNodesWithTag("note_copy")[0].left() > rootWidth() / 2)
    }

    @Test fun blankAiTitleFallbackKeepsOwnDirectionUnderArabicScope() {
        launch(reel(arabic = ar.copy(title = null), sourceTitle = "Source video title"), AppLanguage.ENGLISH)
        waitForText(en.explanation)
        option(AppLanguage.ARABIC).performClick()
        waitForText("Source video title")
        assertParagraph(unmerged("Source video title"), rtl = false)
    }

    // ---- 3.1 matrix A: bilingual reel, all four combinations, both themes ----

    @Test fun matrixAEnEnLight() = assertMatrixA(AppLanguage.ENGLISH, AppLanguage.ENGLISH, ThemeMode.LIGHT)
    @Test fun matrixAEnArLight() = assertMatrixA(AppLanguage.ENGLISH, AppLanguage.ARABIC, ThemeMode.LIGHT)
    @Test fun matrixAArEnLight() = assertMatrixA(AppLanguage.ARABIC, AppLanguage.ENGLISH, ThemeMode.LIGHT)
    @Test fun matrixAArArLight() = assertMatrixA(AppLanguage.ARABIC, AppLanguage.ARABIC, ThemeMode.LIGHT)
    @Test fun matrixAEnEnDark() = assertMatrixA(AppLanguage.ENGLISH, AppLanguage.ENGLISH, ThemeMode.DARK)
    @Test fun matrixAEnArDark() = assertMatrixA(AppLanguage.ENGLISH, AppLanguage.ARABIC, ThemeMode.DARK)
    @Test fun matrixAArEnDark() = assertMatrixA(AppLanguage.ARABIC, AppLanguage.ENGLISH, ThemeMode.DARK)
    @Test fun matrixAArArDark() = assertMatrixA(AppLanguage.ARABIC, AppLanguage.ARABIC, ThemeMode.DARK)

    private fun assertMatrixA(app: AppLanguage, selected: AppLanguage, theme: ThemeMode) {
        assertCoreScope(app, selected, theme)
        val scopeRtl = selected == AppLanguage.ARABIC
        // Metadata row follows the scope; switcher order follows the app language; selected state follows the selection.
        assertEquals("metadata order", scopeRtl, unmerged("Creator").left() > unmerged("YOUTUBE").left())
        val arabicLeft = option(AppLanguage.ARABIC).getBoundsInRoot().left.value
        val englishLeft = option(AppLanguage.ENGLISH).getBoundsInRoot().left.value
        assertEquals("Arabic option side", app == AppLanguage.ENGLISH, arabicLeft < englishLeft)
        option(selected).assertIsSelected()
        option(other(selected)).assertIsNotSelected()
        // AI content direction.
        assertParagraph(unmerged(contentOf(selected).explanation), rtl = scopeRtl)
    }

    // ---- 3.2 matrix B (single-language) and C (loading/error) ----

    @Test fun matrixBArabicOnlyEnglishApp() = assertSingleLanguage(AppLanguage.ENGLISH, AppLanguage.ARABIC, ThemeMode.LIGHT)
    @Test fun matrixBEnglishOnlyArabicApp() = assertSingleLanguage(AppLanguage.ARABIC, AppLanguage.ENGLISH, ThemeMode.LIGHT)
    @Test fun matrixBEnglishOnlyEnglishApp() = assertSingleLanguage(AppLanguage.ENGLISH, AppLanguage.ENGLISH, ThemeMode.LIGHT)
    @Test fun matrixBArabicOnlyArabicApp() = assertSingleLanguage(AppLanguage.ARABIC, AppLanguage.ARABIC, ThemeMode.LIGHT)
    @Test fun matrixBArabicOnlyEnglishAppDark() = assertSingleLanguage(AppLanguage.ENGLISH, AppLanguage.ARABIC, ThemeMode.DARK)
    @Test fun matrixBEnglishOnlyArabicAppDark() = assertSingleLanguage(AppLanguage.ARABIC, AppLanguage.ENGLISH, ThemeMode.DARK)

    private fun assertSingleLanguage(app: AppLanguage, reelLanguage: AppLanguage, theme: ThemeMode) {
        val single = if (reelLanguage == AppLanguage.ARABIC) reel(english = null, notes = notes()) else reel(arabic = null, notes = notes())
        launch(single, app, theme)
        waitForText(contentOf(reelLanguage).explanation)
        val appRtl = app == AppLanguage.ARABIC
        compose.onAllNodes(isSelectable()).assertCountEquals(0)
        listOf(R.string.processing_parity_explanation, R.string.notes_title, R.string.notes_add).forEach { id ->
            compose.onAllNodesWithText(strIn(app, id)).fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
            if (reelLanguage != app) compose.onAllNodesWithText(strIn(reelLanguage, id)).assertCountEquals(0)
        }
        assertEquals("notes order", appRtl,
            unmerged(strIn(app, R.string.notes_title)).left() > unmerged(strIn(app, R.string.notes_add)).left())
        assertParagraph(unmerged(contentOf(reelLanguage).explanation), rtl = reelLanguage == AppLanguage.ARABIC)
        // Copy menu follows the app language for a single-language reel, the clipboard keeps the content.
        val text = contentOf(reelLanguage).explanation
        compose.onNodeWithText(text).performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithText(strIn(app, R.string.details_copy)).assertExists()
        compose.onNodeWithText(strIn(app, R.string.details_copy)).performClick()
        compose.runOnIdle {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(text, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }

    @Test fun errorStateEnglishAppLight() = assertErrorState(AppLanguage.ENGLISH, ThemeMode.LIGHT)
    @Test fun errorStateArabicAppLight() = assertErrorState(AppLanguage.ARABIC, ThemeMode.LIGHT)
    @Test fun errorStateEnglishAppDark() = assertErrorState(AppLanguage.ENGLISH, ThemeMode.DARK)
    @Test fun errorStateArabicAppDark() = assertErrorState(AppLanguage.ARABIC, ThemeMode.DARK)

    private fun assertErrorState(app: AppLanguage, theme: ThemeMode) {
        launch(reel(), app, theme, failLoad = true)
        val message = strIn(app, R.string.library_details_unavailable)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(strIn(app, R.string.processing_parity_video_details)).assertExists()
        assertEquals(app == AppLanguage.ARABIC,
            compose.onNodeWithContentDescription(strIn(app, R.string.back)).left() > rootWidth() / 2)
        compose.onAllNodesWithText(strIn(other(app), R.string.library_details_unavailable)).assertCountEquals(0)
    }

    // ---- 3.3 copy and messages ----

    @Test fun noteCopyPutsNoteTextOnClipboardAndLabelsFollowScope() {
        launchSelected(AppLanguage.ENGLISH, AppLanguage.ARABIC)
        assertTrue(compose.onAllNodesWithContentDescription(strIn(AppLanguage.ARABIC, R.string.notes_copy)).fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodesWithText(strIn(AppLanguage.ENGLISH, R.string.notes_copy)).assertCountEquals(0)
        compose.onAllNodesWithTag("note_copy")[0].performScrollTo().performClick()
        compose.runOnIdle {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(arabicNote, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }

    @Test fun longPressLabelFollowsScopeEnglishAppArabic() = assertLongPressLabel(AppLanguage.ENGLISH, AppLanguage.ARABIC)
    @Test fun longPressLabelFollowsScopeArabicAppEnglish() = assertLongPressLabel(AppLanguage.ARABIC, AppLanguage.ENGLISH)

    private fun assertLongPressLabel(app: AppLanguage, selected: AppLanguage) {
        launchSelected(app, selected)
        val node = compose.onNode(hasText(contentOf(selected).explanation))
        node.performScrollTo()
        assertEquals(strIn(selected, R.string.details_long_press_to_copy),
            node.fetchSemanticsNode().config[SemanticsActions.OnLongClick].label)
    }

    // ---- switcher keeps its position and app language ----

    @Test fun switcherOptionsKeepBoundsAfterSelectionEnglishApp() = assertStableBounds(AppLanguage.ENGLISH)
    @Test fun switcherOptionsKeepBoundsAfterSelectionArabicApp() = assertStableBounds(AppLanguage.ARABIC)

    private fun assertStableBounds(app: AppLanguage) {
        launch(reel(notes = notes()), app)
        waitForText(contentOf(app).explanation)
        val before = AppLanguage.entries.associateWith { option(it).getBoundsInRoot().left.value }
        val tapped = other(app)
        option(tapped).performClick()
        waitForText(contentOf(tapped).explanation)
        compose.waitForIdle()
        AppLanguage.entries.forEach {
            assertEquals("$it option left after selecting $tapped in $app app", before.getValue(it),
                option(it).getBoundsInRoot().left.value, 0.5f)
        }
        option(tapped).assertIsSelected()
    }

    // ---- 3.4 accessibility ----

    @Test fun accessibilityLabelsFollowScopeBelowHeaderAndAppInHeader() {
        launchSelected(AppLanguage.ENGLISH, AppLanguage.ARABIC)
        compose.onNodeWithContentDescription(strIn(AppLanguage.ENGLISH, R.string.back)).assertExists()
        compose.onNodeWithContentDescription(strIn(AppLanguage.ENGLISH, R.string.processing_parity_share_reel)).assertExists()
        compose.onNodeWithContentDescription(strIn(AppLanguage.ENGLISH, R.string.details_content_language)).assertExists()
        compose.onAllNodesWithTag("note_delete")[0].performScrollTo()
        assertTrue(compose.onAllNodesWithContentDescription(strIn(AppLanguage.ARABIC, R.string.notes_delete), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodesWithText(strIn(AppLanguage.ENGLISH, R.string.notes_delete)).assertCountEquals(0)
    }

    @Test fun accessibilityLabelsFollowScopeArabicAppEnglish() {
        launchSelected(AppLanguage.ARABIC, AppLanguage.ENGLISH)
        compose.onNodeWithContentDescription(strIn(AppLanguage.ARABIC, R.string.back)).assertExists()
        compose.onNodeWithContentDescription(strIn(AppLanguage.ARABIC, R.string.details_content_language)).assertExists()
        option(AppLanguage.ENGLISH).assertIsSelected()
        option(AppLanguage.ARABIC).assertIsNotSelected()
    }

    // ---- 3.5 restoration, isolation ----

    @Test fun selectionAndScopeSurviveSavedStateRestoration() {
        val restoration = StateRestorationTester(compose)
        launch(reel(notes = notes()), AppLanguage.ENGLISH, restoration = restoration)
        waitForText(en.explanation)
        option(AppLanguage.ARABIC).performClick()
        waitForText(ar.explanation)
        restoration.emulateSavedInstanceStateRestore()
        waitForText(ar.explanation)
        option(AppLanguage.ARABIC).assertIsSelected()
        compose.onAllNodesWithText(strIn(AppLanguage.ARABIC, R.string.notes_title)).fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
        compose.onAllNodesWithText(strIn(AppLanguage.ENGLISH, R.string.notes_title)).assertCountEquals(0)
        assertTrue(unmerged(strIn(AppLanguage.ARABIC, R.string.notes_title)).left() >
            unmerged(strIn(AppLanguage.ARABIC, R.string.notes_add)).left())
        compose.onNodeWithContentDescription(strIn(AppLanguage.ENGLISH, R.string.back)).assertExists()
    }

    @Test fun switchingMakesNoRepositoryCallAndKeepsAppLanguage() {
        launch(reel(), AppLanguage.ENGLISH)
        waitForText(en.explanation)
        val before = repository.loadCount
        option(AppLanguage.ARABIC).performClick()
        waitForText(ar.explanation)
        option(AppLanguage.ENGLISH).performClick()
        waitForText(en.explanation)
        compose.runOnIdle {
            assertEquals(before, repository.loadCount)
            assertEquals("en", context.resources.configuration.locales[0].language)
        }
    }

    private companion object {
        const val REEL = "00000000-0000-4000-8000-00000000000b"
        const val AR_LABEL = "العربية"
        const val EN_LABEL = "English"
    }
}

/** Hand-written fake; no network or storage. */
internal class ScopeFakeRepository(private val reel: Reel, private val failLoad: Boolean = false) : LibraryDetailsRepository {
    var loadCount = 0
    override val mirrorsRemote = false
    override suspend fun localSnapshot(): LocalLibrarySnapshot? = null
    override suspend fun clearLocal() = Unit
    override suspend fun synchronizeLocal(): DataResult<LocalLibrarySnapshot> =
        DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE)
    override suspend fun loadReel(id: String): DataResult<Reel> {
        loadCount++
        return if (failLoad) DataResult.Failure(DataFailure.NOT_FOUND) else DataResult.Success(reel)
    }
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

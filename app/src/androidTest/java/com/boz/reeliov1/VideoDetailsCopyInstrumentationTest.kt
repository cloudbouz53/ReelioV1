package com.boz.reeliov1

import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.espresso.Espresso
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.ui.screens.VideoDetailsScreen
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class VideoDetailsCopyInstrumentationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun copyEnglishSections() = verifyCopy(AppLanguage.ENGLISH)
    @Test fun copyArabicSections() = verifyCopy(AppLanguage.ARABIC)

    private fun verifyCopy(language: AppLanguage) {
        val en = LanguageResult("Complete English explanation", "Complete English summary", listOf("First point", "Second point"))
        val ar = LanguageResult("الشرح العربي الكامل", "الملخص العربي الكامل", listOf("النقطة الأولى", "النقطة الثانية"))
        val result = if (language == AppLanguage.ARABIC) ar else en
        val reel = Reel(
            id = "00000000-0000-4000-8000-000000000001",
            identity = ReelIdentity(Platform.YOUTUBE, "test", "YOUTUBE:test",
                originalUrl = "https://youtu.be/test", canonicalUrl = "https://youtu.be/test"),
            metadata = ReelMetadata(title = "Copy test"),
            transcript = Transcript("Transcript"),
            processing = ReelProcessing(status = ProcessingStatus.COMPLETED,
                completedAt = "2026-10-29T00:00:00Z", ar = ar, en = en),
            revision = 1, createdAt = "2026-10-29T00:00:00Z", updatedAt = "2026-10-29T00:00:00Z"
        )
        val vm = LibraryViewModel(InMemoryLibraryRepository(LocalLibrarySnapshot(reels = listOf(reel))))
        lateinit var context: Context
        compose.setContent {
            val config = Configuration(LocalConfiguration.current).apply {
                setLocale(Locale.forLanguageTag(if (language == AppLanguage.ARABIC) "ar" else "en"))
            }
            context = LocalContext.current.createConfigurationContext(config)
            CompositionLocalProvider(LocalConfiguration provides config, LocalContext provides context) {
                ReelioTheme(themeMode = ThemeMode.LIGHT, language = language) {
                    VideoDetailsScreen(reel.id, vm, language, onBackClick = {})
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(result.explanation).fetchSemanticsNodes().isNotEmpty()
        }
        // R05: Video Details exposes no permanent Reel-delete action. Note rows (absent here)
        // remain the only deletable content on this screen.
        listOf("Delete", "حذف").forEach { label ->
            compose.onAllNodes(hasContentDescription(label, substring = true)).assertCountEquals(0)
            compose.onAllNodes(hasText(label, substring = true)).assertCountEquals(0)
        }
        val copyLabel = if (language == AppLanguage.ARABIC) "نسخ" else "Copy"
        val explanation = compose.onNodeWithText(result.explanation).performScrollTo()
        explanation.performClick()
        compose.onNodeWithText(copyLabel).assertDoesNotExist()
        explanation.performTouchInput { longClick() }
        compose.onNodeWithText(copyLabel).assertIsDisplayed()
        Espresso.pressBack()
        compose.onNodeWithText(copyLabel).assertDoesNotExist()

        fun copyAndCheck(nodeText: String, expected: String) {
            compose.onNodeWithText(nodeText, substring = true).performScrollTo()
                .performTouchInput { longClick() }
            compose.onNodeWithText(copyLabel).assertIsDisplayed().performClick()
            compose.onNodeWithText(copyLabel).assertDoesNotExist()
            compose.runOnIdle {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            }
        }
        copyAndCheck(result.explanation, result.explanation)
        copyAndCheck(result.summary, result.summary)
        copyAndCheck(result.keyPoints.first(), result.keyPoints.joinToString("\n") { "• $it" })
    }
}

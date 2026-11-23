package com.boz.reeliov1

import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.library.LibraryViewModel
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelIdentity
import com.boz.reeliov1.data.library.ReelMetadata
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.ui.screens.CONTENT_LANGUAGE_INDICATOR_TAG
import com.boz.reeliov1.ui.screens.VideoDetailsScreen
import com.boz.reeliov1.ui.theme.ReelioTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test

private const val MOTION_REEL = "00000000-0000-4000-8000-0000000000c1"
private const val ARABIC_EXPLANATION = "الشرح العربي للمقطع"
private const val ENGLISH_EXPLANATION = "English explanation body"
private const val SETTLE_MS = 250L
private const val POSITION_TOLERANCE_DP = 0.5f

private fun motionReel() = Reel(
    id = MOTION_REEL,
    identity = ReelIdentity(Platform.YOUTUBE, MOTION_REEL, "YOUTUBE:$MOTION_REEL",
        originalUrl = "https://youtu.be/$MOTION_REEL", canonicalUrl = "https://youtu.be/$MOTION_REEL"),
    metadata = ReelMetadata(title = "Source video title", creator = "Creator", durationMs = 61_000),
    processing = ReelProcessing(status = ProcessingStatus.COMPLETED, completedAt = "2026-10-29T00:00:00Z",
        ar = LanguageResult(explanation = ARABIC_EXPLANATION, summary = "الملخص", keyPoints = listOf("نقطة"),
            tags = listOf("وسم"), title = "العنوان"),
        en = LanguageResult(explanation = ENGLISH_EXPLANATION, summary = "Summary", keyPoints = listOf("Point"),
            tags = listOf("tag"), title = "English AI title")),
    revision = 1, createdAt = "2026-10-29T00:00:00Z", updatedAt = "2026-10-29T00:00:00Z"
)

private fun ComposeContentTestRule.showEnglishApp() {
    val vm = LibraryViewModel(ScopeFakeRepository(motionReel()))
    setContent {
        ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
            VideoDetailsScreen(MOTION_REEL, vm, AppLanguage.ENGLISH, onBackClick = {})
        }
    }
    waitUntil(5_000) { onAllNodesWithText(ENGLISH_EXPLANATION).fetchSemanticsNodes().isNotEmpty() }
}

private fun ComposeContentTestRule.option(label: String) = onNode(isSelectable() and hasText(label))
private fun ComposeContentTestRule.indicatorLeft() =
    onNodeWithTag(CONTENT_LANGUAGE_INDICATOR_TAG).getBoundsInRoot().left.value

/** Switcher motion (openspec change refine-content-language-switcher). Ripple absence is checked on a device. */
class VideoDetailsSwitcherMotionInstrumentationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun indicatorSettlesOnSelectedOptionWithinTwoHundredFiftyMs() {
        compose.showEnglishApp()
        compose.mainClock.autoAdvance = false
        val arabicLeft = compose.option("العربية").getBoundsInRoot().left.value
        val englishLeft = compose.option("English").getBoundsInRoot().left.value
        assertEquals("indicator starts on English", englishLeft, compose.indicatorLeft(), POSITION_TOLERANCE_DP)

        compose.option("العربية").performClick()
        compose.mainClock.advanceTimeBy(SETTLE_MS)
        assertEquals("indicator settles on Arabic", arabicLeft, compose.indicatorLeft(), POSITION_TOLERANCE_DP)
    }

    @Test fun contentSwapsOnTheClickFrameWhileIndicatorStillMoves() {
        compose.showEnglishApp()
        compose.mainClock.autoAdvance = false
        compose.option("العربية").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.onAllNodesWithText(ARABIC_EXPLANATION).assertCountAtLeastOne()
        assertNotEquals("indicator is still travelling", compose.option("العربية").getBoundsInRoot().left.value,
            compose.indicatorLeft(), POSITION_TOLERANCE_DP)
    }
}

/** With the system animation scale at 0 the indicator lands immediately. */
class VideoDetailsSwitcherReducedMotionInstrumentationTest {
    @get:Rule val compose = createComposeRule(effectContext = object : MotionDurationScale {
        override val scaleFactor = 0f
    })

    @Test fun indicatorJumpsToSelectionWhenAnimationsAreOff() {
        compose.showEnglishApp()
        compose.mainClock.autoAdvance = false
        val arabicLeft = compose.option("العربية").getBoundsInRoot().left.value

        compose.option("العربية").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(arabicLeft, compose.indicatorLeft(), POSITION_TOLERANCE_DP)
    }
}

private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.assertCountAtLeastOne() {
    check(fetchSemanticsNodes().isNotEmpty()) { "expected the node to be displayed on the click frame" }
}

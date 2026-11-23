package com.boz.reeliov1

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.ui.components.ReelioRadioChoiceCard
import com.boz.reeliov1.ui.theme.ReelioTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class LanguageCardGeometryTest {
    @get:Rule val compose = createComposeRule()

    @Test fun languageCardsKeepGeometryAndArabicFits() {
        val language = mutableStateOf(AppLanguage.ENGLISH)
        compose.setContent {
            ReelioTheme(language = language.value) {
                Column(Modifier.width(320.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
                    listOf(
                        Triple("EN", R.string.language_en_title, R.string.language_en_subtitle),
                        Triple("AR", R.string.language_ar_title, R.string.language_ar_subtitle)
                    ).forEach { (code, title, subtitle) ->
                        ReelioRadioChoiceCard(
                            title = stringResource(title), subtitle = stringResource(subtitle),
                            selected = (code == "AR") == (language.value == AppLanguage.ARABIC),
                            onClick = {}, textTile = code, modifier = Modifier.testTag(code)
                        )
                    }
                }
            }
        }
        fun bounds() = listOf("EN", "AR").map {
            compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot
        }
        fun assertTextFits() {
            compose.onAllNodes(hasText("", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().forEach { node ->
                    val layouts = mutableListOf<TextLayoutResult>()
                    node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                    layouts.forEach {
                        assertTrue("Text overflow: ${it.layoutInput.text}, size=${it.size}, height=${it.multiParagraph.height}, width=${it.multiParagraph.width}",
                            it.lineCount == 1 && it.multiParagraph.height <= it.size.height + 1 &&
                                (0 until it.lineCount).all { line -> it.getLineRight(line) - it.getLineLeft(line) <= it.size.width + 1 })
                    }
                }
        }
        val ltr = bounds()
        compose.onNodeWithTag("EN").assertHeightIsEqualTo(94.dp)
        assertEquals(ltr[0].size, ltr[1].size)
        assertTextFits()
        compose.runOnIdle { language.value = AppLanguage.ARABIC }
        val rtl = bounds()
        assertEquals(ltr, rtl)
        assertTextFits()
        val title = compose.onNodeWithText("English", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val tile = compose.onNodeWithText("EN", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("RTL places the tile to the right of the title", tile.left > title.right)
    }
}

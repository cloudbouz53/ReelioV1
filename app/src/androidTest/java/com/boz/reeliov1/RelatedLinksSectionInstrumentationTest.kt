package com.boz.reeliov1

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.ui.components.RelatedLinksSection
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RelatedLinksSectionInstrumentationTest {
    @get:Rule val compose = createComposeRule()

    private fun link(id: String, url: String, origin: LinkOrigin = LinkOrigin.USER, kind: LinkKind = LinkKind.WEBSITE) =
        RelatedLink(id, url, kind, origin, 1L)

    private class Harness(initial: RelatedLinks) {
        var links by mutableStateOf(initial)
        var language by mutableStateOf(AppLanguage.ENGLISH)
        var clipboardReads = 0
        var clipboard: String? = null
        val added = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val opened = mutableListOf<String>()
        var openResult = true
        var addResult: ((String) -> LinkEditResult)? = null
    }

    private fun show(h: Harness) {
        compose.setContent {
            val config = Configuration(LocalConfiguration.current).apply { setLocale(Locale.forLanguageTag(h.language.code)) }
            val context = LocalContext.current.createConfigurationContext(config)
            CompositionLocalProvider(
                LocalConfiguration provides config, LocalContext provides context,
                LocalLayoutDirection provides if (h.language == AppLanguage.ARABIC) LayoutDirection.Rtl else LayoutDirection.Ltr
            ) {
                ReelioTheme(themeMode = ThemeMode.LIGHT, language = h.language) {
                    RelatedLinksSection(
                        links = h.links, isSaving = false,
                        onAdd = { raw, done ->
                            h.added += raw
                            val result = h.addResult?.invoke(raw) ?: run {
                                val outcome = h.links.add(link("new${h.added.size}", RelatedLinkUrl.parse(raw)?.value ?: raw))
                                when (outcome) {
                                    is AddLinkOutcome.Added -> LinkEditResult.Done(outcome.links).also { h.links = outcome.links }
                                    is AddLinkOutcome.Rejected -> LinkEditResult.Rejected(outcome.failure)
                                }
                            }
                            done(result)
                        },
                        onDelete = { id, done ->
                            h.deleted += id; h.links = h.links.remove(id); done(LinkEditResult.Done(h.links))
                        },
                        readClipboard = { h.clipboardReads++; h.clipboard },
                        onOpen = { url -> h.opened += url; h.openResult }
                    )
                }
            }
        }
    }

    @Test fun listsLinksInOrderWithHostUrlAndOnlyDetectedOnesLabeled() {
        val h = Harness(RelatedLinks(LinkDetection.DONE, listOf(
            link("a", "https://github.com/acme/widget", LinkOrigin.DETECTED, LinkKind.GITHUB),
            link("b", "https://widget.dev/docs"))))
        show(h)
        compose.onNodeWithTag("related_link_a").assertIsDisplayed()
        compose.onNodeWithTag("related_link_b").assertIsDisplayed()
        compose.onNodeWithText("github.com").assertExists()
        compose.onNodeWithText("https://widget.dev/docs").assertExists()
        compose.onAllNodesWithText("Found in video").assertCountEquals(1)
        compose.onNode(hasText("Found in video") and hasAnyAncestor(hasTestTag("related_link_a")), useUnmergedTree = true).assertExists()
        val a = compose.onNodeWithTag("related_link_a").getBoundsInRoot()
        val b = compose.onNodeWithTag("related_link_b").getBoundsInRoot()
        assertTrue(a.top < b.top)
    }

    @Test fun emptyStatesDifferAndBothOfferPaste() {
        val analyzed = Harness(RelatedLinks(LinkDetection.DONE))
        show(analyzed)
        compose.onNodeWithText("No related links were found in this video").assertExists()
        compose.onNodeWithTag("related_links_paste").assertExists()
        compose.onNodeWithText("No links yet. Paste one to add it.").assertDoesNotExist()
    }

    @Test fun notAnalyzedEmptyStateAndPaste() {
        show(Harness(RelatedLinks(LinkDetection.NOT_RUN)))
        compose.onNodeWithText("No links yet. Paste one to add it.").assertExists()
        compose.onNodeWithText("No related links were found in this video").assertDoesNotExist()
        compose.onNodeWithTag("related_links_paste").assertExists()
    }

    @Test fun clipboardIsReadOnlyWhenPasteIsTapped() {
        val h = Harness(RelatedLinks()).apply { clipboard = "https://widget.dev/docs" }
        show(h)
        compose.waitForIdle()
        assertEquals(0, h.clipboardReads)
        compose.onNodeWithTag("related_links_paste").performClick()
        assertEquals(1, h.clipboardReads)
        assertEquals(listOf("https://widget.dev/docs"), h.added)
        compose.onNodeWithText("widget.dev").assertExists()
    }

    @Test fun pasteWithoutAValidLinkShowsAMessageAndSavesNothing() {
        val h = Harness(RelatedLinks()).apply { clipboard = "hello there" }
        show(h)
        compose.onNodeWithTag("related_links_paste").performClick()
        compose.onNodeWithText("The clipboard does not contain a valid link").assertExists()
        assertTrue(h.links.items.isEmpty())
        h.clipboard = null
        compose.onNodeWithTag("related_links_paste").performClick()
        compose.onNodeWithText("The clipboard does not contain a valid link").assertExists()
    }

    @Test fun duplicateAndLimitMessages() {
        val h = Harness(RelatedLinks(LinkDetection.DONE, listOf(link("a", "https://widget.dev")))).apply { clipboard = "https://Widget.dev/" }
        show(h)
        compose.onNodeWithTag("related_links_paste").performClick()
        compose.onNodeWithText("This link is already saved").assertExists()
        assertEquals(1, h.links.items.size)
        h.addResult = { LinkEditResult.Rejected(LinkFailure.LIMIT_REACHED) }
        h.clipboard = "https://other.dev"
        compose.onNodeWithTag("related_links_paste").performClick()
        compose.onNodeWithText("The link limit is reached (20)").assertExists()
    }

    @Test fun failedSaveShowsAMessage() {
        val h = Harness(RelatedLinks()).apply { clipboard = "https://widget.dev"; addResult = { LinkEditResult.Failed(DataFailure.PERSISTENCE) } }
        show(h)
        compose.onNodeWithTag("related_links_paste").performClick()
        compose.onNodeWithText("The change was not saved").assertExists()
    }

    @Test fun tappingARowOpensItAndAFailureShowsAMessage() {
        val h = Harness(RelatedLinks(LinkDetection.DONE, listOf(link("a", "https://widget.dev"))))
        show(h)
        compose.onNodeWithTag("related_link_a").performClick()
        assertEquals(listOf("https://widget.dev"), h.opened)
        compose.onNodeWithText("This link could not be opened").assertDoesNotExist()
        h.openResult = false
        compose.onNodeWithTag("related_link_a").performClick()
        compose.onNodeWithText("This link could not be opened").assertExists()
    }

    @Test fun copyPutsTheFullUrlOnTheClipboard() {
        val h = Harness(RelatedLinks(LinkDetection.DONE, listOf(link("a", "https://widget.dev/docs?x=1"))))
        show(h)
        compose.onNodeWithTag("related_link_a_more").performClick()
        compose.onNodeWithText("Copy link").performClick()
        compose.onNodeWithText("Link copied").assertExists()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var text: String? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        }
        assertEquals("https://widget.dev/docs?x=1", text)
    }

    @Test fun deleteAsksForConfirmationAndCancelKeepsTheLink() {
        val h = Harness(RelatedLinks(LinkDetection.DONE, listOf(link("a", "https://widget.dev"))))
        show(h)
        compose.onNodeWithTag("related_link_a_more").performClick()
        compose.onNodeWithText("Delete link").performClick()
        compose.onNodeWithText("Delete this link?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("related_link_a").assertExists()
        assertTrue(h.deleted.isEmpty())
        compose.onNodeWithTag("related_link_a_more").performClick()
        compose.onNodeWithText("Delete link").performClick()
        compose.onAllNodesWithText("Delete link")[0].performClick() // the confirm button of the dialog
        compose.waitForIdle()
        assertEquals(listOf("a"), h.deleted)
        compose.onNodeWithTag("related_link_a").assertDoesNotExist()
    }

    @Test fun arabicScopeUsesArabicLabelsAndKeepsUrlsLeftToRight() {
        val h = Harness(RelatedLinks(LinkDetection.DONE, listOf(link("a", "https://a.dev", LinkOrigin.DETECTED))))
        h.language = AppLanguage.ARABIC
        show(h)
        compose.onNodeWithText("روابط ذات صلة").assertExists()
        compose.onNodeWithText("وُجد في الفيديو").assertExists()
        val row = compose.onNodeWithTag("related_link_a").getBoundsInRoot()
        val url = compose.onNodeWithText("https://a.dev", useUnmergedTree = true).getBoundsInRoot()
        // Left-to-right text hugs the left edge even inside a right-to-left screen.
        assertTrue("url must sit at the left: row=$row url=$url", (url.left - row.left) < (row.right - url.right))
    }

    @Test fun labelsFollowTheScopeAfterAContentSwitchWhileLinksStay() {
        val h = Harness(RelatedLinks(LinkDetection.DONE, listOf(link("a", "https://a.dev"), link("b", "https://b.dev"))))
        show(h)
        compose.onNodeWithText("RELATED LINKS").assertExists()
        h.language = AppLanguage.ARABIC
        compose.waitForIdle()
        compose.onNodeWithText("روابط ذات صلة").assertExists()
        compose.onNodeWithTag("related_link_a").assertExists()
        compose.onNodeWithTag("related_link_b").assertExists()
        val a = compose.onNodeWithTag("related_link_a").getBoundsInRoot()
        val b = compose.onNodeWithTag("related_link_b").getBoundsInRoot()
        assertTrue(a.top < b.top)
    }

    @Test fun rowExposesHostAndLabeledActionsForAssistiveTechnology() {
        val h = Harness(RelatedLinks(LinkDetection.DONE, listOf(link("a", "https://github.com/acme/widget", kind = LinkKind.GITHUB))))
        show(h)
        val node = compose.onNodeWithTag("related_link_a").fetchSemanticsNode()
        val description = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
        assertTrue(description.orEmpty(), description.orEmpty().contains("github.com"))
        val labels = node.config.getOrNull(SemanticsActions.CustomActions)?.map { it.label }.orEmpty()
        assertEquals(listOf("Open link", "Copy link", "Delete link"), labels)
        compose.onNodeWithTag("related_link_a_more").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        compose.onNodeWithTag("related_links_paste").assertHeightIsAtLeast(48.dp)
    }
}

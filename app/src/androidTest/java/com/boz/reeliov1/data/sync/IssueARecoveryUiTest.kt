package com.boz.reeliov1.data.sync

import android.content.res.Configuration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.SettingsUiState
import com.boz.reeliov1.navigation.ReelioDestinations
import com.boz.reeliov1.ui.screens.RecoveryScreen
import com.boz.reeliov1.ui.screens.SettingsScreen
import com.boz.reeliov1.ui.screens.TAG_SAVE_AS_NEW
import com.boz.reeliov1.ui.screens.TAG_SEPARATE_COPY
import com.boz.reeliov1.ui.screens.TAG_STATUS
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * T12 — the recovery surface renders only durable state and refuses to make a second action for
 * one review. Compose tests use fixed DTOs; the ViewModel tests use the real ViewModel with an
 * injected capability, because the production capability needs an admitted emulator session.
 */
@RunWith(AndroidJUnit4::class)
class IssueARecoveryUiTest {
    @get:Rule val compose = createComposeRule()

    private val reelId = "6f1c1f7e-0000-4000-8000-000000000501"
    private val actionId = "6f1c1f7e-0000-4000-8000-000000000502"

    @Test
    fun settingsRecoveryEntryOpensDurableConflict() {
        var destination: String? = null
        compose.setContent {
            SettingsScreen(SettingsUiState(), onNavigate = { destination = it }, recoveryAvailable = true, recoveryCount = 1)
        }
        compose.onNodeWithText("Recovery (1)").performClick()
        assertEquals(ReelioDestinations.RECOVERY, destination)
    }

    @Test
    fun reviewRowOpensDurableReview() {
        var opened: String? = null
        compose.setContent {
            RecoveryScreen(
                state = RecoveryUiState(
                    available = true, loading = false, total = 1,
                    items = listOf(item())
                ),
                onBackClick = {}, onRefresh = {}, onOpen = { opened = it },
                onSaveAsNew = {}, onSeparateCopy = {}, onDismissReview = {}
            )
        }
        compose.onNodeWithText("A conflicted reel").performClick()
        assertEquals(reelId, opened)
    }

    @Test
    fun recreatedScreenReusesActionAndShowsPendingCopy() = runBlocking {
        val fake = FakeCapability()
        fake.nextReview = review()
        fake.nextAction = RecoveryAction(actionId, "review-1", reelId, "target-1", "LOCAL_COMMITTED", null)
        val recreated = RecoveryViewModel(fake)
        recreated.open(reelId).join()
        assertEquals("a recreated screen reuses the durable action", actionId, recreated.state.value.actionId)

        val recreatedState = recreated.state.value.copy(selectedReview = fake.nextReview)
        compose.setContent {
            RecoveryScreen(
                state = recreatedState,
                onBackClick = {}, onRefresh = {}, onOpen = {}, onSaveAsNew = {}, onSeparateCopy = {}, onDismissReview = {}
            )
        }
        compose.onNodeWithTag(TAG_STATUS).assertIsDisplayed()
        compose.onNodeWithText("Saved on this device — awaiting sync").assertIsDisplayed()

        recreated.saveAsNew().join()
        assertEquals("the persisted action id is what the second tap uses", actionId, fake.lastSaveActionId)
        assertEquals("SAVED_PENDING_SYNC", recreated.state.value.actionStatus)
    }

    @Test
    fun arabicRtlKeepsActionsReadable() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale("ar")) }
        val arabic = context.createConfigurationContext(config)
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides arabic,
                LocalLayoutDirection provides LayoutDirection.Rtl
            ) {
                RecoveryScreen(
                    state = RecoveryUiState(
                        available = true, loading = false, total = 1, items = listOf(item()),
                        selectedReview = review()
                    ),
                    onBackClick = {}, onRefresh = {}, onOpen = {}, onSaveAsNew = {},
                    onSeparateCopy = {}, onDismissReview = {}
                )
            }
        }
        compose.onNodeWithTag(TAG_SAVE_AS_NEW).assertIsDisplayed()
        compose.onNodeWithTag(TAG_SEPARATE_COPY).assertIsDisplayed()
        compose.onNodeWithText("حفظ كنسخة جديدة").assertIsDisplayed()
    }

    @Test
    fun blockedMediaCannotShowRecovered() = runBlocking {
        val fake = FakeCapability()
        fake.nextReview = review()
        fake.saveResult = RecoveryResult.Blocked("CONTENT_NOT_ON_DEVICE")
        val viewModel = RecoveryViewModel(fake)
        viewModel.open(reelId).join()
        viewModel.saveAsNew().join()
        assertEquals("CONTENT_NOT_ON_DEVICE", viewModel.state.value.actionStatus)
        assertNotEquals("SAVED_PENDING_SYNC", viewModel.state.value.actionStatus)
        assertNotEquals("SYNCED", viewModel.state.value.actionStatus)
    }

    @Test
    fun accountSwitchRemovesPriorOwnersReview() = runBlocking {
        val fake = FakeCapability()
        fake.nextReview = review()
        fake.nextItems = listOf(item())
        val viewModel = RecoveryViewModel(fake)
        viewModel.refresh().join()
        viewModel.open(reelId).join()
        assertTrue(viewModel.state.value.items.isNotEmpty())

        fake.enabled = false
        viewModel.refresh().join()
        assertFalse(viewModel.state.value.available)
        assertTrue("prior-owner content must disappear", viewModel.state.value.items.isEmpty())
        assertNull(viewModel.state.value.selectedReview)
    }

    private fun item() = RecoveryListItem(
        reelId = reelId, title = "A conflicted reel", status = "OPEN",
        reasons = listOf("REMOTE_TOMBSTONE_BLOCKS_PUBLISH"),
        liveNotes = 1, deletedNotes = 1, deviceNotes = 0, sourcePresent = true, pendingSync = false
    )

    private fun review() = RecoveryReview(
        reviewId = "review-1", sourceReelId = reelId, status = "OPEN",
        reasons = listOf("REMOTE_TOMBSTONE_BLOCKS_PUBLISH"),
        digest = "a".repeat(64), sourceToken = "token", availabilityJson = "{}",
        title = "A conflicted reel",
        notes = listOf(
            RecoveryNotePreview("n1", "live body", deleted = false, origin = "ROOM"),
            RecoveryNotePreview("n2", "deleted body", deleted = true, origin = "ROOM")
        ),
        createdAtMs = 1_700_000_000_000L
    )

    private class FakeCapability(var enabled: Boolean = true) : RecoveryCapability {
        var nextItems: List<RecoveryListItem> = emptyList()
        var nextReview: RecoveryReview? = null
        var nextAction: RecoveryAction? = null
        var saveResult: RecoveryResult = RecoveryResult.Saved("action-1", "target-1", awaitingSync = true)
        var lastSaveActionId: String? = null

        override val available: Boolean get() = enabled
        override suspend fun list(after: RecoveryCursor?, limit: Int): RecoveryPage =
            RecoveryPage(nextItems, null, nextItems.size)
        override suspend fun review(reelId: String): RecoveryReview = requireNotNull(nextReview)
        override suspend fun reviewForCopy(reelId: String): RecoveryReview = requireNotNull(nextReview)
        override suspend fun saveAsNew(
            reviewId: String, expectedDigest: String, actionId: String, aliasPolicy: RecoveryAliasPolicy
        ): RecoveryResult {
            lastSaveActionId = actionId
            return saveResult
        }
        override suspend fun action(actionId: String): RecoveryAction? = nextAction
        override suspend fun actionForReview(reviewId: String): RecoveryAction? = nextAction
        override suspend fun compact(reviewId: String): CompactionOutcome =
            CompactionOutcome.Skipped(reviewId, "TEST")
        override suspend fun issueCount(): Int = nextItems.size
    }
}

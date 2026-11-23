package com.boz.reeliov1.ui.dialogs

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.theme.ReelioTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ClearDataDialogTest {
    @get:Rule val compose = createComposeRule()
    private val cancelLabel get() = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.cancel)
    private val word get() = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.data_clear_confirm_word)

    @Test fun confirmStaysDisabledUntilConfirmationWordIsTyped() {
        var confirmed = 0
        compose.setContent { ReelioTheme { ClearDataDialog(busy = false, onExportFirst = {}, onDismiss = {}, onConfirm = { confirmed++ }) } }
        compose.onNodeWithTag(CLEAR_CONFIRM_BUTTON_TAG).assertIsNotEnabled()
        compose.onNodeWithTag(CLEAR_CONFIRM_FIELD_TAG).performTextInput("nope")
        compose.onNodeWithTag(CLEAR_CONFIRM_BUTTON_TAG).assertIsNotEnabled()
        compose.onNodeWithTag(CLEAR_CONFIRM_FIELD_TAG).performTextInput("")
        assertEquals(0, confirmed)
    }

    @Test fun typingTheWordEnablesConfirm() {
        var confirmed = 0
        compose.setContent { ReelioTheme { ClearDataDialog(busy = false, onExportFirst = {}, onDismiss = {}, onConfirm = { confirmed++ }) } }
        compose.onNodeWithTag(CLEAR_CONFIRM_FIELD_TAG).performTextInput(word)
        compose.onNodeWithTag(CLEAR_CONFIRM_BUTTON_TAG).assertIsEnabled().performClick()
        assertEquals(1, confirmed)
    }

    @Test fun exportFirstIsOfferedAndBusyDisablesEverything() {
        var exports = 0
        compose.setContent { ReelioTheme { ClearDataDialog(busy = true, onExportFirst = { exports++ }, onDismiss = {}, onConfirm = {}) } }
        compose.onNodeWithTag(CLEAR_EXPORT_FIRST_TAG).assertIsNotEnabled()
        compose.onNodeWithTag(CLEAR_CONFIRM_BUTTON_TAG).assertIsNotEnabled()
        assertEquals(0, exports)
    }

    @Test fun exportFirstInvokesItsCallbackWhenIdle() {
        var exports = 0
        compose.setContent { ReelioTheme { ClearDataDialog(busy = false, onExportFirst = { exports++ }, onDismiss = {}, onConfirm = {}) } }
        compose.onNodeWithTag(CLEAR_EXPORT_FIRST_TAG).assertIsEnabled().performClick()
        assertEquals(1, exports)
    }

    @Test fun busyBlocksDismissFromBackAndKeepsCancelDisabled() {
        var dismissed = 0
        compose.setContent { ReelioTheme { ClearDataDialog(busy = true, onExportFirst = {}, onDismiss = { dismissed++ }, onConfirm = {}) } }
        compose.onNodeWithText(cancelLabel).assertIsNotEnabled()
        androidx.test.espresso.Espresso.pressBack()
        compose.waitForIdle()
        assertEquals(0, dismissed)
    }

    @Test fun cancelDismissesWhenIdle() {
        var dismissed = 0
        compose.setContent { ReelioTheme { ClearDataDialog(busy = false, onExportFirst = {}, onDismiss = { dismissed++ }, onConfirm = {}) } }
        compose.onNodeWithText(cancelLabel).performClick()
        assertEquals(1, dismissed)
    }
}

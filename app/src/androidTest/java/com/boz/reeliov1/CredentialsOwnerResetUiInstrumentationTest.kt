package com.boz.reeliov1

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.boz.reeliov1.data.*
import com.boz.reeliov1.ui.screens.CredentialsSecurityScreen
import com.boz.reeliov1.ui.theme.ReelioTheme
import org.junit.Rule
import org.junit.Test

class CredentialsOwnerResetUiInstrumentationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun typedUnsavedKeyIsClearedWhenTheAccountChanges() {
        var state by mutableStateOf(SettingsUiState(ownerUid = "A"))
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                CredentialsSecurityScreen(state, {}, {}, {}, {})
            }
        }
        compose.onNodeWithTag("openrouter_api_input").performTextInput("typed-but-unsaved")
        compose.onNodeWithTag("openrouter_api_input").assertTextContains("typed-but-unsaved")
        compose.runOnIdle { state = state.copy(ownerUid = "B", isOpenRouterVisible = true) }
        compose.waitForIdle()
        compose.onAllNodesWithText("typed-but-unsaved").assertCountEquals(0)
    }
}

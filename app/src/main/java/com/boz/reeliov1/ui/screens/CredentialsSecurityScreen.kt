package com.boz.reeliov1.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.SettingsUiState
import com.boz.reeliov1.ui.components.ReelioInfoCallout
import com.boz.reeliov1.ui.components.ReelioPasswordField
import com.boz.reeliov1.ui.components.ReelioPrimaryButton
import com.boz.reeliov1.ui.components.ReelioSectionLabel
import com.boz.reeliov1.ui.components.ReelioSecondaryButton
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun CredentialsSecurityScreen(
    state: SettingsUiState,
    onToggleVisibility: () -> Unit,
    onSaveKey: (openRouter: String) -> Unit,
    onClearKey: () -> Unit,
    onBackClick: () -> Unit
) {
    var openRouterKey by remember(state.ownerUid) { mutableStateOf("") }
    LaunchedEffect(state.isSavingCredential) {
        if (!state.isSavingCredential && !state.credentialStorageError) openRouterKey = ""
    }

    ReelioSettingsScaffold(
        title = stringResource(R.string.screen_credentials_title),
        onBackClick = onBackClick
    ) {
        // Page Heading and Description
        Column(modifier = Modifier.padding(top = 8.dp)) {
            Text(
                text = stringResource(R.string.credentials_heading),
                style = ReelioTheme.typography.standardPageHeading,
                color = ReelioTheme.colors.foreground
            )
            Text(
                text = stringResource(R.string.credentials_description),
                style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        // AI Services Section: one OpenRouter key serves transcription and generation.
        Column(verticalArrangement = Arrangement.spacedBy(13.dp)) {
            ReelioSectionLabel(text = stringResource(R.string.section_ai_services))

            ReelioPasswordField(
                value = openRouterKey,
                onValueChange = { openRouterKey = it },
                isVisible = state.isOpenRouterVisible,
                onToggleVisibility = onToggleVisibility,
                label = stringResource(R.string.openrouter_key_label),
                placeholder = stringResource(R.string.openrouter_key_placeholder),
                statusText = stringResource(if (state.credentialStorageError) R.string.credential_storage_unavailable else if (state.isOpenRouterConfigured) R.string.configured else R.string.not_configured),
                testTag = "openrouter_api_input"
            )
        }

        // Security Callout (Lock icon)
        ReelioInfoCallout(
            icon = ReelioIcons.Lock,
            text = stringResource(R.string.credentials_callout)
        )

        // A blank edit never removes a saved credential.
        ReelioPrimaryButton(
            text = stringResource(if (state.isSavingCredential) R.string.credential_saving else R.string.save_securely),
            enabled = !state.isSavingCredential && openRouterKey.isNotBlank(),
            onClick = {
                onSaveKey(openRouterKey)
            },
            minHeight = 55.dp
        )
        if (state.credentialStorageError) {
            Text(text = stringResource(R.string.error_credential_storage), color = ReelioTheme.colors.mutedForeground)
        }
        if (state.isOpenRouterConfigured) {
            ReelioSecondaryButton(
                text = stringResource(R.string.remove_openrouter_key),
                onClick = onClearKey,
                enabled = !state.isSavingCredential,
            )
        }
    }
}

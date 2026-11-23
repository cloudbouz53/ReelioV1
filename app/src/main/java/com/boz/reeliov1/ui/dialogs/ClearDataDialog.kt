package com.boz.reeliov1.ui.dialogs

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.components.ReelioSecondaryButton
import com.boz.reeliov1.ui.components.ReelioTextField
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

const val CLEAR_CONFIRM_FIELD_TAG = "clear-confirm-field"
const val CLEAR_CONFIRM_BUTTON_TAG = "clear-confirm-button"
const val CLEAR_EXPORT_FIRST_TAG = "clear-export-first"

/** The typed word must match exactly (after trimming); case is ignored so a keyboard's auto-capitalisation never blocks it. */
fun clearConfirmationMatches(typed: String, word: String) = typed.trim().equals(word.trim(), ignoreCase = true) && word.isNotBlank()

/**
 * Clear-data confirmation on the unified Data Management modal: offers an export first and keeps Clear
 * disabled until the localized word is typed. While [busy] nothing can be pressed and the dialog cannot be dismissed.
 */
@Composable
fun ClearDataDialog(
    busy: Boolean,
    onExportFirst: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    confirmLabel: String = stringResource(R.string.data_clear_action),
) {
    val word = stringResource(R.string.data_clear_confirm_word)
    var typed by rememberSaveable { mutableStateOf("") }
    DataManagementModalShell(
        title = stringResource(R.string.data_clear_title),
        description = stringResource(R.string.data_clear_confirmation),
        icon = ReelioIcons.Delete,
        iconTint = ReelioTheme.colors.destructive,
        dismissible = !busy,
        onDismiss = { if (!busy) onDismiss() },
        showProgress = busy,
        progressColor = ReelioTheme.colors.destructive,
        primaryLabel = confirmLabel,
        onPrimary = onConfirm,
        primaryEnabled = !busy && clearConfirmationMatches(typed, word),
        primaryBackgroundColor = ReelioTheme.colors.destructive,
        primaryContentColor = ReelioTheme.colors.destructiveForeground,
        primaryModifier = Modifier.testTag(CLEAR_CONFIRM_BUTTON_TAG),
        secondaryLabel = stringResource(R.string.cancel),
        onSecondary = { if (!busy) onDismiss() },
        secondaryEnabled = !busy,
    ) {
        ReelioSecondaryButton(
            text = stringResource(R.string.data_clear_export_first),
            onClick = onExportFirst,
            enabled = !busy,
            modifier = Modifier.testTag(CLEAR_EXPORT_FIRST_TAG)
        )
        Spacer(modifier = Modifier.height(ReelioTheme.spacing.sm))
        ReelioTextField(
            value = typed,
            onValueChange = { typed = it },
            enabled = !busy,
            label = stringResource(R.string.data_clear_type_prompt, word),
            fieldModifier = Modifier.testTag(CLEAR_CONFIRM_FIELD_TAG)
        )
    }
}

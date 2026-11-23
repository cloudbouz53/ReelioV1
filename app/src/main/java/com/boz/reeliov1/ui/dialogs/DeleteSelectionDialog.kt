package com.boz.reeliov1.ui.dialogs

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import com.boz.reeliov1.R

/** Uses the existing destructive dialog visual language for multi-selection deletion. */
@Composable
fun DeleteSelectionDialog(
    visible: Boolean,
    isCategorySelection: Boolean,
    selectedCount: Int,
    includesUnfiled: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    busy: Boolean = false
) {
    if (!visible) return
    val title = stringResource(when {
        isCategorySelection && includesUnfiled && selectedCount == 1 -> R.string.delete_uncategorized_title
        isCategorySelection && includesUnfiled -> R.string.delete_mixed_library_selection_title
        isCategorySelection -> R.string.delete_selected_categories_title
        else -> R.string.delete_selected_reels_title
    })
    val description = when {
        isCategorySelection && includesUnfiled && selectedCount == 1 -> stringResource(R.string.delete_uncategorized_description)
        isCategorySelection && includesUnfiled -> stringResource(R.string.delete_mixed_library_selection_description)
        else -> pluralStringResource(
            if (isCategorySelection) R.plurals.delete_selected_categories_description else R.plurals.delete_selected_reels_description,
            selectedCount,
            selectedCount
        )
    }
    ReelioDestructiveDialog(
        title = title,
        description = description,
        confirmLabel = stringResource(R.string.delete),
        dismissLabel = stringResource(R.string.cancel),
        onDismiss = onDismiss,
        onConfirm = onConfirm,
        busy = busy
    )
}

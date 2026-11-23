package com.boz.reeliov1.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import com.boz.reeliov1.ui.components.LibraryOperationProgress
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.boz.reeliov1.ui.components.ReelioDialog
import com.boz.reeliov1.data.library.UNFILED
import com.boz.reeliov1.data.library.LibraryCategory
import com.boz.reeliov1.ui.components.ReelioIconTile
import com.boz.reeliov1.ui.components.ReelioPrimaryButton
import com.boz.reeliov1.ui.components.ReelioSecondaryButton
import com.boz.reeliov1.ui.components.localizedSystemCategoryName
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme
import com.boz.reeliov1.R

@Composable
fun DeleteCategoryDialog(
    category: LibraryCategory?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    busy: Boolean = false
) {
    if (category == null) return
    ReelioDestructiveDialog(
        title = stringResource(R.string.delete_category_title, localizedSystemCategoryName(category.id, category.name)),
        description = stringResource(if (category.id == UNFILED) R.string.delete_uncategorized_description else R.string.delete_category_description),
        confirmLabel = stringResource(R.string.delete_category),
        dismissLabel = stringResource(R.string.keep_category),
        onDismiss = onDismiss,
        onConfirm = onConfirm,
        busy = busy
    )
}

@Composable
fun ReelioDestructiveDialog(
    title: String,
    description: String,
    confirmLabel: String,
    dismissLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    busy: Boolean = false,
    confirmEnabled: Boolean = true,
    confirmModifier: Modifier = Modifier,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    val dialogShape = RoundedCornerShape(16.dp)

    ReelioDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        Box(
            modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 21.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .shadow(
                            elevation = 8.dp,
                            shape = dialogShape,
                            ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.12f)
                        )
                        .clip(dialogShape)
                        .border(1.dp, ReelioTheme.colors.border, dialogShape)
                        .background(ReelioTheme.colors.popover)
                        .padding(21.dp)
                ) {
                    LibraryOperationProgress(busy)
                    // Header Row with Delete Icon Tile and Title
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ReelioIconTile(
                            icon = ReelioIcons.Delete,
                            contentDescription = null,
                            tileSize = 40.dp,
                            iconSize = 20.dp,
                            backgroundColor = ReelioTheme.colors.secondary,
                            tint = ReelioTheme.colors.destructive
                        )
                        Spacer(modifier = Modifier.width(13.dp))
                        Text(
                            text = title,
                            style = ReelioTheme.typography.standardPageHeading,
                            color = ReelioTheme.colors.popoverForeground,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Spacer(modifier = Modifier.height(13.dp))

                    // Description
                    Text(
                        text = description,
                        style = ReelioTheme.typography.body,
                        color = ReelioTheme.colors.mutedForeground
                    )

                    if (content != null) {
                        Spacer(modifier = Modifier.height(13.dp))
                        content()
                    }

                    Spacer(modifier = Modifier.height(21.dp))

                    // Primary Button: Delete category
                    ReelioPrimaryButton(
                        text = confirmLabel,
                        onClick = onConfirm,
                        modifier = confirmModifier,
                        enabled = !busy && confirmEnabled,
                        minHeight = 48.dp,
                        backgroundColor = ReelioTheme.colors.destructive,
                        contentColor = ReelioTheme.colors.destructiveForeground
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // Secondary Button: Keep category
                    ReelioSecondaryButton(
                        text = dismissLabel,
                        onClick = onDismiss,
                        enabled = !busy
                    )
                }
            }
        }
    }

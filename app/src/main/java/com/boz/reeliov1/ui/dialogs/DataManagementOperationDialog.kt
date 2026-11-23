package com.boz.reeliov1.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.components.ReelioDialog
import com.boz.reeliov1.ui.components.ReelioIconTile
import com.boz.reeliov1.ui.components.ReelioPrimaryButton
import com.boz.reeliov1.ui.components.ReelioSecondaryButton
import com.boz.reeliov1.ui.theme.ReelioTheme

const val DATA_OPERATION_MODAL_TAG = "data-operation-modal"
const val DATA_OPERATION_PROGRESS_TAG = "data-operation-progress"
const val DATA_OPERATION_CLOSE_TAG = "data-operation-close"

/**
 * Unified modal shell for all Data Management operations (Export, Import, Clear) across
 * confirmation, initialization, progress, success, and failure states.
 *
 * Uses [ReelioDialog] so locale, RTL/LTR layout direction, and Light/Dark semantic tokens
 * are preserved automatically.
 */
@Composable
fun DataManagementModalShell(
    title: String,
    description: String,
    icon: ImageVector,
    iconTint: Color,
    dismissible: Boolean,
    onDismiss: () -> Unit,
    descriptionColor: Color = ReelioTheme.colors.mutedForeground,
    showProgress: Boolean = false,
    progressFraction: Float? = null,
    progressColor: Color = ReelioTheme.colors.primary,
    elapsedSeconds: Int? = null,
    primaryLabel: String? = null,
    onPrimary: (() -> Unit)? = null,
    primaryEnabled: Boolean = true,
    primaryBackgroundColor: Color = ReelioTheme.colors.primary,
    primaryContentColor: Color = ReelioTheme.colors.primaryForeground,
    primaryModifier: Modifier = Modifier,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
    secondaryEnabled: Boolean = true,
    secondaryModifier: Modifier = Modifier,
    footerNote: String? = null,
    extraContent: (@Composable ColumnScope.() -> Unit)? = null
) {
    val dialogShape = RoundedCornerShape(16.dp)
    val progressPanelShape = RoundedCornerShape(12.dp)
    val spacing = ReelioTheme.spacing

    ReelioDialog(
        onDismissRequest = { if (dismissible) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = dismissible,
            dismissOnClickOutside = dismissible
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.lg),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .testTag(DATA_OPERATION_MODAL_TAG)
                    .fillMaxWidth()
                    .shadow(
                        elevation = 8.dp,
                        shape = dialogShape,
                        ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.12f)
                    )
                    .clip(dialogShape)
                    .border(1.dp, ReelioTheme.colors.border, dialogShape)
                    .background(ReelioTheme.colors.popover)
                    .verticalScroll(rememberScrollState())
                    .padding(spacing.lg)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ReelioIconTile(
                        icon = icon,
                        contentDescription = null,
                        tileSize = 40.dp,
                        iconSize = 20.dp,
                        backgroundColor = ReelioTheme.colors.secondary,
                        tint = iconTint
                    )
                    Spacer(modifier = Modifier.width(spacing.md))
                    Text(
                        text = title,
                        style = ReelioTheme.typography.standardPageHeading,
                        color = ReelioTheme.colors.popoverForeground,
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(spacing.md))

                Text(
                    text = description,
                    style = ReelioTheme.typography.body,
                    color = descriptionColor
                )

                if (showProgress) {
                    Spacer(modifier = Modifier.height(spacing.md))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(progressPanelShape)
                            .border(1.dp, ReelioTheme.colors.border, progressPanelShape)
                            .background(ReelioTheme.colors.secondary)
                            .padding(spacing.md),
                        verticalArrangement = Arrangement.spacedBy(spacing.sm)
                    ) {
                        val barModifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp))
                            .testTag(DATA_OPERATION_PROGRESS_TAG)
                            .semantics { contentDescription = title }
                        if (progressFraction != null) {
                            LinearProgressIndicator(
                                progress = { progressFraction.coerceIn(0f, 1f) },
                                modifier = barModifier,
                                color = progressColor,
                                trackColor = ReelioTheme.colors.border
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = barModifier,
                                color = progressColor,
                                trackColor = ReelioTheme.colors.border
                            )
                        }

                        if (elapsedSeconds != null || progressFraction != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (elapsedSeconds != null) {
                                    Text(
                                        text = stringResource(R.string.data_elapsed, elapsedSeconds),
                                        style = ReelioTheme.typography.supportingText,
                                        color = ReelioTheme.colors.mutedForeground
                                    )
                                } else {
                                    Spacer(modifier = Modifier.width(1.dp))
                                }
                                if (progressFraction != null) {
                                    Text(
                                        text = "${(progressFraction.coerceIn(0f, 1f) * 100).toInt()}%",
                                        style = ReelioTheme.typography.supportingText,
                                        color = ReelioTheme.colors.popoverForeground
                                    )
                                }
                            }
                        }
                    }
                }

                if (extraContent != null) {
                    Spacer(modifier = Modifier.height(spacing.md))
                    extraContent()
                }

                if (footerNote != null) {
                    Spacer(modifier = Modifier.height(spacing.md))
                    Text(
                        text = footerNote,
                        style = ReelioTheme.typography.supportingText,
                        color = ReelioTheme.colors.mutedForeground
                    )
                }

                val hasPrimary = primaryLabel != null && onPrimary != null
                val hasSecondary = secondaryLabel != null && onSecondary != null
                if (hasPrimary || hasSecondary) {
                    Spacer(modifier = Modifier.height(spacing.lg))
                }

                if (hasPrimary) {
                    ReelioPrimaryButton(
                        text = primaryLabel,
                        onClick = onPrimary,
                        modifier = primaryModifier,
                        enabled = primaryEnabled,
                        minHeight = 48.dp,
                        backgroundColor = primaryBackgroundColor,
                        contentColor = primaryContentColor
                    )
                }

                if (hasPrimary && hasSecondary) {
                    Spacer(modifier = Modifier.height(spacing.sm))
                }

                if (hasSecondary) {
                    ReelioSecondaryButton(
                        text = secondaryLabel,
                        onClick = onSecondary,
                        modifier = secondaryModifier,
                        enabled = secondaryEnabled
                    )
                }
            }
        }
    }
}

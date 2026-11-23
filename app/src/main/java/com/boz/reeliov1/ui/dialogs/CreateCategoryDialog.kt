package com.boz.reeliov1.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import com.boz.reeliov1.ui.components.LibraryOperationProgress
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.boz.reeliov1.ui.components.ReelioDialog
import androidx.compose.ui.res.stringResource
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.components.ReelioIconTile
import com.boz.reeliov1.ui.components.ReelioPrimaryButton
import com.boz.reeliov1.ui.components.ReelioSecondaryButton
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun CreateCategoryDialog(
    isOpen: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    busy: Boolean = false
) {
    if (!isOpen) return

    var categoryName by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val isEnabled = categoryName.trim().isNotEmpty()
    val dialogShape = RoundedCornerShape(16.dp)
    val controlShape = RoundedCornerShape(10.dp)

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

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
                    .imePadding()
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
                    // Header Row with Folder Add Icon Tile and Title
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ReelioIconTile(
                            icon = ReelioIcons.FolderAdd,
                            contentDescription = null,
                            tileSize = 40.dp,
                            iconSize = 20.dp,
                            backgroundColor = ReelioTheme.colors.secondary,
                            tint = ReelioTheme.colors.foreground
                        )
                        Spacer(modifier = Modifier.width(13.dp))
                        Text(
                            text = stringResource(R.string.create_category),
                            style = ReelioTheme.typography.standardPageHeading,
                            color = ReelioTheme.colors.popoverForeground,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Spacer(modifier = Modifier.height(13.dp))

                    // Description
                    Text(
                            text = stringResource(R.string.create_category_description),
                        style = ReelioTheme.typography.body,
                        color = ReelioTheme.colors.mutedForeground
                    )

                    Spacer(modifier = Modifier.height(17.dp))

                    // Input Label
                    Text(
                            text = stringResource(R.string.category_name),
                        style = ReelioTheme.typography.body.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        color = ReelioTheme.colors.foreground
                    )

                    Spacer(modifier = Modifier.height(7.dp))

                    // Text Field (52dp height, control shape, border)
                    BasicTextField(
                        value = categoryName,
                        onValueChange = { if (it.length <= 32) categoryName = it },
                        singleLine = true,
                        textStyle = ReelioTheme.typography.inputText.copy(
                            fontSize = 14.sp,
                            color = ReelioTheme.colors.foreground
                        ),
                        cursorBrush = SolidColor(ReelioTheme.colors.primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 52.dp)
                            .focusRequester(focusRequester),
                        decorationBox = { innerTextField ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 52.dp)
                                    .clip(controlShape)
                                    .border(1.dp, ReelioTheme.colors.input, controlShape)
                                    .background(ReelioTheme.colors.background)
                                    .padding(horizontal = 13.dp, vertical = 8.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                if (categoryName.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.category_name_example),
                                        style = ReelioTheme.typography.inputText.copy(
                                            fontSize = 14.sp,
                                            color = ReelioTheme.colors.mutedForeground
                                        ),
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                innerTextField()
                            }
                        }
                    )

                    Spacer(modifier = Modifier.height(21.dp))

                    // Primary Button: Create category
                    ReelioPrimaryButton(
                        text = stringResource(R.string.create_category),
                        enabled = isEnabled && !busy,
                        onClick = { onConfirm(categoryName.trim()) },
                        minHeight = 48.dp
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // Secondary Button: Cancel
                    ReelioSecondaryButton(
                        text = stringResource(R.string.cancel),
                        onClick = onDismiss,
                        enabled = !busy
                    )
                }
            }
        }
    }

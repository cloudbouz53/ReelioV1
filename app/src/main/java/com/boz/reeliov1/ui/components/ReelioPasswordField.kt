@file:Suppress("DEPRECATION")
package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioPasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    isVisible: Boolean,
    onToggleVisibility: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    statusText: String? = null,
    placeholder: String = "",
    testTag: String? = null
) {
    val clipboardManager = LocalClipboardManager.current
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    val fieldHeight = 52.dp
    val fieldShape = RoundedCornerShape(10.dp)
    val buttonShape = RoundedCornerShape(10.dp)

    val borderColor = if (isFocused) ReelioTheme.colors.primary else ReelioTheme.colors.input

    Column(modifier = modifier.fillMaxWidth()) {
        // Top label and optional status (e.g. Configured)
        if (!label.isNullOrBlank() || !statusText.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!label.isNullOrBlank()) {
                    Text(
                        text = label,
                        style = ReelioTheme.typography.settingRowTitle,
                        color = ReelioTheme.colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
                if (!statusText.isNullOrBlank()) {
                    Text(
                        text = statusText,
                        style = ReelioTheme.typography.supportingText,
                        color = ReelioTheme.colors.mutedForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(fieldHeight),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Password / Credential Input Box (52dp height, 10dp radius, 1dp border)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(fieldShape)
                    .border(1.dp, borderColor, fieldShape)
                    .background(ReelioTheme.colors.card)
                    .padding(start = 13.dp, end = 8.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (value.isEmpty() && placeholder.isNotEmpty()) {
                            Text(
                                text = placeholder,
                                style = ReelioTheme.typography.inputText,
                                color = ReelioTheme.colors.mutedForeground,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        BasicTextField(
                            value = value,
                            onValueChange = onValueChange,
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
                            textStyle = ReelioTheme.typography.inputText.copy(
                                color = ReelioTheme.colors.foreground
                            ),
                            cursorBrush = SolidColor(ReelioTheme.colors.primary),
                            interactionSource = interactionSource,
                            singleLine = true,
                            visualTransformation = if (isVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done
                            )
                        )
                    }

                    if (value.isNotEmpty()) {
                        // Clear Button (36x36, rounded 10dp)
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = { onValueChange("") }
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Cancel,
                                contentDescription = stringResource(R.string.clear_link),
                                size = 16.dp,
                                tint = ReelioTheme.colors.mutedForeground
                            )
                        }
                    } else {
                        // Paste Button (min 36dp height, rounded 10dp)
                        Box(
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(ReelioTheme.colors.secondary)
                                .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = {
                                        val clipText = clipboardManager.getText()?.text?.trim()
                                        if (!clipText.isNullOrEmpty()) {
                                            onValueChange(clipText)
                                        }
                                    }
                                )
                                .padding(horizontal = 9.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                ReelioIcon(
                                    imageVector = ReelioIcons.Clipboard,
                                    contentDescription = null,
                                    size = 16.dp,
                                    tint = ReelioTheme.colors.secondaryForeground
                                )
                                Text(
                                    text = stringResource(R.string.paste),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ReelioTheme.colors.secondaryForeground,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Separate Visibility Toggle Button (52x52dp, 10dp radius, Eye / Eye Off 20dp)
            val toggleInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .size(fieldHeight)
                    .clip(buttonShape)
                    .border(1.dp, ReelioTheme.colors.border, buttonShape)
                    .background(ReelioTheme.colors.secondary)
                    .clickable(
                        interactionSource = toggleInteraction,
                        indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                        onClick = onToggleVisibility
                    ),
                contentAlignment = Alignment.Center
            ) {
                ReelioIcon(
                    imageVector = if (isVisible) ReelioIcons.EyeOff else ReelioIcons.View,
                    contentDescription = null,
                    size = 20.dp,
                    tint = ReelioTheme.colors.foreground
                )
            }
        }
    }
}

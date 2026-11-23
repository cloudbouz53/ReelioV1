package com.boz.reeliov1.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    minHeight: Dp = 55.dp,
    cornerRadius: Dp = 10.dp,
    backgroundColor: Color = ReelioTheme.colors.primary,
    contentColor: Color = ReelioTheme.colors.primaryForeground,
    textStyle: TextStyle = ReelioTheme.typography.buttonText
) {
    val interactionSource = remember { MutableInteractionSource() }
    val effectiveBg = if (enabled) backgroundColor else backgroundColor.copy(alpha = 0.45f)
    val effectiveContent = if (enabled) contentColor else contentColor.copy(alpha = 0.5f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = minHeight)
            .clip(RoundedCornerShape(cornerRadius))
            .background(effectiveBg)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = contentColor.copy(alpha = 0.2f)),
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = textStyle,
            color = effectiveContent,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun ReelioSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    minHeight: Dp = 44.dp,
    cornerRadius: Dp = 10.dp,
    backgroundColor: Color = ReelioTheme.colors.secondary,
    contentColor: Color = ReelioTheme.colors.secondaryForeground,
    borderColor: Color = ReelioTheme.colors.border,
    textStyle: TextStyle = ReelioTheme.typography.buttonText
) {
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(cornerRadius)
    val effectiveBg = if (enabled) backgroundColor else backgroundColor.copy(alpha = 0.45f)
    val effectiveContent = if (enabled) contentColor else contentColor.copy(alpha = 0.5f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = minHeight)
            .clip(shape)
            .border(1.dp, borderColor, shape)
            .background(effectiveBg)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = contentColor.copy(alpha = 0.1f)),
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = textStyle,
            color = effectiveContent,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

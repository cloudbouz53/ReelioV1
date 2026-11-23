package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioSettingsRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    value: String? = null,
    showDisclosureArrow: Boolean = true,
    isStandalone: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(if (isStandalone) 12.dp else 16.dp)

    val rowModifier = if (isStandalone) {
        modifier
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, ReelioTheme.colors.border, shape)
            .background(ReelioTheme.colors.card)
    } else {
        modifier
            .fillMaxWidth()
            .background(ReelioTheme.colors.card)
    }

    val clickableModifier = if (onClick != null) {
        rowModifier.clickable(
            interactionSource = interactionSource,
            indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
            onClick = onClick
        )
    } else {
        rowModifier
    }

    Row(
        modifier = clickableModifier
            .defaultMinSize(minHeight = 55.dp)
            .padding(13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Leading 22dp icon
        if (icon != null) {
            ReelioIcon(
                imageVector = icon,
                contentDescription = null,
                size = 22.dp,
                tint = ReelioTheme.colors.foreground
            )
            Spacer(modifier = Modifier.width(13.dp))
        }

        // Title and optional subtitle
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = title,
                style = ReelioTheme.typography.settingRowTitle.copy(fontSize = 16.sp),
                color = ReelioTheme.colors.foreground
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                    color = ReelioTheme.colors.mutedForeground,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }

        // Trailing Value
        if (!value.isNullOrBlank()) {
            Text(
                text = value,
                style = ReelioTheme.typography.supportingText.copy(fontSize = 13.sp),
                color = ReelioTheme.colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
                modifier = Modifier.padding(start = 8.dp)
            )
        }

        // Trailing Directional Disclosure Arrow
        if (showDisclosureArrow) {
            Spacer(modifier = Modifier.width(8.dp))
            ReelioIcon(
                imageVector = ReelioIcons.DirectionalDisclosure(),
                contentDescription = null,
                size = 20.dp,
                tint = ReelioTheme.colors.mutedForeground
            )
        }
    }
}

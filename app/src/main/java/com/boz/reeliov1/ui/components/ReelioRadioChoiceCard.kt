package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioRadioChoiceCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    textTile: String? = null
) {
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(16.dp)
    // Reserve identical text slots for both fonts; scale with accessibility text size.
    val titleSlot = with(LocalDensity.current) { 36.sp.toDp() }
    val subtitleSlot = with(LocalDensity.current) { 30.sp.toDp() }

    val borderColor = if (selected) ReelioTheme.colors.ring else ReelioTheme.colors.border
    val backgroundColor = if (selected) ReelioTheme.colors.accent else ReelioTheme.colors.card

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 68.dp)
            .clip(shape)
            .border(1.dp, borderColor, shape)
            .background(backgroundColor)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                onClick = onClick
            )
            .padding(13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Leading tile (40x40dp, 10dp radius, secondary background)
        if (icon != null) {
            ReelioIconTile(
                icon = icon,
                contentDescription = null,
                tileSize = 40.dp,
                iconSize = 20.dp,
                cornerRadius = 10.dp
            )
            Spacer(modifier = Modifier.width(13.dp))
        } else if (textTile != null) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ReelioTheme.colors.secondary),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = textTile,
                    style = ReelioTheme.typography.settingRowTitle.copy(fontSize = 14.sp),
                    color = ReelioTheme.colors.foreground
                )
            }
            Spacer(modifier = Modifier.width(13.dp))
        }

        // Title and Subtitle
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = title,
                style = ReelioTheme.typography.settingRowTitle,
                color = ReelioTheme.colors.foreground,
                modifier = if (textTile != null) Modifier.height(titleSlot) else Modifier
            )
            Text(
                text = subtitle,
                style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier.padding(top = 2.dp).then(
                    if (textTile != null) Modifier.height(subtitleSlot) else Modifier
                )
            )
        }

        Spacer(modifier = Modifier.width(13.dp))

        // Trailing Custom Radio Button (20dp outer circle + inner selected dot)
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .border(
                    width = 1.5.dp,
                    color = if (selected) ReelioTheme.colors.primary else ReelioTheme.colors.border,
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(ReelioTheme.colors.primary)
                )
            }
        }
    }
}

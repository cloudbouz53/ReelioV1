package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioIconTile(
    icon: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tileSize: Dp = 40.dp,
    iconSize: Dp = 20.dp,
    backgroundColor: Color = ReelioTheme.colors.secondary,
    tint: Color = ReelioTheme.colors.secondaryForeground,
    cornerRadius: Dp = 10.dp
) {
    Box(
        modifier = modifier
            .size(tileSize)
            .clip(RoundedCornerShape(cornerRadius))
            .background(backgroundColor),
        contentAlignment = Alignment.Center
    ) {
        ReelioIcon(
            imageVector = icon,
            contentDescription = contentDescription,
            size = iconSize,
            tint = tint
        )
    }
}

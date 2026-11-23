package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioInfoCallout(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(12.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(ReelioTheme.colors.secondary)
            .padding(13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ReelioIcon(
            imageVector = icon,
            contentDescription = null,
            size = 16.dp,
            tint = ReelioTheme.colors.mutedForeground
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = text,
            style = ReelioTheme.typography.supportingText,
            color = ReelioTheme.colors.mutedForeground,
            modifier = Modifier.weight(1f)
        )
    }
}

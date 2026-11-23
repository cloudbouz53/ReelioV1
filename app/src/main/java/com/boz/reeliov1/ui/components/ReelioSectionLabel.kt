package com.boz.reeliov1.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioSectionLabel(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        style = ReelioTheme.typography.sectionLabel,
        color = ReelioTheme.colors.mutedForeground,
        modifier = modifier.padding(horizontal = 5.dp)
    )
}

package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioSettingsTopBar(
    title: String,
    onBackClick: (() -> Unit)? = null,
    titleStyle: TextStyle = ReelioTheme.typography.appBarTitle,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(ReelioTheme.colors.background)
            .statusBarsPadding()
            .heightIn(min = 66.dp)
            .padding(horizontal = 13.dp),
        contentAlignment = Alignment.Center
    ) {
        // Centered Title
        Text(
            text = title,
            style = titleStyle,
            color = ReelioTheme.colors.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 52.dp)
        )

        // Leading Back Button if child screen
        if (onBackClick != null) {
            val interactionSource = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(
                        interactionSource = interactionSource,
                        indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.12f)),
                        onClick = onBackClick
                    ),
                contentAlignment = Alignment.Center
            ) {
                ReelioIcon(
                    imageVector = ReelioIcons.DirectionalBack(),
                    contentDescription = stringResource(R.string.back),
                    size = 20.dp,
                    tint = ReelioTheme.colors.foreground
                )
            }
        }
    }
}

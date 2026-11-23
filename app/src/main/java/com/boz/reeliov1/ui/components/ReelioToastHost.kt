package com.boz.reeliov1.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme
import kotlinx.coroutines.delay

@Composable
fun ReelioToastHost(
    message: String?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    durationMs: Long = 2000L
) {
    LaunchedEffect(message) {
        if (!message.isNullOrBlank()) {
            delay(durationMs)
            onDismiss()
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        AnimatedVisibility(
            visible = !message.isNullOrBlank(),
            enter = fadeIn() + slideInVertically { -it / 2 },
            exit = fadeOut() + slideOutVertically { -it / 2 }
        ) {
            message?.let { text ->
                val toastShape = RoundedCornerShape(12.dp)

                Row(
                    modifier = Modifier
                        .statusBarsPadding()
                        .padding(top = 74.dp, start = 21.dp, end = 21.dp)
                        .fillMaxWidth()
                        .shadow(
                            elevation = 6.dp,
                            shape = toastShape,
                            ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.1f)
                        )
                        .clip(toastShape)
                        .background(ReelioTheme.colors.popover)
                        .padding(13.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(ReelioTheme.colors.secondary)
                            .padding(4.dp)
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.Checkmark,
                            contentDescription = null,
                            size = 16.dp,
                            tint = ReelioTheme.colors.primary
                        )
                    }

                    Spacer(modifier = Modifier.width(10.dp))

                    Text(
                        text = text,
                        style = ReelioTheme.typography.settingRowTitle,
                        color = ReelioTheme.colors.popoverForeground,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

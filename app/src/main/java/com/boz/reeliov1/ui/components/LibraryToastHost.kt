package com.boz.reeliov1.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.data.ReelioNotification
import com.boz.reeliov1.data.ReelioNotificationType
import com.boz.reeliov1.data.ReelioText
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme
import kotlinx.coroutines.delay

@Composable
fun LibraryToastHost(
    notification: ReelioNotification?,
    onDismiss: (Long) -> Unit,
    onAction: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    LaunchedEffect(notification?.id) {
        notification?.let {
            delay(if (it.action == null) 2_000L else 4_500L)
            onDismiss(it.id)
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        AnimatedVisibility(
            visible = notification != null,
            enter = fadeIn() + slideInVertically { -it / 2 },
            exit = fadeOut() + slideOutVertically { -it / 2 }
        ) {
            notification?.let { current ->
                val style = notificationStyle(current.type)
                val toastShape = RoundedCornerShape(12.dp)
                val message = current.message.resolve()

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
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .padding(13.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(style.background)
                            .padding(4.dp)
                    ) {
                        ReelioIcon(
                            imageVector = style.icon,
                            contentDescription = null,
                            size = 16.dp,
                            tint = style.accent
                        )
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    Text(
                        text = message,
                        style = ReelioTheme.typography.body.copy(fontSize = 13.sp),
                        color = ReelioTheme.colors.popoverForeground,
                        modifier = Modifier.weight(1f, fill = false)
                    )

                    current.action?.let { action ->
                        val actionLabel = action.label.resolve()
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = actionLabel,
                            style = ReelioTheme.typography.body.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = style.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(
                                    interactionSource = remember(current.id) { MutableInteractionSource() },
                                    indication = ripple(color = style.accent.copy(alpha = 0.15f)),
                                    onClick = { onAction(current.id) }
                                )
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReelioText.resolve(): String = when (this) {
    is ReelioText.Raw -> value
    is ReelioText.Resource -> stringResource(id, *formatArgs.map { it.resolveFormatArgument() }.toTypedArray())
    is ReelioText.Plural -> pluralStringResource(
        id,
        quantity,
        *formatArgs.map { it.resolveFormatArgument() }.toTypedArray()
    )
}

@Composable
private fun Any.resolveFormatArgument(): Any = when (this) {
    is ReelioText -> resolve()
    else -> this
}

private data class NotificationStyle(
    val accent: Color,
    val background: Color,
    val icon: ImageVector
)

@Composable
private fun notificationStyle(type: ReelioNotificationType): NotificationStyle {
    val dark = ReelioTheme.colors.isDark
    return when (type) {
        ReelioNotificationType.Success -> NotificationStyle(
            accent = Color(if (dark) 0xFF4ADE80 else 0xFF16A34A),
            background = Color(if (dark) 0xFF052E16 else 0xFFF0FDF4),
            icon = ReelioIcons.CheckCircle
        )
        ReelioNotificationType.Info -> NotificationStyle(
            accent = Color(if (dark) 0xFF60A5FA else 0xFF2563EB),
            background = Color(if (dark) 0xFF172554 else 0xFFEFF6FF),
            icon = ReelioIcons.InformationCircle
        )
        ReelioNotificationType.Warning -> NotificationStyle(
            accent = Color(if (dark) 0xFFFBBF24 else 0xFFD97706),
            background = Color(if (dark) 0xFF451A03 else 0xFFFFFBEB),
            icon = ReelioIcons.Alert
        )
        ReelioNotificationType.Error -> NotificationStyle(
            accent = Color(if (dark) 0xFFEF4444 else 0xFFE7000B),
            background = Color(if (dark) 0xFF450A0A else 0xFFFEF2F2),
            icon = ReelioIcons.CancelCircle
        )
    }
}

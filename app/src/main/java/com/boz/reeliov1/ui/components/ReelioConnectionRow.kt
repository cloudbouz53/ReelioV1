package com.boz.reeliov1.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.ConnectionCheckStatus
import com.boz.reeliov1.data.labelResId
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioConnectionRow(
    title: String,
    icon: ImageVector,
    status: ConnectionCheckStatus,
    onCheckClick: () -> Unit,
    modifier: Modifier = Modifier,
    isStandalone: Boolean = false
) {
    val shape = RoundedCornerShape(16.dp)
    val buttonShape = RoundedCornerShape(9.dp)

    val infiniteTransition = rememberInfiniteTransition(label = "loading_rotation")
    val rotation by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "rotation"
    )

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

    Row(
        modifier = rowModifier
            .defaultMinSize(minHeight = 55.dp)
            .padding(13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Leading 40x40 tile
        ReelioIconTile(
            icon = icon,
            contentDescription = null,
            tileSize = 40.dp,
            iconSize = 20.dp,
            cornerRadius = 10.dp
        )

        Spacer(modifier = Modifier.width(13.dp))

        // Title and Status
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = ReelioTheme.typography.settingRowTitle,
                color = ReelioTheme.colors.foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .testTag("${title.lowercase()}_status_row"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (status) {
                    ConnectionCheckStatus.NOT_CHECKED -> {
                        Text(
                            text = stringResource(R.string.connection_not_checked),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.mutedForeground
                        )
                    }
                    ConnectionCheckStatus.CHECKING -> {
                        Box(modifier = Modifier.rotate(rotation)) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Loading,
                                contentDescription = null,
                                size = 14.dp,
                                tint = ReelioTheme.colors.mutedForeground
                            )
                        }
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.checking),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.mutedForeground
                        )
                    }
                    ConnectionCheckStatus.CONNECTED -> {
                        ReelioIcon(
                            imageVector = ReelioIcons.CheckCircle,
                            contentDescription = null,
                            size = 14.dp,
                            tint = ReelioTheme.colors.mutedForeground
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.connected),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.mutedForeground
                        )
                    }
                    ConnectionCheckStatus.API_KEY_REQUIRED -> {
                        ReelioIcon(
                            imageVector = ReelioIcons.AlertCircle,
                            contentDescription = null,
                            size = 14.dp,
                            tint = ReelioTheme.colors.destructive
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.status_api_key_required),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.destructive
                        )
                    }
                    ConnectionCheckStatus.INVALID_KEY -> {
                        ReelioIcon(
                            imageVector = ReelioIcons.AlertCircle,
                            contentDescription = null,
                            size = 14.dp,
                            tint = ReelioTheme.colors.destructive
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.status_invalid_api_key),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.destructive
                        )
                    }
                    ConnectionCheckStatus.UNAVAILABLE -> {
                        ReelioIcon(
                            imageVector = ReelioIcons.AlertCircle,
                            contentDescription = null,
                            size = 14.dp,
                            tint = ReelioTheme.colors.destructive
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.status_connection_failed),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.destructive
                        )
                    }
                    else -> {
                        ReelioIcon(
                            imageVector = ReelioIcons.AlertCircle,
                            contentDescription = null,
                            size = 14.dp,
                            tint = ReelioTheme.colors.destructive
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = stringResource(status.labelResId()),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.destructive
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.width(13.dp))

        // Check Button
        val isCheckingActive = status == ConnectionCheckStatus.CHECKING
        val buttonInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .defaultMinSize(minHeight = 40.dp)
                .clip(buttonShape)
                .border(1.dp, ReelioTheme.colors.border, buttonShape)
                .background(Color.Transparent)
                .testTag("${title.lowercase()}_check_button")
                .clickable(
                    interactionSource = buttonInteraction,
                    indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                    enabled = !isCheckingActive,
                    onClick = onCheckClick
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (isCheckingActive) stringResource(R.string.checking) else stringResource(R.string.check),
                style = ReelioTheme.typography.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                color = if (isCheckingActive) ReelioTheme.colors.mutedForeground else ReelioTheme.colors.foreground,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

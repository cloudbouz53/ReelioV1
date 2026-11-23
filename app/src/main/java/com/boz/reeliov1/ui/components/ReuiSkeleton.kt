package com.boz.reeliov1.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.ui.theme.ReelioTheme

/**
 * ReUI-compliant GPU-accelerated Shimmer modifier for Jetpack Compose.
 * Follows official ReUI / shadcn Skeleton guidance (https://reui.io/components/skeleton).
 * Provides smooth, subtle animated shimmer across placeholder shapes without layout shift.
 */
@Composable
fun Modifier.reuiShimmer(
    shape: Shape = RoundedCornerShape(4.dp),
    baseColor: Color = ReelioTheme.colors.secondary,
    highlightColor: Color = if (ReelioTheme.colors.isDark) {
        ReelioTheme.colors.secondary.copy(alpha = 0.35f)
    } else {
        Color.White.copy(alpha = 0.65f)
    }
): Modifier {
    val transition = rememberInfiniteTransition(label = "reui_skeleton_shimmer")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1300, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "reui_shimmer_progress"
    )

    return this
        .clip(shape)
        .drawWithCache {
            val width = size.width
            val height = size.height
            val xOffset = progress * (width * 2.5f) - (width * 0.75f)
            val brush = Brush.linearGradient(
                colors = listOf(baseColor, highlightColor, baseColor),
                start = Offset(xOffset, 0f),
                end = Offset(xOffset + width * 0.8f, height)
            )
            onDrawBehind {
                drawRect(brush = brush)
            }
        }
}

/**
 * ReUI Skeleton placeholder primitive for Jetpack Compose.
 */
@Composable
fun ReuiSkeleton(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(4.dp)
) {
    Box(
        modifier = modifier.reuiShimmer(shape = shape)
    )
}


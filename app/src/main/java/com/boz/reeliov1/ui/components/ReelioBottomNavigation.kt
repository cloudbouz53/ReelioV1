package com.boz.reeliov1.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.navigation.ReelioDestinations
import com.boz.reeliov1.ui.icons.Hugeicons
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.theme.ReelioTheme

enum class ReelioBottomNavDestination(
    val titleRes: Int,
    val route: String
) {
    HOME(R.string.nav_home, ReelioDestinations.HOME),
    LIBRARY(R.string.nav_library, ReelioDestinations.LIBRARY),
    SETTINGS(R.string.nav_settings, ReelioDestinations.SETTINGS);

    fun getIcon(): ImageVector {
        return when (this) {
            HOME -> Hugeicons.Home01
            LIBRARY -> Hugeicons.AllBookmark
            SETTINGS -> Hugeicons.Settings02
        }
    }
}

private val NavContentHeight: Dp = 70.dp
private val TopCornerRadius: Dp = 10.dp

@Composable
fun ReelioBottomNavigation(
    selectedDestination: ReelioBottomNavDestination = ReelioBottomNavDestination.SETTINGS,
    onDestinationSelected: (ReelioBottomNavDestination) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val destinations = remember { ReelioBottomNavDestination.entries }
    val selectedIndex = destinations.indexOf(selectedDestination).coerceAtLeast(0)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    // Android bottom system insets
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val totalHeight = NavContentHeight + bottomInset

    val cardColor = ReelioTheme.colors.card
    val borderColor = ReelioTheme.colors.border
    val primaryColor = ReelioTheme.colors.primary
    val activeIconColor = ReelioTheme.colors.primaryForeground
    val density = LocalDensity.current

    var parentCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val itemCenters = remember { mutableStateMapOf<ReelioBottomNavDestination, Float>() }
    val childCoordinatesMap = remember { mutableStateMapOf<ReelioBottomNavDestination, LayoutCoordinates>() }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(totalHeight)
            .onGloballyPositioned { coords ->
                parentCoordinates = coords
                if (coords.isAttached) {
                    childCoordinatesMap.forEach { (dest, childCoords) ->
                        if (childCoords.isAttached) {
                            val pos = coords.localPositionOf(childCoords, Offset.Zero)
                            itemCenters[dest] = pos.x + (childCoords.size.width / 2f)
                        }
                    }
                }
            }
    ) {
        val totalWidthPx = constraints.maxWidth.toFloat()
        val totalHeightPx = with(density) { totalHeight.toPx() }
        val topRadiusPx = with(density) { TopCornerRadius.toPx() }
        val horizontalPaddingPx = with(density) { 15.dp.toPx() }
        val availableWidthPx = (totalWidthPx - (horizontalPaddingPx * 2f)).coerceAtLeast(0f)

        val count = destinations.size
        val itemWidthPx = availableWidthPx / count.toFloat()

        // Fallback center matching track inset before layout coordinates are available
        val fallbackCenterX = if (isRtl) {
            totalWidthPx - horizontalPaddingPx - itemWidthPx * (selectedIndex + 0.5f)
        } else {
            horizontalPaddingPx + itemWidthPx * (selectedIndex + 0.5f)
        }

        // Authoritative horizontal center derived dynamically from rendered layout geometry
        val targetCenterX = itemCenters[selectedDestination] ?: fallbackCenterX

        val animatedCenterX by animateFloatAsState(
            targetValue = targetCenterX,
            animationSpec = tween(durationMillis = 400, easing = FastOutSlowInEasing),
            label = "CutoutCenterX"
        )

        // 1. Custom Background and Top Border with Cutout
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = animatedCenterX

            // Radii for the cutout arcs in pixels
            val lipRadius = 10.dp.toPx()
            val bowlRadius = 25.dp.toPx()
            val bowlCenterY = 10.dp.toPx()

            val cutoutLeft = cx - 35.dp.toPx()
            val cutoutRight = cx + 35.dp.toPx()

            // Construct card background fill path
            val fillPath = Path().apply {
                // Top-left rounded corner
                moveTo(0f, topRadiusPx)
                arcTo(
                    rect = Rect(0f, 0f, topRadiusPx * 2f, topRadiusPx * 2f),
                    startAngleDegrees = 180f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false
                )

                // Top line to cutout
                lineTo(cutoutLeft, 0f)

                // Arc 1: Downward lip
                arcTo(
                    rect = Rect(
                        left = cx - 45.dp.toPx(),
                        top = 0f,
                        right = cx - 25.dp.toPx(),
                        bottom = lipRadius * 2f
                    ),
                    startAngleDegrees = 270f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false
                )

                // Arc 2: Concave cutout bowl
                arcTo(
                    rect = Rect(
                        left = cx - bowlRadius,
                        top = bowlCenterY - bowlRadius,
                        right = cx + bowlRadius,
                        bottom = bowlCenterY + bowlRadius
                    ),
                    startAngleDegrees = 180f,
                    sweepAngleDegrees = -180f,
                    forceMoveTo = false
                )

                // Arc 3: Upward lip
                arcTo(
                    rect = Rect(
                        left = cx + 25.dp.toPx(),
                        top = 0f,
                        right = cx + 45.dp.toPx(),
                        bottom = lipRadius * 2f
                    ),
                    startAngleDegrees = 180f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false
                )

                // Top line to top-right corner
                lineTo(totalWidthPx - topRadiusPx, 0f)

                // Top-right rounded corner
                arcTo(
                    rect = Rect(
                        left = totalWidthPx - topRadiusPx * 2f,
                        top = 0f,
                        right = totalWidthPx,
                        bottom = topRadiusPx * 2f
                    ),
                    startAngleDegrees = 270f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false
                )

                // Down to bottom-right
                lineTo(totalWidthPx, totalHeightPx)

                // Across bottom to bottom-left
                lineTo(0f, totalHeightPx)

                // Close to top-left corner start
                close()
            }

            // Draw filled card background
            drawPath(path = fillPath, color = cardColor)

            // Construct border stroke path following the top contour
            val borderPath = Path().apply {
                moveTo(0f, topRadiusPx)
                arcTo(
                    rect = Rect(0f, 0f, topRadiusPx * 2f, topRadiusPx * 2f),
                    startAngleDegrees = 180f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false
                )
                lineTo(cutoutLeft, 0f)
                arcTo(
                    rect = Rect(
                        left = cx - 45.dp.toPx(),
                        top = 0f,
                        right = cx - 25.dp.toPx(),
                        bottom = lipRadius * 2f
                    ),
                    startAngleDegrees = 270f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false
                )
                arcTo(
                    rect = Rect(
                        left = cx - bowlRadius,
                        top = bowlCenterY - bowlRadius,
                        right = cx + bowlRadius,
                        bottom = bowlCenterY + bowlRadius
                    ),
                    startAngleDegrees = 180f,
                    sweepAngleDegrees = -180f,
                    forceMoveTo = false
                )
                arcTo(
                    rect = Rect(
                        left = cx + 25.dp.toPx(),
                        top = 0f,
                        right = cx + 45.dp.toPx(),
                        bottom = lipRadius * 2f
                    ),
                    startAngleDegrees = 180f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false
                )
                lineTo(totalWidthPx - topRadiusPx, 0f)
                arcTo(
                    rect = Rect(
                        left = totalWidthPx - topRadiusPx * 2f,
                        top = 0f,
                        right = totalWidthPx,
                        bottom = topRadiusPx * 2f
                    ),
                    startAngleDegrees = 270f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false
                )
            }

            // Draw 1dp top border line
            drawPath(
                path = borderPath,
                color = borderColor,
                style = Stroke(width = 1.dp.toPx())
            )

            // 2. Active Raised Circle Indicator (44dp diameter, center at (cx, 10dp))
            drawCircle(
                color = primaryColor,
                radius = 22.dp.toPx(),
                center = Offset(cx, 10.dp.toPx())
            )
        }

        // 3. Destination Items (with 15dp horizontal padding)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(NavContentHeight)
                .padding(horizontal = 15.dp)
        ) {
            destinations.forEachIndexed { index, destination ->
                val isSelected = index == selectedIndex
                val interactionSource = remember { MutableInteractionSource() }

                val animatedIconY by animateDpAsState(
                    targetValue = if (isSelected) (-25).dp else 0.dp,
                    animationSpec = tween(durationMillis = 400, easing = FastOutSlowInEasing),
                    label = "IconY_$index"
                )

                val animatedIconColor by animateColorAsState(
                    targetValue = if (isSelected) {
                        activeIconColor
                    } else {
                        ReelioTheme.colors.mutedForeground
                    },
                    animationSpec = tween(durationMillis = 400),
                    label = "IconColor_$index"
                )

                val animatedLabelAlpha by animateFloatAsState(
                    targetValue = if (isSelected) 1f else 0f,
                    animationSpec = tween(durationMillis = 400),
                    label = "LabelAlpha_$index"
                )

                val animatedLabelY by animateDpAsState(
                    targetValue = if (isSelected) 10.dp else 20.dp,
                    animationSpec = tween(durationMillis = 400, easing = FastOutSlowInEasing),
                    label = "LabelY_$index"
                )

                val destinationTitle = stringResource(destination.titleRes)

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(NavContentHeight)
                        .onGloballyPositioned { childCoords ->
                            childCoordinatesMap[destination] = childCoords
                            val parent = parentCoordinates
                            if (parent != null && parent.isAttached && childCoords.isAttached) {
                                val pos = parent.localPositionOf(childCoords, Offset.Zero)
                                itemCenters[destination] = pos.x + (childCoords.size.width / 2f)
                            }
                        }
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = { onDestinationSelected(destination) }
                        )
                        .semantics {
                            role = Role.Tab
                            selected = isSelected
                            contentDescription = destinationTitle
                        },
                    contentAlignment = Alignment.Center
                ) {
                    // Icon: 24dp size, shifted up when active
                    Box(
                        modifier = Modifier
                            .offset(y = animatedIconY)
                            .size(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        ReelioIcon(
                            imageVector = destination.getIcon(),
                            contentDescription = null,
                            size = 24.dp,
                            tint = animatedIconColor
                        )
                    }

                    // Label: 12sp, Medium
                    if (animatedLabelAlpha > 0.01f) {
                        Text(
                            text = destinationTitle,
                            color = ReelioTheme.colors.foreground,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            lineHeight = 16.sp,
                            letterSpacing = 0.24.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .offset(y = animatedLabelY)
                                .alpha(animatedLabelAlpha)
                        )
                    }
                }
            }
        }
    }
}

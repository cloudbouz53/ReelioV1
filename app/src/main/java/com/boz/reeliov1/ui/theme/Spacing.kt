package com.boz.reeliov1.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Immutable
data class ReelioSpacing(
    val xxs: Dp = 3.dp,
    val xs: Dp = 5.dp,
    val sm: Dp = 8.dp,
    val md: Dp = 13.dp,
    val lg: Dp = 21.dp,
    val xl: Dp = 34.dp,
    val xxl: Dp = 55.dp,
    val xxxl: Dp = 89.dp,

    // Important semantic defaults
    val screenHorizontal: Dp = 21.dp,
    val sectionGap: Dp = 21.dp,
    val rowPadding: Dp = 13.dp,
    val controlGap: Dp = 8.dp,
    val metadataGap: Dp = 5.dp,
    val screenBottom: Dp = 34.dp
)

val LocalReelioSpacing = staticCompositionLocalOf { ReelioSpacing() }

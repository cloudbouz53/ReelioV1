package com.boz.reeliov1.ui.components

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.ui.theme.ReelioTheme

/**
 * Skeleton version of the DETECTED VIDEO card in Reelio.
 * Strictly replicates the exact dimensions, hierarchy, borders, padding, and corner radius
 * of the real card so that transitioning from loading to loaded state causes zero layout shift.
 */
@Composable
fun DetectedVideoCardSkeleton(
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .shadow(
                elevation = 2.dp,
                shape = RoundedCornerShape(20.dp),
                ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.05f)
            )
            .clip(RoundedCornerShape(20.dp))
            .background(ReelioTheme.colors.card)
            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(20.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left: Thumbnail Skeleton (112 x 84dp, rounded 12dp, border 1dp)
            Box(
                modifier = Modifier
                    .size(width = 112.dp, height = 84.dp)
                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(12.dp))
                    .reuiShimmer(shape = RoundedCornerShape(12.dp))
            )

            // Right: Content Column
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 1.dp)
            ) {
                // Creator Placeholder (12dp height, 70dp width)
                ReuiSkeleton(
                    modifier = Modifier
                        .height(12.dp)
                        .width(70.dp),
                    shape = RoundedCornerShape(4.dp)
                )

                // Title Placeholders (2 lines matching 15sp text / 20sp lineHeight)
                ReuiSkeleton(
                    modifier = Modifier
                        .padding(top = 6.dp)
                        .height(15.dp)
                        .fillMaxWidth(0.92f),
                    shape = RoundedCornerShape(4.dp)
                )
                ReuiSkeleton(
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .height(15.dp)
                        .fillMaxWidth(0.62f),
                    shape = RoundedCornerShape(4.dp)
                )

                // Badges Row (Platform chip and duration)
                Row(
                    modifier = Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Platform Chip (24dp height, 58dp width, 8dp corners)
                    ReuiSkeleton(
                        modifier = Modifier
                            .height(24.dp)
                            .width(58.dp),
                        shape = RoundedCornerShape(8.dp)
                    )
                    // Duration Placeholder (14dp height, 34dp width, 4dp corners)
                    ReuiSkeleton(
                        modifier = Modifier
                            .height(14.dp)
                            .width(34.dp),
                        shape = RoundedCornerShape(4.dp)
                    )
                }
            }
        }
    }
}

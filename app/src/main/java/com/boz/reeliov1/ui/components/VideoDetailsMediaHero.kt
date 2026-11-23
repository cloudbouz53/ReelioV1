package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ResolvedMedia
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

const val VIDEO_DETAILS_HERO_ASPECT_RATIO = 16f / 9f

@Composable
fun VideoDetailsMediaHero(
    reel: Reel,
    isResolvingVideo: Boolean,
    resolveThumbnail: suspend (String) -> DataResult<ResolvedMedia>,
    onPlayClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cardShape = RoundedCornerShape(16.dp)
    // Keep brand colors independent of the app theme and opaque over thumbnails.
    val badgeColors = when (reel.identity.platform) {
        Platform.TIKTOK -> listOf(Color.Black, Color.Black)
        Platform.FACEBOOK -> listOf(Color(0xFF0866FF), Color(0xFF0866FF))
        Platform.YOUTUBE -> listOf(Color(0xFFFF0000), Color(0xFFFF0000))
        Platform.INSTAGRAM -> listOf(
            Color(0xFF833AB4), Color(0xFFC13584), Color(0xFFE1306C), Color(0xFFF77737)
        )
    }
    val badgeAccent = if (reel.identity.platform == Platform.TIKTOK) {
        Color(0xFF25F4EE)
    } else {
        Color.White
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .testTag("video_details_media_card")
            .shadow(
                elevation = 2.dp,
                shape = cardShape,
                ambientColor = Color.Black.copy(alpha = 0.05f)
            )
            .clip(cardShape)
            .border(1.dp, ReelioTheme.colors.border, cardShape)
            .background(ReelioTheme.colors.card)
            .padding(8.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(VIDEO_DETAILS_HERO_ASPECT_RATIO)
                .testTag("video_details_media_hero")
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(12.dp))
                .background(ReelioTheme.colors.secondary),
            contentAlignment = Alignment.Center
        ) {
            LibraryThumbnail(
                reel = reel.toLibraryReelItem(),
                resolve = resolveThumbnail,
                fitPortrait = true,
                // The details hero is the one place with a single authoritative resolver, so it asks
                // rather than trusting a media reference that may lag behind the device's own bytes.
                alwaysAttempt = true
            )

            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(13.dp)
                    .defaultMinSize(minHeight = 28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .border(
                        1.dp,
                        badgeAccent.copy(alpha = 0.6f),
                        RoundedCornerShape(8.dp)
                    )
                    .background(Brush.linearGradient(badgeColors))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(5.dp)
            ) {
                ReelioIcon(
                    imageVector = ReelioIcons.Play,
                    contentDescription = null,
                    size = 14.dp,
                    tint = badgeAccent
                )
                Text(
                    text = "${reel.identity.platform.name} · ${stringResource(R.string.processing_parity_video)}",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White
                )
            }

            Box(
                modifier = Modifier
                    .size(52.dp)
                    .shadow(elevation = 4.dp, shape = RoundedCornerShape(14.dp))
                    .clip(RoundedCornerShape(14.dp))
                    .background(ReelioTheme.colors.primary)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(color = ReelioTheme.colors.primaryForeground.copy(alpha = 0.2f)),
                        onClick = onPlayClick
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isResolvingVideo) {
                    CircularProgressIndicator(
                        color = ReelioTheme.colors.primaryForeground,
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    ReelioIcon(
                        imageVector = ReelioIcons.Play,
                        contentDescription = stringResource(R.string.processing_parity_play_video),
                        size = 22.dp,
                        tint = ReelioTheme.colors.primaryForeground
                    )
                }
            }

            if (reel.metadata.duration.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(13.dp)
                        .height(26.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(ReelioTheme.colors.primary)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = reel.metadata.duration,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ReelioTheme.colors.primaryForeground
                    )
                }
            }
        }
    }
}

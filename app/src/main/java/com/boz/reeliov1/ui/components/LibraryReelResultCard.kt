package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.data.library.ResolvedMedia
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun LibraryReelResultCard(
    reel: ReelItem,
    onClick: () -> Unit,
    resolveThumbnail: suspend (String) -> DataResult<ResolvedMedia>,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(RoundedCornerShape(11.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                onClick = onClick
            )
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                .background(ReelioTheme.colors.secondary),
            contentAlignment = Alignment.Center
        ) {
            ReelioIcon(
                imageVector = ReelioIcons.Play,
                contentDescription = null,
                size = 17.dp,
                tint = ReelioTheme.colors.foreground
            )
            LibraryThumbnail(reel, resolveThumbnail)
        }

        Spacer(modifier = Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = localizedReelTitle(reel),
                style = ReelioTheme.typography.body.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = ReelioTheme.colors.foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = reel.meta,
                style = ReelioTheme.typography.supportingText.copy(fontSize = 11.sp),
                color = ReelioTheme.colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
            val category = reel.categoryName?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.library_unfiled)
            Text(
                text = listOf(category, reel.duration).filter(String::isNotBlank).joinToString(" · "),
                style = ReelioTheme.typography.supportingText.copy(fontSize = 11.sp),
                color = ReelioTheme.colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
        }

        ReelioIcon(
            imageVector = ReelioIcons.DirectionalDisclosure(),
            contentDescription = null,
            size = 15.dp,
            tint = ReelioTheme.colors.mutedForeground
        )
    }
}

fun Reel.toLibraryReelItem(categoryName: String? = null): ReelItem {
    val platform = when (identity.platform) {
        Platform.YOUTUBE -> "YouTube"
        Platform.INSTAGRAM -> "Instagram"
        Platform.FACEBOOK -> "Facebook"
        Platform.TIKTOK -> "TikTok"
    }
    return ReelItem(
        id = id,
        title = metadata.title?.takeIf(String::isNotBlank) ?: identity.canonicalUrl,
        creator = metadata.creator.orEmpty(),
        platform = platform,
        durationMs = metadata.durationMs,
        createdAt = createdAt.orEmpty(),
        categoryId = null,
        categoryName = categoryName,
        titleAr = processing.ar?.title,
        titleEn = processing.en?.title,
        hasThumbnail = media.thumbnail?.let { it.persistent != null || !it.sourceUrl.isNullOrBlank() } == true
    )
}

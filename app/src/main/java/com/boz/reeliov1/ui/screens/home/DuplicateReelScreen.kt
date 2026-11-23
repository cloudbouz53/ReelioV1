package com.boz.reeliov1.ui.screens.home

import com.boz.reeliov1.ui.components.localizedReelTitle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.ui.components.LibraryThumbnail
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.text.SimpleDateFormat
import java.util.Locale

@Composable
fun DuplicateReelScreen(
    viewModel: HomeViewModel,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    onBackClick: () -> Unit,
    onOpenSavedReel: (String) -> Unit,
    onPasteDifferentLink: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val match = uiState.duplicateMatch
    val reel = match?.reel ?: uiState.completedReel
    val savedDate = formatSavedDate(reel?.createdAt)

    val scrollState = rememberScrollState()
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val textStyle = TextStyle(fontFamily = ReelioTheme.typography.body.fontFamily)

    ProvideTextStyle(textStyle) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(ReelioTheme.colors.background)
                .padding(top = topInset)
        ) {
            // App Bar (66dp height, px 13dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(66.dp)
                    .padding(horizontal = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(
                            role = Role.Button,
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

                Text(
                    text = stringResource(R.string.screen_already_saved),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                    color = ReelioTheme.colors.foreground,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp),
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.size(44.dp))
            }

            // Main Content Body
            Column(
                modifier = Modifier
                    .weight(1f)
                    .navigationBarsPadding()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 21.dp)
                    .padding(bottom = 34.dp)
            ) {
                // Compact Status Summary Card
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .shadow(
                            elevation = 2.dp,
                            shape = RoundedCornerShape(20.dp),
                            ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.05f)
                        )
                        .clip(RoundedCornerShape(20.dp))
                        .background(ReelioTheme.colors.card)
                        .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(20.dp))
                        .padding(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(ReelioTheme.colors.secondary),
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Copy01,
                                contentDescription = null,
                                size = 21.dp,
                                tint = ReelioTheme.colors.secondaryForeground
                            )
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.reel_already_in_library),
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    lineHeight = 24.sp,
                                    letterSpacing = (-0.3).sp,
                                    color = ReelioTheme.colors.cardForeground,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Box(
                                    modifier = Modifier
                                        .height(24.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(ReelioTheme.colors.secondary)
                                        .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(8.dp))
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        ReelioIcon(
                                            imageVector = ReelioIcons.CheckCircle,
                                            contentDescription = null,
                                            size = 14.dp,
                                            tint = ReelioTheme.colors.secondaryForeground
                                        )
                                        Text(
                                            text = stringResource(R.string.saved_label),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = ReelioTheme.colors.secondaryForeground
                                        )
                                    }
                                }
                            }

                            Text(
                                text = stringResource(R.string.duplicate_description),
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = ReelioTheme.colors.mutedForeground,
                                modifier = Modifier.padding(top = 5.dp)
                            )
                        }
                    }
                }

                // Existing Reel Section Header
                Spacer(modifier = Modifier.height(18.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 3.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.section_existing_reel),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.5.sp,
                        color = ReelioTheme.colors.mutedForeground
                    )
                    savedDate?.let {
                        Text(
                            text = stringResource(R.string.saved_on, it),
                            fontSize = 11.sp,
                            color = ReelioTheme.colors.mutedForeground
                        )
                    }
                }

                // Saved Reel Card
                Spacer(modifier = Modifier.height(6.dp))
                Box(
                    modifier = Modifier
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
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Thumbnail 112x84
                            val platformName = reel?.identity?.platform?.displayName() ?: "Video"
                            val durationMs = reel?.metadata?.durationMs
                            val durationFormatted = durationMs?.let {
                                "%d:%02d".format(it / 60000, (it / 1000) % 60)
                            }.orEmpty()

                            Box(
                                modifier = Modifier
                                    .size(width = 112.dp, height = 84.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(ReelioTheme.colors.secondary)
                                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(ReelioTheme.colors.primary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    ReelioIcon(
                                        imageVector = ReelioIcons.Play,
                                        contentDescription = null,
                                        size = 19.dp,
                                        tint = ReelioTheme.colors.primaryForeground
                                    )
                                }

                                if (reel != null) {
                                    LibraryThumbnail(ReelItem(
                                        reel.id, reel.metadata.title.orEmpty(), reel.metadata.creator.orEmpty(),
                                        reel.identity.platform.name, reel.metadata.durationMs, reel.createdAt.orEmpty(),
                                        categoryId = null, hasThumbnail = reel.media.thumbnail != null,
                                    ), viewModel::resolveThumbnail)
                                }

                                if (durationFormatted.isNotBlank()) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .padding(6.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(ReelioTheme.colors.primary)
                                            .padding(horizontal = 6.dp, vertical = 3.dp)
                                    ) {
                                        Text(
                                            text = durationFormatted,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = ReelioTheme.colors.primaryForeground
                                        )
                                    }
                                }
                            }

                            // Reel Info
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(vertical = 1.dp)
                            ) {
                                val creatorText = reel?.metadata?.creator?.ifBlank { null } ?: platformName
                                Text(
                                    text = stringResource(R.string.classification_summary, creatorText, platformName),
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp,
                                    color = ReelioTheme.colors.mutedForeground
                                )
                                Text(
                                    text = reel?.let { localizedReelTitle(it) } ?: stringResource(R.string.home_parity_video_source),
                                    fontSize = 15.sp,
                                    lineHeight = 20.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = ReelioTheme.colors.cardForeground,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 3.dp)
                                )

                                Row(
                                    modifier = Modifier.padding(top = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    match?.categoryName?.let { categoryName ->
                                        Box(
                                            modifier = Modifier
                                                .height(24.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(ReelioTheme.colors.secondary)
                                                .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(8.dp))
                                                .padding(horizontal = 8.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = categoryName,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = ReelioTheme.colors.secondaryForeground
                                            )
                                        }
                                    }

                                    Box(
                                        modifier = Modifier
                                            .height(24.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(ReelioTheme.colors.secondary)
                                            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(8.dp))
                                            .padding(horizontal = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = platformName,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = ReelioTheme.colors.secondaryForeground
                                        )
                                    }
                                }
                            }
                        }

                        // Bottom 2-Column Stats (Category & Saved Date)
                        HorizontalDivider(
                            modifier = Modifier.fillMaxWidth(),
                            thickness = 1.dp,
                            color = ReelioTheme.colors.border
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 13.dp, vertical = 11.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.category),
                                    fontSize = 11.sp,
                                    color = ReelioTheme.colors.mutedForeground
                                )
                                Text(
                                    text = match?.categoryName ?: stringResource(R.string.library_unfiled),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ReelioTheme.colors.cardForeground,
                                    modifier = Modifier.padding(top = 2.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            VerticalDivider(
                                modifier = Modifier.height(52.dp),
                                thickness = 1.dp,
                                color = ReelioTheme.colors.border
                            )

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 13.dp, vertical = 11.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.saved_label),
                                    fontSize = 11.sp,
                                    color = ReelioTheme.colors.mutedForeground
                                )
                                Text(
                                    text = savedDate ?: stringResource(R.string.date_today),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ReelioTheme.colors.cardForeground,
                                    modifier = Modifier.padding(top = 2.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                // Clarification Callout
                Spacer(modifier = Modifier.height(18.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(ReelioTheme.colors.secondary)
                        .padding(horizontal = 13.dp, vertical = 12.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.InformationCircle,
                            contentDescription = null,
                            size = 17.dp,
                            tint = ReelioTheme.colors.secondaryForeground,
                            modifier = Modifier.padding(top = 1.dp)
                        )

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.no_duplicate_created),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = ReelioTheme.colors.secondaryForeground
                            )
                            Text(
                                text = stringResource(R.string.duplicate_help),
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = ReelioTheme.colors.mutedForeground,
                                modifier = Modifier.padding(top = 3.dp)
                            )
                        }
                    }
                }

                // Actions
                val targetReelId = reel?.id
                val canOpen = !targetReelId.isNullOrBlank()

                Spacer(modifier = Modifier.height(18.dp))
                // Primary: Open saved Reel
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (canOpen) ReelioTheme.colors.primary else ReelioTheme.colors.primary.copy(alpha = 0.5f)
                        )
                        .clickable(
                            role = Role.Button,
                            enabled = canOpen,
                            onClick = { targetReelId?.let { onOpenSavedReel(it) } }
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.ArrowUpRight01,
                            contentDescription = null,
                            size = 17.dp,
                            tint = ReelioTheme.colors.primaryForeground
                        )
                        Text(
                            text = stringResource(R.string.open_saved_reel),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ReelioTheme.colors.primaryForeground,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                // Secondary: Paste a different link
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(ReelioTheme.colors.card)
                        .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                        .clickable(
                            role = Role.Button,
                            onClick = {
                                viewModel.clearUrl()
                                onPasteDifferentLink()
                            }
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.Link02,
                            contentDescription = null,
                            size = 17.dp,
                            tint = ReelioTheme.colors.foreground
                        )
                        Text(
                            text = stringResource(R.string.paste_different_link),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = ReelioTheme.colors.foreground,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

private fun Platform.displayName(): String = when (this) {
    Platform.YOUTUBE -> "YouTube"
    Platform.INSTAGRAM -> "Instagram"
    Platform.FACEBOOK -> "Facebook"
    Platform.TIKTOK -> "TikTok"
}

private fun formatSavedDate(createdAt: String?): String? {
    if (createdAt.isNullOrBlank()) return null
    return try {
        val normalized = createdAt.replace(Regex("\\.\\d+(?=Z|[+-]\\d\\d:\\d\\d$)"), "")
        val parsed = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(normalized)
        parsed?.let { SimpleDateFormat("MMM d, yyyy", Locale.US).format(it) }
    } catch (_: Exception) {
        createdAt.take(10)
    }
}

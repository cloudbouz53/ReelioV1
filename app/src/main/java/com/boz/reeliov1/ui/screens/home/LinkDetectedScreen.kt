package com.boz.reeliov1.ui.screens.home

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
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.boz.reeliov1.data.home.DetectedVideoLoadState
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.home.NativePreview
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.ui.components.DetectedVideoCardSkeleton
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun LinkDetectedScreen(
    viewModel: HomeViewModel,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    onBackClick: () -> Unit,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val detectionState = uiState.detectionState
    val preview = (detectionState as? DetectedVideoLoadState.Ready)?.preview

    val isLoading = detectionState is DetectedVideoLoadState.Detecting
    val isError = detectionState is DetectedVideoLoadState.Error
    val isReady = detectionState is DetectedVideoLoadState.Ready

    val scrollState = rememberScrollState()
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val textStyle = TextStyle(fontFamily = ReelioTheme.typography.body.fontFamily)

    val currentUrl = uiState.videoUrl.ifEmpty { uiState.urlInput }

    LaunchedEffect(currentUrl) {
        if (currentUrl.isNotBlank() && detectionState is DetectedVideoLoadState.Idle) {
            viewModel.prepareDetectedReel()
        }
    }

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
                    text = stringResource(R.string.screen_add_content),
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

            // Main Scrollable Body
            Column(
                modifier = Modifier
                    .weight(1f)
                    .navigationBarsPadding()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 21.dp)
                    .padding(bottom = 34.dp)
            ) {
                // Detection Summary Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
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
                            imageVector = ReelioIcons.Link02,
                            contentDescription = null,
                            size = 20.dp,
                            tint = ReelioTheme.colors.secondaryForeground
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(top = 1.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.video_link_detected),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                lineHeight = 24.sp,
                                letterSpacing = (-0.3).sp,
                                color = ReelioTheme.colors.foreground,
                                modifier = Modifier.weight(1f, fill = false)
                            )

                            if (isLoading) {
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
                                            imageVector = ReelioIcons.Sparkles,
                                            contentDescription = null,
                                            size = 13.dp,
                                            tint = ReelioTheme.colors.secondaryForeground
                                        )
                                        Text(
                                            text = stringResource(R.string.detecting),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = ReelioTheme.colors.secondaryForeground
                                        )
                                    }
                                }
                            } else if (isError) {
                                Box(
                                    modifier = Modifier
                                        .height(24.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(ReelioTheme.colors.destructive.copy(alpha = 0.12f))
                                        .border(1.dp, ReelioTheme.colors.destructive.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        ReelioIcon(
                                            imageVector = ReelioIcons.AlertCircle,
                                            contentDescription = null,
                                            size = 13.dp,
                                            tint = ReelioTheme.colors.destructive
                                        )
                                        Text(
                                            text = stringResource(R.string.detection_failed),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = ReelioTheme.colors.destructive
                                        )
                                    }
                                }
                            } else {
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
                                            text = stringResource(R.string.ready),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = ReelioTheme.colors.secondaryForeground
                                        )
                                    }
                                }
                            }
                        }

                        Text(
                            text = if (isLoading) {
                                stringResource(R.string.detecting_video_description)
                            } else {
                                stringResource(R.string.link_detected_description)
                            },
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }

                // Section Label
                Spacer(modifier = Modifier.height(18.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 3.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.section_detected_video),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.5.sp,
                        color = ReelioTheme.colors.mutedForeground
                    )
                    if (!isLoading && !isError && preview != null) {
                        val platformText = when (preview) {
                            is NativePreview.Video -> preview.platform.displayName()
                            is NativePreview.Post -> preview.platform.displayName()
                        }
                        Text(
                            text = platformText,
                            fontSize = 11.sp,
                            color = ReelioTheme.colors.mutedForeground
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                // Content Projection
                if (isLoading) {
                    DetectedVideoCardSkeleton()
                } else if (isError) {
                    val errorState = detectionState as? DetectedVideoLoadState.Error
                    val errorMsg = errorState?.message?.ifBlank { null }
                        ?: errorState?.reason?.let { stringResource(it.errorMessage()) }
                        ?: stringResource(R.string.detection_failed)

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
                            .padding(16.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.AlertCircle,
                                contentDescription = null,
                                size = 28.dp,
                                tint = ReelioTheme.colors.destructive
                            )
                            Text(
                                text = stringResource(R.string.detection_failed),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = ReelioTheme.colors.cardForeground
                            )
                            Text(
                                text = errorMsg,
                                fontSize = 12.sp,
                                color = ReelioTheme.colors.mutedForeground,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            )
                            Box(
                                modifier = Modifier
                                    .padding(top = 4.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(ReelioTheme.colors.secondary)
                                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(8.dp))
                                    .clickable(
                                        role = Role.Button,
                                        onClick = { viewModel.prepareDetectedReel() }
                                    )
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.retry),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ReelioTheme.colors.secondaryForeground
                                )
                            }
                        }
                    }
                } else if (preview is NativePreview.Post) {
                    // Post Detected Representation (Unsupported, disabled continue)
                    Column(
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
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = preview.platform.displayName(),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = ReelioTheme.colors.cardForeground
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
                                Text(
                                    text = stringResource(postKindLabel(preview.postKind)),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ReelioTheme.colors.secondaryForeground
                                )
                            }
                        }

                        Text(
                            text = preview.canonicalUrl,
                            fontSize = 12.sp,
                            color = ReelioTheme.colors.mutedForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        Text(
                            text = preview.notice ?: stringResource(R.string.home_parity_post_unsupported),
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            color = ReelioTheme.colors.cardForeground,
                            modifier = Modifier.padding(top = 4.dp)
                        )

                        Text(
                            text = stringResource(R.string.native_post_preview_unavailable),
                            fontSize = 12.sp,
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                } else if (preview is NativePreview.Video) {
                    // Video Detected Representation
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
                        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // Thumbnail Container with Honest Play Placeholder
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

                                    // Duration badge only if duration is authoritatively known
                                    if (preview.durationSeconds != null) {
                                        val durFormatted = "%d:%02d".format(
                                            preview.durationSeconds / 60,
                                            preview.durationSeconds % 60
                                        )
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.BottomEnd)
                                                .padding(6.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(ReelioTheme.colors.primary)
                                                .padding(horizontal = 6.dp, vertical = 3.dp)
                                        ) {
                                            Text(
                                                text = durFormatted,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = ReelioTheme.colors.primaryForeground
                                            )
                                        }
                                    }
                                }

                                // Metadata Column
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 1.dp)
                                ) {
                                    if (preview.creator != null) {
                                        Text(
                                            text = preview.creator,
                                            fontSize = 11.sp,
                                            lineHeight = 16.sp,
                                            color = ReelioTheme.colors.mutedForeground
                                        )
                                    } else {
                                        Text(
                                            text = stringResource(R.string.home_parity_video_source),
                                            fontSize = 11.sp,
                                            lineHeight = 16.sp,
                                            color = ReelioTheme.colors.mutedForeground
                                        )
                                    }

                                    val titleText = preview.title
                                        ?: preview.displayId?.let { "${preview.platform.displayName()} · $it" }
                                        ?: preview.canonicalUrl

                                    Text(
                                        text = titleText,
                                        fontSize = 15.sp,
                                        lineHeight = 20.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = ReelioTheme.colors.cardForeground,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )

                                    // Concise localized metadata-pending notice
                                    Text(
                                        text = stringResource(R.string.home_parity_metadata_pending),
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        color = ReelioTheme.colors.mutedForeground,
                                        modifier = Modifier.padding(top = 3.dp)
                                    )

                                    // Badges row
                                    Row(
                                        modifier = Modifier.padding(top = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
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
                                                text = preview.platform.displayName(),
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = ReelioTheme.colors.secondaryForeground
                                            )
                                        }

                                        if (preview.durationSeconds != null) {
                                            val durFormatted = "%d:%02d".format(
                                                preview.durationSeconds / 60,
                                                preview.durationSeconds % 60
                                            )
                                            Text(
                                                text = durFormatted,
                                                fontSize = 11.sp,
                                                color = ReelioTheme.colors.mutedForeground
                                            )
                                        }
                                    }
                                }
                            }

                            // Informational note for ambiguous Instagram /p links
                            if (preview.isAmbiguous) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(ReelioTheme.colors.secondary)
                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        ReelioIcon(
                                            imageVector = ReelioIcons.InformationCircle,
                                            contentDescription = null,
                                            size = 15.dp,
                                            tint = ReelioTheme.colors.secondaryForeground,
                                            modifier = Modifier.padding(top = 1.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.home_parity_ambiguous_instagram),
                                            fontSize = 11.sp,
                                            lineHeight = 16.sp,
                                            color = ReelioTheme.colors.mutedForeground
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // CTA Button (Continue)
                val canProceed = when {
                    isLoading || isError -> false
                    preview is NativePreview.Post -> false
                    preview is NativePreview.Video -> preview.isEligibleForProcessing
                    else -> false
                }

                Spacer(modifier = Modifier.height(18.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (canProceed) ReelioTheme.colors.primary else ReelioTheme.colors.primary.copy(alpha = 0.5f)
                        )
                        .clickable(
                            enabled = canProceed,
                            role = Role.Button,
                            onClick = {
                                viewModel.startProcessing()
                                onContinue()
                            }
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.content_continue),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ReelioTheme.colors.primaryForeground,
                            maxLines = 1,
                            softWrap = false
                        )
                        ReelioIcon(
                            imageVector = ReelioIcons.DirectionalDisclosure(),
                            contentDescription = null,
                            size = 17.dp,
                            tint = ReelioTheme.colors.primaryForeground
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

private fun postKindLabel(kind: String): Int = when (kind.uppercase()) {
    "TEXT_ONLY", "TEXT" -> R.string.native_post_text
    "SINGLE_IMAGE", "IMAGE" -> R.string.native_post_image
    "MULTI_IMAGE", "CAROUSEL", "IMAGES" -> R.string.native_post_images
    else -> R.string.native_post_mixed
}

private fun DataFailure.errorMessage(): Int = when (this) {
    DataFailure.VALIDATION -> R.string.native_detect_invalid_link
    DataFailure.BACKEND_UNAVAILABLE -> R.string.native_detect_network
    DataFailure.REDIS_UNAVAILABLE -> R.string.native_detect_network
    DataFailure.NOT_FOUND -> R.string.native_detect_unavailable
    DataFailure.MALFORMED_RESPONSE -> R.string.native_detect_failed
    DataFailure.MEDIA_UNAVAILABLE -> R.string.native_detect_no_playable_media
    DataFailure.PERSISTENCE -> R.string.native_detect_failed
    DataFailure.CONFIGURATION -> R.string.native_detect_failed
    DataFailure.CONFLICT -> R.string.native_detect_failed
    DataFailure.UNAUTHORIZED -> R.string.native_detect_failed
}

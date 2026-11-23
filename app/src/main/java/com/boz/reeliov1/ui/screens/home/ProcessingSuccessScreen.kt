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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.home.HomeProcessingStage
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.ui.components.ReelioSettingsGroup
import com.boz.reeliov1.ui.components.localizedSystemCategoryName
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.util.Locale

@Composable
fun ProcessingSuccessScreen(
    viewModel: HomeViewModel,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    onViewInLibrary: () -> Unit,
    onAddAnother: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val reel = uiState.completedReel
    val scrollState = rememberScrollState()
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

    if (reel == null && uiState.stage == HomeProcessingStage.FAILED) {
        // Authoritative Reel load failed after recreation: localized error with retry and back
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
                            onClick = {
                                viewModel.reset()
                                onAddAnother()
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    ReelioIcon(
                        imageVector = ReelioIcons.DirectionalBack(),
                        contentDescription = stringResource(R.string.processing_parity_back_to_home),
                        size = 20.dp,
                        tint = ReelioTheme.colors.foreground
                    )
                }

                Text(
                    text = stringResource(R.string.processing_parity_screen_processing_failure),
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

            // Main Failure Body
            Column(
                modifier = Modifier
                    .weight(1f)
                    .navigationBarsPadding()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 21.dp)
                    .padding(bottom = 34.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(34.dp))
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(ReelioTheme.colors.secondary)
                        .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(20.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    ReelioIcon(
                        imageVector = ReelioIcons.AlertCircle,
                        contentDescription = null,
                        size = 31.dp,
                        tint = ReelioTheme.colors.destructive
                    )
                }

                Text(
                    text = stringResource(R.string.processing_parity_reel_load_failed),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.4).sp,
                    color = ReelioTheme.colors.foreground,
                    modifier = Modifier.padding(top = 16.dp),
                    textAlign = TextAlign.Center
                )

                Text(
                    text = resolveErrorMessage(uiState.failureMessage, uiState.failureReason),
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = ReelioTheme.colors.mutedForeground,
                    modifier = Modifier
                        .padding(top = 5.dp)
                        .widthIn(max = 305.dp)
                        .fillMaxWidth(),
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(28.dp))

                // Retry button: reload authoritative reel without pipeline resubmit
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(ReelioTheme.colors.primary)
                        .clickable(
                            role = Role.Button,
                            onClick = {
                                viewModel.retry()
                            }
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.processing_parity_try_again),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ReelioTheme.colors.primaryForeground,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Back / Add another video button
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(ReelioTheme.colors.card)
                        .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                        .clickable(
                            role = Role.Button,
                            onClick = {
                                viewModel.reset()
                                onAddAnother()
                            }
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.processing_parity_back_to_home),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = ReelioTheme.colors.foreground,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
        return
    }

    val durationFormatted = reel?.metadata?.durationMs?.let {
        String.format(Locale.US, "%02d:%02d", it / 60000, it / 1000 % 60)
    }.orEmpty()

    val categoryText = uiState.selectedCategoryId?.let { selId ->
        uiState.categories.find { it.id == selId }?.let { localizedSystemCategoryName(it.id, it.name) } ?: selId
    }.orEmpty()

    val keyPointsCount = reel?.let { r ->
        r.processing.forLanguage(appLanguage)?.keyPoints?.size
            ?: r.processing.en?.keyPoints?.size
            ?: r.processing.ar?.keyPoints?.size
            ?: 0
    } ?: 0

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
            Spacer(modifier = Modifier.size(44.dp))

            Text(
                text = stringResource(R.string.processing_parity_done),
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
                .padding(bottom = 34.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Success Check Graphic (72x72)
            Spacer(modifier = Modifier.height(21.dp))
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(ReelioTheme.colors.secondary)
                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(20.dp)),
                contentAlignment = Alignment.Center
            ) {
                ReelioIcon(
                    imageVector = ReelioIcons.CheckCircle,
                    contentDescription = null,
                    size = 32.dp,
                    tint = ReelioTheme.colors.secondaryForeground
                )
            }

            Text(
                text = stringResource(R.string.saved_to_library),
                fontSize = 21.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.4).sp,
                color = ReelioTheme.colors.foreground,
                modifier = Modifier.padding(top = 16.dp),
                textAlign = TextAlign.Center
            )

            Text(
                text = stringResource(R.string.processing_parity_success_description),
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier
                    .padding(top = 5.dp)
                    .widthIn(max = 300.dp)
                    .fillMaxWidth(),
                textAlign = TextAlign.Center
            )

            // Reel Card
            Spacer(modifier = Modifier.height(21.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .shadow(
                        elevation = 2.dp,
                        shape = RoundedCornerShape(24.dp),
                        ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.05f)
                    )
                    .clip(RoundedCornerShape(24.dp))
                    .background(ReelioTheme.colors.card)
                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(24.dp))
                    .padding(12.dp)
            ) {
                if (reel == null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 112.dp, height = 84.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(ReelioTheme.colors.secondary)
                                .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(
                                color = ReelioTheme.colors.primary,
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 1.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.processing_parity_details_loading),
                                fontSize = 15.sp,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = ReelioTheme.colors.cardForeground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = stringResource(R.string.processing_parity_details_loading),
                                fontSize = 12.sp,
                                color = ReelioTheme.colors.mutedForeground,
                                modifier = Modifier.padding(top = 5.dp)
                            )
                        }
                    }
                } else {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Thumbnail 112x84
                        Box(
                            modifier = Modifier
                                .size(width = 112.dp, height = 84.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(ReelioTheme.colors.secondary)
                                .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.ChartLineData,
                                contentDescription = null,
                                size = 30.dp,
                                tint = ReelioTheme.colors.secondaryForeground
                            )
                            if (durationFormatted.isNotEmpty()) {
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

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 1.dp)
                        ) {
                            Text(
                                text = localizedReelTitle(reel),
                                fontSize = 15.sp,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = ReelioTheme.colors.cardForeground,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (categoryText.isNotBlank()) {
                                Text(
                                    text = categoryText,
                                    fontSize = 12.sp,
                                    color = ReelioTheme.colors.mutedForeground,
                                    modifier = Modifier.padding(top = 5.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .padding(top = 7.dp)
                                    .height(24.dp)
                                    .clip(CircleShape)
                                    .background(ReelioTheme.colors.secondary)
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.processing_parity_saved_label),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ReelioTheme.colors.secondaryForeground
                                )
                            }
                        }
                    }
                }
            }

            // Summary Info Card (content-card)
            Spacer(modifier = Modifier.height(21.dp))
            ReelioSettingsGroup(shape = RoundedCornerShape(24.dp), elevation = 2.dp) {
                if (categoryText.isNotBlank()) {
                    Item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(13.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.processing_parity_category),
                                fontSize = 13.sp,
                                color = ReelioTheme.colors.mutedForeground,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = categoryText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = ReelioTheme.colors.cardForeground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.End,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                        }
                    }
                }
                Item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(13.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.key_points_label),
                            fontSize = 13.sp,
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.processing_parity_extracted_count, keyPointsCount),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = ReelioTheme.colors.cardForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }
                Item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(13.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.processing_parity_indexing_language_title),
                            fontSize = 13.sp,
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.processing_parity_ready_for_search),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = ReelioTheme.colors.cardForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }
            }

            // Actions
            Spacer(modifier = Modifier.height(21.dp))
            val isActionEnabled = reel != null
            // Primary: View in Library
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (isActionEnabled) ReelioTheme.colors.primary else ReelioTheme.colors.primary.copy(alpha = 0.5f)
                    )
                    .clickable(
                        enabled = isActionEnabled,
                        role = Role.Button,
                        onClick = onViewInLibrary
                    )
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.view_in_library),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ReelioTheme.colors.primaryForeground,
                    maxLines = 1,
                    softWrap = false
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            // Secondary: Add another video
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (isActionEnabled) ReelioTheme.colors.card else ReelioTheme.colors.card.copy(alpha = 0.5f)
                    )
                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                    .clickable(
                        enabled = isActionEnabled,
                        role = Role.Button,
                        onClick = {
                            viewModel.reset()
                            onAddAnother()
                        }
                    )
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.add_another_video),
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

@Composable
private fun resolveErrorMessage(failureMessage: String?, failureReason: DataFailure?): String {
    if (!failureMessage.isNullOrBlank()) return failureMessage
    return when (failureReason) {
        DataFailure.BACKEND_UNAVAILABLE -> stringResource(R.string.processing_parity_failure_server_unavailable)
        DataFailure.REDIS_UNAVAILABLE -> stringResource(R.string.processing_parity_failure_database_unavailable)
        DataFailure.MEDIA_UNAVAILABLE -> stringResource(R.string.processing_parity_failure_media_unavailable)
        DataFailure.PERSISTENCE -> stringResource(R.string.processing_parity_failure_persistence)
        DataFailure.VALIDATION -> stringResource(R.string.processing_parity_failure_validation)
        else -> stringResource(R.string.processing_parity_failure_description)
    }
}

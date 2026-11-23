package com.boz.reeliov1.ui.screens.home

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.home.HomeProcessingStage
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.ui.components.ProcessingStepper
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ProcessingScreen(
    viewModel: HomeViewModel,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    onCancel: () -> Unit,
    onProcessingFinished: () -> Unit,
    onProcessingFailed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val scrollState = rememberScrollState()
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val canCancel = !uiState.isCancelling && uiState.stage.isBusy()

    // Intercept system back: deliberate and safe, honor real cancellation
    BackHandler(enabled = uiState.stage.isBusy() || uiState.isCancelling) {
        if (canCancel) {
            viewModel.cancelProcessing()
        }
    }

    // Observe stage transitions without triggering submission on recomposition.
    // Call onCancel ONLY on confirmed terminal cancellation ("processing_cancelled").
    // Completed wins late cancel -> onProcessingFinished()
    LaunchedEffect(uiState.stage, uiState.failureCode) {
        when (uiState.stage) {
            HomeProcessingStage.COMPLETED -> onProcessingFinished()
            HomeProcessingStage.FAILED -> {
                if (uiState.failureCode == "processing_cancelled") {
                    onCancel()
                } else {
                    onProcessingFailed()
                }
            }
            else -> Unit
        }
    }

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
                        enabled = canCancel,
                        role = Role.Button,
                        onClick = {
                            viewModel.cancelProcessing()
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                ReelioIcon(
                    imageVector = ReelioIcons.Cancel,
                    contentDescription = if (uiState.isCancelling) {
                        stringResource(R.string.cancelling)
                    } else {
                        stringResource(R.string.cancel_processing)
                    },
                    size = 19.dp,
                    tint = if (canCancel) ReelioTheme.colors.foreground else ReelioTheme.colors.mutedForeground
                )
            }

            Text(
                text = stringResource(R.string.processing_parity_screen_processing),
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
            // Header Graphic & Title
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
                    imageVector = ReelioIcons.Sparkles,
                    contentDescription = null,
                    size = 30.dp,
                    tint = ReelioTheme.colors.secondaryForeground
                )
            }

            Text(
                text = stringResource(R.string.processing_parity_heading),
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.4).sp,
                color = ReelioTheme.colors.foreground,
                modifier = Modifier.padding(top = 16.dp),
                textAlign = TextAlign.Center
            )

            Text(
                text = if (uiState.isCancelling) {
                    stringResource(R.string.processing_parity_cancelling)
                } else {
                    stringResource(R.string.processing_parity_description)
                },
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier
                    .padding(top = 5.dp)
                    .widthIn(max = 300.dp)
                    .fillMaxWidth(),
                textAlign = TextAlign.Center
            )

            // Stages Card
            Spacer(modifier = Modifier.height(26.dp))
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
                    .padding(16.dp)
            ) {
                ProcessingStepper(
                    currentStage = uiState.processingStage,
                    activeDetail = when (uiState.stageDetail) {
                        "extracting", "detecting" -> stringResource(R.string.processing_step_extracting)
                        "downloading_transcription_media", "downloading_video" -> stringResource(R.string.processing_step_downloading)
                        "transcribing" -> stringResource(R.string.processing_step_transcribing)
                        "generating" -> stringResource(R.string.processing_step_generating)
                        "syncing" -> stringResource(R.string.processing_step_saving)
                        else -> null
                    }
                )
            }

            // Info note
            Spacer(modifier = Modifier.height(21.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(ReelioTheme.colors.secondary)
                    .padding(13.dp)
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

                    Text(
                        text = stringResource(R.string.processing_parity_progress_callout),
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = ReelioTheme.colors.secondaryForeground,
                        textAlign = TextAlign.Start,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

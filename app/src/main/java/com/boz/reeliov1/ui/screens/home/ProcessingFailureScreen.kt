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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.processing.ProcessingErrorCodes
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ProcessingFailureScreen(
    viewModel: HomeViewModel,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    onRetry: () -> Unit,
    onBackToHome: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsState()
    val scrollState = rememberScrollState()
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

    BackHandler {
        viewModel.reset()
        onBackToHome()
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
                        role = Role.Button,
                        onClick = onBackToHome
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
            // Failure Graphic (72x72)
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
                text = stringResource(R.string.processing_parity_failure_heading),
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.4).sp,
                color = ReelioTheme.colors.foreground,
                modifier = Modifier.padding(top = 16.dp),
                textAlign = TextAlign.Center
            )

            Text(
                text = resolveErrorMessage(state.failureCode, state.failureMessage, state.failureReason),
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier
                    .padding(top = 5.dp)
                    .widthIn(max = 305.dp)
                    .fillMaxWidth(),
                textAlign = TextAlign.Center
            )

            // Suggestion Card
            Spacer(modifier = Modifier.height(21.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(ReelioTheme.colors.card)
                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(16.dp))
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
                        tint = ReelioTheme.colors.mutedForeground,
                        modifier = Modifier.padding(top = 1.dp)
                    )

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.processing_parity_what_you_can_try),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = ReelioTheme.colors.cardForeground
                        )
                        Text(
                            text = stringResource(failureHelp(state.failureCode, state.failureReason)),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.padding(top = 3.dp)
                        )
                    }
                }
            }

            // Actions
            Spacer(modifier = Modifier.height(21.dp))
            if (state.canRetry) {
                // Primary: Try again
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
                                onRetry()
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
            }

            // Secondary: Use another link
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
                            onBackToHome()
                        }
                    )
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.processing_parity_use_another_link),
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
private fun failureHelp(failureCode: String?, failureReason: DataFailure?): Int = when {
    // A missing, rejected or exhausted credential is not a problem with the link, so the generic
    // "check that the video is public" advice would send the user looking in the wrong place.
    failureCode == ProcessingErrorCodes.KEY_MISSING ||
        failureCode == ProcessingErrorCodes.CREDENTIAL_STORAGE ->
        R.string.processing_parity_failure_help_credential

    failureCode == ProcessingErrorCodes.AUTH_FAILED ||
        failureCode == ProcessingErrorCodes.INSUFFICIENT_CREDITS ||
        failureCode == ProcessingErrorCodes.RATE_LIMITED ->
        R.string.processing_parity_failure_help_credential_rejected

    failureReason == DataFailure.BACKEND_UNAVAILABLE -> R.string.processing_parity_failure_help_network
    failureReason == DataFailure.REDIS_UNAVAILABLE -> R.string.processing_parity_failure_help_database
    failureReason == DataFailure.MEDIA_UNAVAILABLE -> R.string.processing_parity_failure_help_media
    else -> R.string.processing_parity_failure_help
}

@Composable
private fun resolveErrorMessage(failureCode: String?, failureMessage: String?, failureReason: DataFailure?): String {
    processingErrorMessage(failureCode)?.let { return stringResource(it) }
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

/** Localized, provider-neutral message for an on-device processing failure code; never raw provider text. */
private fun processingErrorMessage(code: String?): Int? = when (code) {
    ProcessingErrorCodes.CREDENTIAL_STORAGE -> R.string.error_credential_storage
    ProcessingErrorCodes.KEY_MISSING -> R.string.error_openrouter_key_missing
    ProcessingErrorCodes.AUTH_FAILED -> R.string.error_openrouter_auth_failed
    ProcessingErrorCodes.INSUFFICIENT_CREDITS -> R.string.error_insufficient_credits
    ProcessingErrorCodes.RATE_LIMITED -> R.string.error_rate_limited
    ProcessingErrorCodes.MODEL_UNAVAILABLE -> R.string.error_model_unavailable
    ProcessingErrorCodes.INVALID_TRANSCRIPTION_INPUT -> R.string.error_invalid_transcription_input
    ProcessingErrorCodes.TRANSCRIPTION_FAILED -> R.string.error_transcription_failed
    ProcessingErrorCodes.GENERATION_FAILED -> R.string.error_generation_failed
    ProcessingErrorCodes.TIMEOUT -> R.string.error_timeout
    ProcessingErrorCodes.NETWORK -> R.string.error_network
    ProcessingErrorCodes.INVALID_MODEL_RESPONSE -> R.string.error_invalid_model_response
    else -> null
}

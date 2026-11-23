package com.boz.reeliov1.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun PrivacyPolicyScreen(
    onBackClick: () -> Unit
) {
    ReelioSettingsScaffold(
        title = stringResource(R.string.screen_privacy_title),
        onBackClick = onBackClick
    ) {
        // Main Title and Subtitle
        Column(modifier = Modifier.padding(top = 8.dp)) {
            Text(
                text = stringResource(R.string.privacy_main_title),
                style = ReelioTheme.typography.privacyMainTitle,
                color = ReelioTheme.colors.foreground
            )
            Text(
                text = stringResource(R.string.privacy_subtitle),
                style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        // Editorial Sections
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            EditorialSection(
                title = stringResource(R.string.privacy_section_processes_title),
                body = stringResource(R.string.privacy_section_processes_body)
            )

            EditorialSection(
                title = stringResource(R.string.privacy_section_transcript_title),
                body = stringResource(R.string.privacy_section_transcript_body)
            )

            EditorialSection(
                title = stringResource(R.string.privacy_section_credentials_title),
                body = stringResource(R.string.privacy_section_credentials_body)
            )

            EditorialSection(
                title = stringResource(R.string.privacy_section_storage_title),
                body = stringResource(R.string.privacy_section_storage_body)
            )

            EditorialSection(
                title = stringResource(R.string.privacy_section_errors_title),
                body = stringResource(R.string.privacy_section_errors_body)
            )
        }

        // Legal Note Box
        val legalShape = RoundedCornerShape(12.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(legalShape)
                .background(ReelioTheme.colors.secondary)
                .padding(13.dp)
        ) {
            Text(
                text = stringResource(R.string.privacy_legal_note),
                style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground
            )
        }
    }
}

@Composable
private fun EditorialSection(
    title: String,
    body: String
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = title,
            style = ReelioTheme.typography.settingRowTitle.copy(fontSize = 16.sp),
            color = ReelioTheme.colors.foreground
        )
        Text(
            text = body,
            style = ReelioTheme.typography.body,
            color = ReelioTheme.colors.mutedForeground,
            lineHeight = 22.sp
        )
    }
}

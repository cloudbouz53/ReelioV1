package com.boz.reeliov1.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.SettingsUiState
import com.boz.reeliov1.ui.components.ReelioInfoCallout
import com.boz.reeliov1.ui.components.ReelioRadioChoiceCard
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun AppLanguageScreen(
    state: SettingsUiState,
    onLanguageSelected: (AppLanguage) -> Unit,
    onBackClick: () -> Unit
) {
    ReelioSettingsScaffold(
        title = stringResource(R.string.screen_language_title),
        onBackClick = onBackClick
    ) {
        // Page Heading and Description
        Column(modifier = Modifier.padding(top = 8.dp)) {
            Text(
                text = stringResource(R.string.language_heading),
                style = ReelioTheme.typography.standardPageHeading,
                color = ReelioTheme.colors.foreground
            )
            Text(
                text = stringResource(R.string.language_description),
                style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        // Language Options
        Column(verticalArrangement = Arrangement.spacedBy(13.dp)) {
            // English
            ReelioRadioChoiceCard(
                title = stringResource(R.string.language_en_title),
                subtitle = stringResource(R.string.language_en_subtitle),
                selected = state.appLanguage == AppLanguage.ENGLISH,
                textTile = "EN",
                onClick = { onLanguageSelected(AppLanguage.ENGLISH) }
            )

            // Arabic
            ReelioRadioChoiceCard(
                title = stringResource(R.string.language_ar_title),
                subtitle = stringResource(R.string.language_ar_subtitle),
                selected = state.appLanguage == AppLanguage.ARABIC,
                textTile = "AR",
                onClick = { onLanguageSelected(AppLanguage.ARABIC) }
            )
        }

        // Information Callout
        ReelioInfoCallout(
            icon = ReelioIcons.InformationCircle,
            text = stringResource(R.string.language_callout)
        )
    }
}

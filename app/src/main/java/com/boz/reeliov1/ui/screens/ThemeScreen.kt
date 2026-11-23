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
import com.boz.reeliov1.data.SettingsUiState
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.ui.components.ReelioRadioChoiceCard
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ThemeScreen(
    state: SettingsUiState,
    onThemeSelected: (ThemeMode) -> Unit,
    onBackClick: () -> Unit
) {
    ReelioSettingsScaffold(
        title = stringResource(R.string.screen_theme_title),
        onBackClick = onBackClick
    ) {
        // Page Heading and Description
        Column(modifier = Modifier.padding(top = 8.dp)) {
            Text(
                text = stringResource(R.string.theme_heading),
                style = ReelioTheme.typography.standardPageHeading,
                color = ReelioTheme.colors.foreground
            )
            Text(
                text = stringResource(R.string.theme_description),
                style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        // Theme Options (3 Radio Choice Cards)
        Column(verticalArrangement = Arrangement.spacedBy(13.dp)) {
            // 1. System
            ReelioRadioChoiceCard(
                title = stringResource(R.string.theme_system_title),
                subtitle = stringResource(R.string.theme_system_subtitle),
                selected = state.themeMode == ThemeMode.SYSTEM,
                icon = ReelioIcons.ComputerSettings,
                onClick = { onThemeSelected(ThemeMode.SYSTEM) }
            )

            // 2. Light
            ReelioRadioChoiceCard(
                title = stringResource(R.string.theme_light_title),
                subtitle = stringResource(R.string.theme_light_subtitle),
                selected = state.themeMode == ThemeMode.LIGHT,
                icon = ReelioIcons.Sun,
                onClick = { onThemeSelected(ThemeMode.LIGHT) }
            )

            // 3. Dark
            ReelioRadioChoiceCard(
                title = stringResource(R.string.theme_dark_title),
                subtitle = stringResource(R.string.theme_dark_subtitle),
                selected = state.themeMode == ThemeMode.DARK,
                icon = ReelioIcons.Moon,
                onClick = { onThemeSelected(ThemeMode.DARK) }
            )
        }
    }
}

package com.boz.reeliov1.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.SettingsUiState
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.navigation.ReelioDestinations
import com.boz.reeliov1.ui.components.ReelioSectionLabel
import com.boz.reeliov1.ui.components.ReelioSettingsGroup
import com.boz.reeliov1.ui.components.ReelioSettingsRow
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.icons.ReelioIcons

@Composable
fun SettingsScreen(
    state: SettingsUiState,
    onNavigate: (String) -> Unit,
    recoveryAvailable: Boolean = false,
    recoveryCount: Int = 0
) {
    ReelioSettingsScaffold(
        title = stringResource(R.string.screen_settings_title),
        onBackClick = null, // Root screen: no back button
        applyBottomInsets = false,
        contentBottomPadding = 82.dp
    ) {
        // 0. ACCOUNT Section — the reachable entry point for authentication and cloud ownership.
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioSectionLabel(text = stringResource(R.string.account_section_label))
            ReelioSettingsGroup {
                Item {
                    ReelioSettingsRow(
                        title = stringResource(R.string.account_row_title),
                        icon = ReelioIcons.UserCircle,
                        onClick = { onNavigate(ReelioDestinations.ACCOUNT) }
                    )
                }
            }
        }

        // 1. GENERAL Section
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioSectionLabel(text = stringResource(R.string.section_general))
            ReelioSettingsGroup {
                Item {
                    val themeValue = when (state.themeMode) {
                        ThemeMode.SYSTEM -> stringResource(R.string.theme_system_title)
                        ThemeMode.LIGHT -> stringResource(R.string.theme_light_title)
                        ThemeMode.DARK -> stringResource(R.string.theme_dark_title)
                    }
                    ReelioSettingsRow(
                        title = stringResource(R.string.theme_row_title),
                        icon = ReelioIcons.Sun,
                        value = themeValue,
                        onClick = { onNavigate(ReelioDestinations.THEME) }
                    )
                }
                Item {
                    val langValue = when (state.appLanguage) {
                        AppLanguage.ENGLISH -> stringResource(R.string.language_en_title)
                        AppLanguage.ARABIC -> stringResource(R.string.language_ar_title)
                    }
                    ReelioSettingsRow(
                        title = stringResource(R.string.app_language_row_title),
                        icon = ReelioIcons.LanguageCircle,
                        value = langValue,
                        onClick = { onNavigate(ReelioDestinations.APP_LANGUAGE) }
                    )
                }
            }
        }

        // 2. AI SERVICES Section
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioSectionLabel(text = stringResource(R.string.section_ai_services))
            ReelioSettingsGroup {
                Item {
                    ReelioSettingsRow(
                        title = stringResource(R.string.credentials_security_row_title),
                        icon = ReelioIcons.Key,
                        onClick = { onNavigate(ReelioDestinations.CREDENTIALS_SECURITY) }
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioSectionLabel(text = stringResource(R.string.section_database_storage))
            ReelioSettingsGroup {
                Item {
                    ReelioSettingsRow(
                        title = stringResource(R.string.screen_data_management_title),
                        icon = ReelioIcons.Database,
                        onClick = { onNavigate(ReelioDestinations.DATA_MANAGEMENT) }
                    )
                }
                // T12: recovery entry. Shown only in a build whose capability can actually serve it;
                // the screen still renders an explicit unavailable state for a stale navigation.
                if (recoveryAvailable) {
                    Item {
                        ReelioSettingsRow(
                            title = if (recoveryCount > 0) {
                                stringResource(R.string.settings_recovery_row_title_count, recoveryCount)
                            } else {
                                stringResource(R.string.settings_recovery_row_title)
                            },
                            icon = ReelioIcons.Shield,
                            onClick = { onNavigate(ReelioDestinations.RECOVERY) }
                        )
                    }
                }
            }
        }

        // 3. SUPPORT & INFORMATION Section
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioSectionLabel(text = stringResource(R.string.section_support_info))
            ReelioSettingsGroup {
                Item {
                    ReelioSettingsRow(
                        title = stringResource(R.string.help_support_row_title),
                        icon = ReelioIcons.HelpCircle,
                        onClick = { onNavigate(ReelioDestinations.HELP_SUPPORT) }
                    )
                }
                Item {
                    ReelioSettingsRow(
                        title = stringResource(R.string.privacy_policy_row_title),
                        icon = ReelioIcons.Shield,
                        onClick = { onNavigate(ReelioDestinations.PRIVACY_POLICY) }
                    )
                }
                Item {
                    ReelioSettingsRow(
                        title = stringResource(R.string.about_reelio_row_title),
                        icon = ReelioIcons.InformationCircle,
                        onClick = { onNavigate(ReelioDestinations.ABOUT_REELIO) }
                    )
                }
            }
        }
    }
}

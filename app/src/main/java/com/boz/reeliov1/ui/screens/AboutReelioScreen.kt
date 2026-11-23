package com.boz.reeliov1.ui.screens

import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.BuildConfig
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.components.ReelioLogoIcon
import com.boz.reeliov1.ui.components.ReelioSectionLabel
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun AboutReelioScreen(
    onNavigateToPrivacy: () -> Unit,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val appVersion = remember(context) { getAppVersion(context) }

    ReelioSettingsScaffold(
        title = stringResource(R.string.screen_about_title),
        onBackClick = onBackClick
    ) {
        // Logo and Branding Header
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 21.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // 96x96dp Logo Tile
            val logoShape = RoundedCornerShape(24.dp)
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .clip(logoShape)
                    .background(ReelioTheme.colors.primary),
                contentAlignment = Alignment.Center
            ) {
                ReelioLogoIcon(
                    modifier = Modifier.size(60.dp),
                    contentDescription = null,
                    onPrimarySurface = true
                )
            }

            Spacer(modifier = Modifier.height(13.dp))

            // App Title
            Text(
                text = stringResource(R.string.about_app_title),
                style = ReelioTheme.typography.aboutTitle,
                color = ReelioTheme.colors.foreground
            )

            Spacer(modifier = Modifier.height(4.dp))

            // Tagline
            Text(
                text = stringResource(R.string.about_tagline),
                style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground
            )
        }

        // Product Description
        Text(
            text = stringResource(R.string.about_description),
            style = ReelioTheme.typography.body,
            color = ReelioTheme.colors.mutedForeground,
            lineHeight = 22.sp
        )

        // Information Card
        val cardShape = RoundedCornerShape(16.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .border(1.dp, ReelioTheme.colors.border, cardShape)
                .background(ReelioTheme.colors.card)
                .padding(13.dp)
        ) {
            InfoRow(
                label = stringResource(R.string.version_label),
                value = appVersion
            )
            HorizontalDivider(
                thickness = 1.dp,
                color = ReelioTheme.colors.border,
                modifier = Modifier.padding(vertical = 10.dp)
            )
            InfoRow(
                label = stringResource(R.string.languages_label),
                value = stringResource(R.string.languages_value)
            )
            HorizontalDivider(
                thickness = 1.dp,
                color = ReelioTheme.colors.border,
                modifier = Modifier.padding(vertical = 10.dp)
            )
            InfoRow(
                label = stringResource(R.string.theme_label),
                value = stringResource(R.string.theme_value)
            )
        }

        // Supported Discovery Flow Section
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioSectionLabel(text = stringResource(R.string.section_discovery_flow))

            Text(
                text = stringResource(R.string.discovery_flow_content),
                style = ReelioTheme.typography.body,
                color = ReelioTheme.colors.mutedForeground,
                lineHeight = 22.sp
            )
        }

        // Privacy Policy Button
        val privacyBtnShape = RoundedCornerShape(12.dp)
        val privacyInteraction = remember { MutableInteractionSource() }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 55.dp)
                .clip(privacyBtnShape)
                .border(1.dp, ReelioTheme.colors.border, privacyBtnShape)
                .background(ReelioTheme.colors.card)
                .clickable(
                    interactionSource = privacyInteraction,
                    indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                    onClick = onNavigateToPrivacy
                )
                .padding(13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ReelioIcon(
                imageVector = ReelioIcons.Shield,
                contentDescription = null,
                size = 22.dp,
                tint = ReelioTheme.colors.foreground
            )
            Spacer(modifier = Modifier.width(13.dp))
            Text(
                text = stringResource(R.string.privacy_policy_row_title),
                style = ReelioTheme.typography.settingRowTitle.copy(fontSize = 16.sp),
                color = ReelioTheme.colors.foreground,
                modifier = Modifier.weight(1f)
            )
            ReelioIcon(
                imageVector = ReelioIcons.DirectionalDisclosure(),
                contentDescription = null,
                size = 20.dp,
                tint = ReelioTheme.colors.mutedForeground
            )
        }
    }
}

@Composable
private fun InfoRow(
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = ReelioTheme.typography.settingRowTitle.copy(fontSize = 14.sp),
            color = ReelioTheme.colors.mutedForeground
        )
        Text(
            text = value,
            style = ReelioTheme.typography.settingRowTitle.copy(fontSize = 14.sp),
            color = ReelioTheme.colors.foreground
        )
    }
}

private fun getAppVersion(context: Context): String {
    return try {
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        packageInfo.versionName ?: BuildConfig.VERSION_NAME
    } catch (_: Exception) {
        BuildConfig.VERSION_NAME
    }
}

@file:Suppress("DEPRECATION")
package com.boz.reeliov1.ui.theme

import android.app.Activity
import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.WindowCompat
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.ThemeMode
import java.util.Locale

object ReelioTheme {
    val colors: ReelioColors
        @Composable
        @ReadOnlyComposable
        get() = LocalReelioColors.current

    val typography: ReelioTypography
        @Composable
        @ReadOnlyComposable
        get() = LocalReelioTypography.current

    val spacing: ReelioSpacing
        @Composable
        @ReadOnlyComposable
        get() = LocalReelioSpacing.current
}

@Composable
fun ReelioTheme(
    themeMode: ThemeMode = ThemeMode.LIGHT,
    language: AppLanguage = AppLanguage.ENGLISH,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val isDark = when (themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val reelioColors = if (isDark) DarkReelioColors else LightReelioColors
    val reelioTypography = getReelioTypography(isArabic = language == AppLanguage.ARABIC)
    val reelioSpacing = ReelioSpacing()
    val layoutDirection = if (language == AppLanguage.ARABIC) LayoutDirection.Rtl else LayoutDirection.Ltr

    val context = LocalContext.current
    val currentConfig = LocalConfiguration.current
    val targetLocale = Locale.forLanguageTag(if (language == AppLanguage.ARABIC) "ar" else "en")
    val localizedConfig = remember(currentConfig, language) {
        Configuration(currentConfig).apply {
            setLocale(targetLocale)
        }
    }
    val localizedContext = remember(context, language) {
        context.createConfigurationContext(localizedConfig)
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                window.statusBarColor = reelioColors.background.toArgb()
                window.navigationBarColor = reelioColors.background.toArgb()
                val insetsController = WindowCompat.getInsetsController(window, view)
                insetsController.isAppearanceLightStatusBars = !isDark
                insetsController.isAppearanceLightNavigationBars = !isDark
            }
        }
    }

    val materialColorScheme = if (isDark) {
        darkColorScheme(
            background = reelioColors.background,
            onBackground = reelioColors.foreground,
            surface = reelioColors.card,
            onSurface = reelioColors.cardForeground,
            primary = reelioColors.primary,
            onPrimary = reelioColors.primaryForeground,
            secondary = reelioColors.secondary,
            onSecondary = reelioColors.secondaryForeground,
            error = reelioColors.destructive,
            onError = reelioColors.destructiveForeground
        )
    } else {
        lightColorScheme(
            background = reelioColors.background,
            onBackground = reelioColors.foreground,
            surface = reelioColors.card,
            onSurface = reelioColors.cardForeground,
            primary = reelioColors.primary,
            onPrimary = reelioColors.primaryForeground,
            secondary = reelioColors.secondary,
            onSecondary = reelioColors.secondaryForeground,
            error = reelioColors.destructive,
            onError = reelioColors.destructiveForeground
        )
    }

    CompositionLocalProvider(
        LocalConfiguration provides localizedConfig,
        LocalContext provides localizedContext,
        LocalReelioColors provides reelioColors,
        LocalReelioTypography provides reelioTypography,
        LocalReelioSpacing provides reelioSpacing,
        LocalLayoutDirection provides layoutDirection
    ) {
        MaterialTheme(
            colorScheme = materialColorScheme,
            typography = MaterialTypography,
            content = content
        )
    }
}

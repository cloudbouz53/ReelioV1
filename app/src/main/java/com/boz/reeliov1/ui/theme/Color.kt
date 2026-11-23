package com.boz.reeliov1.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
data class ReelioColors(
    val background: Color,
    val foreground: Color,
    val card: Color,
    val cardForeground: Color,
    val popover: Color,
    val popoverForeground: Color,
    val primary: Color,
    val primaryForeground: Color,
    val secondary: Color,
    val secondaryForeground: Color,
    val muted: Color,
    val mutedForeground: Color,
    val accent: Color,
    val accentForeground: Color,
    val destructive: Color,
    val destructiveForeground: Color,
    val border: Color,
    val input: Color,
    val ring: Color,
    val isDark: Boolean
)

val LightReelioColors = ReelioColors(
    background = Color(0xFFFFFFFF),
    foreground = Color(0xFF0A0A0A),
    card = Color(0xFFFFFFFF),
    cardForeground = Color(0xFF0A0A0A),
    popover = Color(0xFFFFFFFF),
    popoverForeground = Color(0xFF0A0A0A),
    primary = Color(0xFF171717),
    primaryForeground = Color(0xFFFAFAFA),
    secondary = Color(0xFFF5F5F5),
    secondaryForeground = Color(0xFF171717),
    muted = Color(0xFFF5F5F5),
    mutedForeground = Color(0xFF737373),
    accent = Color(0xFFF5F5F5),
    accentForeground = Color(0xFF171717),
    destructive = Color(0xFFE7000B),
    destructiveForeground = Color(0xFFFFFFFF),
    border = Color(0xFFE5E5E5),
    input = Color(0xFFE5E5E5),
    ring = Color(0xFFA1A1A1),
    isDark = false
)

val DarkReelioColors = ReelioColors(
    background = Color(0xFF0A0A0A),
    foreground = Color(0xFFFAFAFA),
    card = Color(0xFF171717),
    cardForeground = Color(0xFFFAFAFA),
    popover = Color(0xFF171717),
    popoverForeground = Color(0xFFFAFAFA),
    primary = Color(0xFFE5E5E5),
    primaryForeground = Color(0xFF171717),
    secondary = Color(0xFF262626),
    secondaryForeground = Color(0xFFE5E5E5),
    muted = Color(0xFF262626),
    mutedForeground = Color(0xFFA1A1A1),
    accent = Color(0xFF262626),
    accentForeground = Color(0xFFE5E5E5),
    destructive = Color(0xFFEF4444),
    destructiveForeground = Color(0xFFFFFFFF),
    border = Color(0xFF262626),
    input = Color(0xFF262626),
    ring = Color(0xFF525252),
    isDark = true
)

val LocalReelioColors = staticCompositionLocalOf { LightReelioColors }

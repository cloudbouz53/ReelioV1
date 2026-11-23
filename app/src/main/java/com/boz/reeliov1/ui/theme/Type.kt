package com.boz.reeliov1.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R

val GeistFontFamily = FontFamily(
    Font(R.font.geist, weight = FontWeight.Normal),
    Font(R.font.geist, weight = FontWeight.Medium),
    Font(R.font.geist, weight = FontWeight.SemiBold),
    Font(R.font.geist, weight = FontWeight.Bold)
)

val NotoSansArabicFontFamily = FontFamily(
    Font(R.font.noto_sans_arabic, weight = FontWeight.Normal),
    Font(R.font.noto_sans_arabic, weight = FontWeight.Medium),
    Font(R.font.noto_sans_arabic, weight = FontWeight.SemiBold),
    Font(R.font.noto_sans_arabic, weight = FontWeight.Bold)
)

@Immutable
data class ReelioTypography(
    val appBarTitle: TextStyle,
    val standardPageHeading: TextStyle,
    val privacyMainTitle: TextStyle,
    val aboutTitle: TextStyle,
    val settingRowTitle: TextStyle,
    val sectionLabel: TextStyle,
    val supportingText: TextStyle,
    val body: TextStyle,
    val inputText: TextStyle,
    val buttonText: TextStyle
)

fun getReelioTypography(isArabic: Boolean): ReelioTypography {
    val family = if (isArabic) NotoSansArabicFontFamily else GeistFontFamily
    val lineHeightMultiplier = if (isArabic) 1.25f else 1.28f

    return ReelioTypography(
        appBarTitle = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.SemiBold,
            fontSize = 19.sp,
            lineHeight = (19 * lineHeightMultiplier).sp
        ),
        standardPageHeading = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.SemiBold,
            fontSize = 18.sp,
            lineHeight = (18 * lineHeightMultiplier).sp
        ),
        privacyMainTitle = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.SemiBold,
            fontSize = 21.sp,
            lineHeight = (21 * lineHeightMultiplier).sp
        ),
        aboutTitle = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.SemiBold,
            fontSize = 22.sp,
            lineHeight = (22 * lineHeightMultiplier).sp
        ),
        settingRowTitle = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.Medium,
            fontSize = 15.5.sp,
            lineHeight = (15.5f * lineHeightMultiplier).sp
        ),
        sectionLabel = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            letterSpacing = 0.5.sp
        ),
        supportingText = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.Normal,
            fontSize = 12.5.sp,
            lineHeight = (12.5f * (if (isArabic) 1.35f else 1.25f)).sp
        ),
        body = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.Normal,
            fontSize = 14.sp,
            lineHeight = (14 * (if (isArabic) 1.4f else 1.3f)).sp
        ),
        inputText = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.Normal,
            fontSize = 15.sp,
            lineHeight = (15 * lineHeightMultiplier).sp
        ),
        buttonText = TextStyle(
            fontFamily = family,
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.5.sp,
            lineHeight = (14.5f * lineHeightMultiplier).sp
        )
    )
}

val LocalReelioTypography = staticCompositionLocalOf { getReelioTypography(isArabic = false) }

val MaterialTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp
    )
)

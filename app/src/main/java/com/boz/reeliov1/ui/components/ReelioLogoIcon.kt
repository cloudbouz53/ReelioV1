package com.boz.reeliov1.ui.components

import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.theme.ReelioTheme

/**
 * Theme-aware Reelio logo icon.
 * Displays the black ninja logo in light mode and white ninja logo in dark mode.
 * 
 * @param modifier Modifier for sizing and positioning
 * @param contentDescription Accessibility description (defaults to app name)
 */
@Composable
fun ReelioLogoIcon(
    modifier: Modifier = Modifier,
    contentDescription: String? = stringResource(R.string.app_name),
    onPrimarySurface: Boolean = false
) {
    // On a primary-colored tile (black in light, white in dark) the logo must use the opposite variant.
    val useWhiteLogo = ReelioTheme.colors.isDark != onPrimarySurface
    val logoResource = if (useWhiteLogo) {
        R.drawable.ic_reelio_logo_dark  // white logo for dark theme
    } else {
        R.drawable.ic_reelio_logo_light  // black logo for light theme
    }

    Icon(
        painter = painterResource(logoResource),
        contentDescription = contentDescription,
        modifier = modifier,
        tint = Color.Unspecified  // Don't tint, use original colors from PNG
    )
}

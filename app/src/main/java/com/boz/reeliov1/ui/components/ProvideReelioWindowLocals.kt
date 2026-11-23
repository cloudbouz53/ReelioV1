package com.boz.reeliov1.ui.components

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MenuDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.PopupProperties

/**
 * Encapsulates the parent composition's active context, configuration, layout direction,
 * and density so they can be re-provided inside Compose subwindows (Dialogs, Popups, Dropdowns, Sheets).
 */
class ReelioWindowLocals(
    val context: Context,
    val configuration: Configuration,
    val layoutDirection: LayoutDirection,
    val density: Density
) {
    @Composable
    fun Provider(content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalContext provides context,
            LocalConfiguration provides configuration,
            LocalLayoutDirection provides layoutDirection,
            LocalDensity provides density,
            content = content
        )
    }
}

/**
 * Captures the current composition locals from the parent hierarchy before entering a subwindow.
 */
@Composable
fun rememberReelioWindowLocals(): ReelioWindowLocals {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val layoutDirection = LocalLayoutDirection.current
    val density = LocalDensity.current

    return ReelioWindowLocals(
        context = context,
        configuration = configuration,
        layoutDirection = layoutDirection,
        density = density
    )
}

/**
 * Drop-in wrapper around Compose's [Dialog] that automatically preserves the active locale,
 * string resources, RTL direction, and density inside the Dialog window.
 */
@Composable
fun ReelioDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit
) {
    val locals = rememberReelioWindowLocals()
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = properties
    ) {
        locals.Provider(content)
    }
}

/**
 * Drop-in wrapper around Compose's [DropdownMenu] that preserves the active locale,
 * string resources, RTL direction, and density inside the menu popup.
 */
@Composable
fun ReelioDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    scrollState: ScrollState = rememberScrollState(),
    properties: PopupProperties = PopupProperties(focusable = true),
    shape: Shape = MenuDefaults.shape,
    containerColor: Color = MenuDefaults.containerColor,
    tonalElevation: Dp = MenuDefaults.TonalElevation,
    shadowElevation: Dp = MenuDefaults.ShadowElevation,
    border: BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val locals = rememberReelioWindowLocals()
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        offset = offset,
        scrollState = scrollState,
        properties = properties,
        shape = shape,
        containerColor = containerColor,
        tonalElevation = tonalElevation,
        shadowElevation = shadowElevation,
        border = border
    ) {
        locals.Provider {
            content()
        }
    }
}

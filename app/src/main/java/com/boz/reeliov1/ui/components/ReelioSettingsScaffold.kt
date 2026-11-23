package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioSettingsScaffold(
    title: String,
    onBackClick: (() -> Unit)? = null,
    topBarTitleStyle: TextStyle = ReelioTheme.typography.appBarTitle,
    modifier: Modifier = Modifier,
    bottomBar: (@Composable () -> Unit)? = null,
    applyBottomInsets: Boolean = true,
    contentBottomPadding: Dp? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val scrollState = rememberScrollState()
    val isBottomNavOverlay = bottomBar != null && !applyBottomInsets
    val navBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(ReelioTheme.colors.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
        ) {
            // Global App Bar
            ReelioSettingsTopBar(
                title = title,
                onBackClick = onBackClick,
                titleStyle = topBarTitleStyle
            )

            // Scrollable Content
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .then(
                        if (bottomBar == null && applyBottomInsets) {
                            Modifier.navigationBarsPadding()
                        } else {
                            Modifier
                        }
                    )
                    .verticalScroll(scrollState)
                    .padding(
                        start = ReelioTheme.spacing.screenHorizontal,
                        end = ReelioTheme.spacing.screenHorizontal,
                        bottom = contentBottomPadding?.plus(navBottomInset) ?: when {
                            bottomBar == null -> ReelioTheme.spacing.screenBottom
                            isBottomNavOverlay -> 82.dp + navBottomInset
                            else -> 13.dp
                        }
                    ),
                verticalArrangement = Arrangement.spacedBy(ReelioTheme.spacing.sectionGap)
            ) {
                content()
            }

            // Bottom Bar for screens with action buttons
            if (bottomBar != null && applyBottomInsets) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                ) {
                    bottomBar()
                }
            }
        }
    }
}

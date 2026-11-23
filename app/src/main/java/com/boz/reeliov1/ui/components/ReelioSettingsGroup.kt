package com.boz.reeliov1.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun ReelioSettingsGroup(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(16.dp),
    elevation: Dp = 1.dp,
    content: @Composable ReelioSettingsGroupScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(
                elevation = elevation,
                shape = shape,
                ambientColor = Color.Black.copy(alpha = 0.05f),
                spotColor = Color.Black.copy(alpha = 0.05f)
            )
            .clip(shape)
            .border(1.dp, ReelioTheme.colors.border, shape)
            .background(ReelioTheme.colors.card)
    ) {
        val scope = ReelioSettingsGroupScopeImpl()
        scope.content()
    }
}

interface ReelioSettingsGroupScope {
    @Composable
    fun Item(content: @Composable () -> Unit)
}

private class ReelioSettingsGroupScopeImpl : ReelioSettingsGroupScope {
    private var isFirst = true

    @Composable
    override fun Item(content: @Composable () -> Unit) {
        if (!isFirst) {
            HorizontalDivider(
                thickness = 1.dp,
                color = ReelioTheme.colors.border
            )
        }
        isFirst = false
        content()
    }
}

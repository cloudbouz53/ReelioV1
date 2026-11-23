package com.boz.reeliov1.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun LibraryLoadStatus(loading: Boolean, onRetry: () -> Unit, reels: Boolean = false) {
    if (loading) {
        Column(verticalArrangement = Arrangement.spacedBy(CardGeometry.gap)) {
            repeat(2) {
                if (reels) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = CardGeometry.reelHeight)
                            .clip(RoundedCornerShape(CardGeometry.radius))
                            .background(ReelioTheme.colors.card).padding(CardGeometry.reelPadding),
                        horizontalArrangement = Arrangement.spacedBy(CardGeometry.gap),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Box {
                            ReuiSkeleton(Modifier.size(CardGeometry.thumbnailWidth, CardGeometry.thumbnailHeight), RoundedCornerShape(12.dp))
                            ReuiSkeleton(Modifier.align(androidx.compose.ui.Alignment.BottomEnd).padding(6.dp).size(32.dp, 16.dp), RoundedCornerShape(6.dp))
                        }
                        Column(Modifier.weight(1f).heightIn(min = CardGeometry.thumbnailHeight), verticalArrangement = Arrangement.SpaceBetween) {
                            Column {
                                ReuiSkeleton(Modifier.fillMaxWidth().height(20.dp))
                                Spacer(Modifier.height(4.dp))
                                ReuiSkeleton(Modifier.fillMaxWidth(.75f).height(14.dp))
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                ReuiSkeleton(Modifier.fillMaxWidth(.55f).height(13.dp))
                                ReuiSkeleton(Modifier.size(15.dp))
                            }
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(CardGeometry.gap)) {
                        repeat(2) {
                            CategoryCardSkeleton(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    } else {
        Column(Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
            Text(stringResource(R.string.library_load_unavailable), color = ReelioTheme.colors.foreground)
            TextButton(onClick = onRetry) { Text(stringResource(R.string.library_load_retry)) }
        }
    }
}

/** A single grid cell shared by initial and incremental category loading. */
@Composable
fun CategoryCardSkeleton(modifier: Modifier = Modifier) {
    Column(
        modifier.heightIn(min = CardGeometry.categoryHeight)
            .clip(RoundedCornerShape(CardGeometry.radius))
            .background(ReelioTheme.colors.card).padding(CardGeometry.categoryPadding),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            ReuiSkeleton(Modifier.size(42.dp), RoundedCornerShape(11.dp))
            ReuiSkeleton(Modifier.size(18.dp))
        }
        Spacer(Modifier.height(13.dp))
        Column {
            ReuiSkeleton(Modifier.fillMaxWidth(.8f).height(18.dp))
            Spacer(Modifier.height(3.dp))
            ReuiSkeleton(Modifier.fillMaxWidth(.6f).height(17.dp))
        }
        Spacer(Modifier.height(13.dp))
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            ReuiSkeleton(Modifier.width(42.dp).height(13.dp))
            ReuiSkeleton(Modifier.width(32.dp).height(13.dp))
        }
    }
}

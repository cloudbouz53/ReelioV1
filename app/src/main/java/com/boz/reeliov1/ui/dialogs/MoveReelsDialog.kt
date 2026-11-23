package com.boz.reeliov1.ui.dialogs

import com.boz.reeliov1.ui.components.localizedReelTitle
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import com.boz.reeliov1.ui.components.LibraryPagingFooter
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import com.boz.reeliov1.ui.components.LibraryOperationProgress
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.boz.reeliov1.ui.components.ReelioDialog
import androidx.compose.ui.res.stringResource
import com.boz.reeliov1.R
import com.boz.reeliov1.data.library.LibraryCategory
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.ui.components.ReelioIconTile
import com.boz.reeliov1.ui.components.ReelioPrimaryButton
import com.boz.reeliov1.ui.components.ReelioSecondaryButton
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme
import com.boz.reeliov1.ui.components.localizedSystemCategoryName

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MoveReelsDialog(
    sourceCategory: LibraryCategory?,
    allCategories: List<LibraryCategory>,
    reels: List<ReelItem>,
    onDismiss: () -> Unit,
    onConfirmMove: (selectedIds: Set<String>, destinationCategoryId: String) -> Unit,
    busy: Boolean = false,
    selectedIds: Set<String>, destinationCategoryId: String?,
    onToggleReel: (String) -> Unit, onDestination: (String) -> Unit,
    previousReels: Boolean = false, onPreviousReels: () -> Unit = {},
    previousCategories: Boolean = false, onPreviousCategories: () -> Unit = {},
    moreReels: Boolean = false, loadingReels: Boolean = false, reelsFailed: Boolean = false,
    onMoreReels: () -> Unit = {},
    moreCategories: Boolean = false, loadingCategories: Boolean = false, categoriesFailed: Boolean = false,
    onMoreCategories: () -> Unit = {}
) {
    if (sourceCategory == null) return

    val otherCategories = remember(allCategories, sourceCategory) {
        allCategories.filter { it.id != sourceCategory.id }
    }

    val isEnabled = selectedIds.isNotEmpty() && destinationCategoryId != null
    val buttonText = if (selectedIds.isNotEmpty()) {
        stringResource(R.string.move_reel_count, selectedIds.size)
    } else {
        stringResource(R.string.move_selected_reels)
    }

    val dialogShape = RoundedCornerShape(16.dp)
    val controlShape = RoundedCornerShape(10.dp)
    val innerCardShape = RoundedCornerShape(12.dp)

    ReelioDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                    .padding(horizontal = 21.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 680.dp)
                        .shadow(
                            elevation = 8.dp,
                            shape = dialogShape,
                            ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.12f)
                        )
                        .clip(dialogShape)
                        .border(1.dp, ReelioTheme.colors.border, dialogShape)
                        .background(ReelioTheme.colors.popover)
                        .padding(21.dp)
                ) {
                    LibraryOperationProgress(busy)
                    // Header Row (Icon Tile + Title + Close 'X' button)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ReelioIconTile(
                            icon = ReelioIcons.Move,
                            contentDescription = null,
                            tileSize = 40.dp,
                            iconSize = 20.dp,
                            backgroundColor = ReelioTheme.colors.secondary,
                            tint = ReelioTheme.colors.foreground
                        )
                        Spacer(modifier = Modifier.width(13.dp))
                        Text(
                            text = stringResource(R.string.move_reels),
                            style = ReelioTheme.typography.standardPageHeading,
                            color = ReelioTheme.colors.popoverForeground,
                            modifier = Modifier.weight(1f)
                        )

                        // Close Button
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(controlShape)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.1f)),
                                    onClick = onDismiss,
                    enabled = !busy
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Cancel,
                                contentDescription = stringResource(R.string.close),
                                size = 18.dp,
                                tint = ReelioTheme.colors.foreground
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(13.dp))

                    // Description
                    Text(
                        text = stringResource(R.string.move_reels_description),
                        style = ReelioTheme.typography.body,
                        color = ReelioTheme.colors.mutedForeground
                    )

                    Spacer(modifier = Modifier.height(17.dp))

                // Scrollable Content
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    // Reels Selection List (max-h ~ 285dp in HTML)
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 285.dp)
                    ) {
                        if (previousReels) item {
                            LibraryPagingFooter("previous-${reels.firstOrNull()?.id}", loadingReels, reelsFailed, onPreviousReels, onPreviousReels)
                        }
                        if (reels.isEmpty() && !loadingReels && !reelsFailed) item {
                            Text(
                                text = stringResource(R.string.no_reels_in_category_short),
                                style = ReelioTheme.typography.supportingText,
                                color = ReelioTheme.colors.mutedForeground,
                                modifier = Modifier.padding(vertical = 16.dp)
                            )
                        }
                        itemsIndexed(reels, key = { _, it -> it.id }) { index, reel ->
                                val isSelected = selectedIds.contains(reel.id)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = if (index < reels.lastIndex) 8.dp else 0.dp)
                                        .semantics { selected = isSelected }
                                        .clip(innerCardShape)
                                        .border(1.dp, ReelioTheme.colors.border, innerCardShape)
                                        .background(ReelioTheme.colors.card)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                                            enabled = !busy,
                                            onClick = {
                                                onToggleReel(reel.id)
                                            }
                                        )
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // Custom Checkbox
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .border(
                                                1.dp,
                                                if (isSelected) ReelioTheme.colors.primary else ReelioTheme.colors.border,
                                                RoundedCornerShape(6.dp)
                                            )
                                            .background(
                                                if (isSelected) ReelioTheme.colors.primary else ReelioTheme.colors.card
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (isSelected) {
                                            ReelioIcon(
                                                imageVector = ReelioIcons.Checkmark,
                                                contentDescription = null,
                                                size = 14.dp,
                                                tint = ReelioTheme.colors.primaryForeground
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.width(10.dp))

                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = localizedReelTitle(reel),
                                            style = ReelioTheme.typography.body.copy(
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium
                                            ),
                                            color = ReelioTheme.colors.cardForeground,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = reel.meta,
                                            style = ReelioTheme.typography.supportingText.copy(fontSize = 11.sp),
                                            color = ReelioTheme.colors.mutedForeground,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 2.dp)
                                        )
                                    }
                                }
                            }
                        if (moreReels || loadingReels || reelsFailed) item {
                            LibraryPagingFooter(if (moreReels) reels.lastOrNull()?.id ?: "reels" else null, loadingReels, reelsFailed, onMoreReels, onMoreReels)
                        }
                    }

                    Spacer(modifier = Modifier.height(17.dp))

                    // Move to Section
                    Text(
                        text = stringResource(R.string.move_to),
                        style = ReelioTheme.typography.body.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        color = ReelioTheme.colors.foreground
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // Destination Category Chips
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
                      if (previousCategories) item {
                        LibraryPagingFooter("previous-${otherCategories.firstOrNull()?.id}", loadingCategories, categoriesFailed, onPreviousCategories, onPreviousCategories)
                      }
                      item(key = "destinations") {
                       FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        otherCategories.forEach { destCat ->
                            val isDestSelected = destinationCategoryId == destCat.id
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 36.dp)
                                    .clip(CircleShape)
                                    .border(
                                        1.dp,
                                        if (isDestSelected) ReelioTheme.colors.primary else ReelioTheme.colors.border,
                                        CircleShape
                                    )
                                    .background(
                                        if (isDestSelected) ReelioTheme.colors.primary else ReelioTheme.colors.card
                                    )
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.1f)),
                                        onClick = { onDestination(destCat.id) }
                                    )
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = localizedSystemCategoryName(destCat.id, destCat.name),
                                    style = ReelioTheme.typography.body.copy(
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    ),
                                    color = if (isDestSelected) ReelioTheme.colors.primaryForeground else ReelioTheme.colors.foreground,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                       }
                      }
                      if (moreCategories || loadingCategories || categoriesFailed) item {
                        LibraryPagingFooter(if (moreCategories) otherCategories.lastOrNull()?.id ?: "categories" else null, loadingCategories, categoriesFailed, onMoreCategories, onMoreCategories)
                      }
                    }
                }

                Spacer(modifier = Modifier.height(21.dp))

                // Action Buttons
                ReelioPrimaryButton(
                    text = buttonText,
                    enabled = isEnabled && !busy && !loadingReels && !loadingCategories,
                    onClick = {
                        destinationCategoryId?.let { destId ->
                            onConfirmMove(selectedIds, destId)
                        }
                    },
                    minHeight = 48.dp
                )

                Spacer(modifier = Modifier.height(8.dp))

                ReelioSecondaryButton(
                    text = stringResource(R.string.cancel),
                    onClick = onDismiss,
                    enabled = !busy
                )
            }
        }
    }
}

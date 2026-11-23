package com.boz.reeliov1.ui.screens

import com.boz.reeliov1.ui.components.localizedReelTitle
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import com.boz.reeliov1.data.library.UNFILED
import com.boz.reeliov1.ui.components.LibraryPagingFooter
import com.boz.reeliov1.ui.components.LibraryOperationProgress
import com.boz.reeliov1.ui.components.LibraryError
import com.boz.reeliov1.ui.components.LibraryThumbnail
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import com.boz.reeliov1.ui.components.ReelioDropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.LibraryCategory
import com.boz.reeliov1.data.library.LibraryViewModel
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.ui.dialogs.DeleteCategoryDialog
import com.boz.reeliov1.ui.dialogs.DeleteSelectionDialog
import com.boz.reeliov1.ui.dialogs.MoveReelsDialog
import com.boz.reeliov1.ui.dialogs.RenameCategoryDialog
import com.boz.reeliov1.ui.components.localizedReelioDate
import com.boz.reeliov1.ui.components.localizedSystemCategoryDescription
import com.boz.reeliov1.ui.components.localizedSystemCategoryName
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme
import com.boz.reeliov1.ui.components.LibraryLoadStatus
import com.boz.reeliov1.ui.components.CardGeometry
import com.boz.reeliov1.R
import androidx.activity.compose.BackHandler

@Composable
@OptIn(ExperimentalFoundationApi::class)
fun CategoryDetailsScreen(
    categoryId: String,
    viewModel: LibraryViewModel,
    onBackClick: () -> Unit,
    onNavigateToVideo: (String) -> Unit,
    modifier: Modifier = Modifier,
    onCategoryRenamed: (String) -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsState()
    var isMenuExpanded by remember { mutableStateOf(false) }
    val selectedReelIds = uiState.selectedReelIds
    var isDeleteSelectionDialogOpen by remember { mutableStateOf(false) }
    val isSelectionMode = selectedReelIds.isNotEmpty()
    fun toggleSelection(id: String) = viewModel.toggleReelSelection(id)
    BackHandler(enabled = isSelectionMode) { viewModel.clearReelSelection() }
    LaunchedEffect(categoryId) { viewModel.openCategory(categoryId) }
    DisposableEffect(categoryId) { onDispose { viewModel.leaveCategory(categoryId) } }
    LaunchedEffect(uiState.activeCategoryId, uiState.categoryFailure) {
        if (uiState.activeCategoryId == null && uiState.categoryFailure == DataFailure.NOT_FOUND) {
            onBackClick()
        }
    }
    LaunchedEffect(selectedReelIds) { if (selectedReelIds.isEmpty()) isDeleteSelectionDialogOpen = false }
    val category = uiState.activeCategory ?: LibraryCategory(categoryId, "", 0)
    val displayCategoryName = localizedSystemCategoryName(category.id, category.name)
    val displayCategoryDescription = localizedSystemCategoryDescription(category.id, category.desc)
    val allCategoryReels = uiState.categoryReels
    val filteredReels = allCategoryReels

    val controlShape = RoundedCornerShape(10.dp)
    val cardShape = RoundedCornerShape(24.dp)
    val searchShape = RoundedCornerShape(12.dp)

    Box(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .background(ReelioTheme.colors.background)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 1. Header (66dp minHeight, statusBarsPadding)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ReelioTheme.colors.background)
                    .statusBarsPadding()
                    .heightIn(min = 66.dp)
                    .padding(horizontal = 13.dp),
                contentAlignment = Alignment.Center
            ) {
                if (isSelectionMode) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier.size(44.dp).clip(controlShape).clickable { viewModel.clearReelSelection() },
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(ReelioIcons.Cancel, stringResource(R.string.selection_exit), size = 20.dp, tint = ReelioTheme.colors.foreground)
                        }
                        Text(
                            text = pluralStringResource(R.plurals.selected_count, selectedReelIds.size, selectedReelIds.size),
                            style = ReelioTheme.typography.appBarTitle.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                            color = ReelioTheme.colors.foreground
                        )
                        Box(
                            modifier = Modifier.size(44.dp).clip(controlShape).clickable { isDeleteSelectionDialogOpen = true },
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(ReelioIcons.Delete, stringResource(R.string.delete), size = 20.dp, tint = ReelioTheme.colors.destructive)
                        }
                    }
                } else {
                // Back Button (Leading)
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(44.dp)
                        .clip(controlShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.1f)),
                            onClick = onBackClick
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    ReelioIcon(
                        imageVector = ReelioIcons.DirectionalBack(),
                        contentDescription = stringResource(R.string.back_to_library),
                        size = 20.dp,
                        tint = ReelioTheme.colors.foreground
                    )
                }

                // Centered Category Name
                Text(
                    text = displayCategoryName,
                    style = ReelioTheme.typography.appBarTitle.copy(
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = ReelioTheme.colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 56.dp)
                )

                // 3-Dot More Button (Trailing) with Dropdown Menu
                Box(
                    modifier = Modifier.align(Alignment.CenterEnd)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(controlShape)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.1f)),
                                onClick = { isMenuExpanded = !isMenuExpanded }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.MoreVertical,
                            contentDescription = stringResource(R.string.category_actions),
                            size = 20.dp,
                            tint = ReelioTheme.colors.foreground
                        )
                    }

                    // Dropdown Menu matching #categoryMenu styling (w: 194dp, rounded: 14dp)
                    ReelioDropdownMenu(
                        expanded = isMenuExpanded,
                        onDismissRequest = { isMenuExpanded = false },
                        offset = DpOffset(x = 0.dp, y = 4.dp),
                        shape = RoundedCornerShape(14.dp),
                        containerColor = ReelioTheme.colors.popover,
                        tonalElevation = 0.dp,
                        shadowElevation = 2.dp,
                        modifier = Modifier
                            .width(194.dp)
                            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(14.dp))
                            .padding(6.dp)
                    ) {
                        // Rename category
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                                    onClick = {
                                        isMenuExpanded = false
                                        viewModel.openRenameCategoryDialog(category)
                                    }
                                )
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Edit,
                                contentDescription = null,
                                size = 17.dp,
                                tint = ReelioTheme.colors.foreground
                            )
                            Text(
                                text = stringResource(R.string.rename_category),
                                style = ReelioTheme.typography.body.copy(fontSize = 13.sp, lineHeight = 17.sp),
                                color = ReelioTheme.colors.popoverForeground,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        // Move Reels
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                                    onClick = {
                                        isMenuExpanded = false
                                        viewModel.openMoveReelsDialog(category)
                                    }
                                )
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Move,
                                contentDescription = null,
                                size = 17.dp,
                                tint = ReelioTheme.colors.foreground
                            )
                            Text(
                                text = stringResource(R.string.move_reels),
                                style = ReelioTheme.typography.body.copy(fontSize = 13.sp, lineHeight = 17.sp),
                                color = ReelioTheme.colors.popoverForeground,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 4.dp),
                            thickness = 1.dp,
                            color = ReelioTheme.colors.border
                        )

                        // Delete category (Destructive)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(color = ReelioTheme.colors.destructive.copy(alpha = 0.08f)),
                                    onClick = {
                                        isMenuExpanded = false
                                        viewModel.openDeleteCategoryDialog(category)
                                    }
                                )
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Delete,
                                contentDescription = null,
                                size = 17.dp,
                                tint = ReelioTheme.colors.destructive
                            )
                            Text(
                                text = stringResource(R.string.delete_category),
                                style = ReelioTheme.typography.body.copy(fontSize = 13.sp, lineHeight = 17.sp),
                                color = ReelioTheme.colors.destructive,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
                }
            }

            // 2. Main Scrollable Content with navigationBarsPadding
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 21.dp),
                contentPadding = PaddingValues(top = 5.dp, bottom = 34.dp)
            ) {
              item {
                LibraryOperationProgress(uiState.mutating)
                // Category Header Card (24dp rounded, p: 16dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .shadow(
                            elevation = 2.dp,
                            shape = cardShape,
                            ambientColor = Color.Black.copy(alpha = 0.04f)
                        )
                        .clip(cardShape)
                        .border(1.dp, ReelioTheme.colors.border, cardShape)
                        .background(ReelioTheme.colors.card)
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(13.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(ReelioTheme.colors.secondary),
                        contentAlignment = Alignment.Center
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.getIconByName(category.icon),
                            contentDescription = null,
                            size = 23.dp,
                            tint = ReelioTheme.colors.foreground
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = displayCategoryName,
                                style = ReelioTheme.typography.standardPageHeading.copy(
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = ReelioTheme.colors.cardForeground,
                                modifier = Modifier.weight(1f, fill = false),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(ReelioTheme.colors.secondary)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = pluralStringResource(R.plurals.reel_count, category.count, category.count),
                                    style = ReelioTheme.typography.body.copy(
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium
                                    ),
                                    color = ReelioTheme.colors.secondaryForeground,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        if (category.desc.isNotEmpty()) {
                            Text(
                                text = displayCategoryDescription,
                                style = ReelioTheme.typography.supportingText.copy(
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp
                                ),
                                color = ReelioTheme.colors.mutedForeground,
                                modifier = Modifier.padding(top = 5.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(21.dp))

                // Search in Category (52dp minHeight, 12dp radius)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 52.dp)
                        .clip(searchShape)
                        .border(1.dp, ReelioTheme.colors.input, searchShape)
                        .background(ReelioTheme.colors.background)
                        .padding(horizontal = 13.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ReelioIcon(
                        imageVector = ReelioIcons.Search,
                        contentDescription = null,
                        size = 18.dp,
                        tint = ReelioTheme.colors.mutedForeground
                    )

                    Spacer(modifier = Modifier.width(10.dp))

                    BasicTextField(
                        value = uiState.categorySearchQuery,
                        onValueChange = { viewModel.setCategorySearchQuery(it) },
                        singleLine = true,
                        textStyle = ReelioTheme.typography.inputText.copy(
                            fontSize = 14.sp,
                            color = ReelioTheme.colors.foreground
                        ),
                        cursorBrush = SolidColor(ReelioTheme.colors.primary),
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        decorationBox = { innerTextField ->
                            if (uiState.categorySearchQuery.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.search_in_category, displayCategoryName),
                                    style = ReelioTheme.typography.inputText.copy(
                                        fontSize = 14.sp,
                                        color = ReelioTheme.colors.mutedForeground
                                    ),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            innerTextField()
                        }
                    )

                    if (uiState.categorySearchQuery.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(controlShape)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.1f)),
                                    onClick = { viewModel.setCategorySearchQuery("") }
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Cancel,
                                contentDescription = stringResource(R.string.clear_search),
                                size = 16.dp,
                                tint = ReelioTheme.colors.mutedForeground
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(21.dp))

                // Saved Reels Section Header + Sort Button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.saved_reels),
                            style = ReelioTheme.typography.standardPageHeading.copy(
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = ReelioTheme.colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val countText = if (uiState.categorySearchQuery.isNotEmpty()) {
                            "${pluralStringResource(R.plurals.match_count, uiState.matchCount, uiState.matchCount)} $displayCategoryName"
                        } else {
                            pluralStringResource(R.plurals.reel_count, category.count, category.count)
                        }
                        Text(
                            text = countText,
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.padding(top = 3.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    // Sort Button (Newest / Oldest)
                    Row(
                        modifier = Modifier
                            .defaultMinSize(minHeight = 40.dp)
                            .clip(controlShape)
                            .border(1.dp, ReelioTheme.colors.border, controlShape)
                            .background(ReelioTheme.colors.card)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                                onClick = { viewModel.toggleCategorySort() }
                            )
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.ArrowUpDown,
                            contentDescription = stringResource(R.string.change_sort_order),
                            size = 16.dp,
                            tint = ReelioTheme.colors.foreground
                        )
                        Text(
                            text = stringResource(if (uiState.categorySortMode == "newest") R.string.sort_newest else R.string.sort_oldest),
                            style = ReelioTheme.typography.body.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            color = ReelioTheme.colors.foreground,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                Spacer(modifier = Modifier.height(13.dp))

                // Reels List or Empty State
                if (uiState.categoryLoading) {
                    LibraryLoadStatus(true, viewModel::reloadCategory, reels = true)
                } else if (uiState.categoryFailure != null && allCategoryReels.isEmpty()) {
                    LibraryError(uiState.categoryFailure, viewModel::reloadCategory)
                } else if (allCategoryReels.isEmpty() && uiState.categorySearchQuery.isBlank()) {
                    // Empty Category State
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 380.dp)
                            .padding(vertical = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(ReelioTheme.colors.secondary),
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Folder,
                                contentDescription = null,
                                size = 27.dp,
                                tint = ReelioTheme.colors.foreground
                            )
                        }

                        Spacer(modifier = Modifier.height(13.dp))

                        Text(
                            text = stringResource(R.string.no_reels_in_category),
                            style = ReelioTheme.typography.standardPageHeading.copy(fontSize = 17.sp),
                            color = ReelioTheme.colors.foreground
                        )

                        Text(
                            text = stringResource(R.string.no_reels_in_category_description),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 13.sp, lineHeight = 20.sp),
                            color = ReelioTheme.colors.mutedForeground,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .padding(top = 5.dp)
                                .widthIn(max = 285.dp)
                                .fillMaxWidth()
                        )
                    }
                } else if (filteredReels.isEmpty()) {
                    // No Search Results State
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 340.dp)
                            .padding(vertical = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(ReelioTheme.colors.secondary),
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.SearchEmpty,
                                contentDescription = null,
                                size = 26.dp,
                                tint = ReelioTheme.colors.foreground
                            )
                        }

                        Spacer(modifier = Modifier.height(13.dp))

                        Text(
                            text = stringResource(R.string.no_matching_reels),
                            style = ReelioTheme.typography.standardPageHeading.copy(fontSize = 17.sp),
                            color = ReelioTheme.colors.foreground
                        )

                        Text(
                            text = stringResource(R.string.try_different_category_search),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 13.sp, lineHeight = 20.sp),
                            color = ReelioTheme.colors.mutedForeground,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .padding(top = 5.dp)
                                .widthIn(max = 270.dp)
                                .fillMaxWidth()
                        )
                    }
                }
              }
              item(key = "previous") {
                if (uiState.previousReels) LibraryPagingFooter("previous-${filteredReels.firstOrNull()?.id}",
                    uiState.categoryLoadingMore || uiState.categoryRefreshing, uiState.categoryFailure != null, viewModel::loadPreviousReels, viewModel::loadPreviousReels,
                    loadingContent = {
                        LibraryLoadStatus(true, viewModel::reloadCategory, reels = true)
                        if (filteredReels.isNotEmpty()) Spacer(Modifier.height(CardGeometry.gap))
                    })
              }
              itemsIndexed(filteredReels, key = { _, reel -> reel.id }) { index, reel ->
                ReelCard(reel, reel.id in selectedReelIds,
                    onClick = { if (isSelectionMode) toggleSelection(reel.id) else onNavigateToVideo(reel.id) },
                    onLongClick = { if (!isSelectionMode) toggleSelection(reel.id) },
                    thumbnail = { LibraryThumbnail(reel, viewModel::resolveThumbnail) },
                    modifier = Modifier.padding(bottom = if (index < filteredReels.lastIndex) 12.dp else 0.dp))
              }
              item {
                LibraryPagingFooter(uiState.nextReelCursor, uiState.categoryLoadingMore || uiState.categoryRefreshing,
                    uiState.categoryFailure != null && filteredReels.isNotEmpty(), viewModel::loadMoreReels, viewModel::reloadCategory,
                    loadingContent = {
                        if (filteredReels.isNotEmpty()) Spacer(Modifier.height(CardGeometry.gap))
                        LibraryLoadStatus(true, viewModel::reloadCategory, reels = true)
                    })
              }
            }
        }

        // Dialogs connected to Category Details
        RenameCategoryDialog(
            category = uiState.renameCategoryTarget,
            onDismiss = { viewModel.closeRenameCategoryDialog() },
            busy = uiState.mutating,
            onConfirm = { newName ->
                uiState.renameCategoryTarget?.let { cat ->
                    viewModel.renameCategory(cat.id, newName, onCategoryRenamed)
                }
            }
        )

        DeleteCategoryDialog(
            category = uiState.deleteCategoryTarget,
            onDismiss = { viewModel.closeDeleteCategoryDialog() },
            busy = uiState.mutating,
            onConfirm = {
                uiState.deleteCategoryTarget?.let { cat ->
                    viewModel.deleteCategory(cat.id, onDeleted = onBackClick)
                }
            }
        )

        MoveReelsDialog(
            sourceCategory = uiState.moveReelsTarget,
            allCategories = uiState.destinations,
            reels = uiState.moveReels,
            onDismiss = { viewModel.closeMoveReelsDialog() },
            busy = uiState.mutating,
            selectedIds = uiState.moveSelectedIds,
            destinationCategoryId = uiState.moveDestinationId,
            onToggleReel = viewModel::toggleMoveSelection,
            onDestination = viewModel::selectMoveDestination,
            previousReels = uiState.previousMoveReels,
            onPreviousReels = { viewModel.loadMoveReels(previous = true) },
            previousCategories = uiState.previousDestinations,
            onPreviousCategories = { viewModel.loadDestinations(previous = true) },
            moreReels = uiState.moveCursor != null,
            loadingReels = uiState.moveLoading,
            reelsFailed = uiState.moveFailure != null,
            onMoreReels = { viewModel.loadMoveReels(more = uiState.moveCursor != null) },
            moreCategories = uiState.destinationCursor != null,
            loadingCategories = uiState.destinationsLoading,
            categoriesFailed = uiState.destinationFailure != null,
            onMoreCategories = { viewModel.loadDestinations(more = uiState.destinationCursor != null) },
            onConfirmMove = { selectedIds, destinationCategoryId ->
                uiState.moveReelsTarget?.let { cat ->
                    viewModel.moveReels(cat.id, selectedIds, destinationCategoryId)
                }
            }
        )
        DeleteSelectionDialog(
            visible = isDeleteSelectionDialogOpen,
            isCategorySelection = false,
            selectedCount = selectedReelIds.size,
            onDismiss = { isDeleteSelectionDialogOpen = false },
            busy = uiState.mutating,
            onConfirm = {
                viewModel.deleteReels(categoryId, selectedReelIds)
                isDeleteSelectionDialogOpen = false
            }
        )
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun ReelCard(
    reel: ReelItem,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    thumbnail: @Composable () -> Unit = {}
) {
    val cardShape = RoundedCornerShape(CardGeometry.radius)
    val thumbShape = RoundedCornerShape(12.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag("reel-${reel.id}")
            .semantics { this.selected = selected }
            .heightIn(min = CardGeometry.reelHeight)
            .shadow(
                elevation = 2.dp,
                shape = cardShape,
                ambientColor = Color.Black.copy(alpha = 0.05f)
            )
            .clip(cardShape)
            .border(1.dp, if (selected) ReelioTheme.colors.primary else ReelioTheme.colors.border, cardShape)
            .background(if (selected) ReelioTheme.colors.secondary else ReelioTheme.colors.card)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(CardGeometry.reelPadding),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Thumbnail: 112x84dp, rounded 12dp
        Box(
            modifier = Modifier
                .size(width = CardGeometry.thumbnailWidth, height = CardGeometry.thumbnailHeight)
                .clip(thumbShape)
                .background(ReelioTheme.colors.secondary),
            contentAlignment = Alignment.Center
        ) {
            // Inner icon tile (36x36dp, rounded 10dp)
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                    .background(ReelioTheme.colors.card),
                contentAlignment = Alignment.Center
            ) {
                ReelioIcon(
                    imageVector = ReelioIcons.getIconByName(reel.icon),
                    contentDescription = null,
                    size = 19.dp,
                    tint = ReelioTheme.colors.secondaryForeground
                )
            }

            thumbnail()

            // Duration Badge: bottom 6dp, end 6dp
            if (reel.duration.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(ReelioTheme.colors.primary)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = reel.duration,
                        style = ReelioTheme.typography.body.copy(
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        color = ReelioTheme.colors.primaryForeground
                    )
                }
            }
        }

        // Info Column
        Column(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 84.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = localizedReelTitle(reel),
                    style = ReelioTheme.typography.standardPageHeading.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 20.sp
                    ),
                    color = ReelioTheme.colors.cardForeground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Text(
                    text = reel.meta,
                    style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                    color = ReelioTheme.colors.mutedForeground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            // Bottom Row: Saved date + Right Arrow
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.saved_on, localizedReelioDate(reel.date)),
                    style = ReelioTheme.typography.supportingText.copy(fontSize = 11.sp),
                    color = ReelioTheme.colors.mutedForeground,
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )

                ReelioIcon(
                    imageVector = if (selected) ReelioIcons.Checkmark else ReelioIcons.DirectionalDisclosure(),
                    contentDescription = null,
                    size = 15.dp,
                    tint = if (selected) ReelioTheme.colors.foreground else ReelioTheme.colors.mutedForeground
                )
            }
        }
    }
}

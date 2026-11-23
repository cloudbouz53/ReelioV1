package com.boz.reeliov1.ui.screens

import androidx.compose.foundation.background
import com.boz.reeliov1.ui.components.LibraryReelResultCard
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import com.boz.reeliov1.data.library.UNFILED
import com.boz.reeliov1.ui.components.LibraryPagingFooter
import com.boz.reeliov1.ui.components.LibraryOperationProgress
import com.boz.reeliov1.ui.components.LibraryError
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.boz.reeliov1.data.library.LibraryCategory
import com.boz.reeliov1.data.library.LibraryViewModel
import com.boz.reeliov1.ui.dialogs.CreateCategoryDialog
import com.boz.reeliov1.ui.dialogs.DeleteSelectionDialog
import com.boz.reeliov1.ui.components.localizedReelioDate
import com.boz.reeliov1.ui.components.localizedSystemCategoryDescription
import com.boz.reeliov1.ui.components.localizedSystemCategoryName
import com.boz.reeliov1.ui.components.LibraryLoadStatus
import com.boz.reeliov1.ui.components.CategoryCardSkeleton
import com.boz.reeliov1.ui.components.CardGeometry
import com.boz.reeliov1.R
import androidx.activity.compose.BackHandler
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
@OptIn(ExperimentalFoundationApi::class)
fun LibraryScreen(
    viewModel: LibraryViewModel,
    onNavigateToCategory: (String) -> Unit,
    onNavigateToVideo: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    LaunchedEffect(viewModel) { viewModel.openLibrary() }
    DisposableEffect(viewModel) { onDispose { viewModel.leaveLibrary() } }
    val selectedCategoryIds = uiState.selectedCategoryIds
    var isDeleteDialogOpen by remember { mutableStateOf(false) }
    val isSelectionMode = selectedCategoryIds.isNotEmpty()
    fun toggleSelection(id: String) = viewModel.toggleCategorySelection(id)
    BackHandler(enabled = isSelectionMode) { viewModel.clearCategorySelection() }
    LaunchedEffect(selectedCategoryIds) { if (selectedCategoryIds.isEmpty()) isDeleteDialogOpen = false }
    val navBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomNavPadding = 70.dp + navBottomInset
    val unfiled = if (uiState.unfiledCount > 0 && uiState.librarySearchQuery.isBlank())
        listOf(LibraryCategory(UNFILED, "", uiState.unfiledCount, recentAt = uiState.unfiledRecentAt)) else emptyList()
    val filteredCategories = uiState.categories + unfiled
    val showCategorySkeletons = (uiState.loadingMore || uiState.rootRefreshing) && !uiState.loadFailed && filteredCategories.isNotEmpty()
    // Complete the current row, then show one full row of placeholders.
    val categorySlots: List<LibraryCategory?> = filteredCategories +
        List<LibraryCategory?>(if (showCategorySkeletons) 4 - filteredCategories.size % 2 else 0) { null }
    val totalSavedReels = uiState.reelCount
    val autocompleteResults = uiState.autocompleteResults

    val controlShape = RoundedCornerShape(10.dp)
    val cardShape = RoundedCornerShape(24.dp)
    val searchShape = RoundedCornerShape(12.dp)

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
            // 1. Header (Library + New button) with statusBarsPadding
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ReelioTheme.colors.background)
                    .statusBarsPadding()
                    .heightIn(min = 66.dp)
                    .padding(horizontal = 21.dp, vertical = 8.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (isSelectionMode) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier.size(44.dp).clip(controlShape).clickable { viewModel.clearCategorySelection() },
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(ReelioIcons.Cancel, stringResource(R.string.selection_exit), size = 20.dp, tint = ReelioTheme.colors.foreground)
                        }
                        Text(
                            text = pluralStringResource(R.plurals.selected_count, selectedCategoryIds.size, selectedCategoryIds.size),
                            style = ReelioTheme.typography.appBarTitle.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                            color = ReelioTheme.colors.foreground
                        )
                        Box(
                            modifier = Modifier.size(44.dp).clip(controlShape).clickable { isDeleteDialogOpen = true },
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(ReelioIcons.Delete, stringResource(R.string.delete), size = 20.dp, tint = ReelioTheme.colors.destructive)
                        }
                    }
                } else Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.nav_library),
                            style = ReelioTheme.typography.appBarTitle.copy(
                                fontSize = 22.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = ReelioTheme.colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(R.string.library_subtitle),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.padding(top = 2.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    // "+ New" button (minHeight: 44dp, px: 13dp, rounded: 10dp, bg: primary)
                    Row(
                        modifier = Modifier
                            .testTag("library-new")
                            .defaultMinSize(minHeight = 44.dp)
                            .clip(controlShape)
                            .background(ReelioTheme.colors.primary)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(color = ReelioTheme.colors.primaryForeground.copy(alpha = 0.2f)),
                                onClick = { viewModel.openCreateCategoryDialog() }
                            )
                            .padding(horizontal = 13.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.Add,
                            contentDescription = null,
                            size = 17.dp,
                            tint = ReelioTheme.colors.primaryForeground
                        )
                        Text(
                            text = stringResource(R.string.library_new),
                            style = ReelioTheme.typography.buttonText.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = ReelioTheme.colors.primaryForeground,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            // 2. Main Scrollable Content
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 21.dp),
                contentPadding = PaddingValues(top = 5.dp, bottom = bottomNavPadding + 16.dp)
            ) {
              item {
                LibraryOperationProgress(uiState.mutating)
                // Autocomplete Search Container
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .zIndex(35f)
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        // Search Shell (52dp minHeight, 12dp radius, input border)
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
                                value = uiState.librarySearchQuery,
                                onValueChange = { viewModel.setLibrarySearchQuery(it) },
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
                                    if (uiState.librarySearchQuery.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.search_library),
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

                            if (uiState.librarySearchQuery.isNotEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(controlShape)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.1f)),
                                            onClick = { viewModel.setLibrarySearchQuery("") }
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

                        // Autocomplete Dropdown Panel (ReUI-style typeahead)
                        if (uiState.librarySearchQuery.trim().isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            val panelShape = RoundedCornerShape(16.dp)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 360.dp)
                                    .shadow(elevation = 8.dp, shape = panelShape)
                                    .clip(panelShape)
                                    .border(1.dp, ReelioTheme.colors.border, panelShape)
                                    .background(ReelioTheme.colors.popover)
                                    .padding(5.dp)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                if (uiState.searching) {
                                    LibraryOperationProgress(true)
                                } else if (uiState.searchFailure != null) {
                                    LibraryError(uiState.searchFailure, viewModel::reload)
                                } else if (autocompleteResults.isEmpty()) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 17.dp, horizontal = 13.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Text(
                                            text = stringResource(R.string.no_matching_reels),
                                            style = ReelioTheme.typography.body.copy(
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium
                                            ),
                                            color = ReelioTheme.colors.foreground
                                        )
                                        Text(
                                            text = stringResource(R.string.try_different_library_search),
                                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                                            color = ReelioTheme.colors.mutedForeground,
                                            modifier = Modifier.padding(top = 3.dp),
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                } else {
                                    autocompleteResults.forEach { result ->
                                        LibraryReelResultCard(
                                            reel = result,
                                            onClick = {
                                                viewModel.setLibrarySearchQuery("")
                                                onNavigateToVideo(result.id)
                                            },
                                            resolveThumbnail = viewModel::resolveThumbnail
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(21.dp))                // Section Heading Row: Categories & Sort button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.categories),
                            style = ReelioTheme.typography.standardPageHeading.copy(
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = ReelioTheme.colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${pluralStringResource(R.plurals.category_count, uiState.categoryCount + unfiled.size, uiState.categoryCount + unfiled.size)} · ${pluralStringResource(R.plurals.saved_reel_count, totalSavedReels, totalSavedReels)}",
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 12.sp),
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.padding(top = 3.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    // Sort Button (minHeight: 40dp, px: 11dp, rounded: 10dp, border, bg: card)
                    Row(
                        modifier = Modifier
                            .defaultMinSize(minHeight = 40.dp)
                            .clip(controlShape)
                            .border(1.dp, ReelioTheme.colors.border, controlShape)
                            .background(ReelioTheme.colors.card)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(color = ReelioTheme.colors.foreground.copy(alpha = 0.08f)),
                                onClick = { viewModel.toggleLibrarySort() }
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
                            text = stringResource(if (uiState.libraryRecentSort) R.string.sort_recent else R.string.sort_alphabetical),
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

                // Categories Grid or Empty States
                if (uiState.isLoading || (uiState.loadFailed && filteredCategories.isEmpty())) {
                    LibraryLoadStatus(uiState.isLoading, viewModel::reload)
                } else if (filteredCategories.isEmpty() && uiState.librarySearchQuery.isBlank()) {
                    // True Empty State
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 55.dp, horizontal = 21.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(ReelioTheme.colors.secondary),
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.FolderAdd,
                                contentDescription = null,
                                size = 25.dp,
                                tint = ReelioTheme.colors.foreground
                            )
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        Text(
                            text = stringResource(R.string.library_empty_title),
                            style = ReelioTheme.typography.standardPageHeading.copy(fontSize = 17.sp),
                            color = ReelioTheme.colors.foreground
                        )

                        Text(
                            text = stringResource(R.string.library_empty_description),
                            style = ReelioTheme.typography.supportingText.copy(fontSize = 13.sp, lineHeight = 20.sp),
                            color = ReelioTheme.colors.mutedForeground,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .widthIn(max = 280.dp)
                                .fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(17.dp))

                        Row(
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(controlShape)
                                .background(ReelioTheme.colors.primary)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(color = ReelioTheme.colors.primaryForeground.copy(alpha = 0.2f)),
                                    onClick = { viewModel.openCreateCategoryDialog() }
                                )
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Add,
                                contentDescription = null,
                                size = 17.dp,
                                tint = ReelioTheme.colors.primaryForeground
                            )
                            Text(
                                text = stringResource(R.string.create_first_category),
                                style = ReelioTheme.typography.buttonText.copy(
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                color = ReelioTheme.colors.primaryForeground,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                } else if (filteredCategories.isEmpty()) {
                    // Filter No Results Empty State
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 320.dp)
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
                                tint = ReelioTheme.colors.secondaryForeground
                            )
                        }

                        Spacer(modifier = Modifier.height(13.dp))

                        Text(
                            text = stringResource(R.string.no_categories_found),
                            style = ReelioTheme.typography.standardPageHeading.copy(fontSize = 17.sp),
                            color = ReelioTheme.colors.foreground
                        )

                        Text(
                            text = stringResource(R.string.no_categories_found_description),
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
                if (uiState.previousCategories) LibraryPagingFooter("previous-${filteredCategories.firstOrNull()?.id}",
                    uiState.loadingMore || uiState.rootRefreshing, uiState.loadFailed, viewModel::loadPreviousCategories, viewModel::loadPreviousCategories,
                    loadingContent = {
                        LibraryLoadStatus(true, viewModel::reload)
                        Spacer(Modifier.height(CardGeometry.gap))
                    })
              }
              itemsIndexed(categorySlots.chunked(2), key = { index, row -> row.first()?.id ?: "category-skeleton-row-$index" }) { index, row ->
                Row(Modifier.fillMaxWidth().padding(bottom = if (index < (categorySlots.size - 1) / 2) 12.dp else 0.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { category ->
                        if (category == null) CategoryCardSkeleton(Modifier.weight(1f))
                        else CategoryCard(category, category.count, category.id in selectedCategoryIds,
                            onClick = { if (isSelectionMode) toggleSelection(category.id) else onNavigateToCategory(category.id) },
                            onLongClick = { if (!isSelectionMode) toggleSelection(category.id) },
                            modifier = Modifier.weight(1f))
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
              }
              item {
                LibraryPagingFooter(uiState.nextCategoryCursor, uiState.loadingMore || uiState.rootRefreshing, uiState.loadFailed && filteredCategories.isNotEmpty(),
                    viewModel::loadMoreCategories, viewModel::reload,
                    loadingContent = { })
                Spacer(modifier = Modifier.height(21.dp))

                // Sparkles Info Callout
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(ReelioTheme.colors.secondary)
                        .padding(13.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    ReelioIcon(
                        imageVector = ReelioIcons.Sparkles,
                        contentDescription = null,
                        size = 17.dp,
                        tint = ReelioTheme.colors.foreground,
                        modifier = Modifier.padding(top = 1.dp)
                    )
                    Text(
                        text = stringResource(R.string.library_classification_callout),
                        style = ReelioTheme.typography.supportingText.copy(
                            fontSize = 12.sp,
                            lineHeight = 18.sp
                        ),
                        color = ReelioTheme.colors.secondaryForeground,
                        modifier = Modifier.weight(1f)
                    )
                }
              }
            }
        }
        // 3. Create Category Dialog
        CreateCategoryDialog(
            isOpen = uiState.isCreateCategoryDialogOpen,
            onDismiss = { viewModel.closeCreateCategoryDialog() },
            onConfirm = { name -> viewModel.createCategory(name) },
            busy = uiState.mutating
        )
        DeleteSelectionDialog(
            visible = isDeleteDialogOpen,
            isCategorySelection = true,
            selectedCount = selectedCategoryIds.size,
            includesUnfiled = UNFILED in selectedCategoryIds,
            onDismiss = { isDeleteDialogOpen = false },
            busy = uiState.mutating,
            onConfirm = {
                viewModel.deleteCategories(selectedCategoryIds, deleteContents = true)
                isDeleteDialogOpen = false
            }
        )
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun CategoryCard(
    category: LibraryCategory,
    reelCount: Int,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cardShape = RoundedCornerShape(CardGeometry.radius)
    val iconShape = RoundedCornerShape(11.dp)

    Column(
        modifier = modifier
            .testTag("category-${category.id}")
            .semantics { this.selected = selected }
            .heightIn(min = CardGeometry.categoryHeight)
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
            .padding(CardGeometry.categoryPadding),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Top Row: Icon + Right Arrow
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(iconShape)
                    .background(ReelioTheme.colors.secondary),
                contentAlignment = Alignment.Center
            ) {
                ReelioIcon(
                    imageVector = ReelioIcons.getIconByName(category.icon),
                    contentDescription = null,
                    size = 21.dp,
                    tint = ReelioTheme.colors.foreground
                )
            }

            ReelioIcon(
                imageVector = if (selected) ReelioIcons.Checkmark else ReelioIcons.DirectionalDisclosure(),
                contentDescription = null,
                size = 18.dp,
                tint = if (selected) ReelioTheme.colors.foreground else ReelioTheme.colors.mutedForeground
            )
        }

        Spacer(modifier = Modifier.height(13.dp))

        // Middle: Title + 2-line Description
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = localizedSystemCategoryName(category.id, category.name),
                style = ReelioTheme.typography.standardPageHeading.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                color = ReelioTheme.colors.cardForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Text(
                text = localizedSystemCategoryDescription(category.id, category.desc),
                style = ReelioTheme.typography.supportingText.copy(
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                ),
                color = ReelioTheme.colors.mutedForeground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp)
            )
        }

        Spacer(modifier = Modifier.height(13.dp))

        // Bottom Row: Count + Recent Date
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = pluralStringResource(R.plurals.reel_count, reelCount, reelCount),
                style = ReelioTheme.typography.body.copy(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                ),
                color = ReelioTheme.colors.cardForeground,
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                softWrap = false
            )

            Spacer(modifier = Modifier.width(6.dp))

            Text(
                text = localizedReelioDate(category.recent),
                style = ReelioTheme.typography.supportingText.copy(fontSize = 11.sp),
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier.weight(1f, fill = false),
                textAlign = TextAlign.End,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

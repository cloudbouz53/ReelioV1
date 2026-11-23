package com.boz.reeliov1.ui.screens.home

import com.boz.reeliov1.ui.components.localizedReelTitle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.ui.components.LibraryThumbnail
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.home.HomeCategoryOption
import com.boz.reeliov1.data.home.HomeProcessingStage
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.ui.components.localizedSystemCategoryName
import com.boz.reeliov1.ui.components.rememberReelioWindowLocals
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChooseCategoryScreen(
    viewModel: HomeViewModel,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    onBackClick: () -> Unit,
    onCategorySaved: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val reel = uiState.completedReel
    val scrollState = rememberScrollState()
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

    var newCategoryText by remember { mutableStateOf("") }
    var localValidationError by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val categoryFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        viewModel.loadCategoriesForSelection()
    }

    LaunchedEffect(uiState.isCreateCategoryOpen) {
        if (uiState.isCreateCategoryOpen) {
            newCategoryText = ""
            localValidationError = false
            categoryFocusRequester.requestFocus()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(ReelioTheme.colors.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = topInset)
        ) {
            // App Bar (66dp minHeight, px 13dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 66.dp)
                    .padding(horizontal = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(
                            role = Role.Button,
                            onClick = onBackClick
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    ReelioIcon(
                        imageVector = ReelioIcons.DirectionalBack(),
                        contentDescription = stringResource(R.string.back),
                        size = 20.dp,
                        tint = ReelioTheme.colors.foreground
                    )
                }

                Text(
                    text = stringResource(R.string.processing_parity_screen_choose_category),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                    color = ReelioTheme.colors.foreground,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.size(44.dp))
            }

            if (reel == null && uiState.stage == HomeProcessingStage.FAILED) {
                // Authoritative Reel load failed after recreation: localized error with retry and back
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .navigationBarsPadding()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 21.dp)
                        .padding(bottom = 34.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(modifier = Modifier.height(34.dp))
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(ReelioTheme.colors.secondary)
                            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(20.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.AlertCircle,
                            contentDescription = null,
                            size = 31.dp,
                            tint = ReelioTheme.colors.destructive
                        )
                    }

                    Text(
                        text = stringResource(R.string.processing_parity_reel_load_failed),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.4).sp,
                        color = ReelioTheme.colors.foreground,
                        modifier = Modifier.padding(top = 16.dp),
                        textAlign = TextAlign.Center
                    )

                    Text(
                        text = resolveErrorMessage(uiState.failureMessage, uiState.failureReason),
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = ReelioTheme.colors.mutedForeground,
                        modifier = Modifier
                            .padding(top = 5.dp)
                            .widthIn(max = 305.dp)
                            .fillMaxWidth(),
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(28.dp))

                    // Retry button: reload authoritative reel without pipeline resubmit
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(ReelioTheme.colors.primary)
                            .clickable(
                                role = Role.Button,
                                onClick = {
                                    viewModel.retry()
                                }
                            )
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.processing_parity_try_again),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ReelioTheme.colors.primaryForeground,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // Back button
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(ReelioTheme.colors.card)
                            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                            .clickable(
                                role = Role.Button,
                                onClick = onBackClick
                            )
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.back),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = ReelioTheme.colors.foreground,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            } else {
                // Main Scrollable Body
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .navigationBarsPadding()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 21.dp)
                        .padding(bottom = 34.dp)
                ) {
                    // Heading
                    Column(modifier = Modifier.padding(top = 13.dp)) {
                        Text(
                            text = stringResource(R.string.processing_parity_choose_category_heading),
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.3).sp,
                            color = ReelioTheme.colors.foreground
                        )
                        Text(
                            text = stringResource(R.string.processing_parity_choose_category_description),
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.padding(top = 5.dp)
                        )
                    }

                    // Compact Reel Card (120dp approx, padding 12dp)
                    Spacer(modifier = Modifier.height(21.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .shadow(
                                elevation = 2.dp,
                                shape = RoundedCornerShape(24.dp),
                                ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.05f)
                            )
                            .clip(RoundedCornerShape(24.dp))
                            .background(ReelioTheme.colors.card)
                            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(24.dp))
                            .padding(12.dp)
                    ) {
                        if (reel == null) {
                            // Loading state while authoritative Reel load is in flight
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(width = 112.dp, height = 84.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(ReelioTheme.colors.secondary)
                                        .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(12.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        color = ReelioTheme.colors.primary,
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                }
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 1.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.processing_parity_details_loading),
                                        fontSize = 15.sp,
                                        lineHeight = 20.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = ReelioTheme.colors.cardForeground,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = stringResource(R.string.processing_parity_details_loading),
                                        fontSize = 12.sp,
                                        color = ReelioTheme.colors.mutedForeground,
                                        modifier = Modifier.padding(top = 5.dp)
                                    )
                                }
                            }
                        } else {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // Thumbnail 112x84
                                val durationFormatted = reel.metadata.durationMs?.let {
                                    String.format(Locale.US, "%02d:%02d", it / 60000, it / 1000 % 60)
                                }.orEmpty()

                                Box(
                                    modifier = Modifier
                                        .size(width = 112.dp, height = 84.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(ReelioTheme.colors.secondary)
                                        .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(12.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    ReelioIcon(
                                        imageVector = ReelioIcons.ChartLineData,
                                        contentDescription = null,
                                        size = 30.dp,
                                        tint = ReelioTheme.colors.secondaryForeground
                                    )
                                    LibraryThumbnail(
                                        reel = ReelItem(
                                            id = reel.id,
                                            title = reel.metadata.title.orEmpty(),
                                            creator = reel.metadata.creator.orEmpty(),
                                            platform = reel.identity.platform.name,
                                            durationMs = reel.metadata.durationMs,
                                            createdAt = reel.createdAt.orEmpty(),
                                            categoryId = null,
                                            hasThumbnail = reel.media.thumbnail != null,
                                        ),
                                        resolve = viewModel::resolveThumbnail,
                                    )
                                    if (durationFormatted.isNotEmpty()) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.BottomEnd)
                                                .padding(6.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(ReelioTheme.colors.primary)
                                                .padding(horizontal = 6.dp, vertical = 3.dp)
                                        ) {
                                            Text(
                                                text = durationFormatted,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = ReelioTheme.colors.primaryForeground
                                            )
                                        }
                                    }
                                }

                                // Reel info
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 1.dp)
                                ) {
                                    Text(
                                        text = localizedReelTitle(reel),
                                        fontSize = 15.sp,
                                        lineHeight = 20.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = ReelioTheme.colors.cardForeground,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val platformCreator = listOf(
                                        reel.identity.platform.name,
                                        reel.metadata.creator.orEmpty()
                                    ).filter { it.isNotBlank() }.joinToString(" · ")
                                    if (platformCreator.isNotEmpty()) {
                                        Text(
                                            text = platformCreator,
                                            fontSize = 12.sp,
                                            color = ReelioTheme.colors.mutedForeground,
                                            modifier = Modifier.padding(top = 5.dp)
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .padding(top = 7.dp)
                                            .height(24.dp)
                                            .clip(CircleShape)
                                            .background(ReelioTheme.colors.secondary)
                                            .padding(horizontal = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = stringResource(R.string.processing_parity_ready_to_save),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = ReelioTheme.colors.secondaryForeground
                                        )
                                    }
                                }
                            }
                        }
                    }

                // Categories Header
                Spacer(modifier = Modifier.height(21.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.processing_parity_your_categories),
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.3).sp,
                            color = ReelioTheme.colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = pluralStringResource(R.plurals.category_count, uiState.categories.size, uiState.categories.size),
                            fontSize = 12.sp,
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.padding(top = 3.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    // New category button
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = 40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(ReelioTheme.colors.card)
                            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                            .clickable {
                                viewModel.openCreateCategoryDialog(true)
                            }
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Add,
                                contentDescription = null,
                                size = 16.dp,
                                tint = ReelioTheme.colors.foreground
                            )
                            Text(
                                text = stringResource(R.string.date_new),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = ReelioTheme.colors.foreground,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // Categories List (vertical items)
                Spacer(modifier = Modifier.height(13.dp))
                if (uiState.categoriesLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            color = ReelioTheme.colors.primary,
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp
                        )
                    }
                } else if (uiState.categoriesFailed) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(ReelioTheme.colors.secondary)
                            .padding(13.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.processing_parity_categories_load_failed),
                                fontSize = 12.sp,
                                color = ReelioTheme.colors.destructive,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.processing_parity_retry_categories),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = ReelioTheme.colors.primary,
                                modifier = Modifier.clickable { viewModel.loadCategoriesForSelection() }
                            )
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        uiState.categories.forEach { category ->
                            CategoryOptionCard(
                                category = category,
                                isSelected = uiState.selectedCategoryId == category.id,
                                onClick = { viewModel.selectCategory(category.id) }
                            )
                        }
                    }
                }

                // Callout note
                Spacer(modifier = Modifier.height(21.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(ReelioTheme.colors.secondary)
                        .padding(13.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        ReelioIcon(
                            imageVector = ReelioIcons.InformationCircle,
                            contentDescription = null,
                            size = 17.dp,
                            tint = ReelioTheme.colors.secondaryForeground,
                            modifier = Modifier.padding(top = 1.dp)
                        )

                        Text(
                            text = stringResource(R.string.processing_parity_move_category_later),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = ReelioTheme.colors.secondaryForeground,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // Primary Button: Save to category
                Spacer(modifier = Modifier.height(21.dp))
                val isSaveEnabled = reel != null && !uiState.selectedCategoryId.isNullOrEmpty() && !uiState.isSavingCategory
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isSaveEnabled) ReelioTheme.colors.primary else ReelioTheme.colors.primary.copy(alpha = 0.5f)
                        )
                        .clickable(
                            enabled = isSaveEnabled,
                            role = Role.Button,
                            onClick = {
                                viewModel.saveReelToSelectedCategory(onSuccess = onCategorySaved)
                            }
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.processing_parity_save_to_category),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ReelioTheme.colors.primaryForeground,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Secondary Button: Skip (Save to Uncategorized)
                Spacer(modifier = Modifier.height(8.dp))
                val isSkipEnabled = reel != null && !uiState.isSavingCategory
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isSkipEnabled) ReelioTheme.colors.card else ReelioTheme.colors.card.copy(alpha = 0.5f)
                        )
                        .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                        .clickable(
                            enabled = isSkipEnabled,
                            role = Role.Button,
                            onClick = {
                                viewModel.saveReelToCategory(null, onSuccess = onSkip)
                            }
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.processing_parity_skip_save_unfiled),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = ReelioTheme.colors.foreground,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        }

        // Create Category Modal Bottom Sheet
        val windowLocals = rememberReelioWindowLocals()
        if (uiState.isCreateCategoryOpen) {
            ModalBottomSheet(
                onDismissRequest = { viewModel.openCreateCategoryDialog(false) },
                sheetState = sheetState,
                containerColor = ReelioTheme.colors.popover,
                dragHandle = {
                    Box(
                        modifier = Modifier
                            .padding(top = 13.dp, bottom = 13.dp)
                            .width(38.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(ReelioTheme.colors.border)
                    )
                },
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
            ) {
                windowLocals.Provider {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(horizontal = 21.dp)
                            .padding(bottom = 21.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.create_category),
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = (-0.3).sp,
                                    color = ReelioTheme.colors.popoverForeground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = stringResource(R.string.processing_parity_create_category_for_reel_description),
                                    fontSize = 12.sp,
                                    color = ReelioTheme.colors.mutedForeground,
                                    modifier = Modifier.padding(top = 3.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { viewModel.openCreateCategoryDialog(false) },
                                contentAlignment = Alignment.Center
                            ) {
                                ReelioIcon(
                                    imageVector = ReelioIcons.Cancel,
                                    contentDescription = stringResource(R.string.close),
                                    size = 18.dp,
                                    tint = ReelioTheme.colors.popoverForeground
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(21.dp))
                        Text(
                            text = stringResource(R.string.category_name),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = ReelioTheme.colors.popoverForeground,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )

                        // Input field
                        val hasError = uiState.newCategoryError || localValidationError
                        val inputBorder = if (hasError) ReelioTheme.colors.destructive else ReelioTheme.colors.input
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 52.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(ReelioTheme.colors.background)
                                .border(1.dp, inputBorder, RoundedCornerShape(10.dp))
                                .padding(horizontal = 13.dp, vertical = 8.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (newCategoryText.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.category_name_example),
                                    fontSize = 14.sp,
                                    color = ReelioTheme.colors.mutedForeground,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = newCategoryText,
                                onValueChange = {
                                    if (it.length <= 32) {
                                        newCategoryText = it
                                        if (localValidationError && it.trim().isNotEmpty()) {
                                            localValidationError = false
                                        }
                                    }
                                },
                                singleLine = true,
                                textStyle = TextStyle(
                                    fontSize = 14.sp,
                                    color = ReelioTheme.colors.foreground
                                ),
                                cursorBrush = SolidColor(ReelioTheme.colors.primary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(categoryFocusRequester)
                            )
                        }

                        if (hasError) {
                            Text(
                                text = if (localValidationError) {
                                    stringResource(R.string.processing_parity_enter_category_name)
                                } else {
                                    stringResource(R.string.processing_parity_category_create_failed)
                                },
                                fontSize = 12.sp,
                                color = ReelioTheme.colors.destructive,
                                modifier = Modifier.padding(top = 7.dp)
                            )
                        }

                        // Dialog Actions
                        Spacer(modifier = Modifier.height(21.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(ReelioTheme.colors.card)
                                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                                    .clickable { viewModel.openCreateCategoryDialog(false) }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.cancel),
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ReelioTheme.colors.foreground,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(ReelioTheme.colors.primary)
                                    .clickable {
                                        val trimmed = newCategoryText.trim()
                                        if (trimmed.isEmpty()) {
                                            localValidationError = true
                                        } else {
                                            localValidationError = false
                                            viewModel.createAndSelectCategory(trimmed)
                                        }
                                    }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.processing_parity_create),
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = ReelioTheme.colors.primaryForeground,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryOptionCard(
    category: HomeCategoryOption,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val borderColor = if (isSelected) ReelioTheme.colors.ring else ReelioTheme.colors.border
    val backgroundColor = if (isSelected) ReelioTheme.colors.accent else ReelioTheme.colors.card

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .shadow(
                elevation = 1.dp,
                shape = RoundedCornerShape(16.dp),
                ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.05f)
            )
            .clip(RoundedCornerShape(16.dp))
            .background(backgroundColor)
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Category Icon (44x44, rounded 12dp)
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(ReelioTheme.colors.secondary),
                contentAlignment = Alignment.Center
            ) {
                ReelioIcon(
                    imageVector = ReelioIcons.Folder,
                    contentDescription = null,
                    size = 21.dp,
                    tint = ReelioTheme.colors.secondaryForeground
                )
            }

            // Category Details
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Text(
                        text = localizedSystemCategoryName(category.id, category.name),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = ReelioTheme.colors.cardForeground,
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Box(
                        modifier = Modifier
                            .height(22.dp)
                            .clip(CircleShape)
                            .background(ReelioTheme.colors.secondary)
                            .padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = pluralStringResource(R.plurals.reel_count, category.count, category.count),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = ReelioTheme.colors.secondaryForeground,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            // Radio Circle (20x20)
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .border(1.dp, ReelioTheme.colors.ring, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(ReelioTheme.colors.primary)
                    )
                }
            }
        }
    }
}

@Composable
private fun resolveErrorMessage(failureMessage: String?, failureReason: DataFailure?): String {
    if (!failureMessage.isNullOrBlank()) return failureMessage
    return when (failureReason) {
        DataFailure.BACKEND_UNAVAILABLE -> stringResource(R.string.processing_parity_failure_server_unavailable)
        DataFailure.REDIS_UNAVAILABLE -> stringResource(R.string.processing_parity_failure_database_unavailable)
        DataFailure.MEDIA_UNAVAILABLE -> stringResource(R.string.processing_parity_failure_media_unavailable)
        DataFailure.PERSISTENCE -> stringResource(R.string.processing_parity_failure_persistence)
        DataFailure.VALIDATION -> stringResource(R.string.processing_parity_failure_validation)
        else -> stringResource(R.string.processing_parity_failure_description)
    }
}

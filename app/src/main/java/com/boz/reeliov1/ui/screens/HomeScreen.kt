package com.boz.reeliov1.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.home.HomeProcessingStage
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.ui.components.LibraryReelResultCard
import com.boz.reeliov1.ui.components.ReelioLogoIcon
import com.boz.reeliov1.ui.components.ReelioSettingsGroup
import com.boz.reeliov1.ui.components.toLibraryReelItem
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    // Backward-compatible default callbacks for existing tests/callers:
    onReelCompleted: (Reel) -> Unit = {},
    onViewInLibrary: () -> Unit = {},
    onOpenExistingReel: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val clipboardManager = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scrollState = rememberScrollState()
    val homeFontFamily = ReelioTheme.typography.body.fontFamily

    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomNavHeight = 70.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    fun submitLink() {
        keyboardController?.hide()
        viewModel.continueFromHome(onOpenExistingReel)
    }

    // Guarded completion callback for callers/tests observing reel completion
    LaunchedEffect(uiState.stage, uiState.completedReel?.id) {
        val completedReel = uiState.completedReel
        if (uiState.stage == HomeProcessingStage.COMPLETED && completedReel != null) {
            onReelCompleted(completedReel)
        }
    }

    val currentUrl = uiState.videoUrl.ifEmpty { uiState.urlInput }
    val hasUrlError = uiState.isUrlError || uiState.urlError != null

    LaunchedEffect(currentUrl) {
        viewModel.scheduleDuplicateLookup()
    }

    ProvideTextStyle(TextStyle(fontFamily = homeFontFamily)) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(ReelioTheme.colors.background)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = topInset)
                    .imePadding()
            ) {
                // Header: 66dp height, px 21dp
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 66.dp)
                        .padding(horizontal = 21.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = stringResource(R.string.nav_home),
                            fontSize = 22.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.4).sp,
                            color = ReelioTheme.colors.foreground
                        )
                        Text(
                            text = stringResource(R.string.home_subtitle),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                            color = ReelioTheme.colors.mutedForeground,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }

                    // Top-right Reelio brand badge (44x44, rounded 12dp)
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(ReelioTheme.colors.secondary)
                            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        ReelioLogoIcon(
                            modifier = Modifier.size(26.dp),
                            contentDescription = null
                        )
                    }
                }

                // Scrollable Content
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(scrollState)
                        .padding(horizontal = 21.dp)
                        .padding(bottom = bottomNavHeight + 21.dp)
                ) {
                    // Section 1: Add Video Card
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 5.dp)
                            .shadow(
                                elevation = 2.dp,
                                shape = RoundedCornerShape(24.dp),
                                ambientColor = ReelioTheme.colors.foreground.copy(alpha = 0.05f)
                            )
                            .clip(RoundedCornerShape(24.dp))
                            .background(ReelioTheme.colors.card)
                            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(24.dp))
                            .padding(16.dp)
                    ) {
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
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
                                        imageVector = ReelioIcons.Link01,
                                        contentDescription = null,
                                        size = 22.dp,
                                        tint = ReelioTheme.colors.secondaryForeground
                                    )
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.add_video),
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = (-0.3).sp,
                                        color = ReelioTheme.colors.cardForeground
                                    )
                                    Text(
                                        text = stringResource(R.string.add_video_description),
                                        fontSize = 13.sp,
                                        lineHeight = 19.sp,
                                        color = ReelioTheme.colors.mutedForeground,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                            }

                            // Search Shell / Input Box (height 52dp, rounded 12dp)
                            Spacer(modifier = Modifier.height(16.dp))
                            val shellBorderColor = if (hasUrlError) ReelioTheme.colors.destructive else ReelioTheme.colors.input

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 52.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(ReelioTheme.colors.background)
                                    .border(1.dp, shellBorderColor, RoundedCornerShape(12.dp))
                                    .padding(horizontal = 13.dp, vertical = 8.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    ReelioIcon(
                                        imageVector = ReelioIcons.Link02,
                                        contentDescription = null,
                                        size = 18.dp,
                                        tint = ReelioTheme.colors.mutedForeground
                                    )

                                    Box(
                                        modifier = Modifier.weight(1f),
                                        contentAlignment = Alignment.CenterStart
                                    ) {
                                        if (currentUrl.isEmpty()) {
                                            Text(
                                                text = stringResource(R.string.paste_video_link),
                                                fontSize = 14.sp,
                                                color = ReelioTheme.colors.mutedForeground,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        BasicTextField(
                                            value = currentUrl,
                                            onValueChange = { viewModel.setUrl(it) },
                                            modifier = Modifier
                                                .testTag("url_input_field")
                                                .fillMaxWidth(),
                                            singleLine = true,
                                            textStyle = TextStyle(
                                                fontSize = 14.sp,
                                                fontFamily = homeFontFamily,
                                                color = ReelioTheme.colors.foreground
                                            ),
                                            cursorBrush = SolidColor(ReelioTheme.colors.primary),
                                            keyboardOptions = KeyboardOptions(
                                                keyboardType = KeyboardType.Uri,
                                                imeAction = ImeAction.Go
                                            ),
                                            keyboardActions = KeyboardActions(
                                                onGo = { submitLink() }
                                            )
                                        )
                                    }

                                    if (currentUrl.isNotEmpty()) {
                                        // Clear Button (36x36, rounded 10dp)
                                        Box(
                                            modifier = Modifier
                                                .testTag("clear_url_button")
                                                .size(36.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable(
                                                    interactionSource = remember { MutableInteractionSource() },
                                                    indication = null,
                                                    onClick = { viewModel.clearUrl() }
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            ReelioIcon(
                                                imageVector = ReelioIcons.Cancel,
                                                contentDescription = stringResource(R.string.clear_link),
                                                size = 16.dp,
                                                tint = ReelioTheme.colors.mutedForeground
                                            )
                                        }
                                    } else {
                                        // Paste Button (min 36dp height, rounded 10dp)
                                        Box(
                                            modifier = Modifier
                                                .heightIn(min = 36.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(ReelioTheme.colors.secondary)
                                                .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(10.dp))
                                                .clickable(
                                                    interactionSource = remember { MutableInteractionSource() },
                                                    indication = null,
                                                    onClick = {
                                                        val clipText = clipboardManager.getText()?.text?.trim()
                                                        if (!clipText.isNullOrEmpty()) {
                                                            viewModel.setUrl(clipText)
                                                        }
                                                    }
                                                )
                                                .padding(horizontal = 9.dp, vertical = 6.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                ReelioIcon(
                                                    imageVector = ReelioIcons.Clipboard,
                                                    contentDescription = null,
                                                    size = 16.dp,
                                                    tint = ReelioTheme.colors.secondaryForeground
                                                )
                                                Text(
                                                    text = stringResource(R.string.paste),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = ReelioTheme.colors.secondaryForeground,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Error Banner
                            if (hasUrlError) {
                                Row(
                                    modifier = Modifier.padding(top = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    ReelioIcon(
                                        imageVector = ReelioIcons.AlertCircle,
                                        contentDescription = null,
                                        size = 14.dp,
                                        tint = ReelioTheme.colors.destructive
                                    )
                                    val errorMessage = when (uiState.urlError) {
                                        "invalid_url",
                                        "unsupported_platform",
                                        "unsupported_route" -> stringResource(R.string.invalid_video_link)
                                        else -> stringResource(R.string.invalid_video_link)
                                    }
                                    Text(
                                        text = errorMessage,
                                        fontSize = 12.sp,
                                        color = ReelioTheme.colors.destructive
                                    )
                                }
                            }

                            uiState.duplicateMatch?.let { match ->
                                Spacer(modifier = Modifier.height(8.dp))
                                LibraryReelResultCard(
                                    reel = match.reel.toLibraryReelItem(match.categoryName),
                                    onClick = { onOpenExistingReel(match.reel.id) },
                                    resolveThumbnail = viewModel::resolveThumbnail,
                                    modifier = Modifier
                                        .testTag("home_existing_reel")
                                        .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(11.dp))
                                        .background(ReelioTheme.colors.popover, RoundedCornerShape(11.dp))
                                )
                            }

                            // Continue Button (min-height 48dp, rounded 10dp, primary)
                            Spacer(modifier = Modifier.height(13.dp))
                            val canContinue = uiState.canContinue
                            Box(
                                modifier = Modifier
                                    .testTag("start_processing_button")
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (canContinue) ReelioTheme.colors.primary else ReelioTheme.colors.primary.copy(alpha = 0.5f)
                                    )
                                    .clickable(
                                        enabled = canContinue,
                                        role = Role.Button,
                                        onClick = { submitLink() }
                                    )
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.continue_action),
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = ReelioTheme.colors.primaryForeground,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    ReelioIcon(
                                        imageVector = ReelioIcons.DirectionalDisclosure(),
                                        contentDescription = null,
                                        size = 17.dp,
                                        tint = ReelioTheme.colors.primaryForeground
                                    )
                                }
                            }
                        }
                    }

                    // Section 2: Direct Share Callout (rounded 16dp, bg-secondary, p 13dp)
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
                                imageVector = ReelioIcons.Share01,
                                contentDescription = null,
                                size = 17.dp,
                                tint = ReelioTheme.colors.secondaryForeground,
                                modifier = Modifier.padding(top = 1.dp)
                            )

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.share_directly_title),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ReelioTheme.colors.secondaryForeground
                                )
                                Text(
                                    text = stringResource(R.string.share_directly_description),
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    color = ReelioTheme.colors.mutedForeground,
                                    modifier = Modifier.padding(top = 3.dp)
                                )
                            }
                        }
                    }

                    // Section 3: How It Works Section
                    Spacer(modifier = Modifier.height(21.dp))
                    Text(
                        text = stringResource(R.string.how_it_works),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.3).sp,
                        color = ReelioTheme.colors.foreground
                    )
                    Text(
                        text = stringResource(R.string.three_simple_steps),
                        fontSize = 12.sp,
                        color = ReelioTheme.colors.mutedForeground,
                        modifier = Modifier.padding(top = 3.dp)
                    )

                    Spacer(modifier = Modifier.height(13.dp))
                    ReelioSettingsGroup(shape = RoundedCornerShape(24.dp), elevation = 2.dp) {
                        Item {
                            HowItWorksRow(
                                icon = ReelioIcons.AddCircle,
                                title = stringResource(R.string.how_it_works_add_title),
                                description = stringResource(R.string.how_it_works_add_description)
                            )
                        }
                        Item {
                            HowItWorksRow(
                                icon = ReelioIcons.Bulb,
                                title = stringResource(R.string.how_it_works_understand_title),
                                description = stringResource(R.string.how_it_works_understand_description)
                            )
                        }
                        Item {
                            HowItWorksRow(
                                icon = ReelioIcons.Folder,
                                title = stringResource(R.string.how_it_works_organize_title),
                                description = stringResource(R.string.how_it_works_organize_description)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HowItWorksRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(13.dp),
        horizontalArrangement = Arrangement.spacedBy(13.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(ReelioTheme.colors.secondary),
            contentAlignment = Alignment.Center
        ) {
            ReelioIcon(
                imageVector = icon,
                contentDescription = null,
                size = 19.dp,
                tint = ReelioTheme.colors.secondaryForeground
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = ReelioTheme.colors.cardForeground
            )
            Text(
                text = description,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

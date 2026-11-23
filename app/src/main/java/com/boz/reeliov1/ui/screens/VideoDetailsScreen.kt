package com.boz.reeliov1.ui.screens

import kotlin.math.roundToInt
import com.boz.reeliov1.ui.theme.ReelioTypography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.layout
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.animateColorAsState
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Configuration
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.library.LibraryViewModel
import com.boz.reeliov1.ui.components.ReelNotesSection
import com.boz.reeliov1.ui.components.RelatedLinksSection
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.displayTitle
import com.boz.reeliov1.ui.components.VideoDetailsMediaHero
import com.boz.reeliov1.ui.components.CopyableDetailsContent
import com.boz.reeliov1.ui.components.ReelioDropdownMenu
import com.boz.reeliov1.ui.components.ReelioSettingsGroup
import com.boz.reeliov1.ui.components.localizedSavedTimestamp
import com.boz.reeliov1.ui.components.localizedSystemCategoryName
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.LocalReelioTypography
import com.boz.reeliov1.ui.theme.ReelioTheme
import com.boz.reeliov1.ui.theme.getReelioTypography
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VideoDetailsScreen(
    reelId: String,
    viewModel: LibraryViewModel,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val detailsState by viewModel.reelDetails.collectAsState()
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    var isShareMenuExpanded by remember { mutableStateOf(false) }
    // Only the explicit user choice is saved; the displayed language is derived (design D1).
    var chosenLanguage by rememberSaveable(reelId) { mutableStateOf<AppLanguage?>(null) }

    LaunchedEffect(reelId) {
        viewModel.loadReelDetails(reelId)
    }

    DisposableEffect(reelId) {
        onDispose {
            viewModel.clearPlaybackState(reelId)
        }
    }

    // Auto-launch video player when playback URL is resolved
    val resolvedPlaybackUrl = detailsState.resolvedVideoUrl
    LaunchedEffect(resolvedPlaybackUrl) {
        if (!resolvedPlaybackUrl.isNullOrBlank()) {
            try {
                try {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.parse(resolvedPlaybackUrl), "video/*")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(intent)
                } catch (_: Exception) {
                    val fallbackIntent = Intent(Intent.ACTION_VIEW, Uri.parse(resolvedPlaybackUrl)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(fallbackIntent)
                }
            } catch (_: Exception) {
                // Handled player launch failure without retaining replaying URL
            } finally {
                viewModel.consumeResolvedVideoPlayback(resolvedPlaybackUrl)
            }
        }
    }

    val reel = detailsState.reel
    if (reel == null) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(ReelioTheme.colors.background)
                .statusBarsPadding()
                .padding(21.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onBackClick),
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
                    text = stringResource(R.string.processing_parity_video_details),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ReelioTheme.colors.foreground
                )
            }

            if (detailsState.isLoading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            color = ReelioTheme.colors.primary,
                            modifier = Modifier.size(32.dp),
                            strokeWidth = 3.dp
                        )
                        Text(
                            text = stringResource(R.string.processing_parity_details_loading),
                            color = ReelioTheme.colors.mutedForeground,
                            fontSize = 14.sp
                        )
                    }
                }
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.library_details_unavailable),
                            color = ReelioTheme.colors.mutedForeground,
                            fontSize = 14.sp
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(ReelioTheme.colors.primary)
                                .clickable { viewModel.loadReelDetails(reelId) }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.processing_parity_reload_details),
                                color = ReelioTheme.colors.primaryForeground,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
        return
    }

    val isRtl = appLanguage == AppLanguage.ARABIC
    val direction = if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
    val paragraphDirection = if (isRtl) TextDirection.Rtl else TextDirection.Ltr

    CompositionLocalProvider(
        LocalLayoutDirection provides direction,
        LocalTextStyle provides LocalTextStyle.current.copy(
            textDirection = paragraphDirection,
            textAlign = TextAlign.Start
        )
    ) {
        val controlShape = RoundedCornerShape(10.dp)
        val cardShape = RoundedCornerShape(16.dp)

        val durationFormatted = reel.metadata.duration

        val shareUrl = reel.identity.canonicalUrl.ifBlank { reel.identity.originalUrl }
        val clipboardLabel = stringResource(R.string.processing_parity_clipboard_reelio_link)
        val linkUnavailableText = stringResource(R.string.processing_parity_notification_link_unavailable)
        val linkCopiedText = stringResource(R.string.processing_parity_notification_link_copied)

        val availableLanguages = AppLanguage.entries.filter { reel.processing.forLanguage(it).hasContent() }
        val displayed = chosenLanguage?.takeIf { it in availableLanguages }
            ?: appLanguage.takeIf { it in availableLanguages }
            ?: availableLanguages.firstOrNull()
            ?: appLanguage
        val langResult = reel.processing.forLanguage(displayed)
        // A reel with both languages hands everything below the header to the selected language;
        // a single-language reel keeps the app language around its (self-directed) content.
        val scopeLanguage = if (availableLanguages.size == AppLanguage.entries.size) displayed else appLanguage

        Box(
            modifier = modifier
                .fillMaxSize()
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
                    // Back Button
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
                            contentDescription = stringResource(R.string.back),
                            size = 20.dp,
                            tint = ReelioTheme.colors.foreground
                        )
                    }

                    // Centered Title
                    Text(
                        text = stringResource(R.string.processing_parity_video_details),
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ReelioTheme.colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 56.dp)
                    )

                    // Share button & menu
                    Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(controlShape)
                                .clickable { isShareMenuExpanded = true },
                            contentAlignment = Alignment.Center
                        ) {
                            ReelioIcon(
                                imageVector = ReelioIcons.Share01,
                                contentDescription = stringResource(R.string.processing_parity_share_reel),
                                size = 20.dp,
                                tint = ReelioTheme.colors.foreground
                            )
                        }

                        ReelioDropdownMenu(
                            expanded = isShareMenuExpanded,
                            onDismissRequest = { isShareMenuExpanded = false },
                            shape = RoundedCornerShape(14.dp),
                            containerColor = ReelioTheme.colors.popover,
                            tonalElevation = 0.dp,
                            shadowElevation = 2.dp,
                            modifier = Modifier
                                .width(180.dp)
                                .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(14.dp))
                                .padding(6.dp)
                        ) {
                            ShareMenuItem(
                                icon = ReelioIcons.Share01,
                                label = stringResource(R.string.processing_parity_share),
                                onClick = {
                                    isShareMenuExpanded = false
                                    if (shareUrl.isBlank()) {
                                        android.widget.Toast.makeText(context, linkUnavailableText, android.widget.Toast.LENGTH_SHORT).show()
                                    } else {
                                        // LocalContext may be a locale-wrapped non-Activity context,
                                        // which requires FLAG_ACTIVITY_NEW_TASK to start an activity.
                                        val chooser = Intent.createChooser(
                                            Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_TEXT, shareUrl)
                                            },
                                            null
                                        )
                                        var host: Context = context
                                        while (host is android.content.ContextWrapper && host !is android.app.Activity) {
                                            host = host.baseContext
                                        }
                                        if (host !is android.app.Activity) {
                                            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        (host as? android.app.Activity ?: context).startActivity(chooser)
                                    }
                                }
                            )
                            ShareMenuItem(
                                icon = ReelioIcons.Copy01,
                                label = stringResource(R.string.processing_parity_copy_link),
                                onClick = {
                                    isShareMenuExpanded = false
                                    if (shareUrl.isBlank()) {
                                        android.widget.Toast.makeText(context, linkUnavailableText, android.widget.Toast.LENGTH_SHORT).show()
                                    } else {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        clipboard.setPrimaryClip(ClipData.newPlainText(clipboardLabel, shareUrl))
                                        android.widget.Toast.makeText(context, linkCopiedText, android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        }
                    }
                }

                // 2. Main Scrollable Content: follows the selected language for bilingual reels.
                val appLanguageLocals = captureAppLanguageLocals()
                SelectedLanguageScope(scopeLanguage) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .verticalScroll(scrollState)
                        .padding(start = 21.dp, end = 21.dp, top = 13.dp, bottom = 34.dp),
                    verticalArrangement = Arrangement.spacedBy(21.dp)
                ) {
                    VideoDetailsMediaHero(
                        reel = reel,
                        isResolvingVideo = detailsState.isResolvingVideo,
                        resolveThumbnail = viewModel::resolveThumbnail,
                        onPlayClick = { viewModel.resolveVideoPlayback(reel.id) }
                    )

                    // 2. Primary Content: Title, Metadata, Saved date
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val title: @Composable () -> Unit = {
                            Text(
                                text = reel.displayTitle(displayed),
                                fontSize = 23.sp,
                                fontWeight = FontWeight.SemiBold,
                                lineHeight = 28.sp,
                                color = ReelioTheme.colors.cardForeground,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        // The AI title belongs to the selected content language; the source title or link
                        // used when it is blank does not, so it takes its direction from its own characters.
                        if (langResult?.title?.isNotBlank() == true) {
                            ContentDirection(displayed, title)
                        } else {
                            OwnTextDirection(title)
                        }

                        // Metadata row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (!reel.metadata.creator.isNullOrBlank()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    ReelioIcon(
                                        imageVector = ReelioIcons.UserCircle,
                                        contentDescription = null,
                                        size = 15.dp,
                                        tint = ReelioTheme.colors.mutedForeground
                                    )
                                    // The channel name is source data, not app text: it takes its own direction.
                                    OwnTextDirection {
                                        Text(
                                            text = reel.metadata.creator,
                                            fontSize = 13.sp,
                                            color = ReelioTheme.colors.mutedForeground
                                        )
                                    }
                                }
                                Text(text = "·", fontSize = 13.sp, color = ReelioTheme.colors.mutedForeground)
                            }

                            Text(
                                text = reel.identity.platform.name,
                                fontSize = 13.sp,
                                color = ReelioTheme.colors.mutedForeground
                            )

                            if (durationFormatted.isNotEmpty()) {
                                Text(text = "·", fontSize = 13.sp, color = ReelioTheme.colors.mutedForeground)
                                Text(
                                    text = durationFormatted,
                                    fontSize = 13.sp,
                                    color = ReelioTheme.colors.mutedForeground
                                )
                            }
                        }

                        // Saved Date
                        if (!reel.createdAt.isNullOrBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                ReelioIcon(
                                    imageVector = ReelioIcons.BookmarkCheck,
                                    contentDescription = null,
                                    size = 15.dp,
                                    tint = ReelioTheme.colors.mutedForeground
                                )
                                Text(
                                    text = stringResource(R.string.saved_on, localizedSavedTimestamp(reel.createdAt)),
                                    fontSize = 12.sp,
                                    color = ReelioTheme.colors.mutedForeground
                                )
                            }
                        }
                    }

                    if (availableLanguages.size == AppLanguage.entries.size) {
                        AppLanguageScope(appLanguageLocals) {
                            ContentLanguageSwitcher(
                                selected = displayed,
                                onSelect = { chosenLanguage = it }
                            )
                        }
                    }

                    // Notes Section (persisted with the Reel)
                    ReelNotesSection(
                        notes = reel.notes,
                        isSaving = detailsState.isSavingNote,
                        failure = detailsState.noteFailure,
                        onSave = { noteId, text, done -> viewModel.saveNote(reel.id, noteId, text, done) },
                        onDelete = { noteId, done -> viewModel.deleteNote(reel.id, noteId, done) },
                        onDismissFailure = viewModel::clearNoteFailure
                    )

                    // Related links: follows the selected-language scope like everything in this column.
                    RelatedLinksSection(
                        links = reel.links,
                        isSaving = detailsState.isSavingLink,
                        onAdd = { raw, done -> viewModel.addRelatedLink(reel.id, raw, done) },
                        onDelete = { linkId, done -> viewModel.deleteRelatedLink(reel.id, linkId, done) }
                    )

                    // 3. Explanation Section
                    if (langResult != null && langResult.explanation.isNotBlank()) {
                        SectionContainer(
                            title = stringResource(R.string.processing_parity_explanation),
                            icon = ReelioIcons.Bulb,
                            copyText = langResult.explanation,
                            contentLanguage = displayed
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .shadow(elevation = 2.dp, shape = cardShape, ambientColor = Color.Black.copy(alpha = 0.04f))
                                    .clip(cardShape)
                                    .border(1.dp, ReelioTheme.colors.border, cardShape)
                                    .background(ReelioTheme.colors.card)
                                    .padding(16.dp)
                            ) {
                                Text(
                                    text = langResult.explanation,
                                    modifier = Modifier.fillMaxWidth(),
                                    fontSize = 14.sp,
                                    lineHeight = 23.sp,
                                    color = ReelioTheme.colors.cardForeground
                                )
                            }
                        }
                    }

                    // 4. Summary Section
                    if (langResult != null && langResult.summary.isNotBlank()) {
                        SectionContainer(
                            title = stringResource(R.string.processing_parity_summary),
                            icon = ReelioIcons.TextAlignLeft,
                            copyText = langResult.summary,
                            contentLanguage = displayed
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(cardShape)
                                    .border(1.dp, ReelioTheme.colors.border, cardShape)
                                    .background(ReelioTheme.colors.secondary)
                                    .padding(16.dp)
                            ) {
                                Text(
                                    text = langResult.summary,
                                    modifier = Modifier.fillMaxWidth(),
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    lineHeight = 23.sp,
                                    color = ReelioTheme.colors.secondaryForeground
                                )
                            }
                        }
                    }

                    // 5. Key Points Section
                    if (langResult != null && langResult.keyPoints.isNotEmpty()) {
                        SectionContainer(
                            title = stringResource(R.string.processing_parity_key_points),
                            icon = ReelioIcons.CheckList,
                            copyText = langResult.keyPoints.joinToString("\n") { "• $it" },
                            contentLanguage = displayed
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .shadow(elevation = 2.dp, shape = cardShape, ambientColor = Color.Black.copy(alpha = 0.04f))
                                    .clip(cardShape)
                                    .border(1.dp, ReelioTheme.colors.border, cardShape)
                                    .background(ReelioTheme.colors.card)
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(13.dp)
                            ) {
                                langResult.keyPoints.forEach { point ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        ReelioIcon(
                                            imageVector = ReelioIcons.CheckCircle,
                                            contentDescription = null,
                                            size = 17.dp,
                                            tint = ReelioTheme.colors.mutedForeground,
                                            modifier = Modifier.padding(top = 2.dp)
                                        )
                                        Text(
                                            text = point,
                                            fontSize = 14.sp,
                                            lineHeight = 22.sp,
                                            color = ReelioTheme.colors.cardForeground,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 6. Tags Section
                    val tags = langResult?.tags.orEmpty()
                    if (tags.isNotEmpty()) {
                        SectionContainer(
                            title = stringResource(R.string.processing_parity_tags),
                            icon = ReelioIcons.Tag,
                            contentLanguage = displayed
                        ) {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                tags.forEach { tag ->
                                    Box(
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 32.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                            .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(9.dp))
                                            .background(ReelioTheme.colors.secondary)
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = tag,
                                            style = ReelioTheme.typography.body.copy(
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                                // An explicit style replaces LocalTextStyle, so carry the content language over.
                                                localeList = LocalTextStyle.current.localeList
                                            ),
                                            color = ReelioTheme.colors.secondaryForeground,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                }
                }
            }
        }
    }
}

@Composable
private fun ShareMenuItem(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        ReelioIcon(icon, contentDescription = null, size = 17.dp, tint = ReelioTheme.colors.foreground)
        Text(
            text = label,
            fontSize = 13.sp,
            color = ReelioTheme.colors.popoverForeground,
            maxLines = 1
        )
    }
}

@Composable
private fun SectionContainer(
    title: String,
    icon: ImageVector,
    contentLanguage: AppLanguage,
    copyText: String? = null,
    content: @Composable () -> Unit
) {
    // Only the body follows the content language; the header and the copy popup keep the app direction.
    val body: @Composable () -> Unit = { ContentDirection(contentLanguage, content = content) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ReelioIcon(
                imageVector = icon,
                contentDescription = null,
                size = 15.dp,
                tint = ReelioTheme.colors.mutedForeground
            )
            Text(
                text = title,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.8.sp,
                color = ReelioTheme.colors.mutedForeground
            )
        }
        if (copyText != null) {
            CopyableDetailsContent(text = copyText, label = title, content = body)
        } else {
            body()
        }
    }
}

/** A language is available when its saved version has at least one non-blank field. */
private fun LanguageResult?.hasContent(): Boolean =
    this != null && (
        !title.isNullOrBlank() || explanation.isNotBlank() || summary.isNotBlank() ||
            keyPoints.isNotEmpty() || tags.isNotEmpty()
        )

/**
 * Makes everything inside behave as if the app language were [language]: strings (context,
 * configuration and resources), layout and text direction, and typography. The window helpers
 * capture these locals, so dialogs and menus opened from inside inherit the scope.
 */
@Composable
private fun SelectedLanguageScope(language: AppLanguage, content: @Composable () -> Unit) {
    val baseContext = LocalContext.current
    val baseConfiguration = LocalConfiguration.current
    val isRtl = language == AppLanguage.ARABIC
    val configuration = remember(baseConfiguration, language) {
        Configuration(baseConfiguration).apply { setLocale(Locale.forLanguageTag(language.code)) }
    }
    val scopedContext = remember(baseContext, configuration) {
        baseContext.createConfigurationContext(configuration)
    }
    val resources = remember(scopedContext) { scopedContext.resources }
    CompositionLocalProvider(
        LocalContext provides scopedContext,
        LocalConfiguration provides configuration,
        LocalLayoutDirection provides if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        LocalReelioTypography provides getReelioTypography(isArabic = isRtl),
        LocalTextStyle provides LocalTextStyle.current.copy(
            textDirection = if (isRtl) TextDirection.Rtl else TextDirection.Ltr,
            textAlign = TextAlign.Start
        )
    ) {
        content()
    }
}

/** App-scope composition locals, captured before [SelectedLanguageScope] overrides them. */
private class AppLanguageLocals(
    val context: Context,
    val configuration: Configuration,
    val layoutDirection: LayoutDirection,
    val typography: ReelioTypography,
    val textStyle: TextStyle
)

@Composable
private fun captureAppLanguageLocals() = AppLanguageLocals(
    context = LocalContext.current,
    configuration = LocalConfiguration.current,
    layoutDirection = LocalLayoutDirection.current,
    typography = LocalReelioTypography.current,
    textStyle = LocalTextStyle.current
)

/** Re-applies the app language inside [SelectedLanguageScope] for controls that must not follow the selection. */
@Composable
private fun AppLanguageScope(locals: AppLanguageLocals, content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalContext provides locals.context,
        LocalConfiguration provides locals.configuration,
        LocalLayoutDirection provides locals.layoutDirection,
        LocalReelioTypography provides locals.typography,
        LocalTextStyle provides locals.textStyle,
        content = content
    )
}

/** Lays out [content] in the direction of [language], independent of the app language. */
@Composable
private fun ContentDirection(language: AppLanguage, content: @Composable () -> Unit) {
    val isRtl = language == AppLanguage.ARABIC
    CompositionLocalProvider(
        LocalLayoutDirection provides if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        LocalTextStyle provides LocalTextStyle.current.copy(
            textDirection = if (isRtl) TextDirection.Rtl else TextDirection.Ltr,
            textAlign = TextAlign.Start,
            localeList = LocaleList(language.code)
        )
    ) {
        content()
    }
}

/** Direction from the text's own characters, aligned to its own start; the layout direction stays the app's. */
@Composable
private fun OwnTextDirection(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalTextStyle provides LocalTextStyle.current.copy(
            textDirection = TextDirection.Content,
            textAlign = TextAlign.Start
        ),
        content = content
    )
}

internal const val CONTENT_LANGUAGE_INDICATOR_TAG = "content_language_indicator"
private const val SWITCHER_ANIMATION_MS = 200

@Composable
private fun ContentLanguageSwitcher(
    selected: AppLanguage,
    onSelect: (AppLanguage) -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(10.dp)
    val innerShape = RoundedCornerShape(8.dp)
    val groupDescription = stringResource(R.string.details_content_language)
    val options = listOf(
        AppLanguage.ARABIC to stringResource(R.string.details_content_language_ar),
        AppLanguage.ENGLISH to stringResource(R.string.details_content_language_en)
    )
    val selectedIndex = options.indexOfFirst { it.first == selected }
    val position by animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = tween(SWITCHER_ANIMATION_MS, easing = FastOutSlowInEasing),
        label = "contentLanguageIndicator"
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(shape)
            .border(1.dp, ReelioTheme.colors.border, shape)
            .background(ReelioTheme.colors.secondary)
            .selectableGroup()
            .semantics { contentDescription = groupDescription }
    ) {
        // One indicator, one option wide, placed by the animated index; placeRelative mirrors it in RTL.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layout { measurable, constraints ->
                    val optionWidth = constraints.maxWidth / options.size
                    val placeable = measurable.measure(Constraints.fixed(optionWidth, constraints.maxHeight))
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        placeable.placeRelative((position * optionWidth).roundToInt(), 0)
                    }
                }
                .testTag(CONTENT_LANGUAGE_INDICATOR_TAG)
                .padding(4.dp)
                .shadow(2.dp, innerShape)
                .clip(innerShape)
                .background(ReelioTheme.colors.card)
        )
        Row(modifier = Modifier.fillMaxSize()) {
            options.forEach { (language, label) ->
                val isSelected = language == selected
                val labelColor by animateColorAsState(
                    targetValue = if (isSelected) ReelioTheme.colors.cardForeground else ReelioTheme.colors.mutedForeground,
                    animationSpec = tween(SWITCHER_ANIMATION_MS, easing = FastOutSlowInEasing),
                    label = "contentLanguageLabelColor"
                )
                // The whole 48dp-high half is the touch target; feedback is the sliding indicator, not a ripple.
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .selectable(
                            selected = isSelected,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Tab,
                            onClick = { onSelect(language) }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = ReelioTheme.typography.body.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium
                        ),
                        color = labelColor,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

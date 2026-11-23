package com.boz.reeliov1.ui.components

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.library.LinkDetection
import com.boz.reeliov1.data.library.LinkEditResult
import com.boz.reeliov1.data.library.LinkFailure
import com.boz.reeliov1.data.library.LinkKind
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.RelatedLink
import com.boz.reeliov1.data.library.RelatedLinkUrl
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.ui.dialogs.ReelioDestructiveDialog
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

private val MIN_TOUCH_TARGET = 48.dp

/**
 * Related links of a Reel: open, copy, delete and paste. It reads the clipboard only when Paste is tapped.
 * Edits go through [onAdd]/[onDelete]; the caller owns the list, so the section never shows a link the
 * repository did not confirm. [readClipboard] and [onOpen] default to the real system behavior.
 */
@Composable
fun RelatedLinksSection(
    links: RelatedLinks,
    isSaving: Boolean,
    onAdd: (rawUrl: String, onResult: (LinkEditResult) -> Unit) -> Unit,
    onDelete: (linkId: String, onResult: (LinkEditResult) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
    readClipboard: (() -> String?)? = null,
    onOpen: ((url: String) -> Boolean)? = null
) {
    val context = LocalContext.current
    var message by remember { mutableStateOf<Int?>(null) }
    var deleting by remember { mutableStateOf<RelatedLink?>(null) }
    val cardShape = RoundedCornerShape(14.dp)
    val clipboardLabel = stringResource(R.string.related_links_title)

    fun report(result: LinkEditResult) {
        message = when (result) {
            is LinkEditResult.Done -> null
            is LinkEditResult.Rejected -> when (result.failure) {
                LinkFailure.INVALID -> R.string.related_links_invalid
                LinkFailure.DUPLICATE -> R.string.related_links_duplicate
                LinkFailure.LIMIT_REACHED -> R.string.related_links_limit
            }
            is LinkEditResult.Failed -> R.string.related_links_save_failed
        }
    }

    Column(modifier.fillMaxWidth().testTag("related_links_section"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioIcon(ReelioIcons.Link01, contentDescription = null, size = 15.dp, tint = ReelioTheme.colors.mutedForeground)
            Text(stringResource(R.string.related_links_title), fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.8.sp, color = ReelioTheme.colors.mutedForeground, modifier = Modifier.weight(1f))
            if (isSaving) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = ReelioTheme.colors.primary)
            Row(
                Modifier.heightIn(min = MIN_TOUCH_TARGET).clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = !isSaving) {
                        // The only place the clipboard is read.
                        val text = (readClipboard?.invoke() ?: readSystemClipboard(context))?.trim()
                        if (text.isNullOrEmpty()) message = R.string.related_links_invalid
                        else onAdd(text, ::report)
                    }
                    .testTag("related_links_paste").padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ReelioIcon(ReelioIcons.Clipboard, contentDescription = null, size = 14.dp, tint = ReelioTheme.colors.primary)
                Text(stringResource(R.string.related_links_paste), fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    color = ReelioTheme.colors.primary)
            }
        }
        message?.let {
            val tone = if (it == R.string.related_links_copied) ReelioTheme.colors.mutedForeground else ReelioTheme.colors.destructive
            Text(stringResource(it), fontSize = 12.sp, color = tone,
                modifier = Modifier.padding(horizontal = 5.dp).testTag("related_links_message")
                    .semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (links.items.isEmpty()) {
            Box(Modifier.fillMaxWidth().clip(cardShape).border(BorderStroke(1.dp, ReelioTheme.colors.border), cardShape)
                .background(ReelioTheme.colors.card).padding(16.dp).testTag("related_links_empty")) {
                Text(
                    stringResource(
                        if (links.detection == LinkDetection.DONE) R.string.related_links_empty_analyzed
                        else R.string.related_links_empty_not_analyzed
                    ),
                    fontSize = 13.sp, color = ReelioTheme.colors.mutedForeground
                )
            }
        }
        links.items.forEach { link ->
            RelatedLinkRow(
                link = link, cardShape = cardShape, busy = isSaving,
                onOpen = {
                    val opened = onOpen?.invoke(link.url) ?: openRelatedLink(context, link.url)
                    message = if (opened) null else R.string.related_links_cannot_open
                },
                onCopy = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(clipboardLabel, link.url))
                    message = R.string.related_links_copied
                },
                onDelete = { deleting = link }
            )
        }
    }

    deleting?.let { link ->
        ReelioDestructiveDialog(
            title = stringResource(R.string.related_links_delete_title),
            description = stringResource(R.string.related_links_delete_confirmation),
            confirmLabel = stringResource(R.string.related_links_delete),
            dismissLabel = stringResource(R.string.cancel),
            busy = isSaving,
            onDismiss = { if (!isSaving) deleting = null },
            onConfirm = { onDelete(link.id) { result -> deleting = null; report(result) } }
        )
    }
}

@Composable
private fun RelatedLinkRow(
    link: RelatedLink,
    cardShape: RoundedCornerShape,
    busy: Boolean,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit
) {
    val host = remember(link.url) { RelatedLinkUrl.parse(link.url)?.host ?: link.url }
    val openLabel = stringResource(R.string.related_links_open)
    val copyLabel = stringResource(R.string.related_links_copy)
    val deleteLabel = stringResource(R.string.related_links_delete)
    val description = stringResource(R.string.related_links_row_description, host)
    var menuOpen by remember { mutableStateOf(false) }

    Row(
        Modifier.fillMaxWidth().clip(cardShape).border(BorderStroke(1.dp, ReelioTheme.colors.border), cardShape)
            .background(ReelioTheme.colors.card),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = MIN_TOUCH_TARGET)
                .clickable(onClickLabel = openLabel, onClick = onOpen)
                .testTag("related_link_${link.id}")
                .semantics(mergeDescendants = true) {
                    contentDescription = description
                    customActions = listOf(
                        CustomAccessibilityAction(openLabel) { onOpen(); true },
                        CustomAccessibilityAction(copyLabel) { onCopy(); true },
                        CustomAccessibilityAction(deleteLabel) { if (!busy) onDelete(); !busy }
                    )
                }
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ReelioIcon(kindIcon(link.kind), contentDescription = null, size = 18.dp, tint = ReelioTheme.colors.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // Hosts and URLs are always left-to-right, whatever the screen language.
                LeftToRight {
                    Text(host, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = ReelioTheme.colors.cardForeground,
                        modifier = Modifier.fillMaxWidth())
                    Text(link.url, fontSize = 12.sp, color = ReelioTheme.colors.mutedForeground, modifier = Modifier.fillMaxWidth())
                }
                if (link.origin == LinkOrigin.DETECTED) {
                    Text(stringResource(R.string.related_links_found_in_video), fontSize = 11.sp, fontWeight = FontWeight.Medium,
                        color = ReelioTheme.colors.primary, modifier = Modifier.padding(top = 2.dp))
                }
            }
        }
        Box {
            Box(
                Modifier.size(MIN_TOUCH_TARGET).clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = !busy, onClickLabel = stringResource(R.string.related_links_more)) { menuOpen = true }
                    .testTag("related_link_${link.id}_more")
                    .semantics { contentDescription = description },
                contentAlignment = Alignment.Center
            ) {
                ReelioIcon(ReelioIcons.MoreVertical, contentDescription = stringResource(R.string.related_links_more),
                    size = 18.dp, tint = ReelioTheme.colors.mutedForeground)
            }
            ReelioDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, containerColor = ReelioTheme.colors.popover) {
                DropdownMenuItem(
                    text = { Text(copyLabel, color = ReelioTheme.colors.popoverForeground) },
                    leadingIcon = { ReelioIcon(ReelioIcons.Copy01, contentDescription = null, size = 18.dp, tint = ReelioTheme.colors.popoverForeground) },
                    onClick = { menuOpen = false; onCopy() }
                )
                DropdownMenuItem(
                    text = { Text(deleteLabel, color = ReelioTheme.colors.destructive) },
                    leadingIcon = { ReelioIcon(ReelioIcons.Delete, contentDescription = null, size = 18.dp, tint = ReelioTheme.colors.destructive) },
                    onClick = { menuOpen = false; onDelete() }
                )
            }
        }
    }
}

@Composable
private fun LeftToRight(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalLayoutDirection provides LayoutDirection.Ltr,
        LocalTextStyle provides LocalTextStyle.current.copy(textDirection = TextDirection.Ltr, textAlign = TextAlign.Start)
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) { content() }
    }
}

private fun kindIcon(kind: LinkKind) = when (kind) {
    LinkKind.GITHUB -> ReelioIcons.Layers
    LinkKind.DOCS -> ReelioIcons.BookOpen
    LinkKind.WEBSITE -> ReelioIcons.Link01
    LinkKind.OTHER -> ReelioIcons.Link02
}

private fun readSystemClipboard(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = clipboard.primaryClip?.takeIf { it.itemCount > 0 } ?: return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}

/**
 * Opens [url] outside the app. The scheme is checked again here, so nothing but http(s) is ever handed
 * to the system, whatever the stored value is. Returns false when nothing can open it.
 */
internal fun openRelatedLink(context: Context, url: String): Boolean {
    val parsed = RelatedLinkUrl.parse(url) ?: return false
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(parsed.value)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try { context.startActivity(intent); true } catch (_: ActivityNotFoundException) { false } catch (_: SecurityException) { false }
}

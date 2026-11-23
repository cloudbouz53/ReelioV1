package com.boz.reeliov1.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.boz.reeliov1.R
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.ReelNote
import com.boz.reeliov1.data.library.libraryFailureMessage
import com.boz.reeliov1.ui.dialogs.ReelioDestructiveDialog
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

/** Notes list for a Reel. Mutations are confirmed by the backend before the list changes. */
@Composable
fun ReelNotesSection(
    notes: List<ReelNote>,
    isSaving: Boolean,
    failure: DataFailure?,
    onSave: (noteId: String?, text: String, onDone: (Boolean) -> Unit) -> Unit,
    onDelete: (noteId: String, onDone: (Boolean) -> Unit) -> Unit,
    onDismissFailure: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    // IDs survive configuration/process recreation; the note object is re-derived from the list the
    // repository supplies, so a refreshed body is never overwritten by a stale in-memory copy.
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    // One stable UUID per new editor, reused across retries of the same save attempt.
    var editorNoteId by rememberSaveable { mutableStateOf<String?>(null) }
    val editing = editingId?.let { id -> notes.firstOrNull { it.id == id } }
    var deleting by remember { mutableStateOf<ReelNote?>(null) }
    val cardShape = RoundedCornerShape(14.dp)
    val copiedLabel = stringResource(R.string.notes_title)
    val copiedToast = stringResource(R.string.notes_copied)

    Column(modifier.fillMaxWidth().testTag("notes_section"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioIcon(ReelioIcons.Edit, contentDescription = null, size = 15.dp, tint = ReelioTheme.colors.mutedForeground)
            Text(stringResource(R.string.notes_title), fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.8.sp, color = ReelioTheme.colors.mutedForeground, modifier = Modifier.weight(1f))
            if (isSaving) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp,
                color = ReelioTheme.colors.primary)
            val add = stringResource(R.string.notes_add)
            Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !isSaving) {
                onDismissFailure(); editorNoteId = java.util.UUID.randomUUID().toString(); adding = true
            }
                .testTag("notes_add").padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ReelioIcon(ReelioIcons.Add, contentDescription = null, size = 14.dp, tint = ReelioTheme.colors.primary)
                Text(add, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = ReelioTheme.colors.primary)
            }
        }
        if (failure != null && !adding && editing == null) {
            Text(stringResource(R.string.notes_error, stringResource(libraryFailureMessage(failure))),
                fontSize = 12.sp, color = ReelioTheme.colors.destructive,
                modifier = Modifier.padding(horizontal = 5.dp).testTag("notes_error"))
        }
        if (notes.isEmpty()) {
            Box(Modifier.fillMaxWidth().clip(cardShape).border(BorderStroke(1.dp, ReelioTheme.colors.border), cardShape)
                .background(ReelioTheme.colors.card).padding(16.dp).testTag("notes_empty")) {
                Text(stringResource(R.string.notes_empty), fontSize = 13.sp, color = ReelioTheme.colors.mutedForeground)
            }
        }
        notes.forEach { note ->
            Column(Modifier.fillMaxWidth().clip(cardShape).border(BorderStroke(1.dp, ReelioTheme.colors.border), cardShape)
                .background(ReelioTheme.colors.card).padding(16.dp).testTag("note_${note.id}"),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // The note is user-written: its direction comes from its own characters, not from the app language.
                Text(note.text, fontSize = 14.sp, lineHeight = 23.sp, color = ReelioTheme.colors.cardForeground,
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                    modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    NoteAction(ReelioIcons.Copy01, stringResource(R.string.notes_copy), "note_copy", false) {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText(copiedLabel, note.text))
                        android.widget.Toast.makeText(context, copiedToast, android.widget.Toast.LENGTH_SHORT).show()
                    }
                    NoteAction(ReelioIcons.Edit, stringResource(R.string.notes_edit), "note_edit", isSaving) {
                        onDismissFailure(); editorNoteId = note.id; editingId = note.id
                    }
                    NoteAction(ReelioIcons.Delete, stringResource(R.string.notes_delete), "note_delete", isSaving) {
                        onDismissFailure(); deleting = note
                    }
                }
            }
        }
    }

    if (adding || editing != null) {
        val target = editing
        // Keyed by the editor's stable id: a retry after a failed write keeps the draft text, and a
        // process recreation restores it rather than starting from an empty field.
        var text by rememberSaveable(editorNoteId) {
            mutableStateOf(target?.text.orEmpty())
        }
        val close = {
            adding = false; editingId = null; editorNoteId = null; onDismissFailure()
        }
        ReelioDialog(onDismissRequest = { if (!isSaving) close() },
            properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 21.dp), contentAlignment = Alignment.Center) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(ReelioTheme.colors.popover)
                    .border(1.dp, ReelioTheme.colors.border, RoundedCornerShape(16.dp)).padding(21.dp)
                    .testTag("note_editor")) {
                    Text(stringResource(if (target == null) R.string.notes_add else R.string.notes_edit),
                        fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = ReelioTheme.colors.popoverForeground)
                    Spacer(Modifier.height(13.dp))
                    ReelioTextField(value = text, onValueChange = { text = it.take(10000) },
                        placeholder = stringResource(R.string.notes_placeholder), singleLine = false, height = 120.dp,
                        modifier = Modifier.testTag("note_input"))
                    if (failure != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.notes_error, stringResource(libraryFailureMessage(failure))),
                            fontSize = 12.sp, color = ReelioTheme.colors.destructive, modifier = Modifier.testTag("note_editor_error"))
                    }
                    Spacer(Modifier.height(21.dp))
                    ReelioPrimaryButton(text = stringResource(if (isSaving) R.string.notes_saving else R.string.notes_save),
                        onClick = { onSave(editorNoteId, text) { ok ->
                            if (ok) { adding = false; editingId = null; editorNoteId = null }
                        } },
                        enabled = !isSaving && text.isNotBlank(), minHeight = 48.dp)
                    Spacer(Modifier.height(8.dp))
                    ReelioSecondaryButton(text = stringResource(R.string.cancel), onClick = close, enabled = !isSaving)
                }
            }
        }
    }

    deleting?.let { note ->
        ReelioDestructiveDialog(
            title = stringResource(R.string.notes_delete_title),
            description = stringResource(R.string.notes_delete_confirmation),
            confirmLabel = stringResource(R.string.notes_delete),
            dismissLabel = stringResource(R.string.cancel),
            busy = isSaving,
            onDismiss = { if (!isSaving) deleting = null },
            onConfirm = { onDelete(note.id) { ok -> if (ok) deleting = null } }
        )
    }
}

@Composable
private fun NoteAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, tag: String,
                       disabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !disabled, onClick = onClick).testTag(tag)
        .semantics { contentDescription = label }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        ReelioIcon(icon, contentDescription = null, size = 15.dp, tint = ReelioTheme.colors.mutedForeground)
        Text(label, fontSize = 12.sp, color = ReelioTheme.colors.mutedForeground)
    }
}

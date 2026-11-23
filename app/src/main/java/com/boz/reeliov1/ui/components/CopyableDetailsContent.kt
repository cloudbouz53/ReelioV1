package com.boz.reeliov1.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

/** Copies the complete displayed section, including every key point. */
@Composable
fun CopyableDetailsContent(
    text: String,
    label: String,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val copiedToast = stringResource(R.string.notes_copied)
    var expanded by remember(text, label) { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth().combinedClickable(
                onClick = {},
                onLongClickLabel = stringResource(R.string.details_long_press_to_copy),
                onLongClick = { expanded = true }
            )
        ) {
            content()
        }
        ReelioDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = ReelioTheme.colors.popover
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.details_copy), color = ReelioTheme.colors.popoverForeground) },
                leadingIcon = {
                    ReelioIcon(ReelioIcons.Copy01, contentDescription = null, size = 18.dp,
                        tint = ReelioTheme.colors.popoverForeground)
                },
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val copied = runCatching { clipboard.setPrimaryClip(ClipData.newPlainText(label, text)) }.isSuccess
                    expanded = false
                    if (copied) android.widget.Toast.makeText(context, copiedToast, android.widget.Toast.LENGTH_SHORT).show()
                }
            )
        }
    }
}

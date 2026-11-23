package com.boz.reeliov1.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.sync.RecoveryAliasPolicy
import com.boz.reeliov1.data.sync.RecoveryListItem
import com.boz.reeliov1.data.sync.RecoveryUiState
import com.boz.reeliov1.ui.components.ReelioSectionLabel
import com.boz.reeliov1.ui.components.ReelioSettingsGroup
import com.boz.reeliov1.ui.components.ReelioSettingsRow
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold

/**
 * Minimal Phase I recovery surface: list -> review -> explicit Save as new.
 *
 * It exposes availability and pending-versus-acknowledged state only. There is deliberately no
 * discard/restore-same-ID action, no transport error stack and no raw token. Copy identity is shown
 * as text, never as a button that could re-run a different action.
 */
@Composable
fun RecoveryScreen(
    state: RecoveryUiState,
    onBackClick: () -> Unit,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
    onSaveAsNew: () -> Unit,
    onSeparateCopy: () -> Unit,
    onDismissReview: () -> Unit
) {
    ReelioSettingsScaffold(title = stringResource(R.string.screen_recovery_title), onBackClick = onBackClick) {
        if (!state.available) {
            Text(
                text = stringResource(R.string.recovery_unavailable),
                modifier = Modifier.padding(16.dp)
            )
            return@ReelioSettingsScaffold
        }
        when {
            state.loading -> CircularProgressIndicator(modifier = Modifier.padding(16.dp))
            state.items.isEmpty() -> Text(
                text = stringResource(R.string.recovery_empty),
                modifier = Modifier.padding(16.dp)
            )
            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ReelioSectionLabel(
                    text = stringResource(R.string.recovery_list_label, state.total)
                )
                ReelioSettingsGroup {
                    Item {
                        Column {
                            state.items.forEach { item -> RecoveryRow(item, onOpen) }
                        }
                    }
                }
            }
        }

        val review = state.selectedReview
        if (review != null) {
            val reviewSection = stringResource(R.string.recovery_review_section)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .semantics { contentDescription = reviewSection },
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ReelioSectionLabel(text = reviewSection)
                Text(text = review.title ?: review.sourceReelId)
                Text(stringResource(R.string.recovery_reason_label, readableReasons(review.reasons)))
                Text(
                    stringResource(
                        R.string.recovery_note_counts,
                        review.notes.count { it.origin == "ROOM" && !it.deleted },
                        review.notes.count { it.deleted },
                        review.notes.count { it.origin.startsWith("DEVICE") }
                    )
                )
                review.notes.filter { it.deleted }.take(5).forEach { note ->
                    Text(
                        text = stringResource(R.string.recovery_deleted_note_history, note.text),
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }
                Text(stringResource(R.string.recovery_aliases_default_explanation))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = onSaveAsNew,
                        enabled = !state.busy,
                        modifier = Modifier.testTag(TAG_SAVE_AS_NEW)
                    ) {
                        Text(stringResource(R.string.recovery_save_as_new))
                    }
                    OutlinedButton(
                        onClick = onSeparateCopy,
                        enabled = !state.busy,
                        modifier = Modifier.testTag(TAG_SEPARATE_COPY)
                    ) {
                        Text(stringResource(R.string.recovery_separate_copy))
                    }
                    TextButton(onClick = onDismissReview, enabled = !state.busy) {
                        Text(stringResource(R.string.recovery_close_review))
                    }
                }
                val status = state.actionStatus
                if (status != null) {
                    Text(
                        text = statusText(status),
                        modifier = Modifier.testTag(TAG_STATUS).semantics {
                            contentDescription = when (status) {
                                STATUS_SAVED_PENDING_SYNC -> "SAVED_PENDING_SYNC"
                                STATUS_SYNCED -> "SYNCED"
                                else -> status
                            }
                        }
                    )
                }
                val actionId = state.actionId
                if (actionId != null) Text(stringResource(R.string.recovery_action_identity, actionId))
            }
        }

        val messageCode = state.messageCode
        if (messageCode != null) {
            Text(text = statusText(messageCode), modifier = Modifier.padding(top = 8.dp))
        }
        TextButton(onClick = onRefresh) { Text(stringResource(R.string.recovery_refresh)) }
    }
}

@Composable
private fun RecoveryRow(item: RecoveryListItem, onOpen: (String) -> Unit) {
    ReelioSettingsRow(
        title = item.title ?: item.reelId,
        value = readableReasons(item.reasons),
        onClick = { onOpen(item.reelId) }
    )
}

@Composable
private fun readableReasons(reasons: List<String>): String {
    // Compose resource reads must not go through LocalContext inside this composition.
    val labels = mapOf(
        "REMOTE_CONTENT_NOT_MATERIALIZED" to stringResource(R.string.recovery_reason_remote_content),
        "REMOTE_UNREPRESENTABLE" to stringResource(R.string.recovery_reason_unrepresentable),
        "NOTE_DELETION_OVERLAY_CONFLICT" to stringResource(R.string.recovery_reason_overlay),
        "REMOTE_TOMBSTONE_BLOCKS_PUBLISH" to stringResource(R.string.recovery_reason_tombstone),
        "PENDING_LOCAL_VS_REMOTE_UPSERT" to stringResource(R.string.recovery_reason_pending),
        "PENDING_LOCAL_VS_REMOTE_DELETE" to stringResource(R.string.recovery_reason_pending),
        "IN_FLIGHT_VS_REMOTE_UPSERT" to stringResource(R.string.recovery_reason_in_flight),
        "IN_FLIGHT_VS_REMOTE_DELETE" to stringResource(R.string.recovery_reason_in_flight),
        "TERMINAL_OPERATION_AWAITING_REVIEW" to stringResource(R.string.recovery_reason_terminal),
        "HELD_DRAFT" to stringResource(R.string.recovery_reason_draft),
        "ORPHAN_SOURCE_MISSING" to stringResource(R.string.recovery_reason_orphan)
    )
    return reasons.joinToString(", ") { reason -> labels[reason] ?: reason }
}

@Composable
private fun statusText(status: String): String = when (status) {
    STATUS_SAVED_PENDING_SYNC -> stringResource(R.string.recovery_saved_pending)
    STATUS_SYNCED -> stringResource(R.string.recovery_synced)
    "PREPARED", "LOCAL_COMMITTED" -> stringResource(R.string.recovery_saved_pending)
    "ACKED" -> stringResource(R.string.recovery_synced)
    else -> stringResource(R.string.recovery_status_code, status)
}

private const val STATUS_SAVED_PENDING_SYNC = "SAVED_PENDING_SYNC"
private const val STATUS_SYNCED = "SYNCED"

/** Stable semantics tags for the recovery UI contract. */
const val TAG_SAVE_AS_NEW = "recovery_save_as_new"
const val TAG_SEPARATE_COPY = "recovery_separate_copy"
const val TAG_STATUS = "recovery_action_status"

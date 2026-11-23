package com.boz.reeliov1.ui.screens

import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import kotlinx.coroutines.delay
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.ui.components.*
import com.boz.reeliov1.ui.dialogs.ClearDataDialog
import com.boz.reeliov1.ui.dialogs.ReelioDestructiveDialog
import com.boz.reeliov1.ui.theme.ReelioTheme

@Composable
fun DataManagementRoute(viewModel: DataManagementViewModel, onBack: () -> Unit, onDataChanged: (Boolean) -> Unit) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val resolver = context.contentResolver
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (viewModel.state.value.privatePickerAttempt != null) {
            viewModel.privatePickerResult(uri)
        }
    }
    val select = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull() ?: "reelio-backup.zip"
            viewModel.selectBackup(context.cacheDir, name) { file ->
                checkNotNull(resolver.openInputStream(uri)).use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MAX_BACKUP_BYTES) throw DataManagementException(DataIssue.TOO_LARGE)
                            output.write(buffer, 0, count)
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(viewModel) { viewModel.dataChanges.collect(onDataChanged) }
    BackHandler(state.busy) { /* The backend mutation continues; wait for its result. */ }
    DataManagementScreen(state, onBack = { if (!state.busy) onBack() },
        onExport = viewModel::exportPrivate,
        onSelect = { select.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed")) },
        onImport = viewModel::confirmImport, onCancelImport = viewModel::cancelImport, onReset = viewModel::reset,
        onCancelExport = viewModel::cancelExport,
        onPrivateConfirm = { viewModel.confirmPrivateExport(save::launch) },
        onPrivateCancel = viewModel::cancelPrivateConfirmation)
}

@Composable
fun DataManagementScreen(state: DataManagementState, onBack: () -> Unit, onExport: () -> Unit,
    onSelect: () -> Unit, onImport: () -> Unit, onCancelImport: () -> Unit, onReset: () -> Unit,
    onCancelExport: () -> Unit = {}, onPrivateConfirm: () -> Unit = {}, onPrivateCancel: () -> Unit = {}) {
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var reopenClearAfterExport by rememberSaveable { mutableStateOf(false) }
    var elapsedSeconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.busy, state.operation) {
        elapsedSeconds = 0
        if (state.busy) {
            val started = android.os.SystemClock.elapsedRealtime()
            while (true) {
                delay(1000)
                elapsedSeconds = ((android.os.SystemClock.elapsedRealtime() - started) / 1000).toInt()
            }
        }
    }
    state.privateConfirmation?.let { confirmation ->
        if (!state.busy) ReelioDestructiveDialog(
            title = stringResource(R.string.data_private_export_title),
            description = stringResource(R.string.data_private_export_confirmation,
                confirmation.accountUid, confirmation.archiveType) +
                if (confirmation.mediaNotIncluded > 0)
                    "\n\n" + stringResource(R.string.data_export_media_not_included, confirmation.mediaNotIncluded)
                else "",
            confirmLabel = stringResource(R.string.data_private_export_choose),
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = onPrivateCancel, onConfirm = onPrivateConfirm)
    }
    if (confirmReset) ClearDataDialog(
        busy = state.busy,
        onExportFirst = { confirmReset = false; reopenClearAfterExport = true; onExport() },
        onDismiss = { if (!state.busy) confirmReset = false },
        onConfirm = { confirmReset = false; onReset() },
        confirmLabel = stringResource(if (state.summary?.failed.orZero() > 0) R.string.data_clear_again else R.string.data_clear_action))
    LaunchedEffect(state.busy, state.privateUiStage, state.issue) {
        if (reopenClearAfterExport && !state.busy && state.privateUiStage in EXPORT_FINISHED_STAGES) {
            reopenClearAfterExport = false
            confirmReset = true
        }
    }
    if (state.selectedName != null && !state.busy) ReelioDestructiveDialog(
        title = stringResource(R.string.data_import),
        description = stringResource(R.string.data_import_confirmation, state.selectedName),
        confirmLabel = stringResource(R.string.data_import), dismissLabel = stringResource(R.string.cancel),
        onDismiss = onCancelImport, onConfirm = onImport)
    val enabled = !state.busy && state.privateConfirmation == null && state.privatePickerAttempt == null
    ReelioSettingsScaffold(stringResource(R.string.screen_data_management_title), onBackClick = onBack) {
        Column(Modifier.padding(top = 13.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.screen_data_management_title), style = ReelioTheme.typography.standardPageHeading,
                color = ReelioTheme.colors.foreground)
            Text(stringResource(R.string.data_backup_scope), style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground)
        }
        ReelioSettingsGroup {
            Item { ReelioSettingsRow(stringResource(R.string.data_export), subtitle = stringResource(R.string.data_export_description),
                showDisclosureArrow = false, onClick = if (enabled) onExport else null) }
            Item { ReelioSettingsRow(stringResource(R.string.data_import), subtitle = stringResource(R.string.data_import_description),
                showDisclosureArrow = false, onClick = if (enabled) onSelect else null) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReelioSectionLabel(stringResource(R.string.data_danger_zone))
            ReelioSettingsGroup {
                Item { ReelioSettingsRow(stringResource(R.string.data_clear_action),
                    subtitle = stringResource(R.string.data_clear_description), showDisclosureArrow = false,
                    onClick = if (enabled) ({ confirmReset = true }) else null) }
            }
        }
        LibraryOperationProgress(state.busy)
        if (state.busy) {
            val message = when (state.operation) {
                "export" -> R.string.data_preparing_export
                "import" -> R.string.data_importing
                "reset" -> R.string.data_clearing
                else -> R.string.data_working
            }
            Text(stringResource(message), style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground)
            Text(stringResource(R.string.data_elapsed, elapsedSeconds), style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground)
            if (state.operation == "export") TextButton(onClick = onCancelExport) { Text(stringResource(R.string.cancel)) }
        }
        if (state.privateDestinationReceived && state.privateUiStage == PrivateExportUiStage.DESTINATION_RECEIVED) {
            Text(stringResource(R.string.data_private_destination_received),
                style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.foreground)
        }
        when (state.privateUiStage) {
            PrivateExportUiStage.PREPARING -> Text(stringResource(R.string.data_private_stage_preparing),
                style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.mutedForeground)
            PrivateExportUiStage.VERIFYING -> Text(stringResource(R.string.data_private_stage_verifying),
                style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.mutedForeground)
            PrivateExportUiStage.PUBLISHING -> Text(stringResource(R.string.data_private_stage_publishing),
                style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.mutedForeground)
            PrivateExportUiStage.CANCELLED -> Text(stringResource(R.string.data_private_stage_cancelled),
                style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.mutedForeground)
            PrivateExportUiStage.AUTHORIZATION_REVOKED -> Text(stringResource(R.string.data_private_stage_auth_revoked),
                style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.destructive)
            PrivateExportUiStage.PROVIDER_FAILED -> Text(stringResource(R.string.data_private_stage_provider_failed),
                style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.destructive)
            PrivateExportUiStage.OUTPUT_UNCERTAIN -> Text(stringResource(R.string.data_private_stage_uncertain),
                style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.destructive)
            PrivateExportUiStage.VERIFIED_COMPLETION -> Text(stringResource(R.string.data_private_stage_verified),
                style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.foreground)
            else -> Unit
        }
        if (state.exported) Text(stringResource(R.string.data_export_saved), style = ReelioTheme.typography.supportingText,
            color = ReelioTheme.colors.foreground)
        state.issue?.let { issue ->
            val resource = when (issue) {
                DataIssue.INVALID_BACKUP -> R.string.data_error_invalid
                DataIssue.UNSUPPORTED_VERSION -> R.string.data_error_version
                DataIssue.TOO_LARGE -> R.string.data_error_size
                DataIssue.MEDIA -> R.string.data_error_media
                DataIssue.BUSY -> R.string.data_error_busy
                DataIssue.UNAVAILABLE -> R.string.data_error_unavailable
                DataIssue.AUTH -> R.string.data_error_auth
                DataIssue.FILE -> R.string.data_error_file
                else -> R.string.data_error_connection
            }
            Text(stringResource(resource), style = ReelioTheme.typography.supportingText, color = ReelioTheme.colors.destructive)
        }
        state.summary?.let { result ->
            val text = when {
                state.operation == "reset" && result.status == "partial" && result.failed > 0 ->
                    stringResource(R.string.data_clear_remaining, result.failed)
                state.operation == "reset" && result.status == "partial" -> stringResource(R.string.data_reset_partial,
                    result.pendingMedia, result.retainedMedia)
                state.operation == "reset" -> stringResource(R.string.data_reset_success, result.deletedReels)
                result.status == "conflict" -> stringResource(R.string.data_import_conflict, result.failed, result.skipped)
                else -> importSummaryText(result)
            }
            Text(text, style = ReelioTheme.typography.supportingText, color = if (result.status == "complete") ReelioTheme.colors.foreground else ReelioTheme.colors.destructive)
        }
    }
}

/** Imported count plus one line per non-zero reason. Summaries without the breakdown fall back to the legacy counts. */
@Composable
private fun importSummaryText(result: DataSummary): String {
    val breakdown = result.alreadyPresent + result.missingVideo + result.damaged > 0
    val already = if (breakdown) result.alreadyPresent else result.skipped
    val damaged = if (breakdown) result.damaged else result.failed
    return listOfNotNull(
        stringResource(R.string.data_import_success, result.imported),
        already.takeIf { it > 0 }?.let { stringResource(R.string.data_import_already_present, it) },
        result.missingVideo.takeIf { it > 0 }?.let { stringResource(R.string.data_import_missing_video, it) },
        damaged.takeIf { it > 0 }?.let { stringResource(R.string.data_import_damaged, it) },
    ).joinToString("\n")
}

private fun Int?.orZero() = this ?: 0

private val EXPORT_FINISHED_STAGES = setOf(
    PrivateExportUiStage.VERIFIED_COMPLETION, PrivateExportUiStage.CANCELLED, PrivateExportUiStage.PROVIDER_FAILED,
    PrivateExportUiStage.AUTHORIZATION_REVOKED, PrivateExportUiStage.OUTPUT_UNCERTAIN)

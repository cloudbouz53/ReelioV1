package com.boz.reeliov1.ui.screens

import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.boz.reeliov1.R
import com.boz.reeliov1.data.management.DataIssue
import com.boz.reeliov1.data.management.DataManagementException
import com.boz.reeliov1.data.management.DataManagementState
import com.boz.reeliov1.data.management.DataManagementViewModel
import com.boz.reeliov1.data.management.DataSummary
import com.boz.reeliov1.data.management.MAX_BACKUP_BYTES
import com.boz.reeliov1.data.management.PrivateExportUiStage
import com.boz.reeliov1.ui.components.ReelioSectionLabel
import com.boz.reeliov1.ui.components.ReelioSettingsGroup
import com.boz.reeliov1.ui.components.ReelioSettingsRow
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.dialogs.ClearDataDialog
import com.boz.reeliov1.ui.dialogs.DATA_OPERATION_CLOSE_TAG
import com.boz.reeliov1.ui.dialogs.DataManagementModalShell
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    DataManagementScreen(
        state = state,
        onBack = { if (!state.busy) onBack() },
        onExport = viewModel::exportPrivate,
        onSelect = { select.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed")) },
        onImport = viewModel::confirmImport,
        onCancelImport = viewModel::cancelImport,
        onReset = viewModel::reset,
        onCancelExport = viewModel::cancelExport,
        onPrivateConfirm = { viewModel.confirmPrivateExport(save::launch) },
        onPrivateCancel = viewModel::cancelPrivateConfirmation,
        onDismissResult = viewModel::dismissFeedback
    )
}

@Composable
fun DataManagementScreen(
    state: DataManagementState,
    onBack: () -> Unit,
    onExport: () -> Unit,
    onSelect: () -> Unit,
    onImport: () -> Unit,
    onCancelImport: () -> Unit,
    onReset: () -> Unit,
    onCancelExport: () -> Unit = {},
    onPrivateConfirm: () -> Unit = {},
    onPrivateCancel: () -> Unit = {},
    onDismissResult: () -> Unit = {}
) {
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var reopenClearAfterExport by rememberSaveable { mutableStateOf(false) }
    var elapsedSeconds by remember { mutableIntStateOf(0) }
    var dismissedTerminalKey by remember { mutableStateOf<TerminalFeedbackKey?>(null) }

    val isInProgress = state.busy ||
        state.privatePickerAttempt != null ||
        state.privateUiStage in PRIVATE_IN_PROGRESS_STAGES

    LaunchedEffect(isInProgress, state.operation) {
        elapsedSeconds = 0
        if (isInProgress) {
            val started = android.os.SystemClock.elapsedRealtime()
            while (true) {
                delay(1000)
                elapsedSeconds = ((android.os.SystemClock.elapsedRealtime() - started) / 1000).toInt()
            }
        }
    }

    LaunchedEffect(state.busy, state.privateUiStage, state.issue) {
        if (reopenClearAfterExport && !state.busy && state.privateUiStage in EXPORT_FINISHED_STAGES) {
            reopenClearAfterExport = false
            confirmReset = true
        }
    }

    val terminalKey = state.toTerminalFeedbackKey()
    LaunchedEffect(terminalKey) {
        if (terminalKey == null) dismissedTerminalKey = null
    }

    val dismissTerminalModal = {
        dismissedTerminalKey = terminalKey
        onDismissResult()
    }

    // Unified Modal Router: guarantees only one modal is active at any time.
    when {
        isInProgress -> {
            DataOperationInProgressModal(
                state = state,
                elapsedSeconds = elapsedSeconds,
                onCancelExport = onCancelExport
            )
        }

        state.privateConfirmation != null -> {
            val confirmation = state.privateConfirmation
            val description = stringResource(
                R.string.data_private_export_confirmation,
                confirmation.accountUid,
                confirmation.archiveType
            ) + if (confirmation.mediaNotIncluded > 0) {
                "\n\n" + stringResource(R.string.data_export_media_not_included, confirmation.mediaNotIncluded)
            } else {
                ""
            }
            DataManagementModalShell(
                title = stringResource(R.string.data_private_export_title),
                description = description,
                icon = ReelioIcons.Download,
                iconTint = ReelioTheme.colors.primary,
                dismissible = true,
                onDismiss = onPrivateCancel,
                primaryLabel = stringResource(R.string.data_private_export_choose),
                onPrimary = onPrivateConfirm,
                secondaryLabel = stringResource(R.string.cancel),
                onSecondary = onPrivateCancel
            )
        }

        state.selectedName != null -> {
            DataManagementModalShell(
                title = stringResource(R.string.data_import),
                description = stringResource(R.string.data_import_confirmation, state.selectedName),
                icon = ReelioIcons.Database,
                iconTint = ReelioTheme.colors.primary,
                dismissible = true,
                onDismiss = onCancelImport,
                primaryLabel = stringResource(R.string.data_import),
                onPrimary = onImport,
                secondaryLabel = stringResource(R.string.cancel),
                onSecondary = onCancelImport
            )
        }

        confirmReset -> {
            ClearDataDialog(
                busy = state.busy,
                onExportFirst = {
                    confirmReset = false
                    reopenClearAfterExport = true
                    onExport()
                },
                onDismiss = { if (!state.busy) confirmReset = false },
                onConfirm = {
                    confirmReset = false
                    onReset()
                },
                confirmLabel = stringResource(
                    if (state.summary?.failed.orZero() > 0) R.string.data_clear_again else R.string.data_clear_action
                )
            )
        }

        terminalKey != null && terminalKey != dismissedTerminalKey -> {
            DataOperationResultModal(
                state = state,
                onDismiss = dismissTerminalModal,
                onClearAgain = {
                    dismissTerminalModal()
                    confirmReset = true
                }
            )
        }
    }

    val enabled = !isInProgress && state.privateConfirmation == null && state.selectedName == null && !confirmReset

    ReelioSettingsScaffold(stringResource(R.string.screen_data_management_title), onBackClick = onBack) {
        Column(
            modifier = Modifier.padding(top = ReelioTheme.spacing.md),
            verticalArrangement = Arrangement.spacedBy(ReelioTheme.spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.screen_data_management_title),
                style = ReelioTheme.typography.standardPageHeading,
                color = ReelioTheme.colors.foreground
            )
            Text(
                text = stringResource(R.string.data_backup_scope),
                style = ReelioTheme.typography.supportingText,
                color = ReelioTheme.colors.mutedForeground
            )
        }

        ReelioSettingsGroup {
            Item {
                ReelioSettingsRow(
                    title = stringResource(R.string.data_export),
                    subtitle = stringResource(R.string.data_export_description),
                    showDisclosureArrow = false,
                    onClick = if (enabled) onExport else null
                )
            }
            Item {
                ReelioSettingsRow(
                    title = stringResource(R.string.data_import),
                    subtitle = stringResource(R.string.data_import_description),
                    showDisclosureArrow = false,
                    onClick = if (enabled) onSelect else null
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(ReelioTheme.spacing.sm)) {
            ReelioSectionLabel(stringResource(R.string.data_danger_zone))
            ReelioSettingsGroup {
                Item {
                    ReelioSettingsRow(
                        title = stringResource(R.string.data_clear_action),
                        subtitle = stringResource(R.string.data_clear_description),
                        showDisclosureArrow = false,
                        onClick = if (enabled) ({ confirmReset = true }) else null
                    )
                }
            }
        }
    }
}

@Composable
private fun DataOperationInProgressModal(
    state: DataManagementState,
    elapsedSeconds: Int,
    onCancelExport: () -> Unit
) {
    val isClear = state.operation == "reset"
    val isImport = state.operation == "import" || state.operation == "select"
    val isExport = !isClear && !isImport && (
        state.operation in EXPORT_OPERATIONS ||
            state.privatePickerAttempt != null ||
            state.privateUiStage in PRIVATE_IN_PROGRESS_STAGES
        )

    val title = when {
        isExport -> stringResource(R.string.data_modal_export_in_progress_title)
        isImport -> stringResource(R.string.data_modal_import_in_progress_title)
        isClear -> stringResource(R.string.data_modal_clear_in_progress_title)
        else -> stringResource(R.string.screen_data_management_title)
    }

    val icon = when {
        isClear -> ReelioIcons.Delete
        isImport -> ReelioIcons.Database
        else -> ReelioIcons.Download
    }

    val accentColor = if (isClear) ReelioTheme.colors.destructive else ReelioTheme.colors.primary

    val description = when {
        state.privateUiStage == PrivateExportUiStage.PREPARING ->
            stringResource(R.string.data_private_stage_preparing)
        state.privateUiStage == PrivateExportUiStage.VERIFYING ->
            stringResource(R.string.data_private_stage_verifying)
        state.privateUiStage == PrivateExportUiStage.PUBLISHING ->
            stringResource(R.string.data_private_stage_publishing)
        state.privateUiStage == PrivateExportUiStage.DESTINATION_CHOOSING ||
            state.privatePickerAttempt != null ->
            stringResource(R.string.data_modal_export_waiting_destination)
        state.operation == "export" ->
            stringResource(R.string.data_preparing_export)
        state.operation == "select" -> stringResource(R.string.data_modal_import_preparing)
        state.operation == "import" -> stringResource(R.string.data_importing)
        state.operation == "reset" -> stringResource(R.string.data_clearing)
        else -> stringResource(R.string.data_working)
    }

    val progressFraction: Float? = null

    val canCancel = state.busy && state.operation == "export"

    DataManagementModalShell(
        title = title,
        description = description,
        icon = icon,
        iconTint = accentColor,
        dismissible = false,
        onDismiss = {},
        showProgress = true,
        progressFraction = progressFraction,
        progressColor = accentColor,
        elapsedSeconds = elapsedSeconds,
        footerNote = if (canCancel) null else stringResource(R.string.data_modal_keep_open),
        secondaryLabel = if (canCancel) stringResource(R.string.cancel) else null,
        onSecondary = if (canCancel) onCancelExport else null
    )
}

@Composable
private fun DataOperationResultModal(
    state: DataManagementState,
    onDismiss: () -> Unit,
    onClearAgain: () -> Unit
) {
    val closeModifier = Modifier.testTag(DATA_OPERATION_CLOSE_TAG)

    state.issue?.let { issue ->
        val titleRes = when (state.operation) {
            in EXPORT_OPERATIONS -> R.string.data_modal_export_failed_title
            "import", "select" -> R.string.data_modal_import_failed_title
            "reset" -> R.string.data_modal_clear_failed_title
            else -> R.string.data_modal_operation_failed_title
        }
        DataManagementModalShell(
            title = stringResource(titleRes),
            description = stringResource(issueMessageRes(issue)),
            icon = ReelioIcons.AlertCircle,
            iconTint = ReelioTheme.colors.destructive,
            descriptionColor = ReelioTheme.colors.destructive,
            dismissible = true,
            onDismiss = onDismiss,
            primaryLabel = stringResource(R.string.close),
            onPrimary = onDismiss,
            primaryModifier = closeModifier
        )
        return
    }

    state.summary?.let { result ->
        when {
            state.operation == "reset" && result.status == "partial" && result.failed > 0 -> {
                DataManagementModalShell(
                    title = stringResource(R.string.data_modal_clear_partial_title),
                    description = stringResource(R.string.data_clear_remaining, result.failed),
                    icon = ReelioIcons.AlertCircle,
                    iconTint = ReelioTheme.colors.destructive,
                    descriptionColor = ReelioTheme.colors.destructive,
                    dismissible = true,
                    onDismiss = onDismiss,
                    primaryLabel = stringResource(R.string.data_clear_again),
                    onPrimary = onClearAgain,
                    primaryBackgroundColor = ReelioTheme.colors.destructive,
                    primaryContentColor = ReelioTheme.colors.destructiveForeground,
                    secondaryLabel = stringResource(R.string.close),
                    onSecondary = onDismiss,
                    secondaryModifier = closeModifier
                )
            }

            state.operation == "reset" && result.status == "partial" -> {
                DataManagementModalShell(
                    title = stringResource(R.string.data_modal_clear_partial_title),
                    description = stringResource(R.string.data_reset_partial, result.pendingMedia, result.retainedMedia),
                    icon = ReelioIcons.AlertCircle,
                    iconTint = ReelioTheme.colors.destructive,
                    descriptionColor = ReelioTheme.colors.destructive,
                    dismissible = true,
                    onDismiss = onDismiss,
                    primaryLabel = stringResource(R.string.close),
                    onPrimary = onDismiss,
                    primaryModifier = closeModifier
                )
            }

            state.operation == "reset" -> {
                DataManagementModalShell(
                    title = stringResource(R.string.data_modal_clear_success_title),
                    description = stringResource(R.string.data_reset_success, result.deletedReels),
                    icon = ReelioIcons.CheckCircle,
                    iconTint = ReelioTheme.colors.primary,
                    descriptionColor = ReelioTheme.colors.popoverForeground,
                    dismissible = true,
                    onDismiss = onDismiss,
                    primaryLabel = stringResource(R.string.data_modal_done),
                    onPrimary = onDismiss,
                    primaryModifier = closeModifier
                )
            }

            result.status == "conflict" -> {
                DataManagementModalShell(
                    title = stringResource(R.string.data_modal_import_failed_title),
                    description = stringResource(R.string.data_import_conflict, result.failed, result.skipped),
                    icon = ReelioIcons.AlertCircle,
                    iconTint = ReelioTheme.colors.destructive,
                    descriptionColor = ReelioTheme.colors.destructive,
                    dismissible = true,
                    onDismiss = onDismiss,
                    primaryLabel = stringResource(R.string.close),
                    onPrimary = onDismiss,
                    primaryModifier = closeModifier
                )
            }

            else -> {
                DataManagementModalShell(
                    title = stringResource(R.string.data_modal_import_success_title),
                    description = importSummaryText(result),
                    icon = ReelioIcons.CheckCircle,
                    iconTint = ReelioTheme.colors.primary,
                    descriptionColor = ReelioTheme.colors.popoverForeground,
                    dismissible = true,
                    onDismiss = onDismiss,
                    primaryLabel = stringResource(R.string.data_modal_done),
                    onPrimary = onDismiss,
                    primaryModifier = closeModifier
                )
            }
        }
        return
    }

    when (state.privateUiStage) {
        PrivateExportUiStage.VERIFIED_COMPLETION -> {
            DataManagementModalShell(
                title = stringResource(R.string.data_modal_export_success_title),
                description = stringResource(R.string.data_private_stage_verified),
                icon = ReelioIcons.CheckCircle,
                iconTint = ReelioTheme.colors.primary,
                descriptionColor = ReelioTheme.colors.popoverForeground,
                dismissible = true,
                onDismiss = onDismiss,
                primaryLabel = stringResource(R.string.data_modal_done),
                onPrimary = onDismiss,
                primaryModifier = closeModifier
            )
            return
        }

        PrivateExportUiStage.DESTINATION_RECEIVED -> if (state.privateDestinationReceived) {
            DataManagementModalShell(
                title = stringResource(R.string.data_export),
                description = stringResource(R.string.data_private_destination_received),
                icon = ReelioIcons.InformationCircle,
                iconTint = ReelioTheme.colors.primary,
                descriptionColor = ReelioTheme.colors.popoverForeground,
                dismissible = true,
                onDismiss = onDismiss,
                primaryLabel = stringResource(R.string.close),
                onPrimary = onDismiss,
                primaryModifier = closeModifier
            )
            return
        }

        PrivateExportUiStage.CANCELLED -> {
            DataManagementModalShell(
                title = stringResource(R.string.data_modal_export_cancelled_title),
                description = stringResource(R.string.data_private_stage_cancelled),
                icon = ReelioIcons.CancelCircle,
                iconTint = ReelioTheme.colors.mutedForeground,
                descriptionColor = ReelioTheme.colors.mutedForeground,
                dismissible = true,
                onDismiss = onDismiss,
                primaryLabel = stringResource(R.string.close),
                onPrimary = onDismiss,
                primaryModifier = closeModifier
            )
            return
        }

        PrivateExportUiStage.AUTHORIZATION_REVOKED,
        PrivateExportUiStage.PROVIDER_FAILED,
        PrivateExportUiStage.OUTPUT_UNCERTAIN -> {
            val messageRes = when (state.privateUiStage) {
                PrivateExportUiStage.AUTHORIZATION_REVOKED -> R.string.data_private_stage_auth_revoked
                PrivateExportUiStage.PROVIDER_FAILED -> R.string.data_private_stage_provider_failed
                else -> R.string.data_private_stage_uncertain
            }
            DataManagementModalShell(
                title = stringResource(R.string.data_modal_export_failed_title),
                description = stringResource(messageRes),
                icon = ReelioIcons.AlertCircle,
                iconTint = ReelioTheme.colors.destructive,
                descriptionColor = ReelioTheme.colors.destructive,
                dismissible = true,
                onDismiss = onDismiss,
                primaryLabel = stringResource(R.string.close),
                onPrimary = onDismiss,
                primaryModifier = closeModifier
            )
            return
        }

        else -> Unit
    }

    if (state.exported) {
        DataManagementModalShell(
            title = stringResource(R.string.data_modal_export_success_title),
            description = stringResource(R.string.data_export_saved),
            icon = ReelioIcons.CheckCircle,
            iconTint = ReelioTheme.colors.primary,
            descriptionColor = ReelioTheme.colors.popoverForeground,
            dismissible = true,
            onDismiss = onDismiss,
            primaryLabel = stringResource(R.string.data_modal_done),
            onPrimary = onDismiss,
            primaryModifier = closeModifier
        )
    }
}

private fun issueMessageRes(issue: DataIssue): Int = when (issue) {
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

private data class TerminalFeedbackKey(
    val operation: String?,
    val issue: DataIssue?,
    val summary: DataSummary?,
    val exported: Boolean,
    val privateDestinationReceived: Boolean,
    val privateUiStage: PrivateExportUiStage
)

private fun DataManagementState.toTerminalFeedbackKey(): TerminalFeedbackKey? {
    val hasTerminalStage = privateUiStage in EXPORT_FINISHED_STAGES ||
        (privateDestinationReceived && privateUiStage == PrivateExportUiStage.DESTINATION_RECEIVED)
    if (issue == null && summary == null && !exported && !hasTerminalStage) return null
    return TerminalFeedbackKey(
        operation = operation,
        issue = issue,
        summary = summary,
        exported = exported,
        privateDestinationReceived = privateDestinationReceived,
        privateUiStage = privateUiStage
    )
}

private fun Int?.orZero() = this ?: 0

private val EXPORT_OPERATIONS = setOf("export", "private-confirm", "private-result", "private-cancel")

private val PRIVATE_IN_PROGRESS_STAGES = setOf(
    PrivateExportUiStage.PREPARING,
    PrivateExportUiStage.VERIFYING,
    PrivateExportUiStage.DESTINATION_CHOOSING,
    PrivateExportUiStage.PUBLISHING
)

private val EXPORT_FINISHED_STAGES = setOf(
    PrivateExportUiStage.VERIFIED_COMPLETION,
    PrivateExportUiStage.CANCELLED,
    PrivateExportUiStage.PROVIDER_FAILED,
    PrivateExportUiStage.AUTHORIZATION_REVOKED,
    PrivateExportUiStage.OUTPUT_UNCERTAIN
)

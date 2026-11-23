package com.boz.reeliov1.data.management

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DataManagementState(
    val busy: Boolean = false, val operation: String? = null,
    val selectedName: String? = null,
    val issue: DataIssue? = null, val summary: DataSummary? = null, val exported: Boolean = false,
    val privateConfirmation: PrivateExportConfirmation? = null,
    val privatePickerAttempt: String? = null,
    val privateDestinationReceived: Boolean = false,
    val privateUiStage: PrivateExportUiStage = PrivateExportUiStage.IDLE
)

class DataManagementViewModel(
    private val repository: DataManagementRepository,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val privateExport: PrivateExportController? = null,
    private val gate: DataOperationGate = DataOperationGate.shared
) : ViewModel() {
    companion object {
        private val GATED_OPERATIONS = setOf("export", "private-result", "import", "reset")
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { DataManagementProvider.create(checkNotNull(this[APPLICATION_KEY])) }
        }
    }

    private val _state = MutableStateFlow(DataManagementState())
    val state = _state.asStateFlow()
    private val changes = Channel<Boolean>(Channel.BUFFERED)
    val dataChanges = changes.receiveAsFlow()
    private var selected: File? = null
    private var work: Job? = null

    fun exportPrivate() = action("export") {
        _state.update { it.copy(privateUiStage = PrivateExportUiStage.PREPARING) }
        val confirmation = checkNotNull(privateExport).prepare()
        _state.value = _state.value.copy(
            privateConfirmation = confirmation,
            privateDestinationReceived = false,
            privateUiStage = PrivateExportUiStage.CONFIRMATION_PENDING
        )
    }

    fun confirmPrivateExport(launchPicker: (String) -> Unit) = action("private-confirm", authorizeRepository = false) {
        val attempt = checkNotNull(privateExport).confirm()
        _state.value = _state.value.copy(
            privateConfirmation = null,
            privatePickerAttempt = attempt,
            privateUiStage = PrivateExportUiStage.DESTINATION_CHOOSING
        )
        // Explicit UI action, after durable PICKER_OUTSTANDING. No recreation/result path calls this.
        val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        launchPicker("reelio-room-$date.zip")
    }

    fun cancelPrivateConfirmation() = action("private-cancel", authorizeRepository = false) {
        checkNotNull(privateExport).cancelConfirmation()
        _state.value = _state.value.copy(
            privateConfirmation = null,
            privateDestinationReceived = false,
            privateUiStage = PrivateExportUiStage.CANCELLED
        )
    }

    fun privatePickerResult(uri: android.net.Uri?) = action("private-result", authorizeRepository = false) {
        val controller = checkNotNull(privateExport)
        controller.receivePickerResult(uri)
        if (uri == null) {
            _state.value = _state.value.copy(privatePickerAttempt = null, privateDestinationReceived = false,
                privateUiStage = PrivateExportUiStage.CANCELLED)
            return@action
        }
        _state.value = _state.value.copy(privatePickerAttempt = null, privateDestinationReceived = true,
            privateUiStage = PrivateExportUiStage.PUBLISHING)
        val stage = controller.publish(uri)
        _state.value = _state.value.copy(privateUiStage = stage, exported = stage == PrivateExportUiStage.VERIFIED_COMPLETION)
    }

    fun cancelExport() {
        if (_state.value.busy && _state.value.operation == "export") work?.cancel()
        _state.value = _state.value.copy(exported = false)
    }

    fun selectBackup(directory: File, name: String, copy: suspend (File) -> Unit) = action("select") {
        selected?.delete(); selected = null
        val file = withContext(io) { File.createTempFile("reelio-import-", ".zip", directory) }
        try {
            withContext(io) { copy(file) }
            repository.validateAccess()
            if (file.length() !in 1..MAX_BACKUP_BYTES) throw DataManagementException(DataIssue.TOO_LARGE)
            selected = file
            _state.value = _state.value.copy(selectedName = name)
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
    }

    fun cancelImport() {
        selected?.delete(); selected = null
        _state.value = _state.value.copy(selectedName = null)
    }

    fun confirmImport() = action("import") {
        val file = selected ?: throw DataManagementException(DataIssue.FILE)
        try {
            val result = repository.importBackup(file)
            _state.value = _state.value.copy(summary = result)
            if (result.status == "complete") changes.send(false)
        } catch (failure: Exception) {
            // A connection can fail after commit. Refresh the authoritative Library.
            changes.send(false)
            throw failure
        } finally {
            cancelImport()
        }
    }

    fun reset() = action("reset") {
        try {
            val result = repository.reset()
            _state.value = _state.value.copy(summary = result)
            changes.send(true)
        } catch (failure: Exception) {
            // A lost reply may follow a commit, so refresh without treating the outage as confirmed deletion.
            changes.send(false)
            throw failure
        }
    }

    fun dismissFeedback() {
        val current = _state.value
        if (current.busy || current.privatePickerAttempt != null) return
        _state.value = current.copy(
            issue = null,
            summary = null,
            exported = false,
            privateDestinationReceived = false,
            privateUiStage = PrivateExportUiStage.IDLE
        )
    }

    private fun action(operation: String, authorizeRepository: Boolean = true, block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true, operation = operation, issue = null, summary = null,
            exported = false, privateDestinationReceived = false)
        work = viewModelScope.launch {
            var holdsGate = false
            try {
                if (authorizeRepository) repository.validateAccess()
                if (operation in GATED_OPERATIONS) { gate.acquire(); holdsGate = true }
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: DataManagementException) {
                _state.value = _state.value.copy(issue = failure.issue)
            } catch (failure: Exception) {
                // The snapshot/archive builders report their size caps as *_LIMIT; the user sees "too large", not a file error.
                val tooLarge = failure.message?.contains("_LIMIT") == true
                _state.value = _state.value.copy(issue = if (tooLarge) DataIssue.TOO_LARGE else DataIssue.FILE)
            } finally {
                if (holdsGate) gate.release()
                _state.value = _state.value.copy(busy = false)
                if (_state.value.issue != null && operation == "export") cancelExport()
            if (_state.value.issue != null && operation.startsWith("private-")) {
                _state.value = _state.value.copy(privateConfirmation = null, privatePickerAttempt = null)
            }
            }
        }
    }

    override fun onCleared() {
        selected?.delete()
        privateExport?.close()
        super.onCleared()
    }
}

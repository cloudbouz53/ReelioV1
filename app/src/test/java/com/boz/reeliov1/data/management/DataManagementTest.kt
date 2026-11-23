package com.boz.reeliov1.data.management

import android.net.Uri
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** View-model behavior over a repository double; the storage itself is covered by the Room tests. */
@OptIn(ExperimentalCoroutinesApi::class)
class DataManagementTest {
    private lateinit var directory: File
    @Before fun setup() { Dispatchers.setMain(StandardTestDispatcher()); directory = kotlin.io.path.createTempDirectory().toFile() }
    @After fun cleanup() { Dispatchers.resetMain(); directory.deleteRecursively() }

    private class FakeRepository : DataManagementRepository {
        var exports = 0; var imports = 0; var resets = 0
        var failure: DataIssue? = null
        var result = DataSummary("complete", imported = 1)
        override suspend fun export(destination: File) { exports++; destination.writeText("archive") }
        override suspend fun importBackup(source: File): DataSummary {
            imports++; failure?.let { throw DataManagementException(it) }; return result
        }
        override suspend fun reset(): DataSummary { resets++; failure?.let { throw DataManagementException(it) }; return result }
    }

    @Test fun importRequiresSelectionAndConfirmationThenRefreshesAndReportsFailure() = runTest {
        val repository = FakeRepository(); val vm = DataManagementViewModel(repository, StandardTestDispatcher())
        vm.selectBackup(directory, "chosen.zip") { it.writeText("backup") }
        advanceUntilIdle()
        assertEquals("chosen.zip", vm.state.value.selectedName)
        assertEquals(0, repository.imports)
        vm.cancelImport()
        assertEquals(0, repository.imports)
        vm.selectBackup(directory, "chosen.zip") { it.writeText("backup") }; advanceUntilIdle()
        val changed = async { vm.dataChanges.first() }
        vm.confirmImport(); vm.confirmImport(); advanceUntilIdle()
        assertEquals(false, changed.await())
        assertEquals(1, repository.imports)
        assertEquals(1, vm.state.value.summary!!.imported)
        assertNull(vm.state.value.selectedName)
        repository.failure = DataIssue.INVALID_BACKUP
        vm.selectBackup(directory, "bad.zip") { it.writeText("bad") }; advanceUntilIdle()
        vm.confirmImport(); advanceUntilIdle()
        assertEquals(DataIssue.INVALID_BACKUP, vm.state.value.issue)
        assertNull(vm.state.value.summary)
    }

    @Test fun resetDisablesDuplicatesAndReportsOnlyConfirmedReplies() = runTest {
        val repository = FakeRepository(); val vm = DataManagementViewModel(repository, StandardTestDispatcher())
        repository.result = DataSummary("partial", pendingMedia = 2)
        var changed = async { vm.dataChanges.first() }
        vm.reset(); vm.reset(); advanceUntilIdle()
        assertTrue(changed.await()); assertEquals(1, repository.resets)
        assertEquals("partial", vm.state.value.summary!!.status)
        repository.failure = DataIssue.CONNECTION
        changed = async { vm.dataChanges.first() }
        vm.reset(); advanceUntilIdle()
        assertEquals(false, changed.await()); assertEquals(DataIssue.CONNECTION, vm.state.value.issue)
        assertNull(vm.state.value.summary)
    }

    @Test fun cancellingAnInFlightExportUnlocksActions() = runTest {
        val controller = object : PrivateExportController {
            override suspend fun prepare(): PrivateExportConfirmation = awaitCancellation()
            override suspend fun confirm() = "attempt"
            override suspend fun cancelConfirmation() = Unit
            override suspend fun receivePickerResult(uri: Uri?) = Unit
            override suspend fun publish(uri: Uri) = PrivateExportUiStage.VERIFIED_COMPLETION
            override fun close() = Unit
        }
        val repository = FakeRepository()
        val vm = DataManagementViewModel(repository, StandardTestDispatcher(testScheduler), privateExport = controller)
        vm.exportPrivate()
        runCurrent()
        assertTrue(vm.state.value.busy)
        vm.cancelExport()
        advanceUntilIdle()
        assertFalse(vm.state.value.busy)
        assertFalse(vm.state.value.exported)
        assertNull(vm.state.value.privateConfirmation)
        vm.reset()
        advanceUntilIdle()
        assertEquals("complete", vm.state.value.summary?.status)
    }
}

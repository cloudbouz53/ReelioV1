package com.boz.reeliov1.data.management

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Containment tests, not archive acceptance. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomDataManagementSafetyTest {
    private lateinit var directory: File
    @Before fun setup() {
        Dispatchers.setMain(StandardTestDispatcher())
        directory = kotlin.io.path.createTempDirectory().toFile()
    }
    @After fun cleanup() { Dispatchers.resetMain(); directory.deleteRecursively() }

    @Test fun missingOwnerBlocksEveryOperationWithoutTouchingFiles() = runTest {
        val repository = RoomDataManagementRepository { throw DataManagementException(DataIssue.AUTH) }
        val source = File(directory, "input.zip").also { it.writeText("private") }
        val destination = File(directory, "output.zip")
        for (operation in listOf<suspend () -> Unit>(
            { repository.export(destination) }, { repository.importBackup(source) }, { repository.reset() }
        )) {
            try { operation(); fail("Unverified operation succeeded") }
            catch (failure: DataManagementException) { assertEquals(DataIssue.AUTH, failure.issue) }
        }
        assertEquals("private", source.readText())
        assertFalse(destination.exists())
    }

    @Test fun unsupportedArchiveAndUnsafeResetNeverReportSuccess() = runTest {
        val repository = RoomDataManagementRepository { }
        val vm = DataManagementViewModel(repository, StandardTestDispatcher(testScheduler))
        vm.selectBackup(directory, "legacy.zip") { it.writeText("unowned") }; advanceUntilIdle()
        vm.confirmImport(); advanceUntilIdle()
        assertEquals(DataIssue.UNAVAILABLE, vm.state.value.issue)
        assertNull(vm.state.value.summary)
        vm.reset(); advanceUntilIdle()
        assertEquals(DataIssue.UNAVAILABLE, vm.state.value.issue)
        assertNull(vm.state.value.summary)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun accountSwitchDuringPickerCopyRejectsSelectionAndRemovesTemporaryFile() = runTest {
        var originalSession = true
        val repository = RoomDataManagementRepository {
            if (!originalSession) throw DataManagementException(DataIssue.AUTH)
        }
        val vm = DataManagementViewModel(repository, StandardTestDispatcher(testScheduler))
        vm.selectBackup(directory, "owner.zip") {
            it.writeText("private")
            originalSession = false
        }
        advanceUntilIdle()
        assertNull(vm.state.value.selectedName)
        assertEquals(DataIssue.AUTH, vm.state.value.issue)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun oldScreenCannotAdoptNewSessionForImportOrReset() = runTest {
        var generation = "original"
        val captured = generation
        val repository = RoomDataManagementRepository {
            if (generation != captured) throw DataManagementException(DataIssue.AUTH)
        }
        val vm = DataManagementViewModel(repository, StandardTestDispatcher(testScheduler))
        vm.selectBackup(directory, "owned.zip") { it.writeText("data") }; advanceUntilIdle()
        generation = "new-session"
        vm.confirmImport(); advanceUntilIdle()
        assertEquals(DataIssue.AUTH, vm.state.value.issue)
        assertNull(vm.state.value.summary)
        vm.reset(); advanceUntilIdle()
        assertEquals(DataIssue.AUTH, vm.state.value.issue)
        assertNull(vm.state.value.summary)
    }
}

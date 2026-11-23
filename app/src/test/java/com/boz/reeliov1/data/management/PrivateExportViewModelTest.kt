package com.boz.reeliov1.data.management

import android.net.Uri
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrivateExportViewModelTest {
    private lateinit var directory: File
    @Before fun setup() { Dispatchers.setMain(StandardTestDispatcher()); directory = kotlin.io.path.createTempDirectory().toFile() }
    @After fun cleanup() { Dispatchers.resetMain(); directory.deleteRecursively() }

    private class FakeController : PrivateExportController {
        var preparations = 0; var confirmations = 0; var cancellations = 0; var results = 0; var closed = 0
        override suspend fun prepare() = PrivateExportConfirmation("A", "reelio-room-portable").also { preparations++ }
        override suspend fun confirm() = "attempt".also { confirmations++ }
        override suspend fun cancelConfirmation() { cancellations++ }
        override suspend fun receivePickerResult(uri: Uri?) { results++ }
        override suspend fun publish(uri: Uri) = PrivateExportUiStage.VERIFIED_COMPLETION
        override fun close() { closed++ }
    }

    @Test fun confirmationCarriesTheNumberOfVideosNotIncluded() = runTest {
        val controller = object : PrivateExportController by FakeController() {
            override suspend fun prepare() = PrivateExportConfirmation("A", "reelio-room-portable", mediaNotIncluded = 2)
        }
        val vm = DataManagementViewModel(RoomDataManagementRepository { }, StandardTestDispatcher(testScheduler), privateExport = controller)
        vm.exportPrivate(); advanceUntilIdle()
        assertEquals(2, vm.state.value.privateConfirmation?.mediaNotIncluded)
    }

    @Test fun privateRouteRequiresConfirmationBeforeAnyDestinationIsOpened() = runTest {
        val controller = FakeController()
        val vm = DataManagementViewModel(RoomDataManagementRepository { }, StandardTestDispatcher(testScheduler), privateExport = controller)
        vm.exportPrivate(); advanceUntilIdle()
        assertEquals(1, controller.preparations)
        assertNotNull(vm.state.value.privateConfirmation)
        assertEquals(PrivateExportUiStage.CONFIRMATION_PENDING, vm.state.value.privateUiStage)
        var launches = 0
        vm.confirmPrivateExport { launches++ }; advanceUntilIdle()
        assertEquals(1, launches)
        assertEquals(1, controller.confirmations)
        assertEquals("attempt", vm.state.value.privatePickerAttempt)
        assertEquals(PrivateExportUiStage.DESTINATION_CHOOSING, vm.state.value.privateUiStage)
        vm.privatePickerResult(null); advanceUntilIdle()
        assertEquals(1, controller.results)
        assertNull(vm.state.value.privatePickerAttempt)
        assertFalse(vm.state.value.exported)
        assertEquals(PrivateExportUiStage.CANCELLED, vm.state.value.privateUiStage)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun cancelConfirmationDoesNotLaunchOrReceivePicker() = runTest {
        val controller = FakeController()
        val vm = DataManagementViewModel(RoomDataManagementRepository { }, StandardTestDispatcher(testScheduler), privateExport = controller)
        vm.exportPrivate(); advanceUntilIdle()
        vm.cancelPrivateConfirmation(); advanceUntilIdle()
        assertEquals(1, controller.cancellations)
        assertEquals(0, controller.confirmations)
        assertNull(vm.state.value.privateConfirmation)
        assertNull(vm.state.value.privatePickerAttempt)
        assertEquals(PrivateExportUiStage.CANCELLED, vm.state.value.privateUiStage)
    }

}

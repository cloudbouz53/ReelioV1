package com.boz.reeliov1.data.management

import android.net.Uri
import com.boz.reeliov1.data.local.RoomFeatureGates
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Stage7DProductionIntegrationTest {
    private lateinit var directory: File

    @Before
    fun setup() {
        Dispatchers.setMain(StandardTestDispatcher())
        directory = kotlin.io.path.createTempDirectory().toFile()
    }

    @After
    fun cleanup() {
        Dispatchers.resetMain()
        directory.deleteRecursively()
    }

    @Test
    fun dataManagementGatesAreEnabledKillSwitches() {
        // Enabled for every variant (approved 2026-11-22); the flags stay as one-line kill switches.
        assertTrue("EXPORT_ENABLED", RoomFeatureGates.EXPORT_ENABLED)
        assertTrue("IMPORT_ENABLED", RoomFeatureGates.IMPORT_ENABLED)
        assertTrue("RESET_ENABLED", RoomFeatureGates.RESET_ENABLED)
    }

    @Test
    fun uiStagesRepresentAllFailureAndUncertaintyStates() = runTest {
        class LifecycleController : PrivateExportController {
            override suspend fun prepare() = PrivateExportConfirmation("owner-123", "reelio-room-portable")
            override suspend fun confirm(): String = "attempt-xyz"
            override suspend fun cancelConfirmation() {}
            override suspend fun receivePickerResult(uri: Uri?) {}
            override suspend fun publish(uri: Uri) = PrivateExportUiStage.VERIFIED_COMPLETION
            override fun close() {}
        }

        val controller = LifecycleController()
        val repo = RoomDataManagementRepository { }
        val vm = DataManagementViewModel(repository = repo, io = StandardTestDispatcher(testScheduler), privateExport = controller)

        assertEquals(PrivateExportUiStage.IDLE, vm.state.value.privateUiStage)

        vm.exportPrivate()
        advanceUntilIdle()
        assertEquals(PrivateExportUiStage.CONFIRMATION_PENDING, vm.state.value.privateUiStage)
        assertNotNull(vm.state.value.privateConfirmation)

        vm.confirmPrivateExport { /* launch picker */ }
        advanceUntilIdle()
        assertEquals(PrivateExportUiStage.DESTINATION_CHOOSING, vm.state.value.privateUiStage)
        assertEquals("attempt-xyz", vm.state.value.privatePickerAttempt)

        // Null uri -> CANCELLED
        vm.privatePickerResult(null)
        advanceUntilIdle()
        assertEquals(PrivateExportUiStage.CANCELLED, vm.state.value.privateUiStage)
        assertNull(vm.state.value.privatePickerAttempt)
        assertFalse(vm.state.value.privateDestinationReceived)

        // Ensure all UI stages exist in enum
        val allStages = PrivateExportUiStage.values().map { it.name }
        assertTrue(allStages.contains("OUTPUT_UNCERTAIN"))
        assertTrue(allStages.contains("PROVIDER_FAILED"))
        assertTrue(allStages.contains("AUTHORIZATION_REVOKED"))
        assertTrue(allStages.contains("VERIFIED_COMPLETION"))
    }
}

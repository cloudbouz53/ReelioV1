package com.boz.reeliov1.data.management

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrivateExportPublishTest {
    @Before fun setup() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun cleanup() = Dispatchers.resetMain()

    private val state = ExportPublicationState.DESTINATION_RECEIVED

    @Test fun everyOutcomeMapsToAUserFacingStage() {
        assertEquals(PrivateExportUiStage.VERIFIED_COMPLETION,
            PublicationOutcome.Success("d", 1, 1, "h").toUiStage())
        assertEquals(PrivateExportUiStage.CANCELLED, PublicationOutcome.Cancelled(state, 0).toUiStage())
        assertEquals(PrivateExportUiStage.AUTHORIZATION_REVOKED,
            PublicationOutcome.AuthorizationRevoked(state, 0, "revoked").toUiStage())
        // Destination deleted after a failed write: honest plain failure.
        assertEquals(PrivateExportUiStage.PROVIDER_FAILED,
            PublicationOutcome.ProviderFailure(state, 0, RuntimeException(), true, true).toUiStage())
        // Partial output could not be removed: must say the output is uncertain.
        assertEquals(PrivateExportUiStage.OUTPUT_UNCERTAIN,
            PublicationOutcome.ProviderFailure(state, 5, RuntimeException(), true, false).toUiStage())
        assertEquals(PrivateExportUiStage.PROVIDER_FAILED,
            PublicationOutcome.ReadbackFailed(state, 5, 4, "x", "len", true, true).toUiStage())
        assertEquals(PrivateExportUiStage.OUTPUT_UNCERTAIN,
            PublicationOutcome.ReadbackFailed(state, 5, 4, "x", "len", true, false).toUiStage())
    }

    private class StagedController(private val stage: PrivateExportUiStage) : PrivateExportController {
        var published = 0
        override suspend fun prepare() = PrivateExportConfirmation("A", "reelio-room-portable")
        override suspend fun confirm() = "attempt"
        override suspend fun cancelConfirmation() = Unit
        override suspend fun receivePickerResult(uri: Uri?) = Unit
        override suspend fun publish(uri: Uri): PrivateExportUiStage { published++; return stage }
        override fun close() = Unit
    }

    private fun fakeUri(): Uri = android.net.TestUri.create()

    private suspend fun kotlinx.coroutines.test.TestScope.run(stage: PrivateExportUiStage): Pair<DataManagementViewModel, StagedController> {
        val controller = StagedController(stage)
        val vm = DataManagementViewModel(RoomDataManagementRepository(ManagementGates(true, true, true)) { },
            StandardTestDispatcher(testScheduler), privateExport = controller, gate = DataOperationGate { false })
        vm.privatePickerResult(fakeUri()); advanceUntilIdle()
        return vm to controller
    }

    @Test fun receivedDestinationIsPublishedAndSuccessIsReported() = runTest {
        val (vm, controller) = run(PrivateExportUiStage.VERIFIED_COMPLETION)
        assertEquals(1, controller.published)
        assertEquals(PrivateExportUiStage.VERIFIED_COMPLETION, vm.state.value.privateUiStage)
        assertTrue(vm.state.value.exported)
    }

    @Test fun failedPublicationIsNotReportedAsExported() = runTest {
        for (stage in listOf(PrivateExportUiStage.PROVIDER_FAILED, PrivateExportUiStage.AUTHORIZATION_REVOKED,
            PrivateExportUiStage.OUTPUT_UNCERTAIN, PrivateExportUiStage.CANCELLED)) {
            val (vm, _) = run(stage)
            assertEquals(stage, vm.state.value.privateUiStage)
            assertFalse(vm.state.value.exported)
        }
    }

    @Test fun cancelledPickerNeverPublishes() = runTest {
        val controller = StagedController(PrivateExportUiStage.VERIFIED_COMPLETION)
        val vm = DataManagementViewModel(RoomDataManagementRepository(ManagementGates(true, true, true)) { },
            StandardTestDispatcher(testScheduler), privateExport = controller, gate = DataOperationGate { false })
        vm.privatePickerResult(null); advanceUntilIdle()
        assertEquals(0, controller.published)
        assertEquals(PrivateExportUiStage.CANCELLED, vm.state.value.privateUiStage)
    }

    @Test fun oversizeLibraryIsReportedAsTooLargeNotAsAFileError() = runTest {
        val controller = object : PrivateExportController {
            override suspend fun prepare(): PrivateExportConfirmation = throw IllegalStateException("SNAPSHOT_CONTENT_LIMIT")
            override suspend fun confirm() = "a"
            override suspend fun cancelConfirmation() = Unit
            override suspend fun receivePickerResult(uri: Uri?) = Unit
            override suspend fun publish(uri: Uri) = PrivateExportUiStage.VERIFIED_COMPLETION
            override fun close() = Unit
        }
        val vm = DataManagementViewModel(RoomDataManagementRepository(ManagementGates(true, true, true)) { },
            StandardTestDispatcher(testScheduler), privateExport = controller, gate = DataOperationGate { false })
        vm.exportPrivate(); advanceUntilIdle()
        assertEquals(DataIssue.TOO_LARGE, vm.state.value.issue)
    }
}

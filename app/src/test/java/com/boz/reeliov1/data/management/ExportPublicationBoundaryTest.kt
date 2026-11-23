package com.boz.reeliov1.data.management

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Room never publishes through the plain repository capability; only the guarded private exporter may. */
@OptIn(ExperimentalCoroutinesApi::class)
class ExportPublicationBoundaryTest {
    private lateinit var directory: File
    @Before fun setup() {
        Dispatchers.setMain(StandardTestDispatcher())
        directory = kotlin.io.path.createTempDirectory().toFile()
    }
    @After fun cleanup() { Dispatchers.resetMain(); directory.deleteRecursively() }

    @Test fun verifiedRoomPublicationCapabilityAlwaysRejects() = runTest {
        val repository = RoomDataManagementRepository(ManagementGates(false, false, false)) { }
        try { repository.validatePublication(); fail("ROOM publication enabled") }
        catch (failure: DataManagementException) { assertEquals(DataIssue.UNAVAILABLE, failure.issue) }
    }

}

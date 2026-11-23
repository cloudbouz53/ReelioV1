package com.boz.reeliov1.data.management

import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class RoomDataManagementGatesTest {
    private val off = ManagementGates(export = false, import = false, reset = false)

    private suspend fun issueOf(block: suspend () -> Unit): DataIssue = try {
        block(); fail("expected failure"); error("unreachable")
    } catch (failure: DataManagementException) { failure.issue }

    @Test fun gatedOffOperationsSurfaceUnavailableNotBusy() = runTest {
        val repository = RoomDataManagementRepository(gates = off, authorize = { })
        val file = File("unused.zip")
        assertEquals(DataIssue.UNAVAILABLE, issueOf { repository.export(file) })
        assertEquals(DataIssue.UNAVAILABLE, issueOf { repository.validatePublication() })
        assertEquals(DataIssue.UNAVAILABLE, issueOf { repository.importBackup(file) })
        assertEquals(DataIssue.UNAVAILABLE, issueOf { repository.reset() })
    }

    @Test fun missingOwnerStillReportsAuthBeforeAvailability() = runTest {
        val repository = RoomDataManagementRepository(gates = off,
            authorize = { throw DataManagementException(DataIssue.AUTH) })
        assertEquals(DataIssue.AUTH, issueOf { repository.reset() })
    }
}

package com.boz.reeliov1.data.management

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DataOperationGateTest {
    @Test fun idleOperationStartsWithoutBusyError() {
        val gate = DataOperationGate { false }
        var ran = false
        gate.run { ran = true }
        assertTrue(ran)
        assertFalse(gate.isHeld)
    }

    @Test fun secondOperationDuringRunningOneGetsBusy() {
        val gate = DataOperationGate { false }
        gate.run {
            try {
                gate.run { fail("nested operation must not run") }
                fail("expected BUSY")
            } catch (failure: DataManagementException) {
                assertEquals(DataIssue.BUSY, failure.issue)
            }
        }
        assertFalse(gate.isHeld)
    }

    @Test fun activeProcessingJobGetsBusyAndReleasesNothing() {
        val gate = DataOperationGate { true }
        try {
            gate.run { fail("must not run while processing") }
            fail("expected BUSY")
        } catch (failure: DataManagementException) {
            assertEquals(DataIssue.BUSY, failure.issue)
        }
        assertFalse(gate.isHeld)
    }

    @Test fun lockReleasedAfterFailure() {
        val gate = DataOperationGate { false }
        try { gate.run { throw DataManagementException(DataIssue.FILE) } } catch (_: DataManagementException) {}
        assertFalse(gate.isHeld)
        gate.run { }
    }
}

package com.boz.reeliov1.data.management

import com.boz.reeliov1.data.local.FirebaseLibraryRouter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RoomClearDelegationTest {
    private val on = ManagementGates(export = true, import = true, reset = true)

    @Test fun resetRunsClearOnlyAfterAuthorization() = runTest {
        val calls = mutableListOf<String>()
        val repository = RoomDataManagementRepository(on, clear = { calls += "clear"; DataSummary("complete", deletedReels = 3) }) {
            calls += "authorize"
        }
        val summary = repository.reset()
        assertEquals(listOf("authorize", "clear"), calls)
        assertEquals(3, summary.deletedReels)
    }

    @Test fun resetWithoutOwnerNeverClears() = runTest {
        var cleared = false
        val repository = RoomDataManagementRepository(on, clear = { cleared = true; DataSummary("complete") }) {
            throw DataManagementException(DataIssue.AUTH)
        }
        try { repository.reset(); fail() } catch (failure: DataManagementException) { assertEquals(DataIssue.AUTH, failure.issue) }
        assertTrue(!cleared)
    }

    @Test fun gatedOffResetNeverClears() = runTest {
        var cleared = false
        val repository = RoomDataManagementRepository(ManagementGates(true, true, false),
            clear = { cleared = true; DataSummary("complete") }) { }
        try { repository.reset(); fail() } catch (failure: DataManagementException) { assertEquals(DataIssue.UNAVAILABLE, failure.issue) }
        assertTrue(!cleared)
    }

    @Test fun leftoverItemsAreReportedAsPartialSoUserCanClearAgain() {
        val done = DataManagementModeRouting.clearSummary(FirebaseLibraryRouter.ClearOutcome(5, 2, 0))
        assertEquals("complete", done.status); assertEquals(5, done.deletedReels)
        val partial = DataManagementModeRouting.clearSummary(FirebaseLibraryRouter.ClearOutcome(200, 0, 7))
        assertEquals("partial", partial.status); assertEquals(7, partial.failed)
    }
}

class ClearConfirmationWordTest {
    @Test fun matchingIsTrimmedAndCaseInsensitiveButNeverEmpty() {
        assertTrue(com.boz.reeliov1.ui.dialogs.clearConfirmationMatches(" clear ", "CLEAR"))
        assertTrue(com.boz.reeliov1.ui.dialogs.clearConfirmationMatches("مسح", "مسح"))
        assertTrue(!com.boz.reeliov1.ui.dialogs.clearConfirmationMatches("clea", "CLEAR"))
        assertTrue(!com.boz.reeliov1.ui.dialogs.clearConfirmationMatches("", ""))
    }
}

package com.boz.reeliov1.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T03 classification matrix. The important property is negative: nothing except an explicit typed
 * integrity failure may retire an operation, and no transport status may do so on its own.
 */
class SyncFailurePolicyTest {

    @Test
    fun `only a typed integrity failure is terminal`() {
        val decision = SyncFailurePolicy.classifyReceiptFailure(ReceiptIntegrityFailure("RECEIPT_PAYLOAD_MISMATCH"))
        assertTrue(decision is SyncFailurePolicy.Decision.Terminal)
        assertEquals("RECEIPT_PAYLOAD_MISMATCH", (decision as SyncFailurePolicy.Decision.Terminal).code)
    }

    @Test
    fun `stale claim and stale session stop the attempt without changing work`() {
        assertTrue(SyncFailurePolicy.classifyReceiptFailure(StaleAttemptFailure("STALE_CLAIM")) is SyncFailurePolicy.Decision.StopAttempt)
        assertTrue(SyncFailurePolicy.classifyReceiptFailure(SessionFencedFailure("STALE_SESSION")) is SyncFailurePolicy.Decision.StopAttempt)
        assertTrue(SyncFailurePolicy.classifyReceiptFailure(SessionFencedFailure("RESET_FENCED")) is SyncFailurePolicy.Decision.StopAttempt)
    }

    @Test
    fun `arbitrary local exceptions are retryable, never integrity evidence`() {
        // An untyped IllegalStateException or unknown runtime failure does not prove the request was
        // bad; the server may already have accepted it.
        assertTrue(SyncFailurePolicy.classifyReceiptFailure(IllegalStateException("WAL_NOT_AVAILABLE")) is SyncFailurePolicy.Decision.Retry)
        assertTrue(SyncFailurePolicy.classifyReceiptFailure(RuntimeException("OBJECT_REFERENCE_UNDURABLE")) is SyncFailurePolicy.Decision.Retry)
        assertTrue(SyncFailurePolicy.classifyReceiptFailure(IllegalArgumentException("unexpected")) is SyncFailurePolicy.Decision.Retry)
    }

    @Test
    fun `aborted and ambiguous preconditions are retryable`() {
        for (code in listOf("ABORTED", "FAILED_PRECONDITION", "UNAVAILABLE", "DEADLINE_EXCEEDED", "RESOURCE_EXHAUSTED", "SOME_FUTURE_CODE")) {
            val refusal = SyncFailurePolicy.transportRefusal(code)
            assertFalse("$code must not retire user work", refusal.terminal)
            assertFalse("$code must not demand re-authentication", refusal.auth)
            assertEquals(code, refusal.code)
        }
    }

    @Test
    fun `authentication failures retain the work for explicit session resumption`() {
        for (code in listOf("PERMISSION_DENIED", "UNAUTHENTICATED")) {
            val refusal = SyncFailurePolicy.transportRefusal(code)
            assertTrue(refusal.auth)
            assertFalse(refusal.terminal)
            assertEquals("AUTH_REQUIRED", refusal.code)
        }
    }

    @Test
    fun `explicit protocol violations are terminal`() {
        for (code in listOf("INVALID_ENVELOPE", "OPERATION_ID_REUSED")) {
            val refusal = SyncFailurePolicy.transportRefusal(code)
            assertTrue("$code is never valid by retrying", refusal.terminal)
            assertFalse(refusal.auth)
        }
    }
}

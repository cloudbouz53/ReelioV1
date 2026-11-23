package com.boz.reeliov1.data.startup

import com.boz.reeliov1.data.local.FirebaseOperation
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The periodic loop used to sleep a fixed fifteen minutes, so a short retry deadline stored on an
 * outbox row was never honoured: a membership held behind an absent parent only moved after the next
 * interval, or after the user happened to trigger another kick.
 *
 * [nextCloudSyncDelayMs] is the pure wake calculation: the worker waits for a kick, the next
 * actionable outbox deadline, or the maximum interval — whichever comes first.
 */
class CloudSyncRetryScheduleTest {
    private val now = 1_000_000L

    private fun operation(
        operationId: String,
        state: String,
        nextAttemptMs: Long = 0,
        leaseUntilMs: Long = 0
    ) = FirebaseOperation(
        uid = "owner-1",
        operationId = operationId,
        kind = "memberships",
        id = "reel-1",
        envelope = """{"operationId":"$operationId"}""",
        draftVersion = 1,
        state = state,
        nextAttemptMs = nextAttemptMs,
        leaseUntilMs = leaseUntilMs
    )

    @Test fun noActionableRowsWaitTheMaximumInterval() {
        assertEquals(900_000L, nextCloudSyncDelayMs(emptyList<FirebaseOperation>(), now))
        assertEquals(900_000L, nextCloudSyncDelayMs(listOf(operation("a", "ACKED")), now))
    }

    @Test fun aRetryDueInTwoSecondsWakesInTwoSeconds() {
        assertEquals(2_000L, nextCloudSyncDelayMs(listOf(operation("a", "RETRY", nextAttemptMs = now + 2_000)), now))
    }

    @Test fun anAlreadyDueRetryClampsToTheMinimumDelay() {
        assertEquals(1_000L, nextCloudSyncDelayMs(listOf(operation("a", "READY", nextAttemptMs = 0)), now))
    }

    @Test fun aClaimedLeaseSixtySecondsOutWaitsSixtySeconds() {
        assertEquals(60_000L, nextCloudSyncDelayMs(listOf(operation("a", "CLAIMED", leaseUntilMs = now + 60_000)), now))
    }

    @Test fun theEarliestActionableDeadlineWins() {
        val operations = listOf(
            operation("later", "RETRY", nextAttemptMs = now + 30_000),
            operation("sooner", "READY", nextAttemptMs = now + 5_000),
            operation("claimed", "CLAIMED", leaseUntilMs = now + 120_000),
        )
        assertEquals(5_000L, nextCloudSyncDelayMs(operations, now))
    }

    @Test fun terminalAndAuthRowsDoNotSpin() {
        val operations = listOf(
            operation("auth", "AUTH_REQUIRED", nextAttemptMs = now + 1),
            operation("conflict", "CONFLICT", nextAttemptMs = now + 1),
            operation("rejected", "REJECTED", nextAttemptMs = now + 1),
            operation("acked", "ACKED", nextAttemptMs = now + 1),
            operation("resolved", "RESOLVED", nextAttemptMs = now + 1),
        )
        assertEquals(900_000L, nextCloudSyncDelayMs(operations, now))
    }

    @Test fun extremeDeadlinesClampSafely() {
        assertEquals(1_000L, nextCloudSyncDelayMs(listOf(operation("a", "RETRY", nextAttemptMs = Long.MIN_VALUE)), now))
        assertEquals(
            900_000L,
            nextCloudSyncDelayMs(listOf(operation("a", "RETRY", nextAttemptMs = Long.MAX_VALUE)), now)
        )
        assertEquals(900_000L, nextCloudSyncDelayMs(listOf(operation("a", "CLAIMED", leaseUntilMs = Long.MAX_VALUE)), now))
    }
}
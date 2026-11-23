package com.boz.reeliov1.data.auth

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The coordinator is driven only by hand-written fake request functions and virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class GoogleSignInCoordinatorTest {

    private class Fixture(scope: TestScope, interactive: Boolean = true) {
        val outcomes = mutableListOf<GoogleSignIn.Result>()
        var invocations = 0
        var cancelObserved = false
        val coordinator = GoogleSignInCoordinator(scope.backgroundScope).also {
            it.onHostInteractive(interactive)
        }

        /** A request that never completes and records that the system session would be closed. */
        val neverCompletes: suspend () -> GoogleSignIn.Result = {
            invocations++
            try {
                CompletableDeferred<GoogleSignIn.Result>().await()
            } finally {
                cancelObserved = true
            }
        }

        fun returning(result: GoogleSignIn.Result): suspend () -> GoogleSignIn.Result = {
            invocations++
            result
        }

        fun throwing(error: Throwable): suspend () -> GoogleSignIn.Result = {
            invocations++
            throw error
        }

        fun start(request: suspend () -> GoogleSignIn.Result): Boolean =
            coordinator.start(request) { outcomes += it }
    }

    private suspend fun TestScope.elapse(duration: kotlin.time.Duration) {
        advanceTimeBy(duration)
        runCurrent()
    }

    private val unavailable = GoogleSignIn.Result.Failure(GoogleSignIn.Code.UNAVAILABLE)

    @Test
    fun `a never-completing request recovers to unavailable and is cancelled`() = runTest {
        val f = Fixture(this)
        assertTrue(f.start(f.neverCompletes))
        elapse(LAUNCH_DEADLINE)
        assertEquals(listOf<GoogleSignIn.Result>(unavailable), f.outcomes)
        assertTrue(f.cancelObserved)
    }

    @Test
    fun `a token is passed through`() = runTest {
        val f = Fixture(this)
        f.start(f.returning(GoogleSignIn.Result.Token("synthetic-token")))
        runCurrent()
        assertEquals(listOf<GoogleSignIn.Result>(GoogleSignIn.Result.Token("synthetic-token")), f.outcomes)
    }

    @Test
    fun `a cancellation after a cover is silent`() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<GoogleSignIn.Result>()
        f.start { release.await() }
        runCurrent()
        f.coordinator.onHostInteractive(false)
        elapse(LAUNCH_DEADLINE * 3)
        f.coordinator.onHostInteractive(true)
        release.complete(GoogleSignIn.Result.Cancelled)
        runCurrent()
        assertEquals(listOf<GoogleSignIn.Result>(GoogleSignIn.Result.Cancelled), f.outcomes)
    }

    @Test
    fun `a cancellation without any cover is unavailable`() = runTest {
        val f = Fixture(this)
        f.start(f.returning(GoogleSignIn.Result.Cancelled))
        runCurrent()
        assertEquals(listOf<GoogleSignIn.Result>(unavailable), f.outcomes)
    }

    @Test
    fun `existing codes are kept for the other outcomes`() = runTest {
        val noAccount = GoogleSignIn.Result.Failure(GoogleSignIn.Code.NO_ACCOUNT)
        val notConfigured = GoogleSignIn.Result.Failure(GoogleSignIn.Code.NOT_CONFIGURED)
        val f = Fixture(this)
        f.start(f.returning(noAccount)); runCurrent()
        f.start(f.returning(notConfigured)); runCurrent()
        f.start(f.returning(unavailable)); runCurrent()
        assertEquals(listOf<GoogleSignIn.Result>(noAccount, notConfigured, unavailable), f.outcomes)
    }

    @Test
    fun `an unexpected exception from the request is unavailable and not rethrown`() = runTest {
        val f = Fixture(this)
        f.start(f.throwing(IllegalStateException("provider detail that must not reach the screen")))
        runCurrent()
        assertEquals(listOf<GoogleSignIn.Result>(unavailable), f.outcomes)
    }

    @Test
    fun `there is no automatic retry`() = runTest {
        val f = Fixture(this)
        f.start(f.neverCompletes)
        elapse(LAUNCH_DEADLINE * 10)
        assertEquals(1, f.invocations)
        assertEquals(1, f.outcomes.size)
    }

    @Test
    fun `a second start while one is in flight is refused`() = runTest {
        val f = Fixture(this)
        assertTrue(f.start(f.neverCompletes))
        assertFalse(f.start(f.returning(GoogleSignIn.Result.Token("other"))))
        runCurrent()
        assertEquals(1, f.invocations)
        assertTrue(f.outcomes.isEmpty())
    }

    @Test
    fun `starting again after an outcome is allowed`() = runTest {
        val f = Fixture(this)
        f.start(f.returning(unavailable)); runCurrent()
        assertTrue(f.start(f.returning(unavailable)))
    }

    @Test
    fun `a stale attempt cannot affect a newer one`() = runTest {
        val f = Fixture(this)
        val firstRelease = CompletableDeferred<GoogleSignIn.Result>()
        f.start { firstRelease.await() }
        elapse(LAUNCH_DEADLINE)            // first attempt stalls
        assertEquals(1, f.outcomes.size)
        elapse(10.seconds)
        val secondRelease = CompletableDeferred<GoogleSignIn.Result>()
        f.start { secondRelease.await() }
        runCurrent()
        firstRelease.complete(GoogleSignIn.Result.Token("late-token-from-first"))
        elapse(LAUNCH_DEADLINE - 1.seconds)  // first attempt's old deadline can no longer matter
        assertEquals(1, f.outcomes.size)
        secondRelease.complete(GoogleSignIn.Result.Token("second"))
        runCurrent()
        assertEquals(GoogleSignIn.Result.Token("second"), f.outcomes.last())
        assertEquals(2, f.outcomes.size)
    }

    @Test
    fun `the new attempt gets its own full deadline`() = runTest {
        val f = Fixture(this)
        f.start(f.neverCompletes)
        elapse(LAUNCH_DEADLINE)
        elapse(20.seconds)
        f.start(f.neverCompletes)
        elapse(LAUNCH_DEADLINE - 1.seconds)
        assertEquals(1, f.outcomes.size)
        elapse(1.seconds)
        assertEquals(2, f.outcomes.size)
    }

    @Test
    fun `a request started while the host is covered never stalls`() = runTest {
        val f = Fixture(this, interactive = false)
        f.start(f.neverCompletes)
        elapse(LAUNCH_DEADLINE * 10)
        assertTrue(f.outcomes.isEmpty())
    }
}

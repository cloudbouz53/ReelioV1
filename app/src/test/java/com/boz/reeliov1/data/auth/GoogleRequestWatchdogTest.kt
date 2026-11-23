package com.boz.reeliov1.data.auth

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Virtual-time tests of the lifecycle-aware stall detector. No Android, no mocking library. */
@OptIn(ExperimentalCoroutinesApi::class)
class GoogleRequestWatchdogTest {

    private class Harness(scope: TestScope, interactive: Boolean = true) {
        var stalls = 0
        val watchdog = GoogleRequestWatchdog(
            scope = scope.backgroundScope,
            initialInteractive = interactive,
            onStall = { stalls++ }
        )
    }

    private suspend fun TestScope.elapse(duration: kotlin.time.Duration) {
        advanceTimeBy(duration)
        runCurrent()
    }

    @Test
    fun `constants match the approved design`() {
        assertEquals(30.seconds, LAUNCH_DEADLINE)
        assertEquals(5.seconds, RETURN_GRACE)
    }

    @Test
    fun `launch deadline fires only after the deadline of continuous interactivity`() = runTest {
        val h = Harness(this)
        elapse(LAUNCH_DEADLINE - 1.milliseconds)
        assertEquals(0, h.stalls)
        elapse(1.milliseconds)
        assertEquals(1, h.stalls)
    }

    @Test
    fun `becoming non-interactive cancels the launch deadline for good`() = runTest {
        val h = Harness(this)
        elapse(20.seconds)
        h.watchdog.onHostInteractive(false)
        elapse(LAUNCH_DEADLINE * 10)
        assertEquals(0, h.stalls)
        assertTrue(h.watchdog.sawCover)
    }

    @Test
    fun `staying covered for ten times every deadline never stalls`() = runTest {
        val h = Harness(this, interactive = false)
        elapse((LAUNCH_DEADLINE + RETURN_GRACE) * 10)
        assertEquals(0, h.stalls)
    }

    @Test
    fun `return grace starts on regaining interactivity and replaces the launch deadline`() = runTest {
        val h = Harness(this)
        elapse(10.seconds)
        h.watchdog.onHostInteractive(false)
        elapse(60.seconds)
        h.watchdog.onHostInteractive(true)
        elapse(RETURN_GRACE - 1.milliseconds)
        assertEquals(0, h.stalls)
        elapse(1.milliseconds)
        assertEquals(1, h.stalls)
    }

    @Test
    fun `a new cover cancels the return grace and restarts protection from scratch`() = runTest {
        val h = Harness(this, interactive = false)
        h.watchdog.onHostInteractive(true)
        elapse(RETURN_GRACE - 1.seconds)
        h.watchdog.onHostInteractive(false)
        elapse(LAUNCH_DEADLINE * 10)
        assertEquals(0, h.stalls)
        h.watchdog.onHostInteractive(true)
        elapse(RETURN_GRACE - 1.milliseconds)
        assertEquals(0, h.stalls)
        elapse(1.milliseconds)
        assertEquals(1, h.stalls)
    }

    @Test
    fun `a result in the awaiting state ends the machine without a stall`() = runTest {
        val h = Harness(this)
        elapse(10.seconds)
        h.watchdog.finish()
        elapse(LAUNCH_DEADLINE * 10)
        assertEquals(0, h.stalls)
    }

    @Test
    fun `a result during the return grace ends the machine without a stall`() = runTest {
        val h = Harness(this, interactive = false)
        h.watchdog.onHostInteractive(true)
        elapse(2.seconds)
        h.watchdog.finish()
        elapse(RETURN_GRACE * 10)
        assertEquals(0, h.stalls)
    }

    @Test
    fun `a result while covered ends the machine and later interactivity starts nothing`() = runTest {
        val h = Harness(this, interactive = false)
        h.watchdog.finish()
        h.watchdog.onHostInteractive(true)
        elapse(LAUNCH_DEADLINE * 10)
        assertEquals(0, h.stalls)
    }

    @Test
    fun `a stall fires exactly once`() = runTest {
        val h = Harness(this)
        elapse(LAUNCH_DEADLINE * 10)
        h.watchdog.onHostInteractive(false)
        h.watchdog.onHostInteractive(true)
        elapse(RETURN_GRACE * 10)
        h.watchdog.finish()
        assertEquals(1, h.stalls)
    }

    @Test
    fun `a cover is not recorded when the host never lost interactivity`() = runTest {
        val h = Harness(this)
        elapse(5.seconds)
        assertFalse(h.watchdog.sawCover)
    }
}

package com.boz.reeliov1.testutil

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle

/**
 * Deterministic readiness wait helper for unit tests.
 *
 * Periodically interleaves draining the virtual test scheduler (`advanceUntilIdle()`)
 * with real-time yielding (`Thread.sleep(...)`), checking the given state predicate
 * until it becomes true or a hard timeout expires.
 */
fun TestScope.waitUntil(
    timeoutMs: Long = 5000L,
    pollIntervalMs: Long = 5L,
    message: String = "State predicate condition not met within timeout",
    predicate: () -> Boolean
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        advanceUntilIdle()
        if (predicate()) return
        Thread.sleep(pollIntervalMs)
    }
    advanceUntilIdle()
    if (!predicate()) {
        throw AssertionError("Timed out waiting after ${timeoutMs}ms: $message")
    }
}

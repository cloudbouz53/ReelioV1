package com.boz.platformdetector.extraction.youtube

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One entry per extractor, four-hour TTL, no persistence. Loader is single-flight and cancellable. */
internal class VisitorDataCache(
    private val ttlMs: Long = 4 * 60 * 60 * 1_000L,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    internal class Lease(val value: String, val generation: Long, val hit: Boolean) {
        override fun toString(): String = "VisitorLease(<redacted>, hit=$hit)"
    }
    private val mutex = Mutex()
    private var value: String? = null
    private var expiresAt = 0L
    private var generation = 0L

    init { require(ttlMs > 0) }

    suspend fun get(load: suspend () -> String): Lease = mutex.withLock {
        val cached = value
        if (cached != null && now() < expiresAt) return@withLock Lease(cached, generation, true)
        val fresh = load()
        require(fresh.length in 1..4096 && fresh.none { it == '\r' || it == '\n' })
        value = fresh
        generation++
        expiresAt = now() + ttlMs
        Lease(fresh, generation, false)
    }

    /** A delayed failure cannot evict a newer refresh installed by another extraction. */
    suspend fun invalidate(lease: Lease) = mutex.withLock {
        if (generation == lease.generation) {
            value = null
            expiresAt = 0
        }
    }
}

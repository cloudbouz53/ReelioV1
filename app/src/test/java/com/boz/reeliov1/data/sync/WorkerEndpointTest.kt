package com.boz.reeliov1.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Worker origin is the only cloud address an APK carries, so the validator is the single place
 * where a half-configured or downgradeable build is refused. Each case names the failure code the UI
 * shows, because "sync is off" without a reason is indistinguishable from a bug.
 */
class WorkerEndpointTest {

    @Test
    fun `absent configuration is reported as unconfigured, not invalid`() {
        assertEquals(WorkerEndpoint.Unavailable("WORKER_NOT_CONFIGURED"), WorkerEndpoint.resolve(null, debug = false))
        assertEquals(WorkerEndpoint.Unavailable("WORKER_NOT_CONFIGURED"), WorkerEndpoint.resolve("   ", debug = true))
    }

    @Test
    fun `https origin with a trailing slash is normalized to a bare origin`() {
        assertEquals(
            WorkerEndpoint.Available("https://reelio-r2.example.workers.dev"),
            WorkerEndpoint.resolve("https://reelio-r2.example.workers.dev/", debug = false)
        )
    }

    @Test
    fun `release refuses plain http even on loopback`() {
        assertEquals(
            WorkerEndpoint.Unavailable("INSECURE_ORIGIN"),
            WorkerEndpoint.resolve("http://10.0.2.2:8787", debug = false)
        )
    }

    @Test
    fun `debug accepts plain http only for an emulator loopback host`() {
        assertEquals(
            WorkerEndpoint.Available("http://10.0.2.2:8787"),
            WorkerEndpoint.resolve("http://10.0.2.2:8787", debug = true)
        )
        assertEquals(
            WorkerEndpoint.Available("http://127.0.0.1:8787"),
            WorkerEndpoint.resolve("http://127.0.0.1:8787", debug = true)
        )
        assertEquals(
            WorkerEndpoint.Unavailable("INSECURE_ORIGIN"),
            WorkerEndpoint.resolve("http://r2-worker.example.com", debug = true)
        )
    }

    @Test
    fun `credentials embedded in the origin are refused`() {
        assertEquals(
            WorkerEndpoint.Unavailable("CREDENTIALS_IN_ORIGIN"),
            WorkerEndpoint.resolve("https://user:r2secret@worker.example.workers.dev", debug = false)
        )
    }

    @Test
    fun `query, fragment and path prefixes are refused`() {
        assertEquals(
            WorkerEndpoint.Unavailable("INVALID_ORIGIN"),
            WorkerEndpoint.resolve("https://worker.example.workers.dev?token=abc", debug = false)
        )
        assertEquals(
            WorkerEndpoint.Unavailable("INVALID_ORIGIN"),
            WorkerEndpoint.resolve("https://worker.example.workers.dev#frag", debug = false)
        )
        assertEquals(
            WorkerEndpoint.Unavailable("INVALID_ORIGIN"),
            WorkerEndpoint.resolve("https://worker.example.workers.dev/r2", debug = false)
        )
    }

    @Test
    fun `non-hierarchical and unparseable values are refused rather than half-accepted`() {
        assertEquals(WorkerEndpoint.Unavailable("INVALID_ORIGIN"), WorkerEndpoint.resolve("worker.example.workers.dev", debug = false))
        assertEquals(WorkerEndpoint.Unavailable("INVALID_ORIGIN"), WorkerEndpoint.resolve("ftp://worker.example", debug = false))
        assertEquals(WorkerEndpoint.Unavailable("INVALID_ORIGIN"), WorkerEndpoint.resolve("https://", debug = false))
    }

    @Test
    fun `refused configurations never carry a usable origin`() {
        val refused = WorkerEndpoint.resolve("http://worker.example.com", debug = false)
        assertTrue(refused is WorkerEndpoint.Unavailable)
        assertEquals(null, (refused as WorkerEndpoint.Unavailable).originOrNull())
    }
}

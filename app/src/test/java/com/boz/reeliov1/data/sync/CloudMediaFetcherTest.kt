package com.boz.reeliov1.data.sync

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CloudMediaFetcherTest {
    @get:Rule val folder = TemporaryFolder()

    private val uid = "uid-alpha"
    private val bytes = "cloud video".toByteArray()
    private val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, "reel-1", "video/mp4")

    private fun mediaJson(k: R2ObjectKey = key, digest: String = sha256HexOf(bytes)) = MediaWire.withPersistent(
        "{}", MediaSlot.VIDEO, k, "video/mp4", bytes.size.toLong(), digest, "2026-11-22T00:00:00Z"
    )

    private fun fetcher(rows: Map<Pair<String, String>, String>, requests: MutableList<String> = mutableListOf()) =
        R2CloudMediaFetcher(uid, R2Transfer("https://r2.reelio.test", { "t" }, R2Transfer.HttpTransport {
            requests += it.url
            R2Transfer.HttpResponse(200, mapOf("content-type" to "video/mp4"), bytes)
        })) { id -> rows[uid to id] }

    private fun target() = File(folder.root, "out")

    @Test fun `no persisted reference is unavailable without a request`() = runBlocking {
        val requests = mutableListOf<String>()
        val outcome = fetcher(mapOf((uid to "reel-1") to "{}"), requests).fetch("reel-1", MediaSlot.VIDEO, target(), 1024)
        assertEquals(FetchOutcome.Unavailable("NO_REFERENCE"), outcome)
        assertTrue(requests.isEmpty())
    }

    @Test fun `another uids reel is not readable`() = runBlocking {
        val requests = mutableListOf<String>()
        val outcome = fetcher(mapOf(("uid-mallory" to "reel-1") to mediaJson()), requests)
            .fetch("reel-1", MediaSlot.VIDEO, target(), 1024)
        assertEquals(FetchOutcome.Unavailable("NO_REFERENCE"), outcome)
        assertTrue(requests.isEmpty())
    }

    @Test fun `a foreign key in the row is refused before the network`() = runBlocking {
        val foreign = R2ObjectKey.allocate("uid-mallory", R2ObjectKey.Kind.VIDEO, "reel-1", "video/mp4")
        val requests = mutableListOf<String>()
        val outcome = fetcher(mapOf((uid to "reel-1") to mediaJson(foreign)), requests)
            .fetch("reel-1", MediaSlot.VIDEO, target(), 1024)
        assertEquals(FetchOutcome.Unavailable("FOREIGN_KEY"), outcome)
        assertTrue(requests.isEmpty())
    }

    @Test fun `persisted reference is fetched and verified`() = runBlocking {
        val outcome = fetcher(mapOf((uid to "reel-1") to mediaJson())).fetch("reel-1", MediaSlot.VIDEO, target(), 1024)
        assertEquals(FetchOutcome.Fetched(bytes.size.toLong(), sha256HexOf(bytes), "video/mp4"), outcome)
        assertEquals(bytes.toList(), target().readBytes().toList())
    }

    @Test fun `digest mismatch leaves nothing`() = runBlocking {
        val outcome = fetcher(mapOf((uid to "reel-1") to mediaJson(digest = sha256HexOf("x".toByteArray()))))
            .fetch("reel-1", MediaSlot.VIDEO, target(), 1024)
        assertEquals(FetchOutcome.Unavailable("DIGEST_MISMATCH"), outcome)
        assertTrue(folder.root.list()!!.isEmpty())
    }
}

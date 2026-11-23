package com.boz.reeliov1.data.management

import com.boz.reeliov1.data.sync.CloudMediaFetcher
import com.boz.reeliov1.data.sync.FetchOutcome
import com.boz.reeliov1.data.sync.MediaSlot
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CloudMediaSnapshotTest {
    @get:Rule val folder = TemporaryFolder()

    private val id1 = "2d297668-ef10-44d2-9cc9-060b4f15ac17"
    private val id2 = "a1f00cc9-4259-46e4-897d-41c9797c0359"

    private fun reel(id: String, video: String = "MISSING_LOCAL", thumb: String = "MISSING_LOCAL", deleted: Boolean = false) =
        JSONObject().put("id", id).put("deletedAtMs", if (deleted) 5L else JSONObject.NULL)
            .put("media", JSONObject().put("video", video).put("thumbnail", thumb))

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** Serves bytes per "reel:slot"; anything else is unavailable with [fail]. */
    private class FakeFetcher(val data: Map<String, ByteArray>, val fail: String = "NO_REFERENCE") : CloudMediaFetcher {
        val calls = mutableListOf<String>()
        override suspend fun fetch(reelId: String, slot: MediaSlot, target: File, maxBytes: Long): FetchOutcome {
            calls += "$reelId:${slot.wire}"
            val bytes = data["$reelId:${slot.wire}"] ?: return FetchOutcome.Unavailable(fail)
            if (bytes.size > maxBytes) return FetchOutcome.Unavailable("TOO_LARGE")
            target.writeBytes(bytes)
            return FetchOutcome.Fetched(bytes.size.toLong(), MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, "video/mp4")
        }
    }

    private fun run(reels: List<JSONObject>, fetcher: CloudMediaFetcher?, lines: MutableList<String> = mutableListOf(),
                    entries: JSONArray = JSONArray(), maxTotal: Long = 1000, maxFiles: Int = 10): CloudMediaSnapshot.Outcome =
        runBlocking {
            CloudMediaSnapshot.capture(reels, fetcher, folder.root, entries, 0, 500, maxTotal, maxFiles, ExportLog { lines += it }) { }
        }

    @Test fun `forgotten channel copy with a persisted reference becomes a LOCAL video and thumbnail`() {
        val v = "video".toByteArray(); val t = "thumb".toByteArray()
        val r = reel(id1)
        val entries = JSONArray()
        val out = run(listOf(r), FakeFetcher(mapOf("$id1:video" to v, "$id1:thumbnail" to t)), entries = entries)
        assertEquals("LOCAL:content-0", r.getJSONObject("media").getString("video"))
        assertEquals("LOCAL:content-1", r.getJSONObject("media").getString("thumbnail"))
        assertEquals(2, entries.length())
        assertEquals(sha(v), entries.getJSONObject(0).getString("sha256"))
        assertEquals(v.size + t.size.toLong(), out.totalBytes)
        assertEquals(0, out.reelsWithoutVideo)
        assertEquals(v.toList(), File(folder.root, "content-0").readBytes().toList())
    }

    @Test fun `a reel with no completion row is captured the same way`() {
        val r = reel(id2)
        run(listOf(r), FakeFetcher(mapOf("$id2:video" to "x".toByteArray())))
        assertEquals("LOCAL:content-0", r.getJSONObject("media").getString("video"))
        assertEquals("MISSING_LOCAL", r.getJSONObject("media").getString("thumbnail"))
    }

    @Test fun `fetch failure keeps MISSING_LOCAL, counts the reel and logs only code and id`() {
        val lines = mutableListOf<String>()
        val r = reel(id1)
        val out = run(listOf(r), FakeFetcher(emptyMap(), fail = "AUTH_REQUIRED"), lines)
        assertEquals("MISSING_LOCAL", r.getJSONObject("media").getString("video"))
        assertEquals(1, out.reelsWithoutVideo)
        assertEquals(listOf("reason=AUTH_REQUIRED item=$id1"), lines)
        assertTrue(lines.all { it.matches(Regex("reason=[A-Z_]+ item=[0-9a-f-]+")) })
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test fun `deleted reels and already local slots are not fetched`() {
        val fetcher = FakeFetcher(mapOf("$id1:video" to "x".toByteArray()))
        run(listOf(reel(id1, deleted = true), reel(id2, video = "LOCAL:content-9", thumb = "LOCAL:content-8")), fetcher)
        assertTrue(fetcher.calls.isEmpty())
    }

    @Test fun `no fetcher omits videos without failing`() {
        val lines = mutableListOf<String>()
        val out = run(listOf(reel(id1)), null, lines)
        assertEquals(1, out.reelsWithoutVideo)
        assertEquals(listOf("reason=NO_FETCHER item=$id1"), lines)
    }

    @Test fun `total budget and file count bound the fetch`() {
        val big = ByteArray(600)
        val lines = mutableListOf<String>()
        val a = reel(id1); val b = reel(id2)
        val out = run(listOf(a, b), FakeFetcher(mapOf("$id1:video" to ByteArray(400), "$id2:video" to big)), lines, maxTotal = 500)
        assertEquals("LOCAL:content-0", a.getJSONObject("media").getString("video"))
        assertEquals("MISSING_LOCAL", b.getJSONObject("media").getString("video"))
        assertEquals(400L, out.totalBytes)
        assertEquals(listOf("reason=TOO_LARGE item=$id2"), lines)

        val lines2 = mutableListOf<String>()
        val c = reel(id1)
        run(listOf(c), FakeFetcher(mapOf("$id1:video" to ByteArray(1))), lines2, maxFiles = 0)
        assertEquals(listOf("reason=FILE_COUNT_LIMIT item=$id1"), lines2)
    }
}

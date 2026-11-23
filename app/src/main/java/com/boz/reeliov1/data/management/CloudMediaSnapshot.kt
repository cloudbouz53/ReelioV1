package com.boz.reeliov1.data.management

import android.util.Log
import com.boz.reeliov1.data.sync.CloudMediaFetcher
import com.boz.reeliov1.data.sync.FetchOutcome
import com.boz.reeliov1.data.sync.MediaSlot
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Export diagnostics: reason codes and opaque ids only, like [ImportLog]. */
internal fun interface ExportLogSink { fun line(text: String) }

internal class ExportLog(private val sink: ExportLogSink) {
    fun mediaNotIncluded(reason: String, reelId: String) = sink.line("reason=$reason item=${ImportLog.opaque(reelId)}")

    companion object {
        const val TAG = "ReelioExport"
        val None = ExportLog { }
        fun android() = ExportLog { Log.i(TAG, it) }
    }
}

/**
 * Fills media the device no longer holds from the account's uploaded copy (design D7).
 *
 * Runs after local capture. For each live reel whose slot is still `MISSING_LOCAL` it asks [fetcher]
 * for the persisted object, which is digest-verified and size-bounded while it streams. A fetched file
 * becomes an ordinary `LOCAL:content-N` entry, so the archive format is unchanged. Any failure leaves
 * the slot `MISSING_LOCAL` and never fails the export.
 */
internal object CloudMediaSnapshot {

    class Outcome(val totalBytes: Long, val reelsWithoutVideo: Int)

    suspend fun capture(
        reels: Collection<JSONObject>,
        fetcher: CloudMediaFetcher?,
        directory: File,
        entries: JSONArray,
        startTotal: Long,
        maxFile: Long,
        maxTotal: Long,
        maxFiles: Int,
        log: ExportLog,
        fence: () -> Unit
    ): Outcome {
        var total = startTotal
        var withoutVideo = 0
        for (reel in reels) {
            if (!reel.isNull("deletedAtMs")) continue
            val id = reel.getString("id")
            val media = reel.getJSONObject("media")
            for (slot in listOf(MediaSlot.VIDEO, MediaSlot.THUMBNAIL)) {
                if (media.getString(slot.wire) != MISSING) continue
                fence()
                val reason = fetchOne(fetcher, id, slot, directory, entries, maxFile, maxTotal - total, maxFiles)
                if (reason is Fetched) {
                    total += reason.bytes
                    media.put(slot.wire, "LOCAL:${reason.name}")
                } else if (slot == MediaSlot.VIDEO) {
                    withoutVideo++
                    log.mediaNotIncluded((reason as Skipped).code, id)
                }
            }
        }
        return Outcome(total, withoutVideo)
    }

    private sealed interface Step
    private class Fetched(val name: String, val bytes: Long) : Step
    private class Skipped(val code: String) : Step

    private suspend fun fetchOne(
        fetcher: CloudMediaFetcher?, reelId: String, slot: MediaSlot, directory: File, entries: JSONArray,
        maxFile: Long, remaining: Long, maxFiles: Int
    ): Step {
        if (fetcher == null) return Skipped("NO_FETCHER")
        if (entries.length() >= maxFiles) return Skipped("FILE_COUNT_LIMIT")
        val limit = minOf(maxFile, remaining)
        if (limit <= 0) return Skipped("TOO_LARGE")
        val name = "content-${entries.length()}"
        return when (val outcome = fetcher.fetch(reelId, slot, File(directory, name), limit)) {
            is FetchOutcome.Unavailable -> Skipped(outcome.code)
            is FetchOutcome.Fetched -> {
                check(outcome.bytes > 0) { "SNAPSHOT_EMPTY_CONTENT" }
                entries.put(
                    JSONObject().put("name", name).put("reelId", reelId).put("kind", slot.wire)
                        .put("bytes", outcome.bytes).put("sha256", outcome.sha256).put("mime", outcome.mime)
                )
                Fetched(name, outcome.bytes)
            }
        }
    }

    private const val MISSING = "MISSING_LOCAL"
}

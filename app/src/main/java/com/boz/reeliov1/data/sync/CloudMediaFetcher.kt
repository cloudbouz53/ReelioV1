package com.boz.reeliov1.data.sync

import java.io.File
import org.json.JSONObject

/** Result of asking the cloud for one reel's media. Codes are stable and carry no content. */
sealed interface FetchOutcome {
    data class Fetched(val bytes: Long, val sha256: String, val mime: String) : FetchOutcome
    data class Unavailable(val code: String) : FetchOutcome
}

/**
 * Narrow, owner-scoped read of media a reel has already uploaded.
 *
 * The caller names a reel and a slot, never a key: the object key comes only from the persisted
 * reference on that reel's row for the signed-in owner (D1, D8, D11).
 */
interface CloudMediaFetcher {
    /** On [FetchOutcome.Fetched] the verified bytes are at [target]; otherwise nothing is left behind. */
    suspend fun fetch(reelId: String, slot: MediaSlot, target: File, maxBytes: Long): FetchOutcome
}

/**
 * [mediaJsonOf] must read the live row for this owner only (uid-keyed), returning null for a missing,
 * deleted or foreign reel.
 */
class R2CloudMediaFetcher(
    private val uid: String,
    private val transfer: R2Transfer,
    private val mediaJsonOf: suspend (reelId: String) -> String?
) : CloudMediaFetcher {

    override suspend fun fetch(reelId: String, slot: MediaSlot, target: File, maxBytes: Long): FetchOutcome {
        val json = mediaJsonOf(reelId) ?: return FetchOutcome.Unavailable("NO_REFERENCE")
        val persistent = runCatching { JSONObject(json).optJSONObject(slot.wire)?.optJSONObject("persistent") }.getOrNull()
            ?: return FetchOutcome.Unavailable("NO_REFERENCE")
        val key = persistent.optString("object_key").takeIf { it.isNotBlank() }
            ?.let { runCatching { R2ObjectKey.parse(it) }.getOrNull() }
            ?: return FetchOutcome.Unavailable("NO_REFERENCE")
        if (!key.sameOwnerAs(uid)) return FetchOutcome.Unavailable("FOREIGN_KEY")
        val digest = persistent.optString("sha256").takeIf { it.matches(DIGEST) }
            ?: return FetchOutcome.Unavailable("NO_DIGEST")
        val declared = persistent.optLong("size_bytes", 0L)
        if (declared > maxBytes) return FetchOutcome.Unavailable("TOO_LARGE")
        return when (val result = transfer.getTo(key, digest, target, maxBytes)) {
            is R2Transfer.DownloadResult.Downloaded -> FetchOutcome.Fetched(
                result.sizeBytes, result.sha256,
                persistent.optString("mime_type").takeIf { it.isNotBlank() } ?: result.mime
            )
            R2Transfer.DownloadResult.Oversize -> FetchOutcome.Unavailable("TOO_LARGE")
            is R2Transfer.DownloadResult.Failed -> FetchOutcome.Unavailable(
                when (val failed = result.result) {
                    R2Transfer.Result.AuthRequired -> "AUTH_REQUIRED"
                    R2Transfer.Result.Gone -> "OBJECT_GONE"
                    is R2Transfer.Result.Retryable -> "RETRYABLE"
                    is R2Transfer.Result.Corrupt -> "DIGEST_MISMATCH"
                    is R2Transfer.Result.Refused -> "REFUSED_${failed.status}"
                    else -> "UNAVAILABLE"
                }
            )
        }
    }

    private companion object {
        val DIGEST = Regex("[0-9a-f]{64}")
    }
}

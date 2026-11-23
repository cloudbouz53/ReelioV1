package com.boz.reeliov1.data.local

import android.app.Application
import android.net.Uri
import androidx.core.content.FileProvider
import com.boz.reeliov1.data.auth.FirebaseAccount
import com.boz.reeliov1.data.auth.FirebaseIdentity
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.MediaKind
import com.boz.reeliov1.data.library.ResolvedMedia
import com.boz.reeliov1.data.sync.MediaChannels
import com.boz.reeliov1.data.sync.MediaSlot
import com.boz.reeliov1.data.sync.R2ObjectKey
import com.boz.reeliov1.data.sync.R2Transfer
import com.boz.reeliov1.data.sync.WorkerClient
import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject

/**
 * Owner-checked local media resolution.
 *
 * Order: canonical Room row must be live and owned by the session; then bytes already adopted into
 * the durable media channel; then an authenticated Worker read of the persisted object key into a
 * private cache. Every exposed file is served through a narrowly scoped FileProvider URI, never a
 * Worker URL that would require an Authorization header the receiving player does not have.
 */
internal class RoomMediaResolver(private val application: Application) {

    private val channels = MediaChannels(File(application.noBackupFilesDir, "cloud-media"))
    private val cacheRoot = File(application.cacheDir, CACHE_DIR)
    private val authority = "${application.packageName}.media"

    /**
     * Cheap, network-free answer to "could [resolve] return bytes for this slot?".
     *
     * The library projections need this before they render a card: a reel whose bytes are still held
     * locally (adopted by the completion, not yet uploaded) has no persisted reference yet, so a flag
     * derived from `mediaJson` alone would report "no thumbnail" for media this device can serve.
     */
    suspend fun hasMedia(
        session: LocalSessionAdmission.Session,
        reelId: String,
        kind: MediaKind
    ): Boolean {
        val row = session.db.libraryDao().reel(session.uid, reelId)?.takeIf { it.deletedAtMs == null }
            ?: return false
        val slot = slotOf(kind)
        val scope = R2ObjectKey.ownerScopeOf(session.uid)
        return channels.read(scope, reelId, slot) != null || persistedReference(row.mediaJson, slot) != null
    }

    suspend fun resolve(
        session: LocalSessionAdmission.Session,
        reelId: String,
        kind: MediaKind
    ): DataResult<ResolvedMedia> {
        val row = session.db.libraryDao().reel(session.uid, reelId)?.takeIf { it.deletedAtMs == null }
            ?: return DataResult.Failure(DataFailure.NOT_FOUND)
        val slot = slotOf(kind)
        val scope = R2ObjectKey.ownerScopeOf(session.uid)
        channels.read(scope, reelId, slot)?.let { local ->
            return expose(reelId, slot, local.file, local.mime)
        }
        val reference = persistedReference(row.mediaJson, slot)
            ?: return DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
        // The key must belong to this owner before any network call.
        if (!reference.key.sameOwnerAs(session.uid)) return DataResult.Failure(DataFailure.UNAUTHORIZED)
        // A previously resolved copy is keyed by the owner-scoped object identity, so it can never be
        // served for a different object or aliased by another account. Reading it first is what turns
        // a repeated card/details view into a local file open instead of another authenticated Worker
        // round trip.
        val identity = "${reference.key.ownerScope}-${reference.key.objectId}"
        cached(reelId, slot, identity, reference.sizeBytes)?.let { cached ->
            return DataResult.Success(resolved(cached, reference.mime))
        }
        val transfer = FirebaseIdentity.auth(application)?.let(FirebaseAccount::from)
            ?.let(WorkerClient::transfer)
            ?: return DataResult.Failure(DataFailure.CONFIGURATION)
        return when (val fetched = transfer.get(reference.key)) {
            is R2Transfer.Result.Retrieved ->
                writeAndExpose(reelId, slot, identity, fetched.bytes, fetched.mime, slot.maxBytes)
            R2Transfer.Result.Gone -> DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
            R2Transfer.Result.AuthRequired -> DataResult.Failure(DataFailure.UNAUTHORIZED)
            is R2Transfer.Result.Refused -> DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
            is R2Transfer.Result.Retryable -> DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE, retryable = true)
            is R2Transfer.Result.Corrupt -> DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
            is R2Transfer.Result.Stored -> DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
        }
    }

    private fun slotOf(kind: MediaKind): MediaSlot = when (kind) {
        MediaKind.VIDEO -> MediaSlot.VIDEO
        MediaKind.THUMBNAIL -> MediaSlot.THUMBNAIL
    }

    private fun expose(reelId: String, slot: MediaSlot, source: File, mime: String): DataResult<ResolvedMedia> {
        if (source.length() <= 0L || source.length() > slot.maxBytes) {
            return DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
        }
        // Cloud media lives in noBackupFilesDir, which FileProvider deliberately does not expose.
        // Copying into the private cache gives the player a narrow, revocable read capability.
        return try {
            if (!cacheRoot.isDirectory && !cacheRoot.mkdirs()) error("CACHE_UNAVAILABLE")
            val target = File(cacheRoot, "${slot.wire}-${safeId(reelId)}")
            if (!target.isFile || target.length() != source.length()) {
                val temp = File(cacheRoot, ".${target.name}.tmp")
                source.inputStream().use { input -> FileOutputStream(temp).use { output -> input.copyTo(output) } }
                check(temp.length() == source.length()) { "CACHE_COPY" }
                check(temp.renameTo(target)) { "CACHE_RENAME" }
            }
            DataResult.Success(resolved(target, mime))
        } catch (_: Exception) {
            DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
        }
    }

    private fun writeAndExpose(
        reelId: String,
        slot: MediaSlot,
        identity: String,
        bytes: ByteArray,
        mime: String,
        maxBytes: Long
    ): DataResult<ResolvedMedia> {
        if (bytes.isEmpty() || bytes.size.toLong() > maxBytes) {
            return DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
        }
        return try {
            if (!cacheRoot.isDirectory && !cacheRoot.mkdirs()) error("CACHE_UNAVAILABLE")
            val target = File(cacheRoot, cachedName(slot, reelId, identity))
            val temp = File(cacheRoot, ".${target.name}.tmp")
            FileOutputStream(temp).use { it.write(bytes) }
            check(temp.renameTo(target)) { "CACHE_RENAME" }
            DataResult.Success(resolved(target, mime))
        } catch (_: Exception) {
            DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
        }
    }

    /** A verified copy of [identity] previously written by [writeAndExpose], if it is still intact. */
    private fun cached(reelId: String, slot: MediaSlot, identity: String, sizeBytes: Long): File? {
        val target = File(cacheRoot, cachedName(slot, reelId, identity))
        return target.takeIf {
            it.isFile && it.length() == sizeBytes && it.length() in 1..slot.maxBytes
        }
    }

    private fun cachedName(slot: MediaSlot, reelId: String, identity: String): String =
        "${slot.wire}-${safeId(reelId)}-${safeId(identity)}"

    private fun resolved(file: File, mime: String): ResolvedMedia {
        val uri: Uri = FileProvider.getUriForFile(application, authority, file)
        return ResolvedMedia(uri.toString(), persistent = false, expiresAt = null, objectKey = null, mimeType = mime)
    }

    private class PersistedReference(val key: R2ObjectKey, val mime: String, val sizeBytes: Long)

    private fun persistedReference(mediaJson: String, slot: MediaSlot): PersistedReference? = runCatching {
        val persistent = JSONObject(mediaJson).optJSONObject(slot.wire)?.optJSONObject("persistent")
            ?: return@runCatching null
        val key = persistent.optString("object_key").takeIf { it.isNotBlank() }
            ?.let(R2ObjectKey::parse) ?: return@runCatching null
        val mime = persistent.optString("mime_type").takeIf { it.isNotBlank() } ?: return@runCatching null
        val size = persistent.optLong("size_bytes", 0L)
        if (size <= 0L) return@runCatching null
        PersistedReference(key, mime, size)
    }.getOrNull()

    private fun safeId(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(128)

    private companion object {
        const val CACHE_DIR = "resolved-media"
    }
}
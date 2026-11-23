package com.boz.reeliov1.data.sync

import android.util.Log
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.RejectReason
import com.boz.reeliov1.data.local.WriteResult
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The one media slot shape this application acquires, plus its cloud ceiling.
 *
 * Only video and its poster frame exist as user-facing media: every source route in `SourceValidator`
 * either resolves to a video stream or is refused as an unsupported photo/text post, and
 * `AndroidMediaAcquisition` produces exactly a video file and an optional thumbnail. `audio` and `pdf`
 * exist in [R2ObjectKey.Kind] and in `KnowledgeSyncPolicy.MEDIA_KINDS` as *forward compatibility* for
 * the wire format, not as capabilities of this app — inventing an upload path for them would mint
 * objects nothing in the product can create or display.
 *
 * The byte ceiling is not the Worker's 256 MiB limit; it is a client-side bound. `R2Transfer` holds a
 * request body in memory, so the ceiling is what keeps a single upload from exhausting the heap on a
 * low-memory phone. A slot over its ceiling is *reported*, never dropped silently: the local bytes stay
 * on the device and the reel keeps no cloud reference at all.
 */
enum class MediaSlot(val wire: String, val kind: R2ObjectKey.Kind, val maxBytes: Long) {
    VIDEO("video", R2ObjectKey.Kind.VIDEO, 32L * 1024 * 1024),
    THUMBNAIL("thumbnail", R2ObjectKey.Kind.IMAGE, 4L * 1024 * 1024);

    companion object {
        fun of(wire: String): MediaSlot? = entries.firstOrNull { it.wire == wire }
    }
}

/** One locally held media file and the MIME type it must be uploaded as. */
data class LocalMediaFile(val file: File, val mime: String)

/** Outcome of moving bytes into the durable directory that outlives the processing staging area. */
sealed interface MediaAdoption {
    data class Stored(val slots: Int, val skipped: List<String>) : MediaAdoption
    data class Failed(val code: String) : MediaAdoption
}

/** Outcome of one bounded [MediaSync.cycle]. */
data class MediaReport(
    val uploaded: Int = 0,
    val verified: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    /**
     * Cloud objects this pass **deliberately kept**. A purge that deferred deletion reports them here
     * rather than as `verified`/`skipped`: they are owed work, not a settled state, and [settled] is
     * false because of [skipped].
     */
    val retained: Int = 0,
    /** Stable, non-sensitive reasons for anything that did not reach a verified cloud reference. */
    val reasons: List<String> = emptyList()
) {
    val settled: Boolean get() = failed == 0 && skipped == 0
}

/**
 * The durable local copy of this device's media.
 *
 * It exists because of an ordering fact the processing pipeline imposes: `ProcessingRepository`
 * deletes the whole staging directory as soon as a completion is committed, so a file that is still
 * staging-only at that moment is gone. Adopting the bytes into a directory this class owns — before
 * that cleanup — is what makes a failed upload *retryable across process death* instead of merely
 * retryable in memory.
 *
 * Layout: `<root>/<ownerScope>/<reelId>/{video.bin,thumbnail.bin,media.json}`.
 *
 * [R2ObjectKey.ownerScopeOf] is reused as the directory name, so a directory tree is already fenced to
 * one account and cannot be confused with another's; the manifest carries the digest that must match
 * before anything is uploaded. That is a *containment* property, not an authorization boundary — the
 * authorization boundary is the Worker, which recomputes the same scope from the verified ID token.
 */
class MediaChannels(private val root: File) {

    /**
     * Copies staging bytes into the durable directory.
     *
     * Every write is temp-then-rename and re-hashed afterwards, so a killed process leaves either the
     * previous file or the new one, never a half-written one that would later be uploaded as if it were
     * the real video.
     */
    fun adopt(uid: String, reelId: String, sources: List<Pair<MediaSlot, LocalMediaFile>>): MediaAdoption {
        if (!reelId.isCanonicalUuid()) return MediaAdoption.Failed("INVALID_REEL_ID")
        val directory = directoryOf(uid, reelId)
        if (!directory.isDirectory && !directory.mkdirs()) return MediaAdoption.Failed("MEDIA_DIRECTORY")
        val manifest = readManifest(directory)
        val skipped = mutableListOf<String>()
        var stored = 0
        for ((slot, source) in sources) {
            val length = source.file.length()
            if (length <= 0L || length > slot.maxBytes) { skipped += slot.wire; continue }
            if (!R2ObjectKey.isAllowedMime(slot.kind, source.mime)) { skipped += slot.wire; continue }
            val digest = runCatching { sha256OfFile(source.file) }.getOrNull() ?: run { skipped += slot.wire; continue }
            val target = File(directory, slot.wire + ".bin")
            val recorded = manifest.optJSONObject(slot.wire)
            if (recorded?.soft("sha256") == digest && target.length() == length) {
                // Identical bytes are already adopted. Re-copying them buys nothing and risks a rewrite
                // that a crash could interrupt for no reason.
                stored++
                continue
            }
            if (!copyDurably(source.file, target, digest)) { skipped += slot.wire; continue }
            manifest.put(
                slot.wire,
                JSONObject().put("mime", source.mime).put("sha256", digest).put("sizeBytes", length)
            )
            stored++
        }
        if (!writeManifest(directory, manifest)) return MediaAdoption.Failed("MEDIA_MANIFEST")
        return MediaAdoption.Stored(stored, skipped)
    }

    /**
     * Slots this *owner* still holds bytes for.
     *
     * Fenced by scope, and that fence is load-bearing rather than tidy: the directory tree is shared by
     * every account that has ever signed in on this device, while a cycle is bounded by `limit`. Walking
     * the whole tree and then taking `limit` entries let another account's leftovers consume this
     * account's budget — an account whose scope sorted late uploaded nothing at all, forever, and the
     * failure was silent because "nothing to do" and "never got a turn" looked identical.
     */
    fun pending(scope: String): List<PendingMedia> =
        File(root, scope).listFiles { file -> file.isDirectory }.orEmpty().sortedBy { it.name }.map { reel ->
            PendingMedia(reel.name, readManifest(reel))
        }

    /** Every adopted reel on the device, for sweep tooling. Never use this to decide what to upload. */
    fun pendingAllScopes(): List<PendingMedia> =
        root.listFiles { file -> file.isDirectory }.orEmpty().sortedBy { it.name }.flatMap { account ->
            account.listFiles { file -> file.isDirectory }.orEmpty().sortedBy { it.name }.map { reel ->
                PendingMedia(reel.name, readManifest(reel))
            }
        }

    fun read(scope: String, reelId: String, slot: MediaSlot): LocalMediaFile? {
        val directory = File(File(root, scope), reelId)
        val manifest = readManifest(directory).optJSONObject(slot.wire) ?: return null
        val mime = manifest.soft("mime") ?: return null
        val file = File(directory, slot.wire + ".bin")
        if (!file.isFile || file.length() <= 0L) return null
        return LocalMediaFile(file, mime)
    }

    fun manifest(scope: String, reelId: String): JSONObject = readManifest(File(File(root, scope), reelId))

    fun forget(scope: String, reelId: String, slot: MediaSlot) {
        val directory = File(File(root, scope), reelId)
        File(directory, slot.wire + ".bin").delete()
        val manifest = readManifest(directory)
        manifest.remove(slot.wire)
        writeManifest(directory, manifest)
    }

    fun discard(scope: String, reelId: String) {
        File(File(root, scope), reelId).deleteRecursively()
    }

    private fun directoryOf(uid: String, reelId: String) = File(File(root, R2ObjectKey.ownerScopeOf(uid)), reelId)

    private fun readManifest(directory: File): JSONObject {
        val file = File(directory, MANIFEST)
        if (!file.isFile) return JSONObject()
        return runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
    }

    private fun writeManifest(directory: File, manifest: JSONObject): Boolean {
        val temp = File(directory, ".$MANIFEST.tmp")
        return runCatching {
            FileOutputStream(temp).use { out ->
                out.write(manifest.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!temp.renameTo(File(directory, MANIFEST))) error("MEDIA_MANIFEST")
            true
        }.getOrDefault(false)
    }

    /** Copies and proves the copy, so a truncated file can never be mistaken for the adopted one. */
    private fun copyDurably(source: File, target: File, digest: String): Boolean = runCatching {
        val temp = File(target.parentFile, "." + target.name + ".tmp")
        source.inputStream().use { input -> FileOutputStream(temp).use { output ->
            input.copyTo(output)
            output.flush()
            output.fd.sync()
        } }
        check(sha256OfFile(temp) == digest) { "MEDIA_COPY_CORRUPT" }
        check(temp.renameTo(target)) { "MEDIA_COPY_RENAME" }
        temp.delete()
        true
    }.getOrDefault(false)

    private companion object {
        const val MANIFEST = "media.json"
    }
}

/** One reel directory inside [MediaChannels]: which slots still hold bytes on this device. */
data class PendingMedia(val reelId: String, val manifest: JSONObject) {
    fun slots(): List<MediaSlot> = MediaSlot.entries.filter { manifest.optJSONObject(it.wire) != null }
}

/**
 * The media tier: device bytes → verified Cloudflare R2 objects → `media.<slot>.persistent` in Room.
 *
 * Why this exists at all: the knowledge tier deliberately never carries bytes — `media()` in
 * [RoomKnowledgeMapper] relays a *persisted* reference and refuses a `source_url`, because a signed URL
 * is a bearer capability that must not land in Firestore. Something therefore has to turn "this device
 * has the video" into "this reel has a canonical, owner-scoped R2 key", and that something did not
 * exist: `CompletedReel.localCandidate()` wrote `media: {}` with the comment *never invent backend/R2
 * references*, `ReelMedia` was never constructed with a persisted reference anywhere in `main`, and a
 * reel's media was consequently always empty in the cloud.
 *
 * The order of operations is the whole design:
 *
 *  1. **Bytes before metadata.** Upload happens first; a revision is only bumped once the object has
 *     been read back and compared byte-for-byte. A metadata document that references an object nobody
 *     stored is worse than a late document.
 *  2. **Content-addressed keys.** The object id *is* the SHA-256, so the Worker can reject a key whose
 *     digest does not match the key it is writing, and a retry of the same upload converges on the same
 *     object instead of creating a second copy.
 *  3. **Room is the acknowledgement.** The reference is committed with [LocalWriteStore.updateReel], so
 *     the reel's revision advances and the durable outbox picks the change up. Nothing here publishes.
 *  4. **Failure is not loss.** A slot that cannot be uploaded keeps its bytes, its absence of a
 *     reference *and the object itself*: the next [cycle] retries it. Nothing is deleted from the
 *     device until Room commits, and a failed upload never deletes a cloud object — an object is
 *     content-addressed, so the bytes we just refused to publish may be another reel's only copy.
 *  5. **Never overwrite a foreign reference.** A reel that already carries a persisted object — pulled
 *     from another device, or written by the legacy backend — is left exactly as it is.
 *
 * Cancellation is safe at every suspension point: an abandoned upload leaves either the previous
 * manifest entry or none, and the reel row is only touched after a verified read-back.
 *
 * @param remotePurgeEnabled opt-in for destroying cloud objects in [purge]. Off by default and in every
 * production construction, because this device cannot enumerate references held by another device of
 * the same account; see [MediaPurge].
 */
class MediaSync(
    private val db: ReelioDatabase,
    private val uid: String,
    /** Null when no Worker is configured: the tier then reports, and changes nothing. */
    private val transfer: R2Transfer?,
    private val channels: MediaChannels,
    private val now: () -> Long = System::currentTimeMillis,
    /** One line per cycle, never a token, a key or a byte count of anything personal. */
    private val log: (String) -> Unit = { Log.d(TAG, it) },
    private val session: FirebaseSyncStore? = null,
    private val remotePurgeEnabled: Boolean = false
) {
    init { require(session == null || session.uid == uid) { "ACCOUNT_MISMATCH" } }
    private val scope = R2ObjectKey.ownerScopeOf(uid)

    /**
     * One bounded pass over reels this device still holds media for.
     *
     * The local directory tree *is* the work queue: durable by construction, bounded by [limit], and
     * empty for an account that has nothing left to upload.
     */
    suspend fun cycle(limit: Int = DEFAULT_LIMIT): MediaReport = withContext(Dispatchers.IO) {
        val transport = transfer ?: return@withContext MediaReport(reasons = listOf("WORKER_UNCONFIGURED"))
        var uploaded = 0
        var verified = 0
        var skipped = 0
        var failed = 0
        val reasons = mutableListOf<String>()
        // Pin and archive decisions are made before the bounded window is taken. Filtering after
        // `take(limit)` let four long-lived pinned directories whose ids sort first consume every
        // pass forever, starving every later reel (liveness finding). Pinned/archived entries are
        // still reported, but they do not buy a slot.
        var pinned = 0
        var archived = 0
        val work = buildList {
            for (entry in channels.pending(scope).filter { it.reelId.isCanonicalUuid() }) {
                if (db.recoveryDao().recoveryPinsReel(uid, entry.reelId)) { pinned++; continue }
                if (db.recoveryDao().sourceArchived(uid, entry.reelId)) { archived++; continue }
                add(entry)
                if (size == limit) break
            }
        }
        if (pinned > 0) {
            skipped += pinned
            reasons += "MEDIA_RECOVERY_PINNED"
        }
        if (archived > 0) {
            // A committed Save-as-New archived this source. Its retained bytes are evidence, not
            // upload work: the reference commit would be refused forever, so retrying it every pass
            // is pure bandwidth/battery cost (review finding).
            skipped += archived
            reasons += "MEDIA_RECOVERY_SOURCE_ARCHIVED"
        }
        for (entry in work) {
            val reel = db.libraryDao().reel(uid, entry.reelId)
            if (reel == null) {
                // The row is gone from every record and no pin/archive obligation was found above;
                // its directory is abandoned cleanup.
                channels.discard(scope, entry.reelId)
                continue
            }
            if (reel.deletedAtMs != null) {
                if (persistedKeys(reel).isNotEmpty()) {
                    // Tombstoned with acknowledged cloud references: the cloud copy exists and the
                    // tombstone names it; the local duplicate may go. [purge] owns the objects.
                    channels.discard(scope, entry.reelId)
                } else {
                    // Tombstoned with no persisted reference — the upload was refused, too large, or
                    // never ran. The tombstone is still *recoverable*, and these bytes are the only
                    // copy that exists. Releasing them would destroy the record the restore needs.
                    skipped++
                    reasons += "MEDIA_LOCAL_ONLY_TOMBSTONE"
                }
                continue
            }
            for (slot in entry.slots()) {
                val outcome = runCatching { publish(transport, reel, slot) }.getOrElse { failure ->
                    // Cancellation must propagate; it is not a per-slot condition.
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    // A transport is a boundary: a custom one that throws must not abort the whole pass, or
                    // one unreachable file would wedge every other reel's media behind it.
                    SlotOutcome.Problem(failure.javaClass.simpleName.ifBlank { "MEDIA_EXCEPTION" })
                }
                when (outcome) {
                    is SlotOutcome.Published -> { uploaded += outcome.uploads; verified++ }
                    is SlotOutcome.Settled -> skipped++
                    is SlotOutcome.Problem -> { failed++; reasons += "${slot.wire}:${outcome.code}" }
                }
                if (outcome is SlotOutcome.Problem) break
            }
        }
        if (reasons.isNotEmpty()) log("media cycle uid=$scope uploaded=$uploaded verified=$verified skipped=$skipped failed=$failed ${reasons.joinToString(" ")}")
        MediaReport(uploaded = uploaded, verified = verified, skipped = skipped, failed = failed, reasons = reasons)
    }

    /**
     * Holds a deleted reel's cloud objects, or destroys them **only** when this device can prove none
     * of them is shared and the caller authorized remote deletion ([remotePurgeEnabled]).
     *
     * The reference set is read and acted on behind the account fence, so a stale session can neither
     * enumerate another account's objects nor clear a reference it no longer owns. Idempotent by
     * contract: every path either confirms an absence or changes nothing, so a retry is always safe.
     *
     * What used to happen here, and is now a regression test: delete first, ignore every result
     * (including a null transport), ignore the outcome of the reference clear, then report `settled`.
     * That destroyed objects still named by another reel of the same owner, and it claimed a remote
     * deletion nobody had confirmed.
     */
    suspend fun purge(reelId: String): MediaReport = withContext(Dispatchers.IO) {
        // The fence covers the read as well as the write: enumerating or destroying media under a session
        // that has already been replaced is how one account sweeps another account's objects.
        // Row and reference index are taken in one fenced transaction so no local commit can slip between
        // the two reads and change what `plan` speaks about. The remaining window — a reference committing
        // during the network sweep — cannot be closed on this device at all; see
        // `docs/MEDIA_PURGE_RETENTION.md` §6, blocker (6).
        val snapshot = guardedWrite {
            val row = db.libraryDao().reel(uid, reelId)
            row?.let {
                Triple(it, referenceIndex(excluding = reelId), db.recoveryDao().recoveryPinsReel(uid, reelId))
            }
        } ?: return@withContext MediaReport(skipped = 1, reasons = listOf(MediaPurge.NO_REEL))
        val (reel, index, pinned) = snapshot
        val references = persistedKeys(reel)
        if (references.isEmpty()) {
            // A row with no persisted reference must keep its local bytes: for a reel whose upload was
            // refused or exceeded the ceiling, those bytes are the only copy that exists, and a purge is
            // not licensed to destroy what never reached the cloud. A tombstone keeps them too — it is
            // recoverable, and releasing its bytes here would destroy the only copy of an unrecoverable
            // record. Nothing is ever released here; only [cycle] drops directories, and only under its
            // own conditions.
            return@withContext MediaReport(reasons = listOf(MediaPurge.NOTHING_TO_PURGE))
        }
        // The pin was read in the same fenced transaction as the reference set, so a review/action
        // that becomes durable before this decision wins and no object is deleted or reference
        // cleared. The local bytes stay; the sweep is simply owed again later.
        if (pinned) {
            return@withContext MediaReport(
                skipped = references.size,
                retained = references.size,
                reasons = listOf("MEDIA_RECOVERY_PINNED")
            )
        }
        val transport = transfer ?: return@withContext MediaReport(
            skipped = references.size,
            retained = references.size,
            reasons = listOf(MediaPurge.WORKER_UNCONFIGURED)
        )
        val outcome = MediaPurge.execute(
            plan = MediaPurge.plan(
                uid = uid,
                proposed = references,
                otherReferences = index.owners,
                indexComplete = index.complete,
                remoteDeleteAuthorized = remotePurgeEnabled,
                // A tombstone cannot be rewritten through the mutation ledger (`updateReel` rejects a
                // deleted row), so an object deleted for one would stay referenced forever — remotely and
                // in the cloud document. Retention is the only state that is honest about that.
                referenceClearPossible = reel.deletedAtMs == null
            ),
            // A transport that throws is an unknown, never a deletion: `Refused` carries the reason onward
            // as MEDIA_DELETE_UNCONFIRMED:TRANSPORT_ERROR and the batch stays owed.
            delete = { key ->
                runCatching { transport.delete(key) }
                    .getOrElse { R2Transfer.Result.Refused("TRANSPORT_ERROR", 0) }
            },
            clearReferences = {
                // The command id carries a digest of exactly the references this batch removes, mirroring
                // `commitReference`'s digest-keyed command: an earlier clear that is still owed cloud
                // acknowledgement must never replay as `AlreadyApplied` for a *different* reference set,
                // because that would report Cleared, discard the local bytes, and leave the row naming
                // objects that are gone.
                val token = MediaPurge.clearToken(reelId, references)
                guardedWrite {
                    LocalWriteStore(db).updateReel(uid, "media-purge:$reelId:$token", reelId) { old ->
                        old.copy(mediaJson = MediaWire.withoutReferences(old.mediaJson))
                    }
                }.let { it is WriteResult.Applied || it is WriteResult.AlreadyApplied }
            },
            discardLocal = { channels.discard(scope, reelId) },
            log = log
        )
        when (outcome) {
            MediaPurge.Outcome.Nothing -> MediaReport(reasons = listOf(MediaPurge.NOTHING_TO_PURGE))
            is MediaPurge.Outcome.Cleared -> MediaReport(
                skipped = 0,
                reasons = listOf("MEDIA_OBJECTS_DELETED=${outcome.keys.size}")
            )
            is MediaPurge.Outcome.Retained -> MediaReport(
                skipped = outcome.keys.size,
                retained = outcome.keys.size,
                reasons = outcome.reasons
            )
            is MediaPurge.Outcome.Unconfirmed -> MediaReport(
                failed = outcome.keys.size,
                skipped = outcome.keys.size,
                retained = outcome.keys.size,
                reasons = outcome.reasons
            )
            is MediaPurge.Outcome.ClearRefused -> MediaReport(
                failed = 1,
                retained = outcome.keys.size,
                reasons = listOf(MediaPurge.CLEAR_REFUSED)
            )
        }
    }

    /**
     * Every other row of this account that names a persisted object, tombstones included: a deleted
     * reel is recoverable until its deletion is acknowledged, and a live reel sharing bytes with the
     * reel being purged is the exact loss this index exists to prevent.
     *
     * Bounded, and [ReferenceIndex.complete] is false when the bound was reached — an incomplete index
     * can rule out nothing, so it forces retention rather than permitting deletion. The scan reads full
     * rows rather than a projection because Room needs no second mapping type for a sweep this rare.
     *
     * Scope note: this is the *reel* reference set only. `media_ledger` (`ownerUid`, `reelId`,
     * `relativeStorageKey`, `sha256`) is a second local record that can name media storage, and the media
     * tier does not read it here. A key named only by a ledger row is therefore invisible to this index,
     * which is one of the reasons remote deletion stays unauthorized (`docs/MEDIA_PURGE_RETENTION.md` §6).
     */
    private suspend fun referenceIndex(excluding: String): ReferenceIndex {
        val dao = db.libraryDao()
        val rows = dao.reelsIncludingDeleted(uid, MAX_REFERENCE_SCAN)
        val owners = LinkedHashMap<R2ObjectKey, MutableList<String>>()
        for (row in rows) {
            if (row.id == excluding) continue
            for (key in persistedKeys(row.mediaJson)) {
                owners.getOrPut(key) { mutableListOf() }.add(row.id)
            }
        }
        val complete = rows.size < MAX_REFERENCE_SCAN &&
            runCatching { dao.ownedReelCount(uid) }.getOrDefault(MAX_REFERENCE_SCAN + 1) <= MAX_REFERENCE_SCAN
        return ReferenceIndex(owners, complete)
    }

    private data class ReferenceIndex(val owners: Map<R2ObjectKey, List<String>>, val complete: Boolean)

    // -------------------------------------------------------------------------------- one slot

    private sealed interface SlotOutcome {
        data class Published(val uploads: Int) : SlotOutcome
        /** Already at rest: nothing to upload, nothing wrong. */
        data object Settled : SlotOutcome
        data class Problem(val code: String) : SlotOutcome
    }

    private suspend fun publish(transport: R2Transfer, reel: ReelEntity, slot: MediaSlot): SlotOutcome {
        if (MediaWire.isPersisted(reel.mediaJson, slot)) return SlotOutcome.Settled
        val local = channels.read(scope, reel.id, slot) ?: return SlotOutcome.Settled
        val bytes = runCatching { local.file.readBytes() }.getOrNull()
            ?: return SlotOutcome.Problem("MEDIA_UNREADABLE")
        if (bytes.size > slot.maxBytes) return SlotOutcome.Problem("OBJECT_TOO_LARGE")
        if (!R2ObjectKey.isAllowedMime(slot.kind, local.mime)) return SlotOutcome.Problem("UNSUPPORTED_MIME")
        val digest = sha256HexOf(bytes)
        val recorded = channels.manifest(scope, reel.id).optJSONObject(slot.wire)?.soft("sha256")
        // The bytes on disk must still be the bytes that were adopted; a mismatch means the file changed
        // underneath us, and uploading it would attach a digest the manifest never agreed to.
        if (recorded != null && recorded != digest) return SlotOutcome.Problem("MEDIA_DIGEST_DRIFT")
        val key = runCatching { R2ObjectKey.allocate(uid, slot.kind, digest, local.mime) }.getOrNull()
            ?: return SlotOutcome.Problem("INVALID_OBJECT_ID")

        var uploads = 0
        when (val stored = transport.put(uid, key, local.mime, bytes)) {
            is R2Transfer.Result.Stored -> uploads = 1
            is R2Transfer.Result.Retrieved -> uploads = 1
            is R2Transfer.Result.Refused -> {
                // The object stays exactly where it is. It is addressed by its digest, so these bytes may
                // be another reel's only cloud copy, and the Worker's DELETE has no reference check that
                // could tell us otherwise. An orphan is a cost; deleting a shared object is data loss.
                return SlotOutcome.Problem(stored.code)
            }
            is R2Transfer.Result.Corrupt -> return SlotOutcome.Problem("UPLOAD_CORRUPT")
            R2Transfer.Result.AuthRequired -> return SlotOutcome.Problem("AUTH_REQUIRED")
            is R2Transfer.Result.Retryable -> return SlotOutcome.Problem("RETRYABLE_${stored.status}")
            R2Transfer.Result.Gone -> return SlotOutcome.Problem("UPLOAD_LOST")
        }

        // Read back before publishing: a receipt is evidence that the request was accepted, and this is
        // the only place that proves the round trip produced the same bytes.
        val retrieved = transport.get(key, digest)
        val echoed = (retrieved as? R2Transfer.Result.Retrieved)?.bytes
        if (echoed == null || !echoed.contentEquals(bytes)) {
            // Never publish a reference to bytes we could not reproduce, and never destroy what is under
            // the key to make the failure tidy: the local bytes are still held, so a retry can re-upload
            // them, and anything else sharing this content-addressed object keeps its cloud copy.
            log("media ${MediaPurge.OBJECT_RETAINED} slot=${slot.wire} reason=unverified-readback")
            return SlotOutcome.Problem(
                when (retrieved) {
                    is R2Transfer.Result.AuthRequired -> "AUTH_REQUIRED"
                    is R2Transfer.Result.Refused -> retrieved.code
                    is R2Transfer.Result.Retryable -> "RETRYABLE_${retrieved.status}"
                    is R2Transfer.Result.Corrupt -> "READBACK_DIGEST_MISMATCH"
                    R2Transfer.Result.Gone -> "READBACK_GONE"
                    is R2Transfer.Result.Stored -> "READBACK_DIGEST_MISMATCH"
                    is R2Transfer.Result.Retrieved -> "READBACK_BYTE_MISMATCH"
                }
            )
        }

        val committed = commitReference(reel, slot, key, local.mime, bytes.size.toLong(), digest)
        when (committed) {
            CommitOutcome.Applied -> Unit
            // A review/action became durable before the reference commit. The object is an orphan,
            // the local bytes stay, and the next pass re-evaluates the pin rather than forcing the
            // review stale.
            CommitOutcome.Pinned -> return SlotOutcome.Problem("MEDIA_RECOVERY_PINNED")
            is CommitOutcome.Refused -> return SlotOutcome.Problem(committed.reason)
        }
        // Only now may the local copy go: the durable record of the object exists in both R2 and Room.
        channels.forget(scope, reel.id, slot)
        return SlotOutcome.Published(uploads)
    }

    private sealed interface CommitOutcome {
        data object Applied : CommitOutcome
        data object Pinned : CommitOutcome
        data class Refused(val reason: String) : CommitOutcome
    }

    private suspend fun commitReference(
        reel: ReelEntity,
        slot: MediaSlot,
        key: R2ObjectKey,
        mime: String,
        size: Long,
        digest: String
    ): CommitOutcome {
        val persistedAt = Instant.ofEpochMilli(now()).toString()
        val change = { old: ReelEntity ->
            old.copy(mediaJson = MediaWire.withPersistent(old.mediaJson, slot, key, mime, size, digest, persistedAt))
        }
        return when (val result = guardedWrite {
            // The pin check runs inside this write transaction; see [LocalWriteStore.updateReelUnlessPinned].
            LocalWriteStore(db).updateReelUnlessPinned(uid, "media:${reel.id}:${slot.wire}:$digest", reel.id, change)
        }) {
            is WriteResult.Applied, is WriteResult.AlreadyApplied -> CommitOutcome.Applied
            is WriteResult.Rejected -> {
                if (result.reason == RejectReason.MEDIA_RECOVERY_PINNED) {
                    CommitOutcome.Pinned
                } else {
                    log("media commit refused reel=${reel.id} slot=${slot.wire} reason=${result.reason}")
                    CommitOutcome.Refused(result.reason.name)
                }
            }
        }
    }

    private suspend fun <T> guardedWrite(block: suspend () -> T): T =
        session?.guarded(block) ?: block()

    // ---------------------------------------------------------------------------------- JSON

    private fun persistedKeys(reel: ReelEntity): List<R2ObjectKey> = persistedKeys(reel.mediaJson)

    /** Same read for a bare `media` document, so the retention index needs no entity to be built. */
    private fun persistedKeys(mediaJson: String): List<R2ObjectKey> {
        val media = runCatching { JSONObject(mediaJson) }.getOrNull() ?: return emptyList()
        return MediaSlot.entries.mapNotNull { slot ->
            val value = media.optJSONObject(slot.wire)?.optJSONObject("persistent")?.soft("object_key")
            value?.let { runCatching { R2ObjectKey.parse(it) }.getOrNull() }
        }.filter { it.sameOwnerAs(uid) }
    }

    private companion object {
        /** Small on purpose: one pass must not hold more than a couple of videos' worth of bytes. */
        const val DEFAULT_LIMIT = 4

        /** Rows one retention scan reads. Past this the index is incomplete, so nothing may be deleted. */
        const val MAX_REFERENCE_SCAN = 2_000
        const val TAG = "ReelioMedia"
    }
}

/**
 * The `media` column's wire shape, in one place so it can be tested without a database.
 *
 * `ReelEntity.mediaJson` is read back through `ReelDto`, which enforces
 * `(state == PERSISTED) == (persistent != null)` and requires a positive `size_bytes`. A writer that
 * invents its own shape therefore corrupts a row the library cannot open, so every read and write of
 * that document goes through here rather than through an ad-hoc [JSONObject].
 */
internal object MediaWire {

    fun isPersisted(mediaJson: String, slot: MediaSlot): Boolean =
        runCatching { JSONObject(mediaJson).optJSONObject(slot.wire)?.optJSONObject("persistent") }.getOrNull() != null

    /** Returns [mediaJson] unchanged when the slot already carries a reference: never overwrite one. */
    fun withPersistent(
        mediaJson: String,
        slot: MediaSlot,
        key: R2ObjectKey,
        mime: String,
        size: Long,
        digest: String,
        persistedAt: String
    ): String {
        val media = runCatching { JSONObject(mediaJson) }.getOrDefault(JSONObject())
        if (media.optJSONObject(slot.wire)?.optJSONObject("persistent") != null) return media.toString()
        media.put(
            slot.wire,
            JSONObject()
                .put("state", "persisted")
                .put("source_url", JSONObject.NULL)
                .put("source_expires_at", JSONObject.NULL)
                .put(
                    "persistent",
                    JSONObject()
                        .put("storage", "r2")
                        .put("bucket", "primary")
                        .put("object_key", key.value)
                        .put("mime_type", mime)
                        .put("size_bytes", size)
                        .put("persisted_at", persistedAt)
                        .put("sha256", digest)
                )
        )
        return media.toString()
    }

    /** Removes every persisted slot, leaving unrelated keys of the document alone. */
    fun withoutReferences(mediaJson: String): String {
        val media = runCatching { JSONObject(mediaJson) }.getOrDefault(JSONObject())
        MediaSlot.entries.forEach { media.remove(it.wire) }
        return media.toString()
    }
}

private fun String.isCanonicalUuid(): Boolean =
    runCatching { UUID.fromString(this).toString() == lowercase() }.getOrDefault(false)

private fun JSONObject.soft(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

internal fun sha256OfFile(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

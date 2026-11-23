package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.SyncStates
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The production seam between the local library and the cloud knowledge tier.
 *
 * Each of the six collaborators was previously missing or only exercised by tests; this class is what
 * makes them one pipeline while keeping Room the source of truth:
 *
 * ```
 *  user edit ──► Room (durable, one transaction) ──► KnowledgeSyncBridge.publish
 *                                                └─► durable outbox ──► SyncEngine
 *  remote pull ─► KnowledgeSyncBridge.applyRemote ──► guard + evidence ──► Room
 * ```
 *
 * The rules it enforces, in order:
 *
 *  - **Local first, always.** Nothing here writes to Room for an outbound change; the row already exists
 *    before [publish] is called, so a failed publish cannot lose the user's edit.
 *  - **No unsynced state is invented.** If the row is already acknowledged at its own revision, [publish]
 *    is a no-op. Re-publishing an unchanged row is exactly how a naive implementation creates an
 *    infinite edit loop between two devices.
 *  - **Deletes are tombstones, never payloads.** A deleted row publishes delete semantics; a payload
 *    describing a deleted row is not a shape the wire allows.
 *  - **Bytes before metadata.** Oversize content is uploaded first and the payload is then re-derived.
 *    A metadata document referencing an object nobody uploaded is worse than a late document.
 *  - **Offline is not an error.** A transient upload failure leaves the work item pending and returns
 *    [Publish.Pending]; the durable outbox owns retries, so no attempt is lost or double-counted.
 *  - **A pull never overwrites newer local work.** The guards in [applyRemote] decide, not arrival
 *    order: an unacknowledged reel edit, any unsettled note (deleted included), a held local
 *    deletion, or an in-flight request each turn the delivery into durable conflict evidence instead
 *    of a write. A payload from a future schema is refused rather than partially applied.
 *  - **Account isolation is asserted, not assumed.** The outbox's uid must equal the caller's, so a bug
 *    cannot publish one account's row into another account's namespace.
 *
 * This class is deliberately not wired into `LibraryRepositoryProvider` yet: the activation gate stays
 * closed until device-level verification passes, and opening the gate is a separate, deliberate act.
 */
class KnowledgeSyncBridge(
    private val outbox: Outbox,
    private val local: LocalStore,
    private val transfer: R2Transfer,
    /** Raw bytes for a mapper slot, or null when this device does not hold them. */
    private val content: ContentSource,
    /** Objects this device knows are already durable in R2, addressed by digest. */
    private val registry: ObjectRegistry,
    private val snapshotBackoff: suspend (Int) -> Unit = { attempt -> kotlinx.coroutines.delay(10L shl attempt) }
) {
    /** The durable outbox, as the bridge needs it. */
    interface Outbox {
        val uid: String
        val clearsSnapshotBlocksAtomically: Boolean get() = false

        /** Commits the record's current revision as a pending operation and returns its id. */
        suspend fun publish(id: String, payload: JsonObject): String

        suspend fun publishSnapshot(snapshot: KnowledgeSnapshot, payload: JsonObject, delete: Boolean): String =
            if (delete) tombstone(snapshot.reel.id) else publish(snapshot.reel.id, payload)

        /** Commits a deletion. The payload of a tombstone is always empty. */
        suspend fun tombstone(id: String): String

        /**
         * Whether the cloud already holds this record's deletion.
         *
         * This is a *base-table* question, not a local-row question: no local field changes when a
         * tombstone is acknowledged, so without asking the base table the bridge would re-enqueue the
         * same deletion on every sync run for the life of the install.
         */
        suspend fun tombstoneAcknowledged(id: String): Boolean

        /** Whether a DELETE for this id has a remote document to tombstone at all. */
        suspend fun remoteBaseKnown(id: String): Boolean

        /**
         * Whether this record's only wire history is a terminal `REJECTED` knowledge operation.
         *
         * REJECTED is final — the dispatcher produced it for a rules rejection or a malformed
         * receipt and it will never be retried or acknowledged. Treating it as outstanding work
         * would silently freeze the record forever (never re-offered, never counted, no marker),
         * so the bridge reports it as a visible held state until an explicit review resolves it.
         */
        suspend fun hasTerminalRejectedOperation(id: String): Boolean

        /**
         * The remote revision of the confirmed deletion of this record, or null when the base table
         * holds no knowledge tombstone for it.
         *
         * Publishing an unchanged-but-dirty record against a known remote deletion throws
         * `TOMBSTONED` in the durable store. That exception is not a retryable state — the revision
         * here is what makes the block *recordable* as conflict evidence instead of a crash loop.
         */
        suspend fun remoteTombstoneRevision(id: String): Long?

        /**
         * Whether this record still has wire work outstanding: an operation that has not reached a
         * terminal state, or a held draft awaiting review.
         *
         * Inbound decisions consult this because an in-flight operation carries a snapshot of the
         * record as it was when the request was built. Applying a pulled document while that request
         * is unresolved would replace rows the acknowledged request may still describe, so a receipt
         * would then certify bytes the local library no longer holds.
         */
        suspend fun hasUnresolvedOperation(id: String): Boolean
    }

    /** The local library, narrowed so the bridge cannot reach into unrelated tables. */
    interface LocalStore {
        /** Run the entire inbound read/decision/write as one transaction when backed by Room. */
        suspend fun <T> inbound(block: suspend () -> T): T = block()
        suspend fun reel(uid: String, id: String): ReelEntity?
        suspend fun notes(uid: String, reelId: String): List<NoteEntity>

        /**
         * The knowledge tier's own applied remote revision, or 0 when nothing was applied.
         *
         * Knowledge staleness must never be answered from `reel.remoteVersion`: that field is the
         * metadata document's counter, and comparing the two let a high metadata revision hide a
         * lower knowledge revision forever.
         */
        suspend fun knowledgeRevision(uid: String, id: String): Long = 0L

        /** Records a fully represented knowledge observation in the same inbound transaction. */
        suspend fun recordKnowledgeObservation(uid: String, reelId: String, revision: Long, deleted: Boolean) = Unit
        suspend fun snapshot(uid: String, id: String): KnowledgeSnapshot? {
            val reel = reel(uid, id) ?: return null
            val notes = notes(uid, id)
            return KnowledgeSnapshot(reel, notes, null, emptyList(), null, notes.size >= liveNoteCount(uid, id))
        }
        suspend fun snapshotBytes(snapshot: KnowledgeSnapshot, slot: String): ByteArray? = null
        suspend fun protectUnprocessedBase(snapshot: KnowledgeSnapshot): Boolean = false
        val usesSnapshotBytes: Boolean get() = false
        /** Includes locally deleted notes and is not limited to a page of live notes. */
        suspend fun hasUnsettledNotes(uid: String, reelId: String): Boolean

        /**
         * T12/T06: a committed Save-as-New archived this source as read-only recovery history. No
         * later inbound document may change the bytes that were archived; the remote fact stays in
         * the base table and the delivery becomes durable evidence instead.
         */
        suspend fun isSourceArchived(uid: String, reelId: String): Boolean = false

        /**
         * T09: whether this device can safely infer deletion from [wireNoteIds].
         *
         * Returns a durable hold code instead of guessing when the local live set cannot be compared
         * completely, or when a device-only body makes the note's ownership ambiguous. An absent wire
         * id is never by itself proof that a note may be removed.
         */
        suspend fun noteAbsenceHold(uid: String, reelId: String, wireNoteIds: Set<String>, nowMs: Long): String? = null

        /** T09: soft-deletes clean managed notes proven absent from a complete supported document. */
        suspend fun reconcileAbsentNotes(uid: String, reelId: String, wireNoteIds: Set<String>, nowMs: Long) = Unit

        /** Upserts the pulled row and its notes; the implementation must do so in one transaction. */
        suspend fun apply(applied: RoomKnowledgeMapper.Inbound.Applied)

        /**
         * Durably records that [id] was deleted at [revision].
         *
         * This is not the same as flipping a row: a delete can arrive for a record this device never
         * stored, and without a marker an older payload replayed later would insert it again. The
         * marker is what makes a deletion survive an out-of-order pull.
         */
        suspend fun tombstone(uid: String, id: String, revision: Long, nowMs: Long)

        /** The highest delete revision recorded for [id], or null when it was never deleted. */
        suspend fun tombstoneRevision(uid: String, id: String): Long?

        /**
         * Durably records that a remote delivery at [remoteRevision] was refused because local work
         * (or an in-flight snapshot) owns the record, together with the remote evidence and a pointer
         * snapshot of what was protected.
         *
         * The record is keyed by `(owner, reelId, remoteRevision, remoteDeleted)` and an existing row
         * is never overwritten: repeated delivery of the same remote state is idempotent, and the
         * earliest observation stays intact. The write must happen in the same fenced transaction as
         * the inbound decision that produced it, so a decision that survives cannot lose its evidence.
         * Returns true when the row was newly recorded.
         */
        suspend fun recordProtectedConflict(
            uid: String,
            reelId: String,
            remoteRevision: Long,
            remoteDeleted: Boolean,
            reason: String,
            remoteEvidence: String,
            localSnapshot: String
        ): Boolean

        /**
         * The highest remote revision already persisted as protected evidence for [reelId], or null
         * when nothing was ever observed for it. Remote-versus-remote only: it is never compared with
         * a local revision counter.
         */
        suspend fun lastObservedRemoteRevision(uid: String, reelId: String): Long?

        /**
         * Durably marks that this record's *local* state cannot currently be mapped for publication
         * ([code] is the refusal: an oversize set, a mapping that never converges, a delete whose
         * remote counterpart never existed).
         *
         * The marker is stored at remote revision 0 — no real remote state is ever revision 0 — so
         * it cannot collide with observed-revision evidence and cannot be mistaken for one. Its job
         * is the fairness contract: a permanently refused record must yield the head slots of the
         * bounded selection window to records that can move, while remaining visible and durable
         * rather than clean. A publish that gets through must clear it ([clearLocalBlock]).
         */
        suspend fun recordLocalBlock(uid: String, reelId: String, code: String)
        suspend fun recordSnapshotBlock(snapshot: KnowledgeSnapshot, code: String): Boolean {
            val uid = snapshot.reel.userId
            if (snapshot(uid, snapshot.reel.id) != snapshot) return false
            recordLocalBlock(uid, snapshot.reel.id, code)
            return true
        }

        /** Removes the local-block marker once the record actually reached the outbox. */
        suspend fun clearLocalBlock(uid: String, reelId: String)

        /**
         * The number of live notes this owner holds for [reelId], unbounded by any page size.
         *
         * [notes] is a page, and a page is not a complete set: publishing decides against the count,
         * so a record whose notes were truncated at the page limit is refused rather than mapped from
         * a partial set.
         */
        suspend fun liveNoteCount(uid: String, reelId: String): Int
    }

    /**
     * The bytes for one overflow slot of one record.
     *
     * The record id is part of the contract because a slot name alone (`summary:ar`, `note:<id>`,
     * `transcript`) does not identify which reel it belongs to. Without it a production implementation
     * could only guess, and a wrong guess would upload another record's text under this digest.
     */
    fun interface ContentSource {
        suspend fun bytes(reelId: String, slot: String): ByteArray?
    }

    interface ObjectRegistry {
        fun find(sha256: String): RoomKnowledgeMapper.StoredObject?

        /**
         * Makes one uploaded object's digest -> key mapping durable.
         *
         * Suspending is part of the contract (T08): a blocking bridge into Room froze the caller
         * and made cancellation and storage failure indistinguishable. The write must reach the
         * guarded store **before** the in-memory cache answers `find`, so an enqueue can never be
         * built from a reference that would not survive process death.
         */
        suspend fun remember(sha256: String, stored: RoomKnowledgeMapper.StoredObject)
    }

    sealed interface Publish {
        /** Enqueued in the durable outbox; survives process death. */
        data class Enqueued(val operationId: String) : Publish

        /** Nothing to do: the row is already acknowledged at this revision. */
        data object Unchanged : Publish

        /** Objects could not be uploaded yet. The outbox is untouched; retry when online. */
        data class Pending(val objects: List<RoomKnowledgeMapper.MissingObject>) : Publish

        /**
         * The store kept the draft but did not queue it, because an earlier edit to the same record is
         * still unresolved and needs review. Nothing travels this run, and saying "published" here would
         * make a stuck record look synced.
         */
        data object Held : Publish

        /** Permanently unpublishable. Never enqueued: the outbox would retry it forever. */
        data class Rejected(val code: String) : Publish
    }

    sealed interface Apply {
        data class Applied(val revision: Long) : Apply

        /** This device already has this revision (or newer). Nothing was written. */
        data object IgnoredStale : Apply

        /** Local work (including a local tombstone) is newer than the document. */
        data object KeptLocal : Apply

        /** Written by a newer client; local data is left untouched. */
        data class UnsupportedSchema(val version: Long) : Apply

        data class Rejected(val code: String) : Apply
    }

    // ---------------------------------------------------------------------------------------------
    // outbound
    // ---------------------------------------------------------------------------------------------

    suspend fun publish(uid: String, id: String): Publish {
        require(uid == outbox.uid) { "ACCOUNT_MISMATCH" }
        repeat(MAX_SNAPSHOT_ATTEMPTS) { attempt ->
            val snapshot = local.snapshot(uid, id) ?: return Publish.Rejected("UNKNOWN_REEL")
            val result = publishSnapshot(uid, id, snapshot)
            if (result != null) return result
            if (attempt + 1 < MAX_SNAPSHOT_ATTEMPTS) snapshotBackoff(attempt)
        }
        return Publish.Rejected("SNAPSHOT_CHANGED")
    }

    private suspend fun publishSnapshot(uid: String, id: String, snapshot: KnowledgeSnapshot): Publish? {
        val reel = snapshot.reel
        if ((reel.deletedAtMs != null || !isSettled(reel) || local.hasUnsettledNotes(uid, id)) &&
            local.protectUnprocessedBase(snapshot)) return Publish.Held
        if (reel.deletedAtMs != null) {
            // Acknowledged deletes are settled. Enqueuing again would be an unbounded outbox loop, and
            // the store would refuse it anyway with TOMBSTONED.
            if (outbox.tombstoneAcknowledged(id)) return Publish.Unchanged
            if (!outbox.remoteBaseKnown(id)) {
                // The cloud has never received this record: a DELETE against a document that does not
                // exist is refused by the wire contract (`NO_CONFIRMED_BASE`) and was thrown at every
                // retry pass with no durable trace. The refusal is decided here, visibly: if a CREATE
                // for this id is still outstanding it will either land (making a real tombstone due,
                // which a later pass enqueues) or be retired by its owner's review. Nothing published
                // here; the block is recorded as durable, head-yielding evidence.
                if (!local.recordSnapshotBlock(snapshot, "NO_REMOTE_TOMBSTONE_TARGET")) return null
                return Publish.Rejected("NO_REMOTE_TOMBSTONE_TARGET")
            }
            if (local.snapshot(uid, id) != snapshot) return null
            val tombstoneOperationId = enqueueSnapshot(snapshot, buildJsonObject { }, delete = true)
            if (tombstoneOperationId == STALE) return null
            if (tombstoneOperationId in STORE_REFUSALS) return Publish.Rejected(tombstoneOperationId)
            if (tombstoneOperationId == QUEUE_FULL) return Publish.Rejected(QUEUE_FULL)
            // Same honesty as the live branch: "HELD" is the store declining to enqueue (an
            // unresolved predecessor), never an enqueued deletion.
            if (tombstoneOperationId == HELD) return Publish.Held
            // A previously refused delete ("no remote target") has just been disproven: the CREATE
            // landed and the tombstone queued. The marker must not outlive its refutation.
            if (!outbox.clearsSnapshotBlocksAtomically) local.clearLocalBlock(uid, id)
            return Publish.Enqueued(tombstoneOperationId)
        }
        if (isSettled(reel) && !local.hasUnsettledNotes(uid, id)) return Publish.Unchanged
        val notes = snapshot.notes
        val remoteDeletedRevision = outbox.remoteTombstoneRevision(id)
        if (remoteDeletedRevision != null) {
            // A confirmed remote tombstone outranks every same-ID local edit. Asking the durable store
            // anyway is how a blocked record became a `TOMBSTONED` exception on every retry pass,
            // remembered nowhere. The same-ID delete is final: refuse visibly, and make the block
            // durable so restart and re-selection both see why this record cannot publish.
            local.recordProtectedConflict(
                uid, id, remoteDeletedRevision, remoteDeleted = true,
                reason = "REMOTE_TOMBSTONE_BLOCKS_PUBLISH",
                remoteEvidence = remoteEvidence(remoteDeletedRevision, deleted = true, observedAtMs = null),
                localSnapshot = localSnapshot(uid, id, reel, notes)
            )
            return Publish.Rejected("REMOTE_TOMBSTONED")
        }
        // A page is not a complete set. If the note read was capped, publishing what the page held
        // would send a document whose note list the cloud could never reconcile against the record.
        if (!snapshot.complete) {
            if (!local.recordSnapshotBlock(snapshot, "NOTE_SET_INCOMPLETE")) return null
            return Publish.Rejected("NOTE_SET_INCOMPLETE")
        }
        if (outbox.hasTerminalRejectedOperation(id)) {
            // The record's last wire attempt was terminally rejected — never retried, never
            // acknowledged, and not something this pass can fix by asking again. The design's
            // answer for that state is explicit review (M5), not silence: report Held (the outbox
            // is not being retried here either) and make the reason durable and head-yielding. A
            // REJECTED operation must never re-offer-forever invisibly (selection exclusion) nor
            // re-enqueue against terminal history (the store's held check already refuses that).
            if (!local.recordSnapshotBlock(snapshot, "TERMINAL_OPERATION_AWAITING_REVIEW")) return null
            return Publish.Held
        }

        repeat(MAX_UPLOAD_PASSES) {
            val catalog = RoomKnowledgeMapper.ObjectCatalog { digest -> registry.find(digest) }
            when (val outbound = RoomKnowledgeMapper.toPayload(reel, notes, catalog)) {
                is RoomKnowledgeMapper.Outbound.Ready -> {
                    if (local.snapshot(uid, id) != snapshot) return null
                    if (!KnowledgeReferenceOwnership.isOwned(outbound.payload, uid)) {
                        if (!local.recordSnapshotBlock(snapshot, "CROSS_OWNER_OBJECT_REFERENCE")) return null
                        return Publish.Rejected("CROSS_OWNER_OBJECT_REFERENCE")
                    }
                    if (!KnowledgeContentCompleteness.isComplete(snapshot, outbound.payload)) {
                        if (!local.recordSnapshotBlock(snapshot, "REMOTE_CONTENT_NOT_MATERIALIZED")) return null
                        return Publish.Rejected("REMOTE_CONTENT_NOT_MATERIALIZED")
                    }
                    val operationId = enqueueSnapshot(snapshot, outbound.payload, delete = false)
                    if (operationId == STALE) return null
                    if (operationId in STORE_REFUSALS) return Publish.Rejected(operationId)
                    if (operationId == QUEUE_FULL) return Publish.Rejected(QUEUE_FULL)
                    if (operationId == HELD) return Publish.Held
                    // Whatever refusal marked this record before has just been disproven by a payload
                    // that reached the durable store — the marker must not outlive its evidence.
                    if (!outbox.clearsSnapshotBlocksAtomically) local.clearLocalBlock(uid, id)
                    // "HELD" is the store's way of saying "draft kept, nothing queued". Reporting it as
                    // enqueued would make a record that is stuck behind an unresolved conflict look
                    // synced, which is precisely the silent loss this bridge exists to prevent.
                    return if (operationId == HELD) Publish.Held else Publish.Enqueued(operationId)
                }

                is RoomKnowledgeMapper.Outbound.Rejected -> {
                    if (!local.recordSnapshotBlock(snapshot, outbound.code)) return null
                    return Publish.Rejected(outbound.code)
                }

                is RoomKnowledgeMapper.Outbound.NeedsObjects -> {
                    val pending = mutableListOf<RoomKnowledgeMapper.MissingObject>()
                    for (item in outbound.missing) {
                        when (val uploaded = upload(uid, snapshot, item)) {
                            Upload.Done -> Unit
                            Upload.Retry -> pending += item
                            is Upload.Refused -> {
                                if (!local.recordSnapshotBlock(snapshot, uploaded.code)) return null
                                return Publish.Rejected(uploaded.code)
                            }
                        }
                    }
                    if (pending.isNotEmpty()) {
                        if (local.snapshot(uid, id) != snapshot) return null
                        return Publish.Pending(pending)
                    }
                }
            }
        }
        // Every upload succeeded yet the payload still is not derivable: a contract bug, not a
        // transient state, so it must not sit in the outbox being retried forever.
        if (!local.recordSnapshotBlock(snapshot, "MAPPING_NOT_CONVERGED")) return null
        return Publish.Rejected("MAPPING_NOT_CONVERGED")
    }

    private suspend fun enqueueSnapshot(snapshot: KnowledgeSnapshot, payload: JsonObject, delete: Boolean): String = try {
        outbox.publishSnapshot(snapshot, payload, delete)
    } catch (failure: IllegalStateException) {
        if (failure.message != QUEUE_FULL) throw failure
        if (local.recordSnapshotBlock(snapshot, QUEUE_FULL)) QUEUE_FULL else STALE
    } catch (failure: IllegalArgumentException) {
        // An account mismatch is a caller bug and must escape. Every other store-level refusal
        // (document budget, malformed id/media, an unexpected shape guard) is a per-record outcome:
        // it becomes a durable, head-yielding block and the batch continues. Letting it escape was
        // how one oversize record could kill the periodic cloud pass before any evidence existed.
        if (failure.message == "ACCOUNT_MISMATCH") throw failure
        val code = failure.message?.takeIf { it in STORE_REFUSALS } ?: STORE_REFUSED
        if (local.recordSnapshotBlock(snapshot, code)) code else STALE
    }

    /**
     * True when the row itself reports that nothing local is outstanding for it.
     *
     * M2 requirement 5 removed the numeric clauses this predicate used to carry
     * (`revision <= baseRemoteVersion`, `remoteVersion <= baseRemoteVersion`): the local revision
     * counter and the Firebase document revision are independent counters, and ordering between them
     * proved nothing about whether a specific local edit had been acknowledged. What does prove it is
     * the ledger state the write and acknowledgement paths own: every content-mutating local write
     * marks the row pending, and only an acknowledgement marks it settled.
     */
    private fun isSettled(reel: ReelEntity): Boolean = reel.syncState == SyncStates.SYNCED

    private sealed interface Upload {
        data object Done : Upload
        data object Retry : Upload
        data class Refused(val code: String) : Upload
    }

    /**
     * Uploads one work item under a content-addressed key, so retrying the same bytes lands on the same
     * object instead of creating a second copy.
     */
    private suspend fun upload(uid: String, snapshot: KnowledgeSnapshot, item: RoomKnowledgeMapper.MissingObject): Upload {
        if (item.sha256.isEmpty()) return Upload.Refused("OBJECT_DIGEST_UNKNOWN")
        val bytes = if (local.usesSnapshotBytes) local.snapshotBytes(snapshot, item.slot) else content.bytes(snapshot.reel.id, item.slot)
        if (bytes == null) return Upload.Refused("CONTENT_NOT_ON_DEVICE")
        // The digest is the object's identity; bytes that do not hash to it are not the bytes we meant.
        if (sha256HexOf(bytes) != item.sha256) return Upload.Refused("CONTENT_DIGEST_MISMATCH")
        val key = R2ObjectKey.allocate(uid, item.kind, item.sha256, item.mime)
        return when (val result = transfer.put(uid, key, item.mime, bytes)) {
            is R2Transfer.Result.Stored -> {
                registry.remember(item.sha256, RoomKnowledgeMapper.StoredObject(key, item.mime, bytes.size.toLong(), item.sha256))
                Upload.Done
            }
            R2Transfer.Result.AuthRequired, is R2Transfer.Result.Retryable -> Upload.Retry
            is R2Transfer.Result.Refused -> Upload.Refused(result.code)
            // A put cannot answer with a read outcome; if it somehow does, retrying the identical
            // content-addressed bytes is the safe convergence, and a `when` without else keeps a new
            // terminal subtype from silently inheriting that answer.
            R2Transfer.Result.Gone, is R2Transfer.Result.Retrieved, is R2Transfer.Result.Corrupt -> Upload.Retry
        }
    }

    // ---------------------------------------------------------------------------------------------
    // inbound
    // ---------------------------------------------------------------------------------------------

    /**
     * Applies one pulled knowledge document. Revision and tombstone decisions are made here; the
     * field-level mapping stays in [RoomKnowledgeMapper].
     *
     * Every refusal to overwrite is *recorded* before it is returned, inside the same owner-fenced
     * transaction as the decision ([KnowledgeSyncBridge.LocalStore.inbound]). Protection that lived
     * only in the return value was indistinguishable from inaction after a restart, and a repeat
     * delivery could not tell "never seen" from "seen and refused": the persisted observation answers
     * both, keyed exactly by the remote identity that produced it.
     */
    suspend fun applyRemote(uid: String, id: String, payload: JsonObject, revision: Long, nowMs: Long): Apply = local.inbound {
        require(uid == outbox.uid) { "ACCOUNT_MISMATCH" }
        val existing = local.reel(uid, id)
        // Staleness is answered purely in the remote domain: the last revision this library
        // acknowledged, and the highest revision already persisted as protected evidence. The local
        // revision counter never enters this comparison (M2 requirement 5).
        val observed = local.lastObservedRemoteRevision(uid, id)
        // Knowledge-domain only: the applied knowledge revision and the highest revision already
        // persisted as protected evidence. `existing.remoteVersion` belongs to the metadata document
        // and is deliberately not read here (T02/R09).
        if (revision <= maxOf(local.knowledgeRevision(uid, id), observed ?: -1L)) return@inbound Apply.IgnoredStale
        if (local.isSourceArchived(uid, id)) {
            local.recordProtectedConflict(
                uid, id, revision, remoteDeleted = false, reason = "RECOVERY_SOURCE_ARCHIVED",
                remoteEvidence = remoteEvidence(revision, deleted = false, observedAtMs = nowMs, payload = payload),
                localSnapshot = localSnapshot(uid, id, existing, if (existing == null) emptyList() else local.notes(uid, id))
            )
            return@inbound Apply.KeptLocal
        }

        val marker = local.tombstoneRevision(uid, id)
        val tombstoneHeld = existing?.deletedAtMs != null
        val dirtyReel = existing != null && !isSettled(existing)
        val dirtyNotes = local.hasUnsettledNotes(uid, id)
        val inFlight = outbox.hasUnresolvedOperation(id)
        if (marker != null || tombstoneHeld || dirtyReel || dirtyNotes || inFlight) {
            // Any one of these means the same ID belongs to local work right now: an unacknowledged
            // reel edit, an unacknowledged note edit or note deletion (requirement 2 covers upserts,
            // not just tombstones), a local deletion that is final until explicitly resolved, or an
            // in-flight request whose snapshot these rows still describe. The remote state becomes
            // evidence; the rows stay untouched.
            val reason = when {
                marker != null || tombstoneHeld -> "LOCAL_TOMBSTONE_VS_REMOTE_UPSERT"
                dirtyReel || dirtyNotes -> "PENDING_LOCAL_VS_REMOTE_UPSERT"
                else -> "IN_FLIGHT_VS_REMOTE_UPSERT"
            }
            val notes = if (existing == null) emptyList() else local.notes(uid, id)
            local.recordProtectedConflict(
                uid, id, revision, remoteDeleted = false, reason = reason,
                remoteEvidence = remoteEvidence(revision, deleted = false, observedAtMs = nowMs),
                localSnapshot = localSnapshot(uid, id, existing, notes)
            )
            return@inbound Apply.KeptLocal
        }

        val notes = if (existing == null) emptyList() else local.notes(uid, id)
        when (val inbound = RoomKnowledgeMapper.fromPayload(uid, id, payload, revision, nowMs, existing, notes)) {
            is RoomKnowledgeMapper.Inbound.FutureSchema -> {
                recordRejectedRemote(uid, id, revision, nowMs, "UNSUPPORTED_SCHEMA_${inbound.version}", existing, notes)
                Apply.UnsupportedSchema(inbound.version)
            }
            is RoomKnowledgeMapper.Inbound.Rejected -> {
                recordRejectedRemote(uid, id, revision, nowMs, "REMOTE_REJECTED_${inbound.code}", existing, notes)
                Apply.Rejected(inbound.code)
            }
            is RoomKnowledgeMapper.Inbound.Applied -> {
                // T08: a projection that omitted content is not an application. The full remote base
                // already lives in the base table (unchanged, including the unrepresentable fields);
                // the local rows stay untouched and the exact held slots become durable, reviewable
                // evidence. Advancing the watermark or writing the representable subset here is what
                // let a later publish send a document that had silently lost the rest.
                val slots = inbound.pendingObjects.map { it.slot } + inbound.unrepresentable
                if (slots.isNotEmpty()) {
                    val code = if (inbound.pendingObjects.isNotEmpty()) REMOTE_CONTENT_NOT_MATERIALIZED else REMOTE_UNREPRESENTABLE
                    local.recordProtectedConflict(
                        uid, id, revision, remoteDeleted = false, reason = code,
                        remoteEvidence = remoteEvidence(revision, deleted = false, observedAtMs = nowMs, slots = slots, payload = payload),
                        localSnapshot = localSnapshot(uid, id, existing, notes)
                    )
                    return@inbound Apply.Rejected(code)
                }
                // T09: a complete supported whole-document write represents the live note set, so
                // absence of a clean managed note is deletion evidence. The decision is taken in
                // this same guarded transaction, after the dirty/in-flight gates above, and the
                // mapper has already refused malformed note containers and ids.
                val wireNoteIds = inbound.notes.map { it.id }.toSet()
                val absenceHold = local.noteAbsenceHold(uid, id, wireNoteIds, nowMs)
                if (absenceHold != null) {
                    local.recordProtectedConflict(
                        uid, id, revision, remoteDeleted = false, reason = absenceHold,
                        remoteEvidence = remoteEvidence(revision, deleted = false, observedAtMs = nowMs, payload = payload),
                        localSnapshot = localSnapshot(uid, id, existing, notes)
                    )
                    return@inbound Apply.KeptLocal
                }
                local.apply(inbound)
                local.reconcileAbsentNotes(uid, id, wireNoteIds, nowMs)
                Apply.Applied(revision)
            }
        }
    }

    /** A remote document this build cannot map is a durable visible block, never a silent skip. */
    private suspend fun recordRejectedRemote(
        uid: String, id: String, revision: Long, nowMs: Long, reason: String,
        existing: ReelEntity?, notes: List<NoteEntity>
    ) {
        local.recordProtectedConflict(
            uid, id, revision, remoteDeleted = false, reason = reason,
            remoteEvidence = remoteEvidence(revision, deleted = false, observedAtMs = nowMs),
            localSnapshot = localSnapshot(uid, id, existing, notes)
        )
    }

    /**
     * Applies one pulled tombstone.
     *
     * Three outcomes, all durable: the delete is applied (marker written and, for a row this device
     * holds, marked deleted), an unacknowledged local edit or note change is retained *and recorded*,
     * or the delivery is answered as already-seen from persisted evidence. Local and remote revisions
     * are not comparable; a tombstone is never inferred from absence in a snapshot.
     */
    suspend fun applyRemoteDelete(uid: String, id: String, revision: Long, nowMs: Long): Apply = local.inbound {
        require(uid == outbox.uid) { "ACCOUNT_MISMATCH" }
        val existing = local.reel(uid, id)
        // Remote-domain staleness only, and only counters that describe *this* document: the last
        // knowledge revision this row acknowledged, and the highest revision already persisted as
        // protected evidence (repeated delivery of one remote state cannot re-litigate itself,
        // requirement 4). The tombstone marker deliberately stayed OUT of this comparison: user
        // deletes write it from the local counter, and a local number has no ordering against a
        // server revision (M2 requirement 5) — treating one as evidence of the other is exactly the
        // unsafe comparison this round removes. For a row this device does not hold, replayed
        // deliveries converge on the same no-op state (the marker write is a max, there is no row),
        // and the bounded scan — which may compare the marker only to delete revisions it recorded
        // itself — retires them without the bridge ever seeing them again.
        val known = maxOf(local.knowledgeRevision(uid, id), local.lastObservedRemoteRevision(uid, id) ?: 0L)
        if (revision <= known) return@inbound Apply.IgnoredStale
        if (local.isSourceArchived(uid, id)) {
            local.recordProtectedConflict(
                uid, id, revision, remoteDeleted = true, reason = "RECOVERY_SOURCE_ARCHIVED",
                remoteEvidence = remoteEvidence(revision, deleted = true, observedAtMs = nowMs),
                localSnapshot = localSnapshot(uid, id, existing, if (existing == null) emptyList() else local.notes(uid, id))
            )
            return@inbound Apply.KeptLocal
        }

        val dirtyReel = existing != null && !isSettled(existing)
        val dirtyNotes = local.hasUnsettledNotes(uid, id)
        val inFlight = outbox.hasUnresolvedOperation(id)
        if (dirtyReel || dirtyNotes || inFlight) {
            // Returning protection without recording it is what made a retained delete invisible
            // after restart: the base table kept the deletion, the conflict lived nowhere, and the
            // next publish attempt hit `TOMBSTONED` with no durable explanation. The evidence row is
            // written before the KeptLocal return, in this same fenced transaction.
            val reason = if (inFlight && !dirtyReel && !dirtyNotes) "IN_FLIGHT_VS_REMOTE_DELETE" else "PENDING_LOCAL_VS_REMOTE_DELETE"
            val notes = if (existing == null) emptyList() else local.notes(uid, id)
            local.recordProtectedConflict(
                uid, id, revision, remoteDeleted = true, reason = reason,
                remoteEvidence = remoteEvidence(revision, deleted = true, observedAtMs = nowMs),
                localSnapshot = localSnapshot(uid, id, existing, notes)
            )
            return@inbound Apply.KeptLocal
        }

        local.tombstone(uid, id, revision, nowMs)
        // The remote fact is recorded even when this device holds no reel row: the tombstone marker
        // and the knowledge base are different durable facts (the marker is not a counter).
        local.recordKnowledgeObservation(uid, id, revision, deleted = true)
        if (existing != null) {
            local.apply(
                RoomKnowledgeMapper.Inbound.Applied(
                    reel = existing.copy(
                        // M2 requirement 5: the applied row records the deletion and the remote
                        // revision in the fields that describe remote state. `revision` is the local
                        // counter — copying `maxOf(local, remote)` into it dressed two independent
                        // domains up as one settlement proof.
                        deletedAtMs = existing.deletedAtMs ?: nowMs,
                        updatedAtMs = nowMs,
                        syncState = SETTLED_STATE,
                        remoteVersion = revision,
                        baseRemoteVersion = revision
                    ),
                    notes = emptyList(),
                    pendingObjects = emptyList(),
                    unrepresentable = emptyList()
                )
            )
        }
        Apply.Applied(revision)
    }

    /**
     * Remote evidence for a protected decision: which remote state, of which tier, observed when.
     *
     * For an incomplete payload ([slots] non-empty) the evidence also names every held slot and the
     * digest of the complete document that remains in the base table. The document itself is not
     * duplicated here: the base row is the durable full copy, and evidence must stay small enough to
     * list without paging.
     */
    private fun remoteEvidence(
        revision: Long,
        deleted: Boolean,
        observedAtMs: Long?,
        slots: List<String> = emptyList(),
        payload: JsonObject? = null
    ): String =
        buildJsonObject {
            put("baseKind", "knowledge")
            put("remoteRevision", revision)
            put("remoteDeleted", deleted)
            observedAtMs?.let { put("observedAtMs", it) }
            if (slots.isNotEmpty()) {
                put("slots", kotlinx.serialization.json.buildJsonArray { slots.distinct().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            }
            payload?.let { put("payloadDigest", sha256HexOf(it.toString().toByteArray(Charsets.UTF_8))) }
        }.toString()

    /**
     * A pointer snapshot of what protection preserved: identity, ledger state and note membership —
     * not a copy of user content. The rows themselves stay untouched while the conflict is open, and
     * the immutable content manifest is M3's contract, not this one.
     */
    private suspend fun localSnapshot(uid: String, reelId: String, reel: ReelEntity?, notes: List<NoteEntity>): String {
        val liveCount = local.liveNoteCount(uid, reelId)
        return buildJsonObject {
            put("snapshotVersion", 1)
            put("reelId", reelId)
            if (reel == null) {
                put("reelPresent", false)
            } else {
                put("reelPresent", true)
                put("syncState", reel.syncState)
                put("localRevision", reel.revision)
                put("deletedAtMs", reel.deletedAtMs)
                put("updatedAtMs", reel.updatedAtMs)
            }
            put(
                "notes",
                kotlinx.serialization.json.buildJsonArray {
                    notes.forEach { note ->
                        add(
                            kotlinx.serialization.json.buildJsonObject {
                                put("id", note.id)
                                put("syncState", note.syncState)
                                put("deletedAtMs", note.deletedAtMs)
                            }
                        )
                    }
                }
            )
            put("notePageCount", notes.size)
            put("liveNoteCount", liveCount)
            // A page above the read cap is honestly labelled, never presented as the whole set:
            // the enumeration above may be shorter than the owner's notes, and a reader of this
            // evidence must be able to see that. M3's manifest will carry the complete identity set.
            put("notePageComplete", notes.size >= liveCount)
        }.toString()
    }

    private companion object {
        /** Returned by the store when a draft already exists and no operation was enqueued. */
        const val HELD = "HELD"
        const val STALE = "STALE_SNAPSHOT"
        const val QUEUE_FULL = "QUEUE_FULL"

        /** A complete remote document cannot be applied because part of its content is unavailable. */
        const val REMOTE_CONTENT_NOT_MATERIALIZED = "REMOTE_CONTENT_NOT_MATERIALIZED"

        /** A complete remote document contains fields this build cannot represent in Room. */
        const val REMOTE_UNREPRESENTABLE = "REMOTE_UNREPRESENTABLE"

        /**
         * Store-level per-record refusals. They are recorded as durable blocks and returned as
         * [Publish.Rejected]; they must never abort the pump or the cloud pass. `STORE_REFUSED` is
         * the fallback for a shape guard without a recognised code.
         */
        const val STORE_REFUSED = "STORE_REFUSED"
        val STORE_REFUSALS = setOf("PAYLOAD_TOO_LARGE", "MALFORMED_MEDIA", "MALFORMED_SNAPSHOT_ID", STORE_REFUSED)
        const val MAX_SNAPSHOT_ATTEMPTS = 3

        /** Mirrors `ReelEntity.syncState` for a row the cloud has acknowledged. */
        const val SETTLED_STATE = "SYNCED"

        /** Three passes: one to upload, one to confirm, and one spare for a partially resolvable catalog. */
        const val MAX_UPLOAD_PASSES = 3
    }
}

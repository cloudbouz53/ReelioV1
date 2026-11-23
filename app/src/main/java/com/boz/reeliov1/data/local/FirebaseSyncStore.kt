package com.boz.reeliov1.data.local

import androidx.room.withTransaction
import com.boz.reeliov1.data.sync.KnowledgeSnapshot
import com.boz.reeliov1.data.sync.KnowledgeContentCompleteness
import com.boz.reeliov1.data.sync.KnowledgeReferenceOwnership
import com.boz.reeliov1.data.sync.MutationProtocol
import com.boz.reeliov1.data.sync.RoomKnowledgeMapper
import com.boz.reeliov1.data.sync.RoomKnowledgeSync
import com.boz.reeliov1.data.sync.R2ObjectKey
import com.boz.reeliov1.data.sync.ReceiptIntegrityFailure
import com.boz.reeliov1.data.sync.SessionFencedFailure
import com.boz.reeliov1.data.sync.StaleAttemptFailure
import com.boz.reeliov1.data.sync.sha256HexOf
import kotlinx.serialization.json.*
import java.util.UUID

/** Durable outcome of an explicit metadata deletion request. */
sealed interface MetadataDelete {
    /** A valid DELETE was written to the outbox now. */
    data class ENQUEUED(val operationId: String) : MetadataDelete
    /** A predecessor is pending; the deletion is a durable successor (never an envelope rewrite). */
    data object HELD : MetadataDelete
    /** The cloud never held this identity: local deletion only, no fabricated document. */
    data object LOCAL_ONLY : MetadataDelete
    /** The remote document already carries a confirmed tombstone. */
    data object ALREADY_DELETED : MetadataDelete
}

/** Durable protocol core. All mutating methods validate the persisted session inside the Room transaction. */
class FirebaseSyncStore(private val db: ReelioDatabase, val uid: String, val generation: String, private val queueCap: Int = LocalWriteStore.PENDING_QUEUE_CAP) {
    private val dao = db.firebaseSyncDao()
    private suspend fun requireSession() {
        if (dao.session(uid) != FirebaseSessionRow(uid, generation, true)) throw SessionFencedFailure("STALE_SESSION")
    }
    /**
     * Admits this exact generation.
     *
     * Held under the same per-owner lifecycle mutex as reset's final check-and-cleanup, so an
     * activation cannot replace the principal between that check and the destructive filesystem
     * work — the replacement waits until cleanup has finished instead of losing its cache (T10).
     */
    suspend fun activate() = OwnerGenerationFence.withOwner(OwnerGenerationFence.databaseKey(db), uid) {
        db.withTransaction { dao.session(FirebaseSessionRow(uid, generation, true)) }
    }
    suspend fun fence() = db.withTransaction {
        if (dao.session(uid)?.generation == generation) dao.session(FirebaseSessionRow(uid, generation, false))
    }
    suspend fun <T> guarded(block: suspend () -> T): T = db.withTransaction { requireSession(); block() }
    suspend fun <T> guardedUnfenced(block: suspend () -> T): T = guarded {
        requireUnfenced()
        block()
    }

    /**
     * Explicit protocol-only edit. No library/import table is scanned or implicitly promoted.
     *
     * This is the durability primitive, not the policy boundary. It enforces only what can never be
     * repaired later (a known kind, a well-formed id, a bounded size) and always persists the exact
     * envelope it was given, because that envelope is immutable evidence: an operation written by an
     * older protocol must still be storable so a dispatcher can record it as terminal `REJECTED`.
     *
     * Wire policy is therefore enforced where the bytes actually leave the device —
     * [com.boz.reeliov1.data.sync.MutationProtocol] for the production transport and [SyncWirePolicy]
     * for the emulator transport — and again server-side by Firestore Rules. Validating here instead
     * would make a historical envelope impossible to retain and would turn a recorded rejection into
     * a crash at write time.
     */
    suspend fun edit(kind: String, id: String, payload: JsonObject, delete: Boolean = false): String = guarded {
        check(kind != SyncWirePolicy.KNOWLEDGE) { "KNOWLEDGE_REQUIRES_SNAPSHOT" }
        require(kind in KINDS && ID.matches(id))
        require(payload.toString().toByteArray().size <= SyncWirePolicy.payloadCap(kind))
        val base = dao.base(uid, kind, id)
        check(base?.deleted != true) { "TOMBSTONED" }
        check(!delete || base != null) { "NO_CONFIRMED_BASE" }
        val prior = dao.draft(uid, kind, id)
        val version = (prior?.version ?: 0) + 1
        val held = prior != null || dao.unresolved(uid, kind, id) != null
        if (!held) check(dao.pendingCount(uid) < queueCap) { "QUEUE_FULL" }
        val draft = FirebaseDraft(uid, kind, id, version, delete, payload.toString(), prior?.basis ?: base?.revision ?: 0,
            when {
                // A membership move made while an earlier move is still unsettled is the user's
                // latest desired state, not a conflict. It is kept as a successor and converged by
                // [reconcileMemberships] once the in-flight request settles.
                held && kind == MEMBERSHIPS -> PENDING_SUCCESSOR
                held -> REVIEW_REQUIRED
                else -> QUEUED
            })
        dao.draft(draft)
        if (held) "HELD" else enqueue(draft, base?.revision ?: 0)
    }

    /**
     * An explicit permanent deletion of one metadata representation (DI-02).
     *
     * This is the durable entry point for "the user deleted this, the cloud may still hold it". It
     * never fabricates a cloud identity: a row the cloud never held gets a local deleted marker only,
     * and a predecessor that has not been accepted yet is kept as an immutable operation with the
     * deletion recorded as a successor — never by rewriting the in-flight envelope.
     */
    suspend fun requestMetadataDelete(kind: String, id: String): MetadataDelete = guarded {
        check(kind != SyncWirePolicy.KNOWLEDGE) { "KNOWLEDGE_REQUIRES_SNAPSHOT" }
        require(kind in KINDS && ID.matches(id))
        requestMetadataDeleteLocked(kind, id)
    }

    private suspend fun requestMetadataDeleteLocked(kind: String, id: String): MetadataDelete {
        val base = dao.base(uid, kind, id)
        val prior = dao.draft(uid, kind, id)
        val outstanding = dao.unresolved(uid, kind, id)
        if (base?.deleted == true) {
            if (prior != null && !prior.deleted) {
                persistDeletedDraft(kind, id, prior, if (prior.reason in TERMINAL_REVIEW) REVIEW_REQUIRED else LOCAL_ONLY)
            }
            return MetadataDelete.ALREADY_DELETED
        }
        if (base == null && prior == null && outstanding == null) {
            // No remote identity and no eligible predecessor: deleting it owes the cloud nothing.
            // The deleted draft is still persisted as the durable local marker so a later pull of the
            // other representation cannot resurrect the identity.
            persistDeletedDraft(kind, id, prior, LOCAL_ONLY)
            return MetadataDelete.LOCAL_ONLY
        }
        if (base != null && prior == null && outstanding == null) {
            // A category DELETE is only eligible once every known same-owner reference is detached:
            // otherwise the transport's reference wait retires an ordinary deletion as a conflict.
            if (kind == "categories" && categoryReferencesRemain(id)) {
                persistDeletedDraft(kind, id, prior, PENDING_DELETE)
                return MetadataDelete.HELD
            }
            if (dao.pendingCount(uid) >= queueCap) {
                persistDeletedDraft(kind, id, prior, PENDING_DELETE)
                return MetadataDelete.HELD
            }
            val draft = FirebaseDraft(uid, kind, id, 1, true, EMPTY_PAYLOAD, base.revision, QUEUED)
            dao.draft(draft)
            return MetadataDelete.ENQUEUED(enqueue(draft, base.revision))
        }
        // A predecessor (CREATE/UPDATE) is still pending. A genuine CONFLICT/REJECTED stays explicit
        // review evidence; ordinary pending work keeps the deletion as a durable successor.
        val reason = if (outstanding?.state in TERMINAL_REVIEW) REVIEW_REQUIRED else PENDING_DELETE
        persistDeletedDraft(kind, id, prior, reason)
        return MetadataDelete.HELD
    }

    private suspend fun persistDeletedDraft(kind: String, id: String, prior: FirebaseDraft?, reason: String) {
        val version = (prior?.version ?: 0) + 1
        dao.draft(FirebaseDraft(uid, kind, id, version, true, EMPTY_PAYLOAD,
            prior?.basis ?: dao.base(uid, kind, id)?.revision ?: 0, reason))
    }

    /**
     * Converges metadata deletions whose predecessor and dependencies have settled (DI-02).
     *
     * Only returns to the durable outbox when there is a positive acknowledged base and, for a
     * category, no known same-owner membership still referencing it. Insertion order alone is not
     * dependency ordering; a retired CONFLICT is never resurrected.
     */
    private fun kindPriority(kind: String): Int = when (kind) {
        "notes" -> 0
        MEMBERSHIPS -> 1
        "reels" -> 2
        "categories" -> 3
        else -> 4
    }

    suspend fun reconcileMetadataDeletes(limit: Int = METADATA_DELETE_RECONCILE_LIMIT): Int = guarded {
        var enqueued = 0
        // Clean up orphan child relations first if parent is confirmed deleted (D2 Gap 2 & D7)
        for (noteBase in dao.readBases(uid).filter { it.kind == "notes" && !it.deleted }) {
            if (enqueued >= limit) break
            val reelId = runCatching { Json.parseToJsonElement(noteBase.payload).jsonObject.getValue("reelId").jsonPrimitive.content }.getOrNull()
            if (reelId != null && reelConfirmedDeleted(reelId)) {
                if (dao.draft(uid, "notes", noteBase.id) == null && dao.unresolved(uid, "notes", noteBase.id) == null) {
                    val outcome = requestMetadataDeleteLocked("notes", noteBase.id)
                    if (outcome is MetadataDelete.ENQUEUED) enqueued++
                }
            }
        }
        for (memberBase in dao.readBases(uid).filter { it.kind == MEMBERSHIPS && !it.deleted }) {
            if (enqueued >= limit) break
            val memberCatId = payloadCategoryId(memberBase.payload)
            val parentReelDeleted = reelConfirmedDeleted(memberBase.id)
            // A reference learned after a safe keep-Reels delete was enqueued is detached exactly like
            // one to a confirmed tombstone; otherwise the DELETE waits on it forever (X06, AD-1).
            val parentCategoryDeleted = memberCatId != null &&
                (categoryConfirmedDeleted(memberCatId) || pendingDeleteAuthorizesDetach(memberCatId))
            if (parentReelDeleted) {
                if (dao.draft(uid, MEMBERSHIPS, memberBase.id) == null && dao.unresolved(uid, MEMBERSHIPS, memberBase.id) == null) {
                    val outcome = requestMetadataDeleteLocked(MEMBERSHIPS, memberBase.id)
                    if (outcome is MetadataDelete.ENQUEUED) enqueued++
                }
            } else if (parentCategoryDeleted) {
                if (dao.draft(uid, MEMBERSHIPS, memberBase.id) == null && dao.unresolved(uid, MEMBERSHIPS, memberBase.id) == null) {
                    if (editMembershipDetach(memberBase.id)) enqueued++
                }
            }
        }

        val candidates = dao.readDrafts(uid)
            .filter { it.deleted && it.reason == PENDING_DELETE }
            .sortedWith(compareBy({ kindPriority(it.kind) }, { it.id }))
        for (draft in candidates) {
            val remainingCapacity = queueCap - dao.pendingCount(uid)
            if (remainingCapacity <= 0 || enqueued >= limit) break
            val budget = minOf(remainingCapacity, limit - enqueued)
            enqueued += convergeDelete(draft, budget)
        }
        enqueued
    }

    private suspend fun convergeDelete(draft: FirebaseDraft, budget: Int = 1): Int {
        if (budget <= 0) return 0
        val outstanding = dao.unresolved(uid, draft.kind, draft.id)
        if (outstanding != null) {
            // A terminal refusal is never auto-promoted; it becomes a visible review item.
            if (outstanding.state in TERMINAL_REVIEW) dao.draft(draft.copy(reason = REVIEW_REQUIRED))
            return 0
        }
        val base = dao.base(uid, draft.kind, draft.id)
        if (base == null) {
            // The predecessor was never accepted (or never existed). Still no fiction: nothing remote
            // to delete, and the local deletion marker remains.
            dao.draft(draft.copy(reason = LOCAL_ONLY))
            return 0
        }
        if (base.deleted) {
            // The remote document is already a tombstone: the local intent is redundant, history stays.
            dao.clearDraft(uid, draft.kind, draft.id, draft.version)
            return 0
        }
        if (draft.kind == "categories") {
            // Every known reference must be detached first (or already a membership tombstone). The
            // detach work is scheduled in this same transaction; the category is reconsidered next
            // pass, which is what makes the ordering converge instead of producing a CONFLICT.
            val scheduled = scheduleCategoryReferenceDetach(draft.id, budget)
            if (scheduled > 0) return scheduled
            if (categoryReferencesRemain(draft.id)) return 0
        }
        if (budget <= 0 || dao.pendingCount(uid) >= queueCap) return 0
        val queued = draft.copy(reason = QUEUED, basis = base.revision)
        dao.draft(queued)
        enqueue(queued, base.revision)
        return 1
    }

    /**
     * The latest explicit membership intent is what a parent deletion needs: keep-Reels detaches to
     * null, a deleted parent Reel produces a membership tombstone. An existing draft or in-flight
     * operation already *is* that plan, so it is not duplicated here.
     */
    private suspend fun scheduleCategoryReferenceDetach(categoryId: String, budget: Int = METADATA_DELETE_RECONCILE_LIMIT): Int {
        var scheduled = 0
        val maxToSchedule = minOf(METADATA_DELETE_RECONCILE_LIMIT, budget)
        val ids = (dao.readBases(uid).filter { it.kind == MEMBERSHIPS }.map { it.id } +
            dao.readDrafts(uid).filter { it.kind == MEMBERSHIPS }.map { it.id }).distinct()
        for (id in ids) {
            if (scheduled >= maxToSchedule || dao.pendingCount(uid) >= queueCap) break
            if (dao.draft(uid, MEMBERSHIPS, id) != null || dao.unresolved(uid, MEMBERSHIPS, id) != null) continue
            val base = dao.base(uid, MEMBERSHIPS, id) ?: continue
            if (base.deleted) continue
            if (payloadCategoryId(base.payload) != categoryId) continue
            val reelDeleted = reelConfirmedDeleted(id)
            if (reelDeleted) {
                val deleteOutcome = requestMetadataDeleteLocked(MEMBERSHIPS, id)
                if (deleteOutcome is MetadataDelete.ENQUEUED) scheduled++
            } else {
                if (editMembershipDetach(id)) scheduled++
            }
        }
        return scheduled
    }

    private suspend fun editMembershipDetach(reelId: String): Boolean {
        val payload = buildJsonObject { put("reelId", reelId); put("categoryId", JsonNull) }
        val base = dao.base(uid, MEMBERSHIPS, reelId)
        val heldForCapacity = base != null && dao.pendingCount(uid) >= queueCap
        val version = (dao.draft(uid, MEMBERSHIPS, reelId)?.version ?: 0) + 1
        val draft = FirebaseDraft(uid, MEMBERSHIPS, reelId, version, false, payload.toString(), base?.revision ?: 0,
            if (heldForCapacity) PENDING_SUCCESSOR else QUEUED)
        dao.draft(draft)
        if (base != null && !heldForCapacity) {
            enqueue(draft, base.revision)
            return true
        }
        return false
    }

    /** Whether any known live membership still names this category as its assignment. */
    private suspend fun categoryReferencesRemain(categoryId: String): Boolean =
        dao.readBases(uid).any { it.kind == MEMBERSHIPS && !it.deleted && payloadCategoryId(it.payload) == categoryId } ||
            dao.readDrafts(uid).any { it.kind == MEMBERSHIPS && !it.deleted && payloadCategoryId(it.payload) == categoryId }

    private fun payloadCategoryId(payload: String): String? =
        runCatching {
            val element = Json.parseToJsonElement(payload).jsonObject["categoryId"] ?: return@runCatching null
            if (element is JsonNull) null else element.jsonPrimitive.content
        }.getOrNull()

    /** Commits an exact knowledge snapshot and its wire request in the same guarded transaction. */
    suspend fun editKnowledgeSnapshot(
        snapshot: KnowledgeSnapshot,
        payload: JsonObject,
        delete: Boolean
    ): String {
        val frozenSnapshot = snapshot.copy(notes = snapshot.notes.toList(), noteGenerations = snapshot.noteGenerations.toList(), localBlocks = snapshot.localBlocks.toList())
        val body = if (delete) buildJsonObject { } else Json.parseToJsonElement(payload.toString()).jsonObject
        val bodyBytes = body.toString()
        return guardedUnfenced {
        val snapshot = frozenSnapshot
        val id = snapshot.reel.id
        if (RoomKnowledgeSync.captureSnapshot(db, uid, id) != snapshot) return@guardedUnfenced "STALE_SNAPSHOT"
        if (db.libraryDao().hasOpenRecoveryConflict(uid, id)) return@guardedUnfenced "HELD"
        require(snapshot.reel.userId == uid && ID.matches(id)) { "MALFORMED_SNAPSHOT_ID" }
        val kind = SyncWirePolicy.KNOWLEDGE
        require(bodyBytes.toByteArray(Charsets.UTF_8).size <= SyncWirePolicy.payloadCap(kind)) { "PAYLOAD_TOO_LARGE" }
        val base = dao.base(uid, kind, id)
        check(base == snapshot.base) { "STALE_SNAPSHOT" }
        check(base?.deleted != true) { "TOMBSTONED" }
        check(!delete || base != null) { "NO_CONFIRMED_BASE" }
        if (base != null && !base.deleted && base.revision > snapshot.observedKnowledgeRevision) {
            db.libraryDao().insertRecoveryConflict(RecoveryConflictEntity(
                uid, id, base.revision, false, "UNPROCESSED_REMOTE_BASE", "OPEN", base.payload,
                buildJsonObject { put("reelId", id); put("reason", "UNPROCESSED_REMOTE_BASE") }.toString()
            ))
            return@guardedUnfenced "HELD"
        }
        validateKnowledgeSnapshot(snapshot, body, delete)
        if (dao.draft(uid, kind, id) != null || dao.unresolved(uid, kind, id) != null) return@guardedUnfenced "HELD"
        check(dao.pendingCount(uid) < queueCap) { "QUEUE_FULL" }
        val draft = FirebaseDraft(uid, kind, id, 1, delete, bodyBytes, base?.revision ?: 0, "QUEUED")
        dao.draft(draft)
        val operationId = enqueue(draft, base?.revision ?: 0, hasKnowledgeManifest = true)
        val operation = requireNotNull(dao.operation(uid, operationId))
        val components = buildJsonObject {
            put("owner", uid)
            put("operationId", operationId)
            put("reelId", id)
            put("baseRevision", base?.revision ?: 0)
            put("envelopeDigest", sha256HexOf(operation.envelope.toByteArray(Charsets.UTF_8)))
            put("notes", buildJsonArray {
                snapshot.notes.zip(snapshot.noteGenerations).forEach { (note, generation) ->
                    add(buildJsonObject {
                        put("id", note.id)
                        put("generation", generation.localGeneration)
                        put("deleted", note.deletedAtMs != null)
                    })
                }
            })
        }
        db.libraryDao().insertRecoveryManifest(RecoveryManifestEntity(
            uid, operationId, "KNOWN", id, requireNotNull(snapshot.reelGeneration).localGeneration,
            components.toString(), sha256HexOf(draft.payload.toByteArray(Charsets.UTF_8))
        ))
        // T08: a successful enqueue disproves *every* local publication block that was captured with
        // this snapshot, whatever reason it carried — upload refusals, store refusal, queue pressure,
        // mapping blocks. The old reason allowlist left the rest behind as permanent, misleading
        // evidence. The delete is exact: a block updated or inserted after capture does not match its
        // captured tuple and therefore survives; positive remote evidence (`remoteRevision >= 1`) is
        // excluded inside `deleteMatchingLocalBlock`.
        snapshot.localBlocks.forEach { block ->
            db.libraryDao().deleteMatchingLocalBlock(uid, id, block.remoteRevision, block.remoteDeleted, block.reason, block.status, block.remoteEvidence, block.localSnapshot)
        }
        operationId
        }
    }

    private suspend fun validateKnowledgeSnapshot(snapshot: KnowledgeSnapshot, body: JsonObject, delete: Boolean) {
        require((snapshot.reel.deletedAtMs != null) == delete) { "SNAPSHOT_DELETE_MISMATCH" }
        require(snapshot.complete && snapshot.reelGeneration?.componentId == snapshot.reel.id) { "INCOMPLETE_SNAPSHOT" }
        require(snapshot.notes.size == snapshot.noteGenerations.size && snapshot.notes.zip(snapshot.noteGenerations).all { (note, generation) ->
            note.userId == uid && note.reelId == snapshot.reel.id && generation.userId == uid &&
                generation.componentType == "NOTE" && generation.componentId == note.id
        }) { "INCOMPLETE_SNAPSHOT" }
        if (delete) return
        val objects = dao.objects(uid).associateBy { it.sha256 }
        val catalog = RoomKnowledgeMapper.ObjectCatalog { digest ->
            val row = objects[digest]
            val key = row?.let { runCatching { R2ObjectKey.parse(it.objectKey) }.getOrNull() }
            if (row == null || key == null) null else RoomKnowledgeMapper.StoredObject(key, row.mime, row.sizeBytes, row.sha256)
        }
        val mapped = RoomKnowledgeMapper.toPayload(snapshot.reel, snapshot.notes, catalog)
        require(mapped is RoomKnowledgeMapper.Outbound.Ready && mapped.payload == body) { "SNAPSHOT_PAYLOAD_MISMATCH" }
        require(KnowledgeReferenceOwnership.isOwned(body, uid)) { "CROSS_OWNER_OBJECT_REFERENCE" }
        require(KnowledgeContentCompleteness.isComplete(snapshot, body)) { "REMOTE_CONTENT_NOT_MATERIALIZED" }
    }

    /**
     * Converges the latest membership move after an earlier, overlapped move has settled.
     *
     * Memberships are the one metadata kind where a move is a single-valued choice: while an earlier
     * request is in flight, [edit] keeps a newer move as a [PENDING_SUCCESSOR] draft instead of
     * enqueueing a second, overlapping request. Once the outbox has no unsettled operation for that
     * reel, this method schedules the successor against the acknowledged base. It never bypasses a
     * conflict review: a conflict receipt rewrites the draft to [REVIEW_REQUIRED], and an unresolved
     * (including `CONFLICT`) operation is skipped.
     *
     * Parent ordering is enforced here before anything is enqueued: a membership is only scheduled
     * when its reel (metadata or canonical knowledge document) and category are already acknowledged
     * locally. A parent that has not been published yet leaves the successor held for the next pass
     * rather than producing a terminal conflict in the outbox.
     */
    suspend fun reconcileMemberships(limit: Int = MEMBERSHIP_RECONCILE_LIMIT): Int = guarded {
        var enqueued = 0
        val candidates = dao.readDrafts(uid)
            .filter { it.kind == MEMBERSHIPS && it.reason == PENDING_SUCCESSOR }
            .take(limit)
        for (draft in candidates) {
            // The outbox owns every unsettled request (READY/RETRY/CLAIMED/CONFLICT/REJECTED).
            val outstanding = dao.unresolved(uid, MEMBERSHIPS, draft.id)
            if (outstanding != null) {
                // A terminal refusal is never retried blindly, but the newer intent must become a
                // visible review item instead of masquerading as an ordinary pending successor.
                if (outstanding.state == "REJECTED") dao.draft(draft.copy(reason = REVIEW_REQUIRED))
                continue
            }
            val base = dao.base(uid, MEMBERSHIPS, draft.id)
            if (base?.deleted == true) continue
            val desired = runCatching { Json.parseToJsonElement(draft.payload).jsonObject }.getOrNull() ?: continue
            if (runCatching { MetadataSyncPolicy.validate(MEMBERSHIPS, draft.id, desired) }.isFailure) continue
            if (base != null && Json.parseToJsonElement(base.payload) == Json.parseToJsonElement(draft.payload)) {
                dao.clearDraft(uid, MEMBERSHIPS, draft.id, draft.version)
                continue
            }
            if (!membershipParentsVisible(draft.id, desired)) continue
            if (dao.pendingCount(uid) >= queueCap) break
            val revision = base?.revision ?: 0
            val queued = draft.copy(reason = QUEUED, basis = revision)
            dao.draft(queued)
            enqueue(queued, revision)
            enqueued++
        }
        enqueued
    }

    /**
     * Both references must already be acknowledged locally before a membership is scheduled.
     *
     * The metadata `reels` document, when present, is authoritative — exactly as in
     * [com.boz.reeliov1.data.sync.MutationProtocol.decide] and the production rules. A tombstoned
     * metadata reel stays terminal even while a `knowledge/{reelId}` document is still live; the
     * canonical record is consulted only when no metadata document exists at all.
     */
    private suspend fun membershipParentsVisible(reelId: String, payload: JsonObject): Boolean {
        val metadata = dao.base(uid, "reels", reelId)
        val reelLive = if (metadata != null) {
            !metadata.deleted
        } else {
            dao.base(uid, "knowledge", reelId)?.let { !it.deleted } == true
        }
        if (!reelLive) return false
        val categoryId = payload["categoryId"]?.jsonPrimitive?.contentOrNull
        if (categoryId == null) return true
        return dao.base(uid, "categories", categoryId)?.let { !it.deleted } == true
    }

    /**
     * Explicit, version-checked promotion of a held draft. The caller must review the current base;
     * there is never an automatic rebase.
     *
     * A repeated promotion of the same reviewed draft returns the operation the first call already
     * scheduled rather than enqueueing a second one. The request id is the identity of the user's
     * action, so retrying the action must converge on one immutable envelope (M4 requirement 5);
     * a different expected base is refused instead of silently returning an operation for another
     * base. Terminal and conflicting operations are never returned here — they are not successors.
     */
    suspend fun promote(kind: String, id: String, expectedDraftVersion: Long, expectedBaseRevision: Long): String = guarded {
        check(kind != SyncWirePolicy.KNOWLEDGE) { "KNOWLEDGE_REQUIRES_SNAPSHOT" }
        val draft = requireNotNull(dao.draft(uid, kind, id))
        check(draft.version == expectedDraftVersion)
        // Replay first: the first promotion marked this exact draft version QUEUED, so a repeated
        // review action must resolve to that operation, not fail on the review-state check.
        dao.operationForDraft(uid, kind, id, expectedDraftVersion)?.let { alreadyScheduled ->
            val request = Json.parseToJsonElement(alreadyScheduled.envelope).jsonObject
            check(request.getValue("baseRevision").jsonPrimitive.long == expectedBaseRevision) { "STALE_BASE" }
            return@guarded alreadyScheduled.operationId
        }
        check(draft.reason != "QUEUED")
        check(dao.unresolved(uid, kind, id) == null) { "UNRESOLVED_OPERATION" }
        val base = dao.base(uid, kind, id)
        check((base?.revision ?: 0) == expectedBaseRevision && base?.deleted != true)
        check(dao.pendingCount(uid) < queueCap) { "QUEUE_FULL" }
        enqueue(draft.copy(reason = "QUEUED", basis = expectedBaseRevision).also { dao.draft(it) }, expectedBaseRevision)
    }
    /**
     * Deliberate conflict review only; keeps the immutable operation and receipt as evidence.
     * A replay of the same review is a no-op: resolution is itself a durable action whose duplicate
     * delivery must not turn a settled review into a failure. Different evidence is still refused.
     */
    suspend fun resolveConflict(operationId: String, reviewedReceipt: String) = guarded {
        val op = requireNotNull(dao.operation(uid, operationId))
        val stored = Json.parseToJsonElement(op.receipt ?: error("NO_RECEIPT"))
        val reviewed = runCatching { Json.parseToJsonElement(reviewedReceipt) }.getOrNull()
        require(reviewed == stored) { "RECEIPT_MISMATCH" }
        if (op.state == "RESOLVED") return@guarded
        check(op.state == "CONFLICT") { "NOT_A_CONFLICT" }
        dao.update(op.copy(state = "RESOLVED"))
    }
    private suspend fun enqueue(d: FirebaseDraft, revision: Long, hasKnowledgeManifest: Boolean = false): String {
        val operationId = UUID.randomUUID().toString()
        val envelope = buildJsonObject {
            put("operationId", operationId); put("schemaVersion", 1); put("entityType", d.kind); put("entityId", d.id)
            put("kind", if (d.deleted) "DELETE" else if (revision == 0L) "CREATE" else "UPDATE")
            put("baseRevision", revision); put("payload", if (d.deleted) buildJsonObject {} else Json.parseToJsonElement(d.payload))
        }.toString()
        dao.insert(FirebaseOperation(uid, operationId, d.kind, d.id, envelope, d.version, "READY"))
        if (d.kind == SyncWirePolicy.KNOWLEDGE && !hasKnowledgeManifest) {
            db.libraryDao().insertRecoveryManifest(RecoveryManifestEntity(uid, operationId, "UNKNOWN", null, null, null, null))
        }
        return operationId
    }
    suspend fun claim(now: Long, process: String = PROCESS): FirebaseOperation? = guarded {
        val candidate = dao.due(uid, now, process) ?: return@guarded null
        val claim = UUID.randomUUID().toString()
        if (dao.claim(uid, candidate.operationId, now, process, claim, now + 60_000) != 1) return@guarded null
        dao.operation(uid, candidate.operationId)
    }
    suspend fun fail(op: FirebaseOperation, now: Long, code: String, terminal: Boolean = false, auth: Boolean = false) = guarded {
        require(op.uid == uid)
        val current = dao.operation(uid, op.operationId)
        if (current == null || current.claim != op.claim || current.state != "CLAIMED") return@guarded
        val attempt = current.attempt.coerceAtMost(30) + 1
        val delay = (1_000L shl attempt.coerceAtMost(8)).coerceAtMost(300_000L)
        dao.update(current.copy(state = if (auth) "AUTH_REQUIRED" else if (terminal) "REJECTED" else "RETRY", attempt = attempt,
            nextAttemptMs = now + delay + (Math.random() * 1_000).toLong(), claim = null, error = code.take(64)))
    }
    suspend fun resumeAuth() = guarded {
        dao.operations(uid).filter { it.state == "AUTH_REQUIRED" }.forEach { dao.update(it.copy(state = "READY", nextAttemptMs = 0)) }
    }
    /**
     * Applies one validated receipt, atomically with every state change it implies.
     *
     * For an accepted knowledge operation this is also the exact component acknowledgement (M4):
     * the immutable manifest written with the envelope is re-read and bound to the same bytes, then
     * each represented component is advanced only when its **current local generation equals the
     * captured generation**. A component edited, inserted or deleted after the snapshot therefore
     * stays dirty; a successor is built from the accepted remote base by the normal publish path,
     * never by acknowledging newer bytes with an older receipt.
     *
     * Replay is idempotent: an operation already `ACKED`, `CONFLICT` or `RESOLVED` accepts only its
     * exact stored receipt and changes nothing. A stale claim, a fenced session or a
     * malformed/adulterated manifest aborts the whole transaction — the base write, the component
     * acknowledgements, the draft change and the operation state cannot diverge.
     */
    suspend fun receipt(op: FirebaseOperation, receipt: JsonObject) = guarded {
        integrity(op.uid == uid, "ACCOUNT_MISMATCH")
        val current = dao.operation(uid, op.operationId) ?: throw ReceiptIntegrityFailure("UNKNOWN_OPERATION")
        // RESOLVED is included: an exact replay of the reviewed conflict receipt is descriptive
        // history, not a new delivery, and must not turn a settled review into a failure.
        if (current.state == "ACKED" || current.state == "CONFLICT" || current.state == "RESOLVED") {
            val stored = current.receipt ?: throw ReceiptIntegrityFailure("NO_RECEIPT")
            integrity(Json.parseToJsonElement(stored) == receipt, "RECEIPT_MISMATCH")
            return@guarded
        }
        // A stale claim or a stale caller handle stops this attempt. It is not evidence about the
        // request's validity and must never reject the replacement owner's work (T03).
        if (!(current.state == "CLAIMED" && current.claim == op.claim)) throw StaleAttemptFailure("STALE_CLAIM")
        // The persisted immutable row is the only evidence. A caller-supplied handle may identify it,
        // never retarget it: a changed kind or id would otherwise write a base under another wire
        // collection and skip the component acknowledgement while still marking this operation
        // ACKED. All behaviour below is derived from `current`, not from the caller's object.
        if (op != current) throw StaleAttemptFailure("STALE_OPERATION")
        // Everything below compares immutable bytes. A mismatch is an explicit integrity violation:
        // it is terminal, retains the envelope/receipt as evidence, and settles nothing.
        integrity(receipt.keys == setOf("schemaVersion", "request", "status", "result"), "MALFORMED_RECEIPT")
        integrity(!receipt.getValue("schemaVersion").jsonPrimitive.isString && receipt.getValue("schemaVersion").jsonPrimitive.int == 1, "MALFORMED_RECEIPT")
        integrity(receipt.getValue("status").jsonPrimitive.isString, "MALFORMED_RECEIPT")
        integrity(receipt["request"] == Json.parseToJsonElement(current.envelope), "RECEIPT_REQUEST_MISMATCH")
        val request = Json.parseToJsonElement(current.envelope).jsonObject
        val accepted = receipt["status"]?.jsonPrimitive?.content == "ACCEPTED"
        integrity(accepted || receipt["status"]?.jsonPrimitive?.content == "CONFLICT", "MALFORMED_RECEIPT")
        val result = receipt["result"]
        if (result != null && result != JsonNull) {
            val base = decode(current.kind, result.jsonObject)
            integrity(base.id == current.id, "RECEIPT_ENTITY_MISMATCH")
            if (accepted) {
                integrity(base.revision == request.getValue("baseRevision").jsonPrimitive.long + 1, "RECEIPT_REVISION_MISMATCH")
                integrity(base.deleted == (request.getValue("kind").jsonPrimitive.content == "DELETE"), "RECEIPT_DELETION_MISMATCH")
                integrity(Json.parseToJsonElement(base.payload) == request.getValue("payload"), "RECEIPT_PAYLOAD_MISMATCH")
            }
            apply(base)
            if (accepted && current.kind == SyncWirePolicy.KNOWLEDGE) {
                acknowledgeManifestComponents(current, request, base.revision)
                // T07: an accepted new-copy CREATE with a KNOWN manifest settles the reviewed action
                // and only the conflict keys captured by that review — in this same transaction.
                settleRecoveryTarget(current, request)
            }
        } else integrity(!accepted, "MALFORMED_RECEIPT")
        dao.update(current.copy(state = if (accepted) "ACKED" else "CONFLICT", receipt = receipt.toString(), claim = null, error = null))
        if (accepted) dao.clearDraft(uid, current.kind, current.id, current.draftVersion)
        // An accepted membership request must not demote a newer move to a review draft: its latest
        // desired state is converged by [reconcileMemberships]. Every other kind keeps the explicit
        // review contract (the metadata-only note/reel path needs it), as does a conflict receipt.
        dao.draft(uid, current.kind, current.id)?.let { remaining ->
            val keepMembershipSuccessor =
                accepted && current.kind == MEMBERSHIPS && (remaining.reason == PENDING_SUCCESSOR || remaining.reason == "LOCAL_ONLY_COMPLETION")
            // A deletion recorded while an earlier request was in flight is the user's latest desired
            // state, not a review item. Relabelling it REVIEW_REQUIRED held an ordinary delete forever
            // (C4); [reconcileMetadataDeletes] schedules it against the accepted base instead.
            val keepDeleteSuccessor = remaining.reason == PENDING_DELETE
            if (!keepMembershipSuccessor && !keepDeleteSuccessor) dao.draft(remaining.copy(reason = REVIEW_REQUIRED))
        }
        if (accepted && current.kind == "categories") {
            dao.base(uid, "categories", current.id)?.let { reconcileCategory(it) }
        }
        if (accepted && current.kind == MEMBERSHIPS) {
            dao.base(uid, MEMBERSHIPS, current.id)?.let { reconcileMembership(it) }
        }
    }

    private fun integrity(condition: Boolean, message: String) {
        if (!condition) throw ReceiptIntegrityFailure(message)
    }

    /** One note entry exactly as the immutable manifest recorded it. */
    private data class ManifestNote(val id: String, val generation: Long, val deleted: Boolean)

    /**
     * Settles exactly the components the accepted request embodied.
     *
     * Evidence chain, all verified inside the receipt transaction: the receipt's request already
     * equals the immutable envelope; the manifest is addressed by `(owner, operationId)` and its
     * stored envelope digest must equal this envelope's digest; its payload digest must equal the
     * envelope payload; owner, operation id, reel id and base revision must match. Any mismatch is
     * an integrity failure and aborts the transaction rather than acknowledging unproven bytes.
     *
     * A legacy `UNKNOWN` mapping (or a missing manifest) has no trustworthy snapshot. Its accepted
     * receipt may advance the remote base — that is remote state, true for the document — but no
     * local component is touched and no acknowledgement evidence is invented. Reconciliation then
     * happens as a fresh snapshot bound to the accepted base.
     */
    private suspend fun acknowledgeManifestComponents(op: FirebaseOperation, request: JsonObject, acceptedRevision: Long) {
        val library = db.libraryDao()
        val deleteRequest = request.getValue("kind").jsonPrimitive.content == "DELETE"
        // The accepted knowledge revision is recorded in the knowledge tier's own observation. It is
        // what lets a dirty component's successor start from the accepted base instead of being
        // refused as an unprocessed remote base. It never touches `reel.remoteVersion`: that field
        // belongs to the metadata document, and a knowledge ACK must not advance it (T02/R09).
        db.recoveryDao().insertKnowledgeStateIfAbsent(uid, op.id, acceptedRevision, deleteRequest)
        db.recoveryDao().advanceKnowledgeState(uid, op.id, acceptedRevision, deleteRequest)
        // A delivered document at this exact accepted identity is provably this operation's own
        // committed write (one write per revision, and the receipt result equals the request bytes).
        // If the pump observed it while the request was in flight, it recorded protected evidence;
        // that observation must be retired or it suppresses every successor forever. The evidence
        // row is kept; only its open status changes. A CONFLICT receipt never reaches this method.
        library.resolveSelfObservedConflict(uid, op.id, acceptedRevision, deleteRequest)

        val manifest = library.recoveryManifest(uid, op.operationId) ?: return
        if (manifest.mappingState != "KNOWN") return
        integrity(manifest.reelId == op.id, "MANIFEST_MISMATCH")
        val capturedReelGeneration = manifest.capturedReelGeneration
            ?: throw ReceiptIntegrityFailure("MALFORMED_MANIFEST")
        val componentsJson = manifest.componentsJson ?: throw ReceiptIntegrityFailure("MALFORMED_MANIFEST")
        val components = Json.parseToJsonElement(componentsJson).jsonObject
        val owner = components.getValue("owner").jsonPrimitive
        integrity(owner.isString && owner.content == uid, "MANIFEST_MISMATCH")
        val operationId = components.getValue("operationId").jsonPrimitive
        integrity(operationId.isString && operationId.content == op.operationId, "MANIFEST_MISMATCH")
        val reelId = components.getValue("reelId").jsonPrimitive
        integrity(reelId.isString && reelId.content == op.id, "MANIFEST_MISMATCH")
        val manifestBase = components.getValue("baseRevision").jsonPrimitive
        integrity(!manifestBase.isString && manifestBase.long == request.getValue("baseRevision").jsonPrimitive.long, "MANIFEST_MISMATCH")
        val manifestDigest = components.getValue("envelopeDigest").jsonPrimitive
        integrity(manifestDigest.isString && manifestDigest.content == sha256HexOf(op.envelope.toByteArray(Charsets.UTF_8)), "MANIFEST_MISMATCH")
        integrity(manifest.payloadDigest == sha256HexOf(request.getValue("payload").toString().toByteArray(Charsets.UTF_8)), "MANIFEST_MISMATCH")
        val notes = components.getValue("notes").jsonArray.map { element ->
            val note = element.jsonObject
            val id = note.getValue("id").jsonPrimitive
            val generation = note.getValue("generation").jsonPrimitive
            val deleted = note.getValue("deleted").jsonPrimitive
            integrity(id.isString && !generation.isString && !deleted.isString, "MALFORMED_MANIFEST")
            ManifestNote(id = id.content, generation = generation.long, deleted = deleted.boolean)
        }

        // Reel first, notes second. A failure anywhere rolls back the entire enclosing transaction,
        // so a partially applied acknowledgement can never survive.
        val reel = library.reel(uid, op.id)
        if (reel != null && (reel.deletedAtMs != null) == deleteRequest &&
            library.acknowledgeRecoveryComponent(uid, "REEL", op.id, capturedReelGeneration) == 1
        ) {
            // Cleanliness only: the exact component generation was just acknowledged, and the
            // knowledge revision already lives in `knowledge_remote_state`. A metadata-version
            // writer here would overwrite the other document kind's counter.
            library.markReelKnowledgeSettled(uid, op.id)
            if (deleteRequest) {
                db.syncDao().deleteMutationsFor(uid, EntityTypes.REEL, op.id, MutationOps.DELETE)
            }
        }
        notes.forEach { entry ->
            val note = library.note(uid, entry.id) ?: return@forEach
            if (note.reelId != op.id || (note.deletedAtMs != null) != entry.deleted) return@forEach
            if (library.acknowledgeRecoveryComponent(uid, "NOTE", entry.id, entry.generation) == 1) {
                library.markNoteSettled(uid, entry.id)
                if (entry.deleted) {
                    db.syncDao().deleteMutationsFor(uid, EntityTypes.NOTE, entry.id, MutationOps.DELETE)
                }
            }
        }
    }
    /**
     * Completes a reviewed recovery when its new copy is accepted.
     *
     * The evidence chain is exact: the target id must belong to a LOCAL_COMMITTED action, the
     * accepted request must be the initial CREATE, and the manifest must be KNOWN. Only the conflict
     * keys frozen into that review are resolved. A CONFLICT receipt or a rejection never reaches
     * here, so an unaccepted copy stays visibly pending.
     */
    private suspend fun settleRecoveryTarget(op: FirebaseOperation, request: JsonObject) {
        if (request.getValue("kind").jsonPrimitive.content != "CREATE") return
        val recovery = db.recoveryDao()
        val action = recovery.actionForTarget(uid, op.id) ?: return
        if (action.state != RecoveryActionStates.LOCAL_COMMITTED) return
        val manifest = db.libraryDao().recoveryManifest(uid, op.operationId) ?: return
        if (manifest.mappingState != "KNOWN") return
        val review = recovery.review(uid, action.reviewId) ?: return
        val keys = runCatching { Json.parseToJsonElement(review.conflictKeysJson).jsonArray }.getOrNull() ?: emptyList()
        keys.forEach { element ->
            val key = element.jsonObject
            val revision = (key["remoteRevision"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.long ?: return@forEach
            val deleted = (key["remoteDeleted"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.boolean ?: false
            val reason = (key["reason"] as? JsonPrimitive)?.content ?: return@forEach
            recovery.resolveReviewedConflict(uid, action.sourceReelId, revision, deleted, reason)
        }
        val now = System.currentTimeMillis()
        recovery.acknowledgeAction(uid, action.actionId, now)
        recovery.transitionReview(uid, action.reviewId, listOf(RecoveryReviewStatuses.COPY_PENDING_SYNC), RecoveryReviewStatuses.RESOLVED, now)
    }

    suspend fun inbound(kind: String, rows: List<JsonObject>) = guarded {
        requireUnfenced()
        require(kind in KINDS && rows.size <= 500)
        rows.forEach { apply(decode(kind, it)) }
        // No cursor: bounded current-state reconciliation. Absence NEVER deletes local data.
    }
    private fun decode(kind: String, data: JsonObject): FirebaseBase {
        val baseKeys = setOf("id", "uid", "schemaVersion", "revision", "deleted", "payload")
        val marked = data.keys == baseKeys + "writeProtocol"
        integrity(
            data.keys == baseKeys || (
                // A knowledge write is marked by the reviewed transport (T2). A legacy document has no
                // marker and stays readable. Metadata documents never carry one.
                marked && kind == SyncWirePolicy.KNOWLEDGE &&
                    !data.getValue("writeProtocol").jsonPrimitive.isString &&
                    // One authority for the marker value (T2); a future bump cannot make the
                    // transport and this ACK decoder disagree.
                    data.getValue("writeProtocol").jsonPrimitive.longOrNull == MutationProtocol.WRITE_PROTOCOL
                ),
            "MALFORMED_DOCUMENT"
        )
        integrity(data.getValue("uid").jsonPrimitive.isString && data.getValue("id").jsonPrimitive.isString, "MALFORMED_DOCUMENT")
        integrity(!data.getValue("schemaVersion").jsonPrimitive.isString && !data.getValue("revision").jsonPrimitive.isString && !data.getValue("deleted").jsonPrimitive.isString, "MALFORMED_DOCUMENT")
        integrity(data.getValue("uid").jsonPrimitive.content == uid && data.getValue("schemaVersion").jsonPrimitive.int == 1, "MALFORMED_DOCUMENT")
        val id = data.getValue("id").jsonPrimitive.content
        val rev = data.getValue("revision").jsonPrimitive.long
        integrity(ID.matches(id) && rev in 1..9_007_199_254_740_991L, "MALFORMED_DOCUMENT")
        return FirebaseBase(uid, kind, id, rev, data.getValue("deleted").jsonPrimitive.boolean, data.getValue("payload").jsonObject.toString())
    }
    // Called only inside guarded Room transactions. There is no automatic lift: a reset
    // remains fenced until a separately authorized recovery protocol is implemented.
    private suspend fun requireUnfenced() {
        if (db.syncDao().syncState(uid)?.migrationState == "RESET_FENCED") throw SessionFencedFailure("RESET_FENCED")
    }
    private suspend fun apply(base: FirebaseBase) {
        // Both listener/pull and operation receipts converge here, in the same transaction
        // as the durable fence check and the base write.
        requireUnfenced()
        val old = dao.base(uid, base.kind, base.id)
        if (old != null && base.revision < old.revision) return
        if (old != null && base.revision == old.revision) {
            integrity(old.deleted == base.deleted && Json.parseToJsonElement(old.payload) == Json.parseToJsonElement(base.payload), "REVISION_DIVERGENCE")
            return
        }
        integrity(old?.deleted != true || base.deleted, "RESURRECTION")
        dao.base(base)
        reconcileCanonical(base)
        if (base.deleted) {
            revisitChildrenOfDeletedParent(base.kind, base.id)
        }
    }

    private suspend fun revisitChildrenOfDeletedParent(kind: String, id: String) {
        if (kind in listOf("reels", SyncWirePolicy.KNOWLEDGE)) {
            for (noteBase in dao.readBases(uid).filter { it.kind == "notes" && !it.deleted }) {
                val reelId = runCatching { Json.parseToJsonElement(noteBase.payload).jsonObject.getValue("reelId").jsonPrimitive.content }.getOrNull()
                if (reelId == id) {
                    if (dao.draft(uid, "notes", noteBase.id) == null && dao.unresolved(uid, "notes", noteBase.id) == null) {
                        requestMetadataDeleteLocked("notes", noteBase.id)
                    }
                }
            }
            val memberBase = dao.base(uid, MEMBERSHIPS, id)
            if (memberBase != null && !memberBase.deleted) {
                if (dao.draft(uid, MEMBERSHIPS, id) == null && dao.unresolved(uid, MEMBERSHIPS, id) == null) {
                    requestMetadataDeleteLocked(MEMBERSHIPS, id)
                }
            }
        }
        // A category tombstone schedules no membership work here (X06, AD-3). Pulls apply the categories
        // page before the memberships page, so a detach built now would use a membership revision the
        // same pull may already supersede, and its CAS would fail as a false CONFLICT. The post-pull
        // [reconcileMetadataDeletes] sweep produces the same cleanup (tombstone for a deleted Reel,
        // detach to null otherwise, same draft/outbox guards and capacity) against complete state.
    }

    /**
     * Converges **existing** same-owner canonical rows with an acknowledged metadata fact (DI-01).
     *
     * This is the other half of one identity definition: the read model already resolves both
     * representations, but a confirmed category tombstone must also release the canonical row and its
     * references so the FK and later mutations agree with what the user sees. It never inserts a
     * canonical Reel and never enqueues an echo write — inbound facts are not local user commands —
     * and a newer local draft/operation always wins over the delivered base.
     */
    private suspend fun reconcileCanonical(base: FirebaseBase) {
        when (base.kind) {
            "categories" -> reconcileCategory(base)
            MEMBERSHIPS -> reconcileMembership(base)
            "notes" -> reconcileNote(base)
        }
    }

    /**
     * A metadata note delivered for a confirmed deleted parent is a relation to clean up, not content
     * to retain on the wire. The body stays in local history; only the document is tombstoned.
     */
    private suspend fun reconcileNote(base: FirebaseBase) {
        if (base.deleted) return
        val reelId = runCatching { Json.parseToJsonElement(base.payload).jsonObject.getValue("reelId").jsonPrimitive.content }
            .getOrNull() ?: return
        if (!reelConfirmedDeleted(reelId)) return
        if (dao.draft(uid, "notes", base.id) != null || dao.unresolved(uid, "notes", base.id) != null) return
        requestMetadataDeleteLocked("notes", base.id)
    }

    /** A Reel is confirmed deleted when any of its representations carries a tombstone. */
    private suspend fun reelConfirmedDeleted(reelId: String): Boolean =
        dao.base(uid, "reels", reelId)?.deleted == true ||
            dao.base(uid, SyncWirePolicy.KNOWLEDGE, reelId)?.deleted == true ||
            db.libraryDao().reel(uid, reelId)?.deletedAtMs != null

    /** A Category is confirmed deleted when any of its representations carries a tombstone. */
    private suspend fun categoryConfirmedDeleted(categoryId: String): Boolean =
        dao.base(uid, "categories", categoryId)?.deleted == true ||
            db.libraryDao().tombstone(uid, EntityTypes.CATEGORY, categoryId) != null ||
            db.libraryDao().category(uid, categoryId)?.deletedAtMs != null

    /**
     * Whether this device's own pending keep-Reels category deletion may detach a membership reference
     * it learned only after the DELETE was enqueued (X06, AD-1; integrity plan DI-02).
     *
     * Deliberately narrow, so a deletion that may still conflict never acts as a confirmed fact:
     * the category draft is a deletion that is queued (or held behind it), the acknowledged base is
     * live, and exactly one unsettled operation exists for the category — a non-terminal DELETE built
     * on that exact base revision. A CONFLICT/REJECTED deletion, an outdated base, or any other
     * outstanding category work authorizes nothing.
     */
    private suspend fun pendingDeleteAuthorizesDetach(categoryId: String): Boolean {
        val draft = dao.draft(uid, "categories", categoryId) ?: return false
        if (!draft.deleted || draft.reason !in setOf(QUEUED, PENDING_DELETE)) return false
        val base = dao.base(uid, "categories", categoryId) ?: return false
        if (base.deleted) return false
        val operation = dao.unresolvedOperations(uid, "categories", categoryId).singleOrNull() ?: return false
        if (operation.state !in NON_TERMINAL_SENDABLE) return false
        val request = runCatching { Json.parseToJsonElement(operation.envelope).jsonObject }.getOrNull() ?: return false
        return request["kind"]?.jsonPrimitive?.contentOrNull == "DELETE" &&
            request["baseRevision"]?.jsonPrimitive?.longOrNull == base.revision
    }

    private suspend fun reconcileCategory(base: FirebaseBase) {
        val lib = db.libraryDao()
        val row = lib.category(uid, base.id)
        if (row == null) {
            settleAcknowledgedCanonicalOnlyRenames(base)
            return
        }
        val now = System.currentTimeMillis()
        if (base.deleted) {
            if (row.deletedAtMs != null) return
            // A category with live references cannot be hard-deleted (RESTRICT FK); the deletion is a
            // soft tombstone and every reference it still owns becomes Uncategorized, except where the
            // user already has a newer local membership intent.
            lib.membershipsOfCategory(uid, base.id, MEMBERSHIP_RECONCILE_LIMIT * 8).forEach { membership ->
                if (dao.draft(uid, MEMBERSHIPS, membership.reelId) != null ||
                    dao.unresolved(uid, MEMBERSHIPS, membership.reelId) != null
                ) return@forEach
                lib.upsertMembership(membership.copy(categoryId = null, updatedAtMs = now, deletedAtMs = null, syncState = SyncStates.SYNCED))
            }
            lib.updateCategory(row.copy(deletedAtMs = now, updatedAtMs = now, syncState = SyncStates.SYNCED))
            lib.putTombstone(TombstoneEntity(uid, EntityTypes.CATEGORY, base.id, maxOf(row.revision, base.revision), now))
            return
        }
        // An old live CREATE/UPDATE receipt arriving after a local delete must never undelete the row,
        // clear its marker, or replace a newer local rename draft.
        if (row.deletedAtMs != null || lib.tombstone(uid, EntityTypes.CATEGORY, base.id) != null) return
        if (dao.draft(uid, "categories", base.id) != null || dao.unresolved(uid, "categories", base.id) != null) return
        val name = runCatching {
            Json.parseToJsonElement(base.payload).jsonObject.getValue("name").jsonPrimitive.content
        }.getOrNull() ?: return
        // A device-only rename of a canonical-only category is a local command, not remote state.
        if (db.syncDao().pendingCountFor(uid, EntityTypes.CATEGORY, base.id) > 0 && row.name != name) return
        if (row.name != name || row.syncState != SyncStates.SYNCED) {
            lib.updateCategory(row.copy(name = name, updatedAtMs = now, syncState = SyncStates.SYNCED))
            db.syncDao().deleteMutationsFor(uid, EntityTypes.CATEGORY, base.id, MutationOps.UPDATE)
        }
    }

    /**
 * Settles the device-only rename ledger of a canonical-only category (no canonical row).
 *
 * Such an identity has no row for [reconcileCategory] to converge, so returning immediately left
 * every matching `pending_mutation` row undrained forever — an eternal fence. A confirmed base
 * (accepted receipt or pull) proves the intent it carries; only a row whose name equals that
 * intent is removed. A row carrying a different (newer) name is the user's later intent and is
 * preserved, and no canonical identity is ever fabricated here.
 */
private suspend fun settleAcknowledgedCanonicalOnlyRenames(base: FirebaseBase) {
    if (base.deleted) return
    val name = runCatching {
        Json.parseToJsonElement(base.payload).jsonObject.getValue("name").jsonPrimitive.content
    }.getOrNull() ?: return
    db.syncDao().mutationsFor(uid, EntityTypes.CATEGORY, base.id, MutationOps.UPDATE)
        .filter { mutation ->
            runCatching {
                Json.parseToJsonElement(mutation.payloadJson).jsonObject["name"]?.jsonPrimitive?.content == name
            }.getOrDefault(false)
        }
        .forEach { mutation -> db.syncDao().deleteMutation(uid, mutation.mutationId) }
}

private suspend fun reconcileMembership(base: FirebaseBase) {
        val lib = db.libraryDao()
        val row = lib.membership(uid, base.id)
        // The local command is the newer intent until its own operation settles: replaying a
        // predecessor must not restore its destination.
        if (dao.draft(uid, MEMBERSHIPS, base.id) != null || dao.unresolved(uid, MEMBERSHIPS, base.id) != null) return
        if (db.syncDao().pendingCountFor(uid, EntityTypes.MEMBERSHIP, base.id) > 0) return
        val now = System.currentTimeMillis()
        // A child of a confirmed deleted Reel is tombstoned; a later pull must not keep it alive.
        if (!base.deleted && reelConfirmedDeleted(base.id)) {
            if (row != null && row.deletedAtMs == null) {
                lib.upsertMembership(row.copy(categoryId = null, updatedAtMs = now, deletedAtMs = now, syncState = SyncStates.SYNCED))
            }
            requestMetadataDeleteLocked(MEMBERSHIPS, base.id)
            return
        }
        if (base.deleted) {
            if (row != null && row.deletedAtMs == null) {
                lib.upsertMembership(row.copy(categoryId = null, updatedAtMs = now, deletedAtMs = now, syncState = SyncStates.SYNCED))
            }
            return
        }
        val payload = runCatching { Json.parseToJsonElement(base.payload).jsonObject }.getOrNull() ?: return
        val element = payload["categoryId"]
        var categoryId = if (element == null || element is JsonNull) null else element.jsonPrimitive.contentOrNull
        if (categoryId != null) {
            // A live assignment to a confirmed deleted category is Uncategorized.
            val categoryBase = dao.base(uid, "categories", categoryId)
            val categoryTombstone = lib.tombstone(uid, EntityTypes.CATEGORY, categoryId) != null
            if (categoryBase?.deleted == true || categoryTombstone) {
                // A live Reel referencing a confirmed deleted category is detached to null, and the
                // live remote assignment is scheduled for the same detach (no bulk scan, own CAS base).
                categoryId = null
            } else if (row != null && lib.category(uid, categoryId) == null) {
                // The membership FK needs an admitted category. Materialize only the identical
                // owner-scoped identity; this is local admission, not a publication of the category.
                val name = categoryBase?.payload?.let { raw ->
                    runCatching { Json.parseToJsonElement(raw).jsonObject.getValue("name").jsonPrimitive.content }.getOrNull()
                } ?: return
                lib.insertCategory(CategoryEntity(categoryId, uid, name, now, now, null, SyncStates.SYNCED, 0, 1))
            }
        }
        if (row != null) {
            lib.upsertMembership(row.copy(categoryId = categoryId, updatedAtMs = now, deletedAtMs = null, syncState = SyncStates.SYNCED))
        }
        if (categoryId == null && payloadCategoryId(base.payload) != null) {
            if (dao.draft(uid, MEMBERSHIPS, base.id) == null && dao.unresolved(uid, MEMBERSHIPS, base.id) == null) {
                editMembershipDetach(base.id)
            }
        }
    }
    companion object {
        /** The metadata kind whose single-valued state needs successor convergence. */
        const val MEMBERSHIPS = "memberships"
        const val QUEUED = "QUEUED"
        const val REVIEW_REQUIRED = "REVIEW_REQUIRED"
        /** A newer membership move held behind an in-flight request; scheduled by [reconcileMemberships]. */
        const val PENDING_SUCCESSOR = "PENDING_SUCCESSOR"
        /**
         * A deletion recorded while an earlier request is still in flight. Local storage state only —
         * it is never a wire kind; [reconcileMetadataDeletes] schedules it against the accepted base.
         */
        const val PENDING_DELETE = "PENDING_DELETE"
        /** A deletion with no remote identity and no eligible predecessor: local only, never published. */
        const val LOCAL_ONLY = "LOCAL_ONLY"
        /** Bounded so one sync pass cannot scan an unbounded draft table. */
        const val MEMBERSHIP_RECONCILE_LIMIT = 64
        const val METADATA_DELETE_RECONCILE_LIMIT = 64
        private const val EMPTY_PAYLOAD = "{}"
        /** A recorded refusal is explicit review evidence; it is never auto-promoted. */
        val TERMINAL_REVIEW = setOf("CONFLICT", "REJECTED")
        /** Outbox states of an operation that is still owed a delivery attempt (never a review item). */
        private val NON_TERMINAL_SENDABLE = setOf("READY", "RETRY", "CLAIMED", "AUTH_REQUIRED")

        val KINDS = listOf("categories", "reels", "notes", MEMBERSHIPS, SyncWirePolicy.KNOWLEDGE)
        private val ID = Regex("[A-Za-z0-9_-]{1,128}")
        // Shared by foreground and Worker instances. New process reclaims dead-process claims, never changes operation IDs.
        val PROCESS: String = UUID.randomUUID().toString()
    }
}

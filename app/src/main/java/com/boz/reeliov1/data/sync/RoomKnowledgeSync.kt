package com.boz.reeliov1.data.sync

import androidx.room.withTransaction
import com.boz.reeliov1.data.local.FirebaseObject
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryConflictEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.AliasHasher
import com.boz.reeliov1.data.local.AliasKinds
import com.boz.reeliov1.data.local.ReelAliasEntity
import com.boz.reeliov1.data.processing.VideoIdentity
import com.boz.reeliov1.data.local.SyncWirePolicy
import com.boz.reeliov1.data.local.TombstoneEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The production binding of every port [KnowledgeSyncBridge] and [KnowledgeSyncPump] declare.
 *
 * It lives in `main` — not in a test source set and not in `debug` — because the whole point of the
 * Phase A work is that these are the *runtime* adapters. Everything here is owner-scoped through
 * [store], whose every mutation re-validates the persisted session inside the Room transaction, so a
 * stale coroutine cannot write under a session that was fenced while it was suspended.
 */
object RoomKnowledgeSync {
    /** Called only within the owner-fenced transaction; missing metadata starts unknown, never acknowledged. */
    internal suspend fun captureSnapshot(db: ReelioDatabase, uid: String, id: String): KnowledgeSnapshot? {
        val library = db.libraryDao()
        val reel = library.reel(uid, id) ?: return null
        val notes = library.notesIncludingDeleted(uid, id)
        library.ensureRecoveryComponent(uid, "REEL", id)
        notes.forEach { library.ensureRecoveryComponent(uid, "NOTE", it.id) }
        return KnowledgeSnapshot(
            reel = reel,
            notes = notes.toList(),
            reelGeneration = requireNotNull(library.recoveryComponent(uid, "REEL", id)),
            noteGenerations = notes.map { requireNotNull(library.recoveryComponent(uid, "NOTE", it.id)) },
            base = db.firebaseSyncDao().base(uid, SyncWirePolicy.KNOWLEDGE, id),
            localBlocks = library.localRecoveryBlocks(uid, id),
            observedKnowledgeRevision = db.recoveryDao().knowledgeRevision(uid, id) ?: 0L
        )
    }

    /**
     * Outbound crate: the knowledge tier of the durable outbox.
     *
     * `publish` and `tombstone` both go through [FirebaseSyncStore.edit], which means the mutation is
     * committed in Room before any network call can see it. That is what makes a publish survive
     * process death: there is no in-memory queue to lose.
     */
    fun outbox(db: ReelioDatabase, store: FirebaseSyncStore): KnowledgeSyncBridge.Outbox = object : KnowledgeSyncBridge.Outbox {
        override val uid: String get() = store.uid
        override val clearsSnapshotBlocksAtomically: Boolean get() = true
        override suspend fun publish(id: String, payload: JsonObject): String =
            store.edit(SyncWirePolicy.KNOWLEDGE, id, payload)
        override suspend fun publishSnapshot(snapshot: KnowledgeSnapshot, payload: JsonObject, delete: Boolean): String =
            store.editKnowledgeSnapshot(snapshot, payload, delete)
        override suspend fun tombstone(id: String): String =
            // The payload of a tombstone is empty on purpose: the envelope's `deleted` flag carries the
            // deletion, and any body here would be a second, conflicting source of truth.
            store.edit(SyncWirePolicy.KNOWLEDGE, id, buildJsonObject { }, delete = true)

        /**
         * Answered from the base table, which is the only place an acknowledgement is recorded.
         *
         * The local reel row is deliberately not consulted: nothing writes it when a tombstone is
         * acknowledged, so a local check would answer "not acknowledged" forever.
         */
        override suspend fun tombstoneAcknowledged(id: String): Boolean =
            db.firebaseSyncDao().base(store.uid, SyncWirePolicy.KNOWLEDGE, id)?.deleted == true

        /** Presence, not content: absence means the cloud never received this record at all. */
        override suspend fun remoteBaseKnown(id: String): Boolean =
            db.firebaseSyncDao().base(store.uid, SyncWirePolicy.KNOWLEDGE, id) != null

        /** The base table holds the deletion and its revision; absence of the row is not a deletion. */
        override suspend fun remoteTombstoneRevision(id: String): Long? =
            db.firebaseSyncDao().base(store.uid, SyncWirePolicy.KNOWLEDGE, id)?.takeIf { it.deleted }?.revision

        /**
         * Outstanding wire work: an operation that has not reached a terminal state, or a held draft
         * awaiting review. Both mean the record has content the cloud has not settled.
         */
        override suspend fun hasUnresolvedOperation(id: String): Boolean =
            db.firebaseSyncDao().unresolved(store.uid, SyncWirePolicy.KNOWLEDGE, id) != null ||
                db.firebaseSyncDao().draft(store.uid, SyncWirePolicy.KNOWLEDGE, id) != null

        override suspend fun hasTerminalRejectedOperation(id: String): Boolean =
            db.firebaseSyncDao().terminalRejected(store.uid, SyncWirePolicy.KNOWLEDGE, id)
    }

    /** Inbound crate: Room reads and the single transaction that applies a pulled record. */
    fun local(db: ReelioDatabase, store: FirebaseSyncStore): KnowledgeSyncBridge.LocalStore = object : KnowledgeSyncBridge.LocalStore {
        private val ownerUid = store.uid
        private val library = db.libraryDao()

        override suspend fun <T> inbound(block: suspend () -> T): T = store.guardedUnfenced(block)

        override suspend fun snapshot(uid: String, id: String): KnowledgeSnapshot? =
            if (uid != ownerUid) null else store.guardedUnfenced { captureSnapshot(db, uid, id) }

        override suspend fun protectUnprocessedBase(snapshot: KnowledgeSnapshot): Boolean = store.guardedUnfenced {
            val base = snapshot.base ?: return@guardedUnfenced false
            // The knowledge base is compared only to the knowledge observation, never to the
            // metadata document's `remoteVersion` (T02/R09).
            if (base.deleted || base.revision <= snapshot.observedKnowledgeRevision ||
                captureSnapshot(db, ownerUid, snapshot.reel.id) != snapshot) return@guardedUnfenced false
            library.insertRecoveryConflict(RecoveryConflictEntity(
                ownerUid, snapshot.reel.id, base.revision, false, "UNPROCESSED_REMOTE_BASE", "OPEN",
                base.payload, "{\"reelId\":\"${snapshot.reel.id}\"}"
            ))
            true
        }

        override val usesSnapshotBytes: Boolean get() = true
        override suspend fun snapshotBytes(snapshot: KnowledgeSnapshot, slot: String): ByteArray? = when {
            slot == SLOT_TRANSCRIPT -> runCatching { org.json.JSONObject(snapshot.reel.transcriptJson).toString().toByteArray(Charsets.UTF_8) }.getOrNull()
            slot.startsWith(SLOT_NOTE_PREFIX) -> snapshot.notes.firstOrNull { it.id == slot.removePrefix(SLOT_NOTE_PREFIX) }?.text?.toByteArray(Charsets.UTF_8)
            else -> localizedSlot(snapshot.reel.metadataProcessing(), slot)
        }

        override suspend fun reel(uid: String, id: String): ReelEntity? =
            if (uid == ownerUid) library.reel(uid, id) else null

        override suspend fun notes(uid: String, reelId: String): List<NoteEntity> =
            if (uid == ownerUid) library.notesOf(uid, reelId, MAX_NOTES) else emptyList()

        override suspend fun knowledgeRevision(uid: String, id: String): Long =
            if (uid == ownerUid) db.recoveryDao().knowledgeRevision(uid, id) ?: 0L else 0L

        override suspend fun recordKnowledgeObservation(uid: String, reelId: String, revision: Long, deleted: Boolean) {
            if (uid != ownerUid) return
            db.withTransaction {
                val recovery = db.recoveryDao()
                // Insert-if-absent then monotonic advance: an older delivery can never move the base
                // backwards, exactly like every other remote-domain observation.
                recovery.insertKnowledgeStateIfAbsent(uid, reelId, revision, deleted)
                recovery.advanceKnowledgeState(uid, reelId, revision, deleted)
            }
        }

        override suspend fun hasUnsettledNotes(uid: String, reelId: String): Boolean =
            uid == ownerUid && library.hasUnsettledNotes(uid, reelId)

        override suspend fun isSourceArchived(uid: String, reelId: String): Boolean =
            uid == ownerUid && db.recoveryDao().sourceArchived(uid, reelId)

        /**
         * T09: the complete local live set must be readable before absence can mean deletion. Above
         * the read bound the comparison is impossible and the inbound decision holds instead of
         * guessing. A device-only body for an absent note makes ownership ambiguous: the payload may
         * have omitted a note this device still holds off-wire, so deletion is not applied.
         */
        override suspend fun noteAbsenceHold(uid: String, reelId: String, wireNoteIds: Set<String>, nowMs: Long): String? {
            if (uid != ownerUid) return "ACCOUNT_MISMATCH"
            val live = library.liveNotesOf(uid, reelId, MAX_NOTES + 1)
            if (live.size > MAX_NOTES) return "REMOTE_NOTE_SET_INCOMPLETE"
            val ambiguous = live.any { note ->
                note.id !in wireNoteIds && db.firebaseSyncDao().localNote(uid, note.id) != null
            }
            return if (ambiguous) "NOTE_DELETION_OVERLAY_CONFLICT" else null
        }

        /**
         * T09: soft-delete only clean managed notes the complete document omitted. A remote omission
         * is not local user work: the body stays, the note's own generation is not advanced, and the
         * still-independent knowledge observation is recorded by [apply] for the same revision.
         */
        override suspend fun reconcileAbsentNotes(uid: String, reelId: String, wireNoteIds: Set<String>, nowMs: Long) {
            if (uid != ownerUid) return
            val live = library.liveNotesOf(uid, reelId, MAX_NOTES + 1)
            if (live.size > MAX_NOTES) return
            for (note in live) {
                if (note.id in wireNoteIds || note.syncState != "SYNCED") continue
                // A device-only body is never discarded by inference; `noteAbsenceHold` blocks the
                // whole document in that case, and this defensive skip keeps the invariant local.
                if (db.firebaseSyncDao().localNote(uid, note.id) != null) continue
                library.softDeleteNoteFromInbound(uid, reelId, note.id, nowMs)
            }
        }

        override suspend fun apply(applied: RoomKnowledgeMapper.Inbound.Applied) = db.withTransaction {
            val owner = applied.reel.userId
            require(owner == ownerUid) { "ACCOUNT_MISMATCH" }
            // A lossy projection is never a complete application (T08). The bridge refuses these
            // before they get here and records durable evidence instead; this check makes the
            // contract explicit so no future caller can quietly write partial rows.
            require(applied.pendingObjects.isEmpty() && applied.unrepresentable.isEmpty()) {
                "INCOMPLETE_APPLICATION"
            }
            val existing = library.reel(owner, applied.reel.id)
            if (existing == null) library.insertReel(applied.reel) else library.updateReel(applied.reel)
            if (applied.reel.deletedAtMs != null) {
                library.deleteAliasesOf(owner, applied.reel.id)
            } else {
                // The wire carries a URL, not the local alias index. Only index literal,
                // validator-backed platform IDs; share-link tokens are not video identities.
                val identity = VideoIdentity.of(applied.reel.originalUrl)?.platformId
                val oldIdentity = existing?.let { VideoIdentity.of(it.originalUrl)?.platformId }
                if (oldIdentity != null && oldIdentity != identity) {
                    library.deleteAliasForReel(owner, applied.reel.id, AliasHasher.hash(AliasKinds.PLATFORM_ID, oldIdentity))
                }
                if (identity != null && identity.substringBefore(':') == applied.reel.platform.uppercase()) {
                    library.insertAlias(ReelAliasEntity(owner, AliasHasher.hash(AliasKinds.PLATFORM_ID, identity),
                        applied.reel.id, AliasKinds.PLATFORM_ID, applied.reel.updatedAtMs))
                }
            }
            for (note in applied.notes) {
                if (library.note(owner, note.id) == null) library.insertNote(note) else library.updateNote(note)
            }
            // Only a fully represented application proves the knowledge base. A lossy projection
            // (T08) keeps the old watermark so the decision is retried and no partial row set can
            // be republished as if it were the complete document.
            if (applied.pendingObjects.isEmpty() && applied.unrepresentable.isEmpty()) {
                val revision = applied.reel.remoteVersion
                if (revision > 0) {
                    val recovery = db.recoveryDao()
                    recovery.insertKnowledgeStateIfAbsent(owner, applied.reel.id, revision, applied.reel.deletedAtMs != null)
                    recovery.advanceKnowledgeState(owner, applied.reel.id, revision, applied.reel.deletedAtMs != null)
                }
            }
        }

        override suspend fun tombstone(uid: String, id: String, revision: Long, nowMs: Long) = db.withTransaction {
            if (uid != ownerUid) return@withTransaction
            val known = library.tombstone(uid, EntityTypeReel, id)?.revision ?: 0L
            library.putTombstone(TombstoneEntity(uid, EntityTypeReel, id, maxOf(known, revision), nowMs))
        }

        override suspend fun tombstoneRevision(uid: String, id: String): Long? =
            if (uid == ownerUid) library.tombstone(uid, EntityTypeReel, id)?.revision else null

        /**
         * Owner-scoped INSERT OR IGNORE on `(userId, reelId, remoteRevision, remoteDeleted)`. The
         * status column opens the row for review; the payload columns hold evidence, never copies of
         * mutable rows — the rows themselves stay untouched while the conflict is unresolved.
         *
         * Written inside [FirebaseSyncStore.guarded] so both call sites — the inbound decision (which
         * already runs in the same guarded transaction) and the outbound block check, which does not
         * — commit atomically and re-validate the persisted session. A fenced-out coroutine cannot
         * record evidence for a session that no longer owns the database.
         */
        override suspend fun recordProtectedConflict(
            uid: String, reelId: String, remoteRevision: Long, remoteDeleted: Boolean,
            reason: String, remoteEvidence: String, localSnapshot: String
        ): Boolean = uid == ownerUid && store.guardedUnfenced {
            library.insertRecoveryConflict(
                RecoveryConflictEntity(uid, reelId, remoteRevision, remoteDeleted, reason, "OPEN", remoteEvidence, localSnapshot)
            ) != -1L
        }

        override suspend fun lastObservedRemoteRevision(uid: String, reelId: String): Long? =
            if (uid == ownerUid) library.lastObservedRemoteRevision(uid, reelId) else null

        override suspend fun recordSnapshotBlock(snapshot: KnowledgeSnapshot, code: String): Boolean = store.guardedUnfenced {
            val id = snapshot.reel.id
            if (captureSnapshot(db, ownerUid, id) != snapshot) return@guardedUnfenced false
            if (code == "NO_REMOTE_TOMBSTONE_TARGET" && db.firebaseSyncDao().base(ownerUid, SyncWirePolicy.KNOWLEDGE, id) != null) return@guardedUnfenced false
            if (code == "TERMINAL_OPERATION_AWAITING_REVIEW" && !db.firebaseSyncDao().terminalRejected(ownerUid, SyncWirePolicy.KNOWLEDGE, id)) return@guardedUnfenced false
            recordLocalBlockMarker(
                id, if (code == "QUEUE_FULL") QUEUE_BLOCK_REVISION else LOCAL_BLOCK_REVISION, code,
                "{\"blocked\":\"$id\"}"
            )
            true
        }

        override suspend fun recordLocalBlock(uid: String, reelId: String, code: String) {
            if (uid != ownerUid) return
            store.guardedUnfenced {
                recordLocalBlockMarker(reelId, LOCAL_BLOCK_REVISION, code, "{\"blocked\":\"$reelId\"}")
            }
        }

        /**
         * Checked marker write: exactly one row per `(owner, reel, sentinel revision)`. A changed
         * refusal reason replaces the stale evidence and records the reason it replaced; an identical
         * reason is idempotent. INSERT IGNORE here used to leave the first reason in place forever,
         * so the review list explained the current block with evidence from an older failure (T08).
         */
        private suspend fun recordLocalBlockMarker(reelId: String, revision: Long, code: String, localSnapshot: String) {
            val existing = library.localRecoveryBlocks(ownerUid, reelId)
                .firstOrNull { it.remoteRevision == revision && !it.remoteDeleted }
            val evidence = buildJsonObject {
                put("localBlock", code)
                existing?.reason?.takeIf { it != code }?.let { put("replacedReason", it) }
            }.toString()
            val inserted = library.insertRecoveryConflict(
                RecoveryConflictEntity(
                    ownerUid, reelId, remoteRevision = revision, remoteDeleted = false,
                    reason = code, status = "BLOCKED", remoteEvidence = evidence,
                    localSnapshot = localSnapshot
                )
            )
            if (inserted == -1L) {
                library.updateLocalBlockMarker(ownerUid, reelId, revision, code, evidence, localSnapshot)
            }
        }

        override suspend fun clearLocalBlock(uid: String, reelId: String) {
            if (uid != ownerUid) return
            store.guardedUnfenced {
                library.clearRecoveryLocalBlock(uid, reelId)
                library.clearQueueFullBlock(uid, reelId)
            }
        }

        override suspend fun liveNoteCount(uid: String, reelId: String): Int =
            if (uid == ownerUid) library.liveNoteCount(uid, reelId) else 0
    }

    /**
     * Which local records still owe the cloud something.
     *
     * All of the M2 selection rules live in [com.boz.reeliov1.data.local.LibraryDao.unsyncedReels]:
     * a reel is a candidate when it or any note of it (deleted included) carries unacknowledged
     * ledger state, once rows with outstanding outbox work and rows under a known remote deletion
     * have been excluded so bounded batches rotate fairly instead of starving later records.
     */
    fun pending(db: ReelioDatabase, uid: String): KnowledgeSyncPump.PendingKnowledge =
        KnowledgeSyncPump.PendingKnowledge { owner, limit ->
            if (owner != uid) emptyList() else db.libraryDao().unsyncedReels(owner, limit).map { it.id }
        }

    /**
     * Documents already pulled into the base table, in the shape the bridge consumes.
     *
     * The base table is the *remote current state*, not a work queue: an absent row means "not pulled",
     * never "deleted". Only an explicit `deleted` flag is applied as a deletion.
     *
     * The scan is bounded *and* fair ([com.boz.reeliov1.data.local.FirebaseSyncDao.
     * knowledgeBasesNeedingDecision]): rows already observed into durable conflict evidence, already
     * recorded in a tombstone marker, or already acknowledged by a settled row no longer occupy
     * batch windows, so head-of-scan records can neither freeze the scan nor starve the rows behind
     * them. The skip derives from rows, so it survives restart without a cursor.
     */
    fun inbound(db: ReelioDatabase, uid: String): KnowledgeSyncPump.InboundKnowledge =
        KnowledgeSyncPump.InboundKnowledge { owner, limit ->
            if (owner != uid) return@InboundKnowledge emptyList()
            db.firebaseSyncDao().knowledgeBasesNeedingDecision(owner, SyncWirePolicy.KNOWLEDGE, limit)
                .mapNotNull { row ->
                    val payload = runCatching { Json.parseToJsonElement(row.payload) as? JsonObject }.getOrNull()
                    if (payload == null) {
                        // An unparseable body is reported as a rejected document rather than skipped, so
                        // the caller can see that the cloud sent something this build cannot read. The
                        // bridge persists that rejection as evidence, which retires the row from the
                        // scan instead of letting it consume a batch slot on every pass.
                        KnowledgeSyncPump.Row(row.id, row.revision, row.deleted, buildJsonObject { })
                    } else {
                        KnowledgeSyncPump.Row(row.id, row.revision, row.deleted, payload)
                    }
                }
        }

    /** Durable digest -> object reference, written the instant a Worker receipt is accepted. */
    fun registry(db: ReelioDatabase, store: FirebaseSyncStore): RoomObjectRegistry = RoomObjectRegistry(db, store)

    /**
     * Reads the bytes for one overflow slot from the record that produced it.
     *
     * A value only overflows because it was too large to inline, so it is still held locally in the JSON
     * the mapper read it from — that is what makes an oversize AI output recoverable rather than lost.
     * Media slots deliberately return null: their bytes are files managed by the media ledger, and
     * silently uploading whatever the record happens to point at would publish the wrong object under a
     * digest that claims otherwise. A null is reported as `CONTENT_NOT_ON_DEVICE`, the outbox keeps the
     * mutation, and the transfer is retried once the file is stored.
     */
    fun content(db: ReelioDatabase, uid: String): KnowledgeSyncBridge.ContentSource =
        KnowledgeSyncBridge.ContentSource { reelId, slot ->
            val reel = db.libraryDao().reel(uid, reelId) ?: return@ContentSource null
            when {
                slot == SLOT_TRANSCRIPT -> reel.transcriptJson.toByteArray(Charsets.UTF_8)
                slot.startsWith(SLOT_NOTE_PREFIX) -> {
                    val noteId = slot.removePrefix(SLOT_NOTE_PREFIX)
                    db.libraryDao().note(uid, noteId)?.text?.toByteArray(Charsets.UTF_8)
                }
                else -> localizedSlot(reel.metadataProcessing(), slot)
            }
        }

    /**
     * `summary:ar`, `explanation:en`, `keyPoints:2:ar` — all live under the processing JSON's
     * per-language objects. Anything else is not a content slot and resolves to null.
     */
    private fun localizedSlot(processing: org.json.JSONObject?, slot: String): ByteArray? {
        if (processing == null) return null
        val parts = slot.split(':')
        val language = parts.lastOrNull()?.takeIf { it == "ar" || it == "en" } ?: return null
        val field = parts.firstOrNull() ?: return null
        val languageObject = processing.optJSONObject(language) ?: return null
        val text = when (field) {
            "summary" -> languageObject.optString("summary").takeIf { it.isNotEmpty() }
            "explanation" -> languageObject.optString("explanation").takeIf { it.isNotEmpty() }
            "keyPoints" -> {
                val index = parts.getOrNull(1)?.toIntOrNull() ?: return null
                languageObject.optJSONArray("key_points")?.optString(index)?.takeIf { it.isNotEmpty() }
            }
            else -> null
        }
        return text?.toByteArray(Charsets.UTF_8)
    }

    private fun ReelEntity.metadataProcessing(): org.json.JSONObject? =
        runCatching { org.json.JSONObject(processingJson) }.getOrNull()

    private const val MAX_NOTES = 500

    /**
     * Marker revision for local publication blocks. No knowledge document is ever revision 0 —
     * valid remote revisions start at 1 (`FirebaseSyncStore.decode`) — so a local block can never
     * be mistaken for, or collide with, the evidence of a delivered remote revision.
     */
    private const val LOCAL_BLOCK_REVISION: Long = 0L
    private const val QUEUE_BLOCK_REVISION: Long = -1L
    private const val SLOT_TRANSCRIPT = "transcript"
    private const val SLOT_NOTE_PREFIX = "note:"
    private const val EntityTypeReel = "REEL"
}

/**
 * Digest -> R2 reference, durable in Room and cached for the synchronous lookups the mapper needs.
 *
 * The mapper is not a suspend call chain, so [find] cannot query Room. The cache is therefore preloaded
 * once per session ([preload]) and written through synchronously on [remember]; a restart re-populates it
 * from the table, which is what stops an already-uploaded AI output from being re-uploaded — or, when the
 * source bytes are gone, from being dropped as unresolvable.
 */
class RoomObjectRegistry(
    private val db: ReelioDatabase,
    private val store: FirebaseSyncStore
) : KnowledgeSyncBridge.ObjectRegistry {
    private val uid get() = store.uid

    private val cache = java.util.concurrent.ConcurrentHashMap<String, RoomKnowledgeMapper.StoredObject>()

    /** Loads every reference this owner already stored. Safe to call repeatedly. */
    suspend fun preload() {
        for (row in db.firebaseSyncDao().objects(uid)) {
            val key = runCatching { R2ObjectKey.parse(row.objectKey) }.getOrNull() ?: continue
            cache[row.sha256] = RoomKnowledgeMapper.StoredObject(key, row.mime, row.sizeBytes, row.sha256)
        }
    }

    override fun find(sha256: String): RoomKnowledgeMapper.StoredObject? = cache[sha256]

    /**
     * Writes through, suspending on one indexed upsert.
     *
     * The durable row comes first: only after the guarded store commits does the cache answer
     * `find`, so a payload can never be enqueued from a reference that would not survive process
     * death. The write is suspending (T08) — the previous `runBlocking` bridge froze the caller's
     * dispatcher and made cancellation indistinguishable from a storage failure. Cancellation
     * propagates; any other failure becomes a visible `OBJECT_REFERENCE_UNDURABLE` refusal, which
     * keeps the content-addressed work owed rather than publishing an unverifiable reference.
     */
    override suspend fun remember(sha256: String, stored: RoomKnowledgeMapper.StoredObject) {
        try {
            store.guardedUnfenced {
                db.firebaseSyncDao().objectRow(
                    FirebaseObject(
                        uid = uid,
                        sha256 = stored.sha256,
                        objectKey = stored.objectKey.value,
                        mime = stored.mime,
                        sizeBytes = stored.sizeBytes,
                        storedAtMs = System.currentTimeMillis()
                    )
                )
            }
            cache[sha256] = stored
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // The table row is what makes the reference survive process death. Swallowing a write
            // failure would let a payload publish a reference that no durable row names — the exact
            // loss the firebase_object table was introduced to close. Propagating is safe: the bytes
            // are content-addressed (the retry converges on the same object), and the outbox keeps
            // the work owed.
            throw IllegalStateException("OBJECT_REFERENCE_UNDURABLE", failure)
        }
    }
}

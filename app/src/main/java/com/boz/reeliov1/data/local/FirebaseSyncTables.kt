package com.boz.reeliov1.data.local

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** Emulator protocol projection. Not an importer: historical library tables are never read or claimed. */
@Entity(tableName = "firebase_base", primaryKeys = ["uid", "kind", "id"])
data class FirebaseBase(val uid: String, val kind: String, val id: String, val revision: Long, val deleted: Boolean, val payload: String)

@Entity(tableName = "firebase_object", primaryKeys = ["uid", "sha256"])
/**
 * A digest -> R2 reference, persisted the moment an upload is acknowledged.
 *
 * Without this row the reference only exists in the published payload, so a process death between the
 * upload and the publish would leave the bytes uploaded but the local record still claiming "object
 * missing" — and if the source bytes are gone, the AI output can never be published again. The table is
 * the durable half of [com.boz.reeliov1.data.sync.KnowledgeSyncBridge.ObjectRegistry].
 */
data class FirebaseObject(
    val uid: String,
    val sha256: String,
    val objectKey: String,
    val mime: String,
    val sizeBytes: Long,
    val storedAtMs: Long
)

@Entity(tableName = "firebase_draft", primaryKeys = ["uid", "kind", "id"])
data class FirebaseDraft(val uid: String, val kind: String, val id: String, val version: Long, val deleted: Boolean, val payload: String, val basis: Long, val reason: String)

@Entity(tableName = "firebase_outbox", primaryKeys = ["uid", "operationId"], indices = [Index(value = ["uid", "state", "nextAttemptMs"])])
data class FirebaseOperation(
    val uid: String, val operationId: String, val kind: String, val id: String,
    val envelope: String, val draftVersion: Long, val state: String,
    val attempt: Int = 0, val nextAttemptMs: Long = 0,
    val claim: String? = null, val process: String? = null, val leaseUntilMs: Long = 0,
    val receipt: String? = null, val error: String? = null
)

@Entity(tableName = "firebase_session")
data class FirebaseSessionRow(@PrimaryKey val uid: String, val generation: String, val active: Boolean)

/** Device-only note bodies. Deliberately separate from every serializable protocol payload. */
@Entity(tableName = "firebase_local_note", primaryKeys = ["uid", "id"])
data class FirebaseLocalNote(val uid: String, val id: String, val reelId: String, val text: String, val createdAt: String, val updatedAt: String)

@Dao
interface FirebaseSyncDao {
    @Query("SELECT * FROM firebase_local_note WHERE uid=:uid AND id=:id") suspend fun localNote(uid: String, id: String): FirebaseLocalNote?
    /** Every device-local body for one reel, including bodies whose Room counterpart is deleted. */
    @Query("SELECT * FROM firebase_local_note WHERE uid=:uid AND reelId=:reelId ORDER BY id") suspend fun localNotesForReel(uid: String, reelId: String): List<FirebaseLocalNote>
    @Upsert suspend fun localNote(row: FirebaseLocalNote)
    @Query("SELECT * FROM firebase_base WHERE uid=:uid ORDER BY kind,id") suspend fun readBases(uid: String): List<FirebaseBase>

    /**
     * Bases of one kind that still deserve an inbound decision, in deterministic order.
     *
     * A plain `readBases(...).take(limit)` scan starves everything past the first page whenever the
     * head rows keep returning the same non-applying answer (a retained conflict, an applied
     * deletion): those rows would occupy the batch window forever. M2 fairness derives the skip from
     * durable state — nothing transient:
     *  - an equal-or-higher revision of the same delete/live identity already persisted as protected
     *    conflict evidence has been *observed*; delivering it again would only answer
     *    `IgnoredStale` from that evidence, so it is skipped at the scan instead;
     *  - a known deletion no higher than this owner's recorded tombstone marker is settled here;
     *  - a document the row already acknowledged (`remoteVersion >=`) is converged. `syncState`
     *    deliberately does not appear here: the staleness gate answers `IgnoredStale` from
     *    `remoteVersion` alone regardless of pending local work, and the scan must agree with the
     *    gate — a PENDING row past its acked revision re-occupied the window forever, receiving a
     *    no-decision answer and writing no evidence, which is exactly how head-of-window rows
     *    starve the bounded pull. Pending *outbound* work for such a row is reached through
     *    selection, not through re-delivering a document the cloud already has.
     * Absence still never means deletion: only rows in this table are decisions, and this query
     * narrows which of those are outstanding.
     */
    @Query(
        """SELECT b.* FROM firebase_base b
             WHERE b.uid = :uid AND b.kind = :kind
               AND NOT EXISTS (SELECT 1 FROM recovery_conflict c
                   WHERE c.userId = :uid AND c.reelId = b.id
                     AND c.remoteDeleted = b.deleted AND c.remoteRevision >= b.revision)
               AND NOT (b.deleted = 1 AND EXISTS (SELECT 1 FROM tombstone t
                   WHERE t.userId = :uid AND t.entityType = 'REEL' AND t.entityId = b.id AND t.revision >= b.revision))
               AND NOT EXISTS (SELECT 1 FROM knowledge_remote_state s
                   WHERE s.userId = :uid AND s.reelId = b.id
                     AND s.appliedRevision >= b.revision)
             ORDER BY b.kind, b.id LIMIT :limit"""
    )
    suspend fun knowledgeBasesNeedingDecision(uid: String, kind: String, limit: Int): List<FirebaseBase>
    @Query("SELECT * FROM firebase_draft WHERE uid=:uid ORDER BY kind,id") suspend fun readDrafts(uid: String): List<FirebaseDraft>
    @Query("SELECT * FROM firebase_session WHERE uid=:uid") suspend fun session(uid: String): FirebaseSessionRow?
    @Upsert suspend fun session(row: FirebaseSessionRow)
    @Query("SELECT * FROM firebase_base WHERE uid=:uid AND kind=:kind AND id=:id") suspend fun base(uid: String, kind: String, id: String): FirebaseBase?
    @Upsert suspend fun base(row: FirebaseBase)
    @Query("SELECT * FROM firebase_base WHERE uid=:uid ORDER BY kind,id") fun bases(uid: String): Flow<List<FirebaseBase>>
    @Query("SELECT * FROM firebase_draft WHERE uid=:uid AND kind=:kind AND id=:id") suspend fun draft(uid: String, kind: String, id: String): FirebaseDraft?
    @Upsert suspend fun draft(row: FirebaseDraft)
    @Query("SELECT * FROM firebase_draft WHERE uid=:uid ORDER BY kind,id") fun drafts(uid: String): Flow<List<FirebaseDraft>>
    @Query("DELETE FROM firebase_draft WHERE uid=:uid AND kind=:kind AND id=:id AND version=:version") suspend fun clearDraft(uid: String, kind: String, id: String, version: Long): Int
    @Query("SELECT * FROM firebase_outbox WHERE uid=:uid AND operationId=:id") suspend fun operation(uid: String, id: String): FirebaseOperation?
    /** Explicit reviewed replay: restores the *same* immutable request to the normal claim path. */
    @Query("UPDATE firebase_outbox SET state='READY', nextAttemptMs=0, attempt=0, claim=NULL, process=NULL, leaseUntilMs=0 WHERE uid=:uid AND operationId=:id AND state='REJECTED'")
    suspend fun retryReviewed(uid: String, id: String): Int
    @Query("SELECT * FROM firebase_outbox WHERE uid=:uid AND kind=:kind AND id=:id AND state NOT IN ('ACKED','RESOLVED') LIMIT 1") suspend fun unresolved(uid: String, kind: String, id: String): FirebaseOperation?
    /** At most two unsettled operations for one entity: enough to prove "exactly one" without a scan. */
    @Query("SELECT * FROM firebase_outbox WHERE uid=:uid AND kind=:kind AND id=:id AND state NOT IN ('ACKED','RESOLVED') ORDER BY rowid LIMIT 2")
    suspend fun unresolvedOperations(uid: String, kind: String, id: String): List<FirebaseOperation>
    /** REJECTED is terminal history, not outstanding work — see `KnowledgeSyncBridge.Outbox.hasTerminalRejectedOperation`. */
    @Query("SELECT EXISTS(SELECT 1 FROM firebase_outbox WHERE uid=:uid AND kind=:kind AND id=:id AND state='REJECTED')") suspend fun terminalRejected(uid: String, kind: String, id: String): Boolean
    /**
     * Bounded queue occupancy. `REJECTED` is terminal history, not outstanding work: counting it
     * meant a run of terminal rejections could exhaust the queue cap permanently and refuse every
     * new valid operation with `QUEUE_FULL` (M4 requirement 7). The rows are retained as evidence —
     * they simply do not consume capacity.
     */
    @Query("SELECT COUNT(*) FROM firebase_outbox WHERE uid=:uid AND state NOT IN ('ACKED','RESOLVED','REJECTED')") suspend fun pendingCount(uid: String): Int
    /**
     * The operation already scheduled from a specific draft version, if any. Used to make an
     * explicit promotion replay idempotent: a repeated review action returns the same immutable
     * request instead of enqueueing a second one. Terminal/conflict history is excluded — those are
     * not successor operations.
     */
    @Query("""SELECT * FROM firebase_outbox WHERE uid=:uid AND kind=:kind AND id=:id AND draftVersion=:version
        AND state NOT IN ('ACKED','CONFLICT','RESOLVED','REJECTED') ORDER BY rowid DESC LIMIT 1""")
    suspend fun operationForDraft(uid: String, kind: String, id: String, version: Long): FirebaseOperation?
    @Query("SELECT * FROM firebase_object WHERE uid=:uid AND sha256=:sha256") suspend fun objectRow(uid: String, sha256: String): FirebaseObject?
    @Upsert suspend fun objectRow(row: FirebaseObject)
    @Query("SELECT * FROM firebase_object WHERE uid=:uid") suspend fun objects(uid: String): List<FirebaseObject>
    @Query("SELECT * FROM firebase_outbox WHERE uid=:uid ORDER BY operationId") suspend fun operations(uid: String): List<FirebaseOperation>
    @Insert suspend fun insert(row: FirebaseOperation)
    @Update suspend fun update(row: FirebaseOperation): Int
    @Query("""SELECT * FROM firebase_outbox WHERE uid=:uid AND
        ((state IN ('READY','RETRY') AND (nextAttemptMs<=:now OR process!=:process)) OR
         (state='CLAIMED' AND (process!=:process OR leaseUntilMs<=:now)))
        ORDER BY rowid LIMIT 1""")
    suspend fun due(uid: String, now: Long, process: String): FirebaseOperation?
    @Query("""UPDATE firebase_outbox SET state='CLAIMED',claim=:claim,process=:process,leaseUntilMs=:untilMs
        WHERE uid=:uid AND operationId=:id AND
        ((state IN ('READY','RETRY') AND (nextAttemptMs<=:now OR process!=:process)) OR
         (state='CLAIMED' AND (process!=:process OR leaseUntilMs<=:now)))""")
    suspend fun claim(uid: String, id: String, now: Long, process: String, claim: String, untilMs: Long): Int
}

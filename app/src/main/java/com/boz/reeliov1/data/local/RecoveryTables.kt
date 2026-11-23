package com.boz.reeliov1.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * Durable Phase I recovery state.
 *
 * A review is a frozen, self-contained capture of one source reel; it intentionally has **no
 * foreign key** to `reel`, so deleting or archiving the source can never cascade away the only
 * evidence of what the user reviewed. An action is the single durable identity for one Save-as-New
 * attempt: its target reel ID is reserved before any filesystem work, which is why a repeated tap
 * (or a process death) converges on the same reservation instead of creating a second copy.
 */
object RecoveryCodecs {
    const val PLAIN = "PLAIN"
    const val GZIP = "GZIP"
}

object RecoveryReviewStatuses {
    const val OPEN = "OPEN"
    const val BLOCKED = "BLOCKED"
    const val COPY_PENDING_SYNC = "COPY_PENDING_SYNC"
    const val RESOLVED = "RESOLVED"
}

object RecoveryActionStates {
    const val PREPARED = "PREPARED"
    const val BLOCKED = "BLOCKED"
    const val LOCAL_COMMITTED = "LOCAL_COMMITTED"
    const val ACKED = "ACKED"
}

object RecoveryAliasPolicies {
    const val REQUIRE_AVAILABLE = "REQUIRE_AVAILABLE"
    const val SEPARATE_COPY_KEEP_ALIASES = "SEPARATE_COPY_KEEP_ALIASES"
}

/**
 * Immutable review bytes plus the exact token they were captured against.
 *
 * [contentBlob] is the only copy the recovery flow may treat as "what the user reviewed": the
 * mutable library rows are re-read solely to detect change. [decodedDigest] is the SHA-256 of the
 * decoded bytes; [decodedBytes] bounds replay and retention sizing (16 MiB decoded limit).
 */
@Entity(
    tableName = "recovery_review",
    primaryKeys = ["userId", "reviewId"],
    indices = [
        Index(value = ["userId", "sourceReelId", "reviewId"]),
        Index(value = ["userId", "status"])
    ]
)
data class RecoveryReviewEntity(
    val userId: String,
    val reviewId: String,
    val sourceReelId: String,
    val status: String,
    val conflictKeysJson: String,
    val sourceToken: String,
    val contentBlob: ByteArray,
    val codec: String,
    val decodedDigest: String,
    val decodedBytes: Long,
    val availabilityJson: String,
    val createdAtMs: Long,
    val updatedAtMs: Long
)

/**
 * One durable local recovery action. `(userId, reviewId)` is unique: one reviewed source has one
 * copy identity per installation. `(userId, targetReelId)` is unique: a reserved target cannot be
 * claimed by a second action. All states except [RecoveryActionStates.ACKED] are unresolved work;
 * [RecoveryActionStates.BLOCKED] keeps its identity so a retry reuses it.
 */
@Entity(
    tableName = "recovery_action",
    primaryKeys = ["userId", "actionId"],
    indices = [
        Index(value = ["userId", "reviewId"], unique = true),
        Index(value = ["userId", "targetReelId"], unique = true),
        Index(value = ["userId", "sourceReelId"]),
        Index(value = ["userId", "state"])
    ]
)
data class RecoveryActionEntity(
    val userId: String,
    val actionId: String,
    val reviewId: String,
    val sourceReelId: String,
    val targetReelId: String,
    val noteIdMapJson: String,
    val aliasPolicy: String,
    val preparationManifestJson: String?,
    val state: String,
    val errorCode: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long
)

/**
 * The knowledge tier's own remote observation (`appliedRevision` of `firebase_base`), never a
 * local ACK and never a copy of `reel.remoteVersion`. Metadata and knowledge revisions are
 * independent servers-side counters; sharing one field let a high metadata revision suppress a
 * lower knowledge revision (R09).
 */
@Entity(
    tableName = "knowledge_remote_state",
    primaryKeys = ["userId", "reelId"],
    indices = [Index(value = ["userId", "deleted"])]
)
data class KnowledgeRemoteStateEntity(
    val userId: String,
    val reelId: String,
    val appliedRevision: Long,
    val deleted: Boolean
)

/** Owner-scoped durable recovery queries. Multi-statement decisions are composed by the service. */
@Dao
interface RecoveryDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertReview(review: RecoveryReviewEntity)

    @Query("SELECT * FROM recovery_review WHERE userId = :userId AND reviewId = :reviewId")
    suspend fun review(userId: String, reviewId: String): RecoveryReviewEntity?

    @Query("SELECT * FROM recovery_review WHERE userId = :userId AND sourceReelId = :sourceReelId ORDER BY createdAtMs DESC, reviewId DESC LIMIT :limit")
    suspend fun reviewsForSource(userId: String, sourceReelId: String, limit: Int): List<RecoveryReviewEntity>

    @Query("SELECT COUNT(*) FROM recovery_review WHERE userId = :userId")
    suspend fun reviewCount(userId: String): Int

    /**
     * Keyset page over `(sourceReelId, reviewId)`. [afterSource] null starts at the beginning;
     * both cursor parts are opaque to the UI. Stable ordering means a caller can enumerate every
     * row exactly once without OFFSET drift.
     */
    @Query(
        """SELECT * FROM recovery_review WHERE userId = :userId
             AND (:afterSource IS NULL OR sourceReelId > :afterSource
                  OR (sourceReelId = :afterSource AND reviewId > :afterReview))
             ORDER BY sourceReelId, reviewId LIMIT :limit"""
    )
    suspend fun reviewsPage(userId: String, afterSource: String?, afterReview: String?, limit: Int): List<RecoveryReviewEntity>

    @Query("UPDATE recovery_review SET status = :nextStatus, updatedAtMs = :nowMs WHERE userId = :userId AND reviewId = :reviewId AND status IN (:expected)")
    suspend fun transitionReview(userId: String, reviewId: String, expected: List<String>, nextStatus: String, nowMs: Long): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAction(action: RecoveryActionEntity)

    @Query("SELECT * FROM recovery_action WHERE userId = :userId AND actionId = :actionId")
    suspend fun action(userId: String, actionId: String): RecoveryActionEntity?

    @Query("SELECT * FROM recovery_action WHERE userId = :userId AND reviewId = :reviewId")
    suspend fun actionForReview(userId: String, reviewId: String): RecoveryActionEntity?

    @Query("SELECT * FROM recovery_action WHERE userId = :userId AND sourceReelId = :sourceReelId ORDER BY createdAtMs, actionId LIMIT :limit")
    suspend fun actionsForSource(userId: String, sourceReelId: String, limit: Int): List<RecoveryActionEntity>

    @Query("SELECT * FROM recovery_action WHERE userId = :userId AND targetReelId = :targetReelId")
    suspend fun actionForTarget(userId: String, targetReelId: String): RecoveryActionEntity?

    /** Conditional transition: 0 rows means the action was not in an expected state (or not owned). */
    @Query("UPDATE recovery_action SET state = :nextState, errorCode = :errorCode, updatedAtMs = :nowMs WHERE userId = :userId AND actionId = :actionId AND state IN (:expected)")
    suspend fun transitionAction(userId: String, actionId: String, expected: List<String>, nextState: String, errorCode: String?, nowMs: Long): Int

    @Query("SELECT COUNT(*) FROM recovery_action WHERE userId = :userId")
    suspend fun actionCount(userId: String): Int

    /** Actions that still owe a copy, a sync acknowledgement, or an explicit block review. */
    @Query("SELECT COUNT(*) FROM recovery_action WHERE userId = :userId AND state != 'ACKED'")
    suspend fun unresolvedActionCount(userId: String): Int

    /**
     * T10: the single owner-scoped predicate an ordinary reset consults.
     *
     * A RESOLVED review, an ACKED action with a fully settled target, and RESOLVED historical
     * conflict rows alone are history, not obligations. Everything that still owes a decision, a
     * copy, an acknowledgement or a visible block blocks the purge: un-resolved reviews, non-ACKED
     * actions, held knowledge drafts, unresolved knowledge operations (including terminal
     * rejections that await review), and dirty reel/note generations on a recovery target — a
     * saved copy awaiting CREATE ACK or edited after acceptance is still unresolved.
     */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM recovery_review
              WHERE userId = :userId AND status IN ('OPEN','BLOCKED','COPY_PENDING_SYNC'))
           OR EXISTS(SELECT 1 FROM recovery_action
              WHERE userId = :userId AND state IN ('PREPARED','BLOCKED','LOCAL_COMMITTED'))
           OR EXISTS(SELECT 1 FROM recovery_conflict
              WHERE userId = :userId AND status IN ('OPEN','BLOCKED','COPY_PENDING_SYNC'))
           OR EXISTS(SELECT 1 FROM firebase_draft WHERE uid = :userId AND kind = 'knowledge')
           OR EXISTS(SELECT 1 FROM firebase_outbox
              WHERE uid = :userId AND kind = 'knowledge' AND state NOT IN ('ACKED','RESOLVED'))
           OR EXISTS(SELECT 1 FROM recovery_action a JOIN reel r
                        ON r.userId = a.userId AND r.id = a.targetReelId
              WHERE a.userId = :userId AND a.state IN ('LOCAL_COMMITTED','ACKED')
                AND r.syncState NOT IN ('SYNCED','IMPORTED','LOCAL_ONLY'))
           OR EXISTS(SELECT 1 FROM recovery_action a JOIN note n
                        ON n.userId = a.userId AND n.reelId = a.targetReelId
              WHERE a.userId = :userId AND a.state IN ('LOCAL_COMMITTED','ACKED')
                AND n.syncState NOT IN ('SYNCED','IMPORTED','LOCAL_ONLY'))"""
    )
    suspend fun hasUnresolvedRecoveryObligation(userId: String): Boolean

    @Query("INSERT OR IGNORE INTO knowledge_remote_state (userId, reelId, appliedRevision, deleted) VALUES (:userId, :reelId, :revision, :deleted)")
    suspend fun insertKnowledgeStateIfAbsent(userId: String, reelId: String, revision: Long, deleted: Boolean): Long

    /** Monotonic: an older observation can never move the base backwards. */
    @Query("UPDATE knowledge_remote_state SET appliedRevision = :revision, deleted = :deleted WHERE userId = :userId AND reelId = :reelId AND appliedRevision < :revision")
    suspend fun advanceKnowledgeState(userId: String, reelId: String, revision: Long, deleted: Boolean): Int

    @Query("SELECT appliedRevision FROM knowledge_remote_state WHERE userId = :userId AND reelId = :reelId")
    suspend fun knowledgeRevision(userId: String, reelId: String): Long?

    @Query("SELECT * FROM knowledge_remote_state WHERE userId = :userId AND reelId = :reelId")
    suspend fun knowledgeState(userId: String, reelId: String): KnowledgeRemoteStateEntity?

    @Query("SELECT COUNT(*) FROM knowledge_remote_state WHERE userId = :userId")
    suspend fun knowledgeStateCount(userId: String): Int

    @Query("DELETE FROM knowledge_remote_state WHERE userId = :userId")
    suspend fun clearKnowledgeStates(userId: String): Int

    // --- T04 discovery: every durable reason a record needs an explicit decision. -----------------

    /**
     * The union of positive-revision conflicts, unresolved CONFLICT/REJECTED knowledge operations and
     * held knowledge drafts. Deliberately independent of normal library selection, which excludes
     * confirmed tombstones and archived sources. Keyset-ordered by reel id so a page is complete and
     * stable without OFFSET drift.
     */
    @Query(
        """SELECT reelId FROM (
             SELECT reelId AS reelId FROM recovery_conflict WHERE userId = :userId AND status != 'RESOLVED'
             UNION
             SELECT id AS reelId FROM firebase_outbox WHERE uid = :userId AND kind = 'knowledge' AND state IN ('CONFLICT','REJECTED')
             UNION
             SELECT id AS reelId FROM firebase_draft WHERE uid = :userId AND kind = 'knowledge'
           )
           WHERE (:after IS NULL OR reelId > :after) ORDER BY reelId LIMIT :limit"""
    )
    suspend fun candidateReelIdsPage(userId: String, after: String?, limit: Int): List<String>

    @Query(
        """SELECT COUNT(*) FROM (
             SELECT reelId FROM recovery_conflict WHERE userId = :userId AND status != 'RESOLVED'
             UNION
             SELECT id FROM firebase_outbox WHERE uid = :userId AND kind = 'knowledge' AND state IN ('CONFLICT','REJECTED')
             UNION
             SELECT id FROM firebase_draft WHERE uid = :userId AND kind = 'knowledge'
           )"""
    )
    suspend fun candidateCount(userId: String): Int

    @Query("SELECT * FROM recovery_conflict WHERE userId = :userId AND reelId = :reelId ORDER BY remoteRevision, remoteDeleted")
    suspend fun conflictsForReel(userId: String, reelId: String): List<RecoveryConflictEntity>

    @Query("SELECT * FROM media_ledger WHERE ownerUid = :userId AND reelId = :reelId ORDER BY mediaKind, mediaId")
    suspend fun mediaLedgerForReel(userId: String, reelId: String): List<MediaLedgerEntry>

    /** Conditional state/error/preparation-manifest write used by the reservation pipeline (T05). */
    @Query("UPDATE recovery_action SET state = :state, errorCode = :errorCode, preparationManifestJson = :manifest, updatedAtMs = :nowMs WHERE userId = :userId AND actionId = :actionId AND state IN (:expected)")
    suspend fun updatePreparation(userId: String, actionId: String, expected: List<String>, state: String, errorCode: String?, manifest: String?, nowMs: Long): Int

    /**
     * Durable media pins. A review source, a prepared/blocked/committed action and its reserved
     * target are recovery obligations: local cleanup must not discard their bytes while the copy is
     * not yet acknowledged, even though the target reel row deliberately does not exist yet.
     */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM recovery_action
              WHERE userId = :userId AND state IN ('PREPARED','BLOCKED','LOCAL_COMMITTED')
                AND (sourceReelId = :reelId OR targetReelId = :reelId))
           OR EXISTS(SELECT 1 FROM recovery_review
              WHERE userId = :userId AND sourceReelId = :reelId AND status != 'RESOLVED')"""
    )
    suspend fun recoveryPinsReel(userId: String, reelId: String): Boolean

    /**
     * T12: reels the actual library must show beyond metadata/completion projections — committed
     * recovery targets and fully applied knowledge rows. Archived sources are filtered by the
     * router with [sourceArchived]; tombstones by the caller's live-row check.
     */
    @Query(
        """SELECT reelId FROM (
             SELECT targetReelId AS reelId FROM recovery_action
               WHERE userId = :userId AND state IN ('LOCAL_COMMITTED','ACKED')
             UNION
             SELECT reelId FROM knowledge_remote_state WHERE userId = :userId
           ) ORDER BY reelId LIMIT :limit"""
    )
    suspend fun managedKnowledgeReels(userId: String, limit: Int): List<String>

    /** Complete count of the managed-kid set, so a bounded read can refuse a silent truncation. */
    @Query(
        """SELECT COUNT(*) FROM (
             SELECT targetReelId AS reelId FROM recovery_action
               WHERE userId = :userId AND state IN ('LOCAL_COMMITTED','ACKED')
             UNION
             SELECT reelId FROM knowledge_remote_state WHERE userId = :userId
           )"""
    )
    suspend fun managedKnowledgeReelCount(userId: String): Int

    /** True when a different action already committed/acknowledged this source (T06 replay guard). */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM recovery_action
              WHERE userId = :userId AND sourceReelId = :sourceReelId AND actionId != :exceptActionId
                AND state IN ('LOCAL_COMMITTED','ACKED'))"""
    )
    suspend fun hasCommittedActionForSource(userId: String, sourceReelId: String, exceptActionId: String): Boolean

    /** Archived source ids for filtering metadata/completion projections (T12). */
    @Query(
        """SELECT DISTINCT sourceReelId FROM recovery_action
              WHERE userId = :userId AND state IN ('LOCAL_COMMITTED','ACKED') ORDER BY sourceReelId LIMIT :limit"""
    )
    suspend fun archivedSourceIds(userId: String, limit: Int): List<String>

    /** A committed copy makes its source read-only recovery history (T06). */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM recovery_action
              WHERE userId = :userId AND sourceReelId = :reelId AND state IN ('LOCAL_COMMITTED','ACKED'))"""
    )
    suspend fun sourceArchived(userId: String, reelId: String): Boolean

    /** A separately-copied target deliberately left an occupied alias with its current owner. */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM recovery_action
              WHERE userId = :userId AND targetReelId = :reelId AND aliasPolicy = 'SEPARATE_COPY_KEEP_ALIASES')"""
    )
    suspend fun aliasExcludedTarget(userId: String, reelId: String): Boolean

    /** Local clone committed: its reviewed conflicts remain a visible, pinned sync obligation. */
    @Query("UPDATE recovery_conflict SET status = 'COPY_PENDING_SYNC' WHERE userId = :userId AND reelId = :reelId AND status = 'OPEN'")
    suspend fun markConflictsCopyPending(userId: String, reelId: String): Int

    /** Resolves one exact reviewed conflict key; anything not captured by the review is untouched. */
    @Query("UPDATE recovery_conflict SET status = 'RESOLVED' WHERE userId = :userId AND reelId = :reelId AND remoteRevision = :revision AND remoteDeleted = :deleted AND reason = :reason AND status != 'RESOLVED'")
    suspend fun resolveReviewedConflict(userId: String, reelId: String, revision: Long, deleted: Boolean, reason: String): Int

    /** The accepted new-copy CREATE settles the action that produced that exact target. */
    @Query("UPDATE recovery_action SET state = 'ACKED', errorCode = NULL, updatedAtMs = :nowMs WHERE userId = :userId AND actionId = :actionId AND state = 'LOCAL_COMMITTED'")
    suspend fun acknowledgeAction(userId: String, actionId: String, nowMs: Long): Int

    // --- T11 retention: bounded aggregates and lossless representation changes only. ------------

    @Query("SELECT COUNT(*) FROM recovery_review WHERE userId = :userId AND status = :status")
    suspend fun reviewCountByStatus(userId: String, status: String): Int

    @Query("SELECT COUNT(*) FROM recovery_action WHERE userId = :userId AND state = :state")
    suspend fun actionCountByState(userId: String, state: String): Int

    @Query("SELECT COUNT(*) FROM recovery_conflict WHERE userId = :userId AND status = :status")
    suspend fun conflictCountByStatus(userId: String, status: String): Int

    @Query("SELECT COUNT(*) FROM firebase_draft WHERE uid = :userId AND kind = 'knowledge'")
    suspend fun knowledgeDraftCount(userId: String): Int

    @Query("SELECT COUNT(*) FROM firebase_outbox WHERE uid = :userId AND kind = 'knowledge' AND state = :state")
    suspend fun knowledgeOperationCountByState(userId: String, state: String): Int

    @Query("SELECT COUNT(*) FROM recovery_manifest WHERE userId = :userId AND mappingState = 'UNKNOWN'")
    suspend fun unknownManifestCount(userId: String): Int

    @Query("SELECT COUNT(*) FROM note WHERE userId = :userId AND deletedAtMs IS NOT NULL")
    suspend fun deletedNoteHistoryCount(userId: String): Int

    @Query("SELECT SUM(decodedBytes) FROM recovery_review WHERE userId = :userId")
    suspend fun retainedReviewDecodedBytes(userId: String): Long?

    /**
     * Reviews that may be compacted: resolved by an accepted target, with the action that owns the
     * target already ACKED. Only PLAIN representations are selected; GZIP is already compact.
     */
    @Query(
        """SELECT r.reviewId FROM recovery_review r
             WHERE r.userId = :userId AND r.status = 'RESOLVED' AND r.codec = 'PLAIN'
               AND EXISTS (SELECT 1 FROM recovery_action a
                     WHERE a.userId = r.userId AND a.reviewId = r.reviewId AND a.state = 'ACKED')
             ORDER BY r.reviewId LIMIT :limit"""
    )
    suspend fun compactableReviewIds(userId: String, limit: Int): List<String>

    /**
     * Replaces only the storage representation. Identity, source token and the decoded digest are
     * immutable, and the conditional `codec` predicate makes a concurrent change a no-op so the
     * caller can report failure instead of overwriting newer bytes.
     */
    @Query(
        """UPDATE recovery_review SET contentBlob = :blob, codec = :codec, updatedAtMs = :updatedAtMs
             WHERE userId = :userId AND reviewId = :reviewId AND codec = :expectedCodec
               AND decodedDigest = :expectedDigest AND decodedBytes = :expectedBytes"""
    )
    suspend fun replaceReviewRepresentation(
        userId: String, reviewId: String, expectedCodec: String, expectedDigest: String,
        expectedBytes: Long, blob: ByteArray, codec: String, updatedAtMs: Long
    ): Int
}

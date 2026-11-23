package com.boz.reeliov1.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Every query is user-scoped and every list query is bounded by an explicit LIMIT.
 * DAOs perform no multi-statement business logic: compose them in [LocalWriteStore] inside one transaction.
 */
@Dao
interface LibraryDao {
    @Query("SELECT * FROM recovery_component WHERE userId = :userId AND componentType = :type AND componentId = :id")
    suspend fun recoveryComponent(userId: String, type: String, id: String): RecoveryComponentEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM recovery_conflict WHERE userId=:userId AND reelId=:reelId AND remoteRevision>0 AND status != 'RESOLVED')")
    suspend fun hasOpenRecoveryConflict(userId: String, reelId: String): Boolean

    @Query("SELECT * FROM recovery_conflict WHERE userId=:userId AND reelId=:reelId AND remoteRevision <= 0 ORDER BY remoteRevision, remoteDeleted")
    suspend fun localRecoveryBlocks(userId: String, reelId: String): List<RecoveryConflictEntity>

    @Query("DELETE FROM recovery_conflict WHERE userId=:userId AND reelId=:reelId AND remoteRevision=:revision AND remoteDeleted=:deleted AND reason=:reason AND status=:status AND remoteEvidence=:evidence AND localSnapshot=:snapshot AND remoteRevision <= 0")
    suspend fun deleteMatchingLocalBlock(userId: String, reelId: String, revision: Long, deleted: Boolean, reason: String, status: String, evidence: String, snapshot: String): Int

    /**
     * Replaces the evidence of one **local publication-block marker**.
     *
     * A marker is keyed by `(owner, reel, sentinel revision, deleted)`, so a different refusal for
     * the same record collides with the previous marker. `INSERT OR IGNORE` silently retained the
     * old reason — the review list then explained the current block with evidence that no longer
     * described it. This checked update is allowed only at sentinel revisions (`<= 0`); delivered
     * remote evidence (`revision >= 1`) can never be changed through it.
     */
    @Query(
        """UPDATE recovery_conflict SET reason=:reason, remoteEvidence=:evidence, localSnapshot=:snapshot, status='BLOCKED'
             WHERE userId=:userId AND reelId=:reelId AND remoteRevision=:revision AND remoteDeleted=0
               AND remoteRevision <= 0"""
    )
    suspend fun updateLocalBlockMarker(
        userId: String, reelId: String, revision: Long, reason: String, evidence: String, snapshot: String
    ): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRecoveryManifest(manifest: RecoveryManifestEntity)

    @Query("INSERT OR IGNORE INTO recovery_component (userId, componentType, componentId, localGeneration, ackedGeneration) VALUES (:userId, :type, :id, 0, NULL)")
    suspend fun ensureRecoveryComponent(userId: String, type: String, id: String)

    @Query("UPDATE recovery_component SET localGeneration = localGeneration + 1 WHERE userId = :userId AND componentType = :type AND componentId = :id")
    suspend fun incrementRecoveryGeneration(userId: String, type: String, id: String): Int

    @androidx.room.Transaction
    suspend fun advanceRecoveryGeneration(userId: String, type: String, id: String) {
        ensureRecoveryComponent(userId, type, id)
        check(incrementRecoveryGeneration(userId, type, id) == 1)
    }

    /**
     * Advances one component's acknowledgement **only while the captured generation is still the
     * current generation**. A newer local edit, a note inserted after capture, or a note deleted after
     * capture has a higher generation, so a receipt for the older bytes can never settle it. The
     * `ackedGeneration` comparison also makes a delayed or replayed update monotonic: evidence never
     * moves backwards and an already acknowledged generation is not rewritten.
     *
     * Returns 1 only when a row was actually advanced; callers use that as the proof that the row
     * itself (not merely an old receipt) is now settled.
     */
    @Query(
        """UPDATE recovery_component SET ackedGeneration = :generation
             WHERE userId = :userId AND componentType = :type AND componentId = :id
               AND localGeneration = :generation
               AND (ackedGeneration IS NULL OR ackedGeneration < :generation)"""
    )
    suspend fun acknowledgeRecoveryComponent(userId: String, type: String, id: String, generation: Long): Int

    /** The immutable manifest bound to one operation, or null when the operation never had one. */
    @Query("SELECT * FROM recovery_manifest WHERE userId = :userId AND operationId = :operationId")
    suspend fun recoveryManifest(userId: String, operationId: String): RecoveryManifestEntity?

    /**
     * Marks one note's own ledger row settled. Called only after [acknowledgeRecoveryComponent]
     * advanced the exact captured generation inside the same transaction, so this cannot mark a
     * newer edit clean. A soft-deleted note keeps its tombstone row; only its ledger state changes.
     */
    @Query("UPDATE note SET syncState = 'SYNCED' WHERE userId = :userId AND id = :id")
    suspend fun markNoteSettled(userId: String, id: String): Int

    /**
     * Records the acknowledged remote revision without touching local ledger state. A reel edited
     * after its snapshot was captured stays dirty, but the successor built from it must start from
     * this accepted remote base rather than being refused as an unprocessed remote base.
     */
    @Query("UPDATE reel SET syncState = 'SYNCED' WHERE userId = :userId AND id = :id")
    suspend fun markReelKnowledgeSettled(userId: String, id: String): Int

    @Query("UPDATE reel SET remoteVersion = MAX(remoteVersion, :revision) WHERE userId = :userId AND id = :id")
    suspend fun markReelRemoteRevision(userId: String, id: String, revision: Long): Int
    // --- reels
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertReel(reel: ReelEntity)
    @Update suspend fun updateReel(reel: ReelEntity): Int
    @Query("SELECT * FROM reel WHERE userId = :userId AND id = :id") suspend fun reel(userId: String, id: String): ReelEntity?

    /**
     * Every row this owner holds, **soft-deleted included**, up to [limit]. Media retention needs the
     * tombstones: a deleted reel is still recoverable until its deletion is acknowledged, and its
     * `media` document is the only record that another account's bytes were uploaded here at all.
     */
    @Query("SELECT * FROM reel WHERE userId = :userId ORDER BY id LIMIT :limit")
    suspend fun reelsIncludingDeleted(userId: String, limit: Int): List<ReelEntity>

    /** Whether [reelsIncludingDeleted] reached the end of this owner's rows. */
    @Query("SELECT COUNT(*) FROM reel WHERE userId = :userId") suspend fun ownedReelCount(userId: String): Int
    @Query("SELECT * FROM reel WHERE userId = :userId AND platform = :platform COLLATE NOCASE AND (platformContentId = :contentId OR instr(originalUrl, :contentId) > 0) AND deletedAtMs IS NULL ORDER BY id")
    suspend fun reelsForPlatformId(userId: String, platform: String, contentId: String): List<ReelEntity>

    /**
     * Reels that still owe the cloud something — their own edits *or* any unsettled note, including a
     * locally deleted note, whose pending generation is embodied only in this parent's document.
     *
     * Four clauses make selection complete, fair and safe (M2):
     *  - **Completeness.** The note-exists clause means a settled reel with only note work is still
     *    offered; before it, note-only work behind a settled parent was invisible to the pump forever.
     *    Deleted notes count: their deletion is exactly the pending state.
     *  - **No cross-counter settlement.** The old `revision > baseRemoteVersion` clause compared a
     *    local counter to a server counter and read their order as evidence; it is gone. Ledger state
     *    alone marks a row pending or settled (requirement 5).
     *  - **Fair rotation.** A reel whose knowledge operation has not reached a terminal state is not
     *    re-offered: the outbox owns that work's retry, and a bounded batch cannot let already-queued
     *    records occupy the first slots every cycle while later reels starve (requirement 6). A
     *    terminal `REJECTED` operation is not outstanding work either — the record comes back into
     *    the offered set, where the bridge reports it as held with a durable review marker rather
     *    than freezing it invisibly. The rules derive entirely from durable rows, so rotation is
     *    restart-safe without a cursor to lose.
     *    The `ORDER BY` puts locally blocked records (a `remoteRevision = 0` marker — see
     *    [com.boz.reeliov1.data.sync.KnowledgeSyncBridge.publish]) behind movable ones within the
     *    same deterministic ordering: a permanently refused record yields head slots without being
     *    hidden, and the ordering stays fully derived from durable rows.
     *  - **Known deletions.** A base-table knowledge tombstone settles every same-ID offer — an
     *    acknowledged deletion must never re-queue, and a live reel under a known remote deletion is
     *    blocked; the bridge records that block once, and re-selecting it every cycle would be the
     *    crash loop the `REMOTE_TOMBSTONED` path exists to end. The clause is kind-scoped: only the
     *    knowledge tier acknowledges a reel's own deletion (the membership-row trap `aMembership…
     *    NeverSuppressesTheReelsOwnDeletion` pins).
     *
     * `IMPORTED` and `LOCAL_ONLY` rows owe nothing: they were written by the import and the processing-
     * completion paths, which promise zero cloud backfill, and they never had a server base to advance
     * toward. A later edit moves such a row to `PENDING` through `LocalWriteStore`, where selection
     * picks it up. Publishing them anyway would push note bodies and source URLs of records the user
     * never opted into — the contract `roomProcessingJourney...NeverPublishesPrivateContent` pins.
     */
    @Query(
        """SELECT * FROM reel WHERE userId = :userId
             AND syncState NOT IN ('IMPORTED', 'LOCAL_ONLY')
             AND (syncState != 'SYNCED'
                  OR EXISTS (SELECT 1 FROM note n
                             WHERE n.userId = reel.userId AND n.reelId = reel.id
                               AND n.syncState NOT IN ('SYNCED', 'IMPORTED', 'LOCAL_ONLY')))
             AND NOT EXISTS (SELECT 1 FROM firebase_base b
                 WHERE b.uid = reel.userId AND b.kind = 'knowledge' AND b.id = reel.id AND b.deleted = 1)
             AND NOT EXISTS (SELECT 1 FROM firebase_outbox o
                 WHERE o.uid = reel.userId AND o.kind = 'knowledge' AND o.id = reel.id
                   AND o.state NOT IN ('ACKED', 'RESOLVED', 'REJECTED'))
             AND NOT EXISTS (SELECT 1 FROM recovery_action a
                 WHERE a.userId = reel.userId AND a.sourceReelId = reel.id
                   AND a.state IN ('LOCAL_COMMITTED','ACKED'))
           ORDER BY EXISTS (SELECT 1 FROM recovery_conflict c
                            WHERE c.userId = reel.userId AND c.reelId = reel.id AND c.remoteRevision <= 0) ASC,
                    updatedAtMs ASC, id LIMIT :limit"""
    )
    suspend fun unsyncedReels(userId: String, limit: Int): List<ReelEntity>

    /** Presence probe for the account disclosure: counts rows without loading any. */
    @Query("SELECT COUNT(*) FROM reel") suspend fun reelCount(): Int

    @Query("SELECT * FROM reel WHERE userId = :userId AND id = :id AND deletedAtMs IS NULL") fun observeReel(userId: String, id: String): Flow<ReelEntity?>
    @Query("SELECT * FROM reel WHERE userId = :userId AND deletedAtMs IS NULL ORDER BY createdAtMs DESC, id LIMIT :limit")
    fun observeReels(userId: String, limit: Int): Flow<List<ReelEntity>>
    @Query("""SELECT r.* FROM reel r JOIN membership m ON m.reelId = r.id
              WHERE r.userId = :userId AND r.deletedAtMs IS NULL AND m.categoryId = :categoryId AND m.deletedAtMs IS NULL
              ORDER BY r.createdAtMs DESC, r.id LIMIT :limit""")
    fun observeReelsInCategory(userId: String, categoryId: String, limit: Int): Flow<List<ReelEntity>>
    /** Stage 4 bulk reads for the repository snapshot (bounded by [limit]). */
    @Query("SELECT * FROM reel WHERE userId = :userId AND deletedAtMs IS NULL ORDER BY createdAtMs DESC, id LIMIT :limit")
    suspend fun liveReels(userId: String, limit: Int): List<ReelEntity>
    @Query("SELECT COUNT(*) FROM reel WHERE userId = :userId AND deletedAtMs IS NULL") suspend fun liveReelCount(userId: String): Int
    /** Hard delete (cascades to notes/membership/aliases). Reserved for tombstone GC / tests; normal deletes are soft. */
    @Query("DELETE FROM reel WHERE id = :id") suspend fun purgeReel(id: String): Int

    // --- categories
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertCategory(category: CategoryEntity)
    @Update suspend fun updateCategory(category: CategoryEntity): Int
    @Query("SELECT * FROM category WHERE userId = :userId AND id = :id") suspend fun category(userId: String, id: String): CategoryEntity?
    @Query("SELECT * FROM category WHERE userId = :userId AND deletedAtMs IS NULL ORDER BY name COLLATE NOCASE, id LIMIT :limit")
    fun observeCategories(userId: String, limit: Int): Flow<List<CategoryEntity>>
    @Query("SELECT * FROM category WHERE userId = :userId AND deletedAtMs IS NULL ORDER BY name COLLATE NOCASE, id LIMIT :limit")
    suspend fun liveCategories(userId: String, limit: Int): List<CategoryEntity>
    @Query("DELETE FROM category WHERE id = :id") suspend fun purgeCategory(id: String): Int

    // --- notes
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertNote(note: NoteEntity)
    @Update suspend fun updateNote(note: NoteEntity): Int
    @Query("SELECT * FROM note WHERE userId = :userId AND id = :id") suspend fun note(userId: String, id: String): NoteEntity?
    @Query("SELECT * FROM note WHERE userId = :userId AND reelId = :reelId AND deletedAtMs IS NULL ORDER BY createdAtMs, id LIMIT :limit")
    fun observeNotes(userId: String, reelId: String, limit: Int): Flow<List<NoteEntity>>
    @Query("SELECT * FROM note WHERE userId = :userId AND reelId = :reelId AND deletedAtMs IS NULL LIMIT :limit")
    suspend fun liveNotesOf(userId: String, reelId: String, limit: Int): List<NoteEntity>

    @Query("SELECT * FROM note WHERE userId = :userId AND reelId = :reelId ORDER BY id")
    suspend fun notesIncludingDeleted(userId: String, reelId: String): List<NoteEntity>

    @Query("SELECT * FROM note WHERE userId = :userId AND reelId = :reelId AND deletedAtMs IS NULL ORDER BY createdAtMs, id LIMIT :limit")
    suspend fun notesOf(userId: String, reelId: String, limit: Int): List<NoteEntity>

    /**
     * Whether any note of this reel still carries unacknowledged local state — live or soft-deleted.
     *
     * Deliberately *not* limited to live rows: a locally deleted note's deletion is itself pending
     * work until its generation is acknowledged, and its absence from a document proves nothing.
     * `revision > remoteVersion` (the clause this query used to carry) compared two independent
     * counters (M2 requirement 5) and proved nothing. And IMPORTED/LOCAL_ONLY notes share the exact
     * semantics their parents already have in [unsyncedReels]: they are local-only history that the
     * knowledge tier never publishes, so they must not block reconciliation of the record either —
     * treating them as pending made a record defend itself against every pull forever with work
     * that will never be offered, and permanently conflicted the device with its own import.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM note WHERE userId = :userId AND reelId = :reelId AND syncState NOT IN ('SYNCED', 'IMPORTED', 'LOCAL_ONLY'))")
    suspend fun hasUnsettledNotes(userId: String, reelId: String): Boolean

    /** Total live notes for one reel, unbounded: the page from [notesOf] is only complete when its size equals this. */
    @Query("SELECT COUNT(*) FROM note WHERE userId = :userId AND reelId = :reelId AND deletedAtMs IS NULL")
    suspend fun liveNoteCount(userId: String, reelId: String): Int

    /**
     * T09: soft-deletes one clean managed note because a complete supported document omitted it.
     *
     * The `syncState = 'SYNCED'` and `deletedAtMs IS NULL` predicates make this a no-op for anything
     * with pending local work or an existing tombstone, and the body is deliberately retained. No
     * recovery generation is advanced: a remote omission is not local user work, and advancing it
     * would make the note look like a pending local deletion the next publish must send.
     */
    @Query(
        """UPDATE note SET deletedAtMs = :nowMs, updatedAtMs = :nowMs
             WHERE userId = :userId AND reelId = :reelId AND id = :noteId
               AND deletedAtMs IS NULL AND syncState = 'SYNCED'"""
    )
    suspend fun softDeleteNoteFromInbound(userId: String, reelId: String, noteId: String, nowMs: Long): Int

    /**
     * Records protected-inbound evidence exactly once. The primary key
     * `(userId, reelId, remoteRevision, remoteDeleted)` is the dedup identity: a repeated delivery of
     * the same remote state must not overwrite the earliest evidence or create a second conflict.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRecoveryConflict(conflict: RecoveryConflictEntity): Long

    /**
     * The highest remote revision already persisted as protected evidence for one reel. Remote-domain
     * only — it is never compared against a local revision counter.
     */
    @Query("SELECT MAX(remoteRevision) FROM recovery_conflict WHERE userId = :userId AND reelId = :reelId")
    suspend fun lastObservedRemoteRevision(userId: String, reelId: String): Long?

    /**
     * Retires a protected-inbound observation that an accepted receipt proves was **this operation's
     * own committed write**, not competing remote state.
     *
     * The protocol admits exactly one write per remote revision, and the receipt's result at
     * [revision] is byte-identical to the immutable request, so a delivered document at that exact
     * identity cannot be a conflict. If the pump observed it while the operation was in flight, the
     * evidence row is real history but its *open* flag would suppress every successor forever
     * (M4 lost-ACK scenario). The row is retained; only the status changes, so the evidence stays
     * auditable and the successor can be scheduled. Never called for a `CONFLICT` receipt — there
     * the remote document genuinely diverged.
     */
    @Query(
        """UPDATE recovery_conflict SET status = 'RESOLVED'
             WHERE userId = :userId AND reelId = :reelId AND remoteRevision = :revision
               AND remoteDeleted = :remoteDeleted AND status != 'RESOLVED'"""
    )
    suspend fun resolveSelfObservedConflict(userId: String, reelId: String, revision: Long, remoteDeleted: Boolean): Int

    /**
     * Clears only a local publication-block marker: remote revision 0 is a value no delivered
     * document can have (`FirebaseSyncStore.decode` requires rev >= 1), so real conflict evidence —
     * whatever its status — is untouchable through this statement.
     */
    @Query("DELETE FROM recovery_conflict WHERE userId = :userId AND reelId = :reelId AND remoteRevision = 0 AND remoteDeleted = 0")
    suspend fun clearRecoveryLocalBlock(userId: String, reelId: String): Int

    @Query("DELETE FROM recovery_conflict WHERE userId = :userId AND reelId = :reelId AND remoteRevision = -1 AND remoteDeleted = 0 AND reason = 'QUEUE_FULL'")
    suspend fun clearQueueFullBlock(userId: String, reelId: String): Int

    // --- membership
    @Query("SELECT * FROM membership WHERE userId = :userId AND categoryId IS NOT NULL AND deletedAtMs IS NULL LIMIT :limit")
    suspend fun liveMemberships(userId: String, limit: Int): List<MembershipEntity>
    @Query("SELECT * FROM membership WHERE userId = :userId AND categoryId IS NOT NULL AND deletedAtMs IS NULL LIMIT :limit")
    fun observeMemberships(userId: String, limit: Int): Flow<List<MembershipEntity>>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsertMembership(m: MembershipEntity)
    @Query("SELECT * FROM membership WHERE reelId = :reelId AND userId = :userId") suspend fun membership(userId: String, reelId: String): MembershipEntity?
    @Query("SELECT * FROM membership WHERE userId = :userId AND categoryId = :categoryId AND deletedAtMs IS NULL LIMIT :limit")
    suspend fun membershipsOfCategory(userId: String, categoryId: String, limit: Int): List<MembershipEntity>

    // --- aliases (duplicate detection)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertAlias(alias: ReelAliasEntity): Long
    @Query("DELETE FROM reel_alias WHERE userId = :userId AND reelId = :reelId AND aliasHash = :hash")
    suspend fun deleteAliasForReel(userId: String, reelId: String, hash: String): Int
    /** Caller passes a small list (a reel has a handful of aliases); SQLite variable limit is 999. */
    @Query("SELECT * FROM reel_alias WHERE userId = :userId AND aliasHash IN (:hashes)")
    suspend fun aliasesByHash(userId: String, hashes: List<String>): List<ReelAliasEntity>
    /** A deleted reel no longer owns its aliases (mirrors the backend): the same URL may be saved again as a new reel. */
    @Query("DELETE FROM reel_alias WHERE userId = :userId AND reelId = :reelId") suspend fun deleteAliasesOf(userId: String, reelId: String): Int
    @Query("SELECT * FROM reel_alias WHERE userId = :userId AND reelId = :reelId LIMIT :limit")
    suspend fun aliasesOf(userId: String, reelId: String, limit: Int): List<ReelAliasEntity>

    // --- tombstones
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putTombstone(t: TombstoneEntity)
    @Query("SELECT * FROM tombstone WHERE userId = :userId AND entityType = :type AND entityId = :id")
    suspend fun tombstone(userId: String, type: String, id: String): TombstoneEntity?
    @Query("DELETE FROM tombstone WHERE userId = :userId AND entityType = :type AND entityId = :id")
    suspend fun clearTombstone(userId: String, type: String, id: String): Int

    // --- conflicts
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertConflict(c: ConflictEntity): Long
    @Query("SELECT * FROM conflict WHERE userId = :userId AND resolvedAtMs IS NULL ORDER BY createdAtMs DESC, id LIMIT :limit")
    fun observeOpenConflicts(userId: String, limit: Int): Flow<List<ConflictEntity>>
    @Query("SELECT COUNT(*) FROM conflict WHERE userId = :userId AND resolvedAtMs IS NULL") suspend fun openConflictCount(userId: String): Int
}

@Dao
interface SyncDao {
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertMutation(m: PendingMutationEntity): Long
    @Query("SELECT EXISTS(SELECT 1 FROM pending_mutation WHERE mutationId = :mutationId)") suspend fun mutationExists(mutationId: String): Boolean
    @Query("SELECT COUNT(*) FROM pending_mutation WHERE userId = :userId") suspend fun pendingCount(userId: String): Int
    @Query("SELECT COUNT(*) FROM pending_mutation WHERE userId = :userId") fun observePendingCount(userId: String): Flow<Int>
    @Query("SELECT COUNT(*) FROM pending_mutation WHERE userId = :userId AND entityType = :type AND entityId = :id")
    suspend fun pendingCountFor(userId: String, type: String, id: String): Int
    /** The device-only ledger rows for one identity and operation, oldest first. */
    @Query(
        "SELECT * FROM pending_mutation WHERE userId = :userId AND entityType = :type AND entityId = :id " +
            "AND op = :op ORDER BY createdAtMs, seq"
    )
    suspend fun mutationsFor(userId: String, type: String, id: String, op: String): List<PendingMutationEntity>
    @Query("SELECT * FROM pending_mutation WHERE userId = :userId AND mutationId = :mutationId") suspend fun mutation(userId: String, mutationId: String): PendingMutationEntity?
    @Query("SELECT * FROM pending_mutation WHERE userId = :userId AND nextAttemptAtMs <= :nowMs ORDER BY seq LIMIT :limit")
    suspend fun nextBatch(userId: String, nowMs: Long, limit: Int): List<PendingMutationEntity>
    /** Acknowledge removes exactly the matching immutable operation. */
    @Query("DELETE FROM pending_mutation WHERE userId = :userId AND mutationId = :mutationId") suspend fun deleteMutation(userId: String, mutationId: String): Int
    @Query("DELETE FROM pending_mutation WHERE userId = :userId AND entityType = :type AND entityId = :id AND op = :op")
    suspend fun deleteMutationsFor(userId: String, type: String, id: String, op: String): Int
    @Query("UPDATE pending_mutation SET attempts = attempts + 1, nextAttemptAtMs = :nextAttemptAtMs, lastError = :error WHERE userId = :userId AND mutationId = :mutationId")
    suspend fun recordFailure(userId: String, mutationId: String, nextAttemptAtMs: Long, error: String): Int

    @Query("UPDATE reel SET remoteVersion = MAX(remoteVersion, :rev), syncState = CASE WHEN :clean THEN 'SYNCED' ELSE syncState END WHERE userId = :userId AND id = :id")
    suspend fun markReelAcked(userId: String, id: String, rev: Long, clean: Boolean): Int
    @Query("UPDATE category SET remoteVersion = MAX(remoteVersion, :rev), syncState = CASE WHEN :clean THEN 'SYNCED' ELSE syncState END WHERE userId = :userId AND id = :id")
    suspend fun markCategoryAcked(userId: String, id: String, rev: Long, clean: Boolean): Int
    @Query("UPDATE note SET remoteVersion = MAX(remoteVersion, :rev), syncState = CASE WHEN :clean THEN 'SYNCED' ELSE syncState END WHERE userId = :userId AND id = :id")
    suspend fun markNoteAcked(userId: String, id: String, rev: Long, clean: Boolean): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSyncState(s: SyncStateEntity)
    @Query("SELECT * FROM sync_state WHERE userId = :userId") suspend fun syncState(userId: String): SyncStateEntity?
}

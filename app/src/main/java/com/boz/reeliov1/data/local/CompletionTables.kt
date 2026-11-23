package com.boz.reeliov1.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

/** Local-only immutable ownership and candidate evidence. NEVER a Firebase payload or upload source. */
@Entity(tableName = "completion_handoff", primaryKeys = ["uid", "requestId"])
data class CompletionRow(
    val uid: String,
    val requestId: String,
    val originGeneration: String,
    val url: String,
    val state: String,
    val candidateJson: String?,
    val candidateHash: String?,
    val backendReelId: String?,
)

@Dao
interface CompletionDao {
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insert(row: CompletionRow)
    @Update suspend fun update(row: CompletionRow): Int
    @Query("SELECT * FROM completion_handoff WHERE uid = :uid AND requestId = :requestId")
    suspend fun find(uid: String, requestId: String): CompletionRow?
    @Query("SELECT * FROM completion_handoff WHERE uid = :uid AND state = 'COMMITTED' ORDER BY requestId LIMIT :limit")
    suspend fun committed(uid: String, limit: Int): List<CompletionRow>
    @Query("""SELECT r.* FROM reel r JOIN completion_handoff c ON c.uid = r.userId AND c.requestId = r.id
        WHERE c.uid = :uid AND c.state = 'COMMITTED' AND r.deletedAtMs IS NULL
        AND NOT EXISTS (SELECT 1 FROM tombstone t WHERE t.userId = :uid AND t.entityType = 'REEL' AND t.entityId = r.id)
        AND NOT EXISTS (SELECT 1 FROM firebase_base b WHERE b.uid = :uid AND b.kind = 'reels' AND b.id = r.id AND b.deleted = 1)
        AND NOT EXISTS (SELECT 1 FROM firebase_draft d WHERE d.uid = :uid AND d.kind = 'reels' AND d.id = r.id AND d.deleted = 1)
        ORDER BY r.id LIMIT :limit""")
    suspend fun localReels(uid: String, limit: Int): List<ReelEntity>
}

package com.boz.reeliov1.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** Metadata only: storage keys are opaque allocations, never filesystem paths. */
@Entity(tableName = "media_ledger", primaryKeys = ["ownerUid", "mediaId"], indices = [
    Index(value = ["relativeStorageKey"], unique = true),
    Index(value = ["ownerUid", "reelId", "mediaKind"], unique = true)
])
data class MediaLedgerEntry(
    val mediaId: String,
    val ownerUid: String,
    val reelId: String,
    val mediaKind: String,
    val relativeStorageKey: String,
    val sha256: String,
    val byteLength: Long,
    val installationState: String,
    val createdAt: Long,
    val updatedAt: Long
)

/** SQL scoping is not authentication. Access only through a session-fenced repository. */
@Dao
internal abstract class MediaLedgerDao {
    suspend fun insert(entry: MediaLedgerEntry) {
        require(entry.installationState == "PENDING") { "UNVERIFIED_MEDIA_PUBLICATION" }
        insertPending(entry)
    }

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertPending(entry: MediaLedgerEntry)

    suspend fun install(ownerUid: String, mediaId: String, updatedAt: Long): Int =
        error("VERIFIED_MEDIA_PUBLICATION_UNAVAILABLE")

    @Query("SELECT * FROM media_ledger WHERE ownerUid = :ownerUid AND mediaId = :mediaId")
    abstract suspend fun find(ownerUid: String, mediaId: String): MediaLedgerEntry?

    @Query("SELECT * FROM media_ledger WHERE ownerUid = :ownerUid AND reelId = :reelId AND mediaKind = :kind")
    abstract suspend fun findKind(ownerUid: String, reelId: String, kind: String): MediaLedgerEntry?

    @Query("SELECT * FROM media_ledger WHERE ownerUid = :ownerUid AND installationState != 'INSTALLED'")
    abstract suspend fun incomplete(ownerUid: String): List<MediaLedgerEntry>

    @Query("DELETE FROM media_ledger WHERE ownerUid = :ownerUid AND mediaId = :mediaId")
    abstract suspend fun delete(ownerUid: String, mediaId: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM media_ledger WHERE relativeStorageKey = :key)")
    abstract suspend fun storageKeyExists(key: String): Boolean
}

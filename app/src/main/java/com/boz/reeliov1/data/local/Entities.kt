package com.boz.reeliov1.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.boz.reeliov1.data.library.RelatedLinksStorage

/** Sync state values stored as text (stable across enum reordering). */
object SyncStates { const val SYNCED = "SYNCED"; const val PENDING = "PENDING"; const val FAILED = "FAILED"; const val CONFLICT = "CONFLICT"
    /** Stage 3: copied from legacy storage, verified, NOT yet uploaded anywhere and with no queue entry. */
    const val IMPORTED = "IMPORTED"
    /** Processing-completion rows: local-only until an explicit user edit opts them into sync. */
    const val LOCAL_ONLY = "LOCAL_ONLY" }
object EntityTypes { const val REEL = "REEL"; const val NOTE = "NOTE"; const val CATEGORY = "CATEGORY"; const val MEMBERSHIP = "MEMBERSHIP" }
object MutationOps { const val CREATE = "CREATE"; const val UPDATE = "UPDATE"; const val DELETE = "DELETE" }
object AliasKinds { const val CANONICAL_URL = "CANONICAL_URL"; const val PLATFORM_ID = "PLATFORM_ID"; const val KNOWN_ALIAS = "KNOWN_ALIAS" }
object ConflictKinds { const val DUPLICATE_ALIAS = "DUPLICATE_ALIAS"; const val DELETE_VS_EDIT = "DELETE_VS_EDIT"; const val CONCURRENT_EDIT = "CONCURRENT_EDIT"
    /** Stage 3: an imported record was not applied (tombstone / missing parent); reported, never silently dropped. */
    const val IMPORT_SKIPPED = "IMPORT_SKIPPED" }

@Entity(
    tableName = "reel",
    indices = [Index(value = ["userId", "deletedAtMs", "createdAtMs"], orders = [Index.Order.ASC, Index.Order.ASC, Index.Order.DESC])]
)
data class ReelEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val platform: String,
    val platformContentId: String,
    val canonicalIdentity: String?,
    val contentType: String,
    val originalUrl: String,
    val canonicalUrl: String?,
    val metadataJson: String,
    val mediaJson: String,
    val transcriptJson: String,
    val processingJson: String,
    val schemaVersion: Int,
    /** Local monotonic revision; incremented by every local mutation. Never derived from clocks. */
    val revision: Long,
    val createdAtMs: Long,
    /** Display/audit only: client clock is untrusted and never used in conflict decisions. */
    val updatedAtMs: Long,
    val deletedAtMs: Long?,
    @ColumnInfo(defaultValue = "SYNCED") val syncState: String,
    /** Last server-acknowledged revision (0 = never synced). */
    @ColumnInfo(defaultValue = "0") val remoteVersion: Long,
    /** Remote revision that pending local edits were based on. */
    @ColumnInfo(defaultValue = "0") val baseRemoteVersion: Long,
    /** Related links and whether detection ran (see `RelatedLinks`). Default marks a reel as not analyzed. */
    @ColumnInfo(defaultValue = RelatedLinksStorage.NOT_RUN_SQL_DEFAULT)
    val linksJson: String = RelatedLinksStorage.NOT_RUN_JSON
)

@Entity(
    tableName = "category",
    indices = [Index(value = ["userId", "deletedAtMs"])]
)
data class CategoryEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val name: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val deletedAtMs: Long?,
    @ColumnInfo(defaultValue = "SYNCED") val syncState: String,
    @ColumnInfo(defaultValue = "0") val remoteVersion: Long,
    @ColumnInfo(defaultValue = "1") val revision: Long = 1
)

@Entity(
    tableName = "note",
    foreignKeys = [ForeignKey(ReelEntity::class, parentColumns = ["id"], childColumns = ["reelId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("reelId")]
)
data class NoteEntity(
    @PrimaryKey val id: String,
    val reelId: String,
    val userId: String,
    val text: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val deletedAtMs: Long?,
    @ColumnInfo(defaultValue = "SYNCED") val syncState: String,
    @ColumnInfo(defaultValue = "0") val remoteVersion: Long,
    @ColumnInfo(defaultValue = "1") val revision: Long = 1
)

/** One row per reel; `categoryId == null` means detached/uncategorised. RESTRICT: categories are detached explicitly, never cascaded silently. */
@Entity(
    tableName = "membership",
    foreignKeys = [
        ForeignKey(ReelEntity::class, parentColumns = ["id"], childColumns = ["reelId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(CategoryEntity::class, parentColumns = ["id"], childColumns = ["categoryId"], onDelete = ForeignKey.RESTRICT)
    ],
    indices = [Index("categoryId")]
)
data class MembershipEntity(
    @PrimaryKey val reelId: String,
    val userId: String,
    val categoryId: String?,
    val updatedAtMs: Long,
    val deletedAtMs: Long?,
    @ColumnInfo(defaultValue = "SYNCED") val syncState: String
)

/** Duplicate-detection alias, unique per (userId, aliasHash). Hash scheme mirrors backend `alias_key`. */
@Entity(
    tableName = "reel_alias",
    primaryKeys = ["userId", "aliasHash"],
    foreignKeys = [ForeignKey(ReelEntity::class, parentColumns = ["id"], childColumns = ["reelId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("reelId")]
)
data class ReelAliasEntity(
    val userId: String,
    val aliasHash: String,
    val reelId: String,
    val kind: String,
    val createdAtMs: Long
)

@Entity(
    tableName = "pending_mutation",
    indices = [Index(value = ["mutationId"], unique = true), Index(value = ["userId", "nextAttemptAtMs"])]
)
data class PendingMutationEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val mutationId: String,
    val userId: String,
    val entityType: String,
    val entityId: String,
    val op: String,
    /** Local-only payload; may contain user content. Never logged. */
    val payloadJson: String,
    val baseVersion: Long,
    val attempts: Int = 0,
    val nextAttemptAtMs: Long = 0,
    /** Error class/code only, never content. */
    val lastError: String? = null,
    val createdAtMs: Long
)

@Entity(tableName = "tombstone", primaryKeys = ["userId", "entityType", "entityId"])
data class TombstoneEntity(
    val userId: String,
    val entityType: String,
    val entityId: String,
    val revision: Long,
    val deletedAtMs: Long
)

@Entity(tableName = "conflict", indices = [Index(value = ["userId", "resolvedAtMs"])])
data class ConflictEntity(
    @PrimaryKey val id: String,
    val userId: String,
    val kind: String,
    val entityType: String,
    val entityId: String,
    val otherEntityId: String?,
    val detail: String,
    val createdAtMs: Long,
    val resolvedAtMs: Long? = null
)

@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val userId: String,
    val lastPullToken: String?,
    val lastFullSyncMs: Long?,
    val migrationState: String,
    val migrationCheckpoint: String?
)

/** A null acknowledgement means no exact local generation has been proven accepted. */
@Entity(tableName = "recovery_component", primaryKeys = ["userId", "componentType", "componentId"])
data class RecoveryComponentEntity(
    val userId: String,
    val componentType: String,
    val componentId: String,
    val localGeneration: Long,
    val ackedGeneration: Long?
)

/** UNKNOWN historical operations have no trustworthy snapshot or digest. */
@Entity(tableName = "recovery_manifest", primaryKeys = ["userId", "operationId"])
data class RecoveryManifestEntity(
    val userId: String,
    val operationId: String,
    val mappingState: String,
    val reelId: String?,
    val capturedReelGeneration: Long?,
    val componentsJson: String?,
    val payloadDigest: String?
)

/** Evidence and protected snapshot are retained independently of mutable library rows. */
@Entity(tableName = "recovery_conflict", primaryKeys = ["userId", "reelId", "remoteRevision", "remoteDeleted"])
data class RecoveryConflictEntity(
    val userId: String,
    val reelId: String,
    val remoteRevision: Long,
    val remoteDeleted: Boolean,
    val reason: String,
    val status: String,
    val remoteEvidence: String,
    val localSnapshot: String
)

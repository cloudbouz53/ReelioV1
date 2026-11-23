package com.boz.reeliov1.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.boz.reeliov1.data.library.RelatedLinksStorage

/**
 * Library schema plus isolated emulator sync tables. Migration is additive; no historical ownership is inferred.
 * No destructive migration fallback is configured.
 */
@Database(
    entities = [
        ReelEntity::class, CategoryEntity::class, NoteEntity::class, MembershipEntity::class, ReelAliasEntity::class,
        PendingMutationEntity::class, TombstoneEntity::class, ConflictEntity::class, SyncStateEntity::class,
        FirebaseBase::class, FirebaseDraft::class, FirebaseOperation::class, FirebaseSessionRow::class, FirebaseLocalNote::class, CompletionRow::class, MediaLedgerEntry::class, FirebaseObject::class,
        RecoveryComponentEntity::class, RecoveryManifestEntity::class, RecoveryConflictEntity::class,
        RecoveryReviewEntity::class, RecoveryActionEntity::class, KnowledgeRemoteStateEntity::class
    ],
    version = ReelioDatabase.VERSION,
    exportSchema = true
)
abstract class ReelioDatabase : RoomDatabase() {
    abstract fun libraryDao(): LibraryDao
    abstract fun syncDao(): SyncDao
    abstract fun firebaseSyncDao(): FirebaseSyncDao
    abstract fun completionDao(): CompletionDao
    internal abstract fun mediaLedgerDao(): MediaLedgerDao
    abstract fun recoveryDao(): RecoveryDao

    companion object {
        const val FILE_NAME = "reelio-room.db"

        /**
         * The schema version, in one place.
         *
         * `PortableRoomProjection` pins the exact schema it can serialize, and it used to pin the bare
         * literal `5` — so it went stale the moment the database reached v6 and every export failed with
         * SNAPSHOT_SCHEMA_UNSUPPORTED. Naming the constant lets a unit test tie the two together.
         */
        const val VERSION = 9

        // Containment only. A future verified publisher must deliberately replace this policy.
        // Room does not include triggers in its exported table schema, so install on every open.
        internal val MEDIA_PUBLICATION_CONTAINMENT = object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                // A previous experimental build installed a permit-based trigger under
                // the same name. IF NOT EXISTS alone would leave that exception active.
                // Replace both triggers atomically; retain existing rows and any permit
                // table as evidence rather than deleting application data.
                db.beginTransaction()
                try {
                    db.execSQL("DROP TRIGGER IF EXISTS media_ledger_no_installed_insert")
                    db.execSQL("DROP TRIGGER IF EXISTS media_ledger_no_installed_update")
                    db.execSQL("CREATE TRIGGER media_ledger_no_installed_insert BEFORE INSERT ON media_ledger WHEN NEW.installationState = 'INSTALLED' BEGIN SELECT RAISE(ABORT, 'UNVERIFIED_MEDIA_PUBLICATION'); END")
                    db.execSQL("CREATE TRIGGER media_ledger_no_installed_update BEFORE UPDATE ON media_ledger WHEN NEW.installationState = 'INSTALLED' BEGIN SELECT RAISE(ABORT, 'UNVERIFIED_MEDIA_PUBLICATION'); END")
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `firebase_base` (`uid` TEXT NOT NULL, `kind` TEXT NOT NULL, `id` TEXT NOT NULL, `revision` INTEGER NOT NULL, `deleted` INTEGER NOT NULL, `payload` TEXT NOT NULL, PRIMARY KEY(`uid`, `kind`, `id`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `firebase_draft` (`uid` TEXT NOT NULL, `kind` TEXT NOT NULL, `id` TEXT NOT NULL, `version` INTEGER NOT NULL, `deleted` INTEGER NOT NULL, `payload` TEXT NOT NULL, `basis` INTEGER NOT NULL, `reason` TEXT NOT NULL, PRIMARY KEY(`uid`, `kind`, `id`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `firebase_outbox` (`uid` TEXT NOT NULL, `operationId` TEXT NOT NULL, `kind` TEXT NOT NULL, `id` TEXT NOT NULL, `envelope` TEXT NOT NULL, `draftVersion` INTEGER NOT NULL, `state` TEXT NOT NULL, `attempt` INTEGER NOT NULL, `nextAttemptMs` INTEGER NOT NULL, `claim` TEXT, `process` TEXT, `leaseUntilMs` INTEGER NOT NULL, `receipt` TEXT, `error` TEXT, PRIMARY KEY(`uid`, `operationId`))")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_firebase_outbox_uid_state_nextAttemptMs` ON `firebase_outbox` (`uid`, `state`, `nextAttemptMs`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `firebase_session` (`uid` TEXT NOT NULL, `generation` TEXT NOT NULL, `active` INTEGER NOT NULL, PRIMARY KEY(`uid`))")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `firebase_local_note` (`uid` TEXT NOT NULL, `id` TEXT NOT NULL, `reelId` TEXT NOT NULL, `text` TEXT NOT NULL, `createdAt` TEXT NOT NULL, `updatedAt` TEXT NOT NULL, PRIMARY KEY(`uid`, `id`))")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `completion_handoff` (`uid` TEXT NOT NULL, `requestId` TEXT NOT NULL, `originGeneration` TEXT NOT NULL, `url` TEXT NOT NULL, `state` TEXT NOT NULL, `candidateJson` TEXT, `candidateHash` TEXT, `backendReelId` TEXT, PRIMARY KEY(`uid`, `requestId`))")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `media_ledger` (`mediaId` TEXT NOT NULL, `ownerUid` TEXT NOT NULL, `reelId` TEXT NOT NULL, `mediaKind` TEXT NOT NULL, `relativeStorageKey` TEXT NOT NULL, `sha256` TEXT NOT NULL, `byteLength` INTEGER NOT NULL, `installationState` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`ownerUid`, `mediaId`))")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_media_ledger_relativeStorageKey` ON `media_ledger` (`relativeStorageKey`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_media_ledger_ownerUid_reelId_mediaKind` ON `media_ledger` (`ownerUid`, `reelId`, `mediaKind`)")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `firebase_object` (`uid` TEXT NOT NULL, `sha256` TEXT NOT NULL, `objectKey` TEXT NOT NULL, `mime` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, `storedAtMs` INTEGER NOT NULL, PRIMARY KEY(`uid`, `sha256`))")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `recovery_component` (`userId` TEXT NOT NULL, `componentType` TEXT NOT NULL, `componentId` TEXT NOT NULL, `localGeneration` INTEGER NOT NULL, `ackedGeneration` INTEGER, PRIMARY KEY(`userId`, `componentType`, `componentId`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `recovery_manifest` (`userId` TEXT NOT NULL, `operationId` TEXT NOT NULL, `mappingState` TEXT NOT NULL, `reelId` TEXT, `capturedReelGeneration` INTEGER, `componentsJson` TEXT, `payloadDigest` TEXT, PRIMARY KEY(`userId`, `operationId`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `recovery_conflict` (`userId` TEXT NOT NULL, `reelId` TEXT NOT NULL, `remoteRevision` INTEGER NOT NULL, `remoteDeleted` INTEGER NOT NULL, `reason` TEXT NOT NULL, `status` TEXT NOT NULL, `remoteEvidence` TEXT NOT NULL, `localSnapshot` TEXT NOT NULL, PRIMARY KEY(`userId`, `reelId`, `remoteRevision`, `remoteDeleted`))")
                // Existing revisions are not local generations, and no historical snapshot proves an ACK.
                db.execSQL("INSERT INTO recovery_component SELECT userId, 'REEL', id, 1, NULL FROM reel r WHERE r.syncState != 'SYNCED' OR r.revision > r.baseRemoteVersion OR r.remoteVersion > r.baseRemoteVersion OR EXISTS (SELECT 1 FROM pending_mutation p WHERE p.userId = r.userId AND p.entityType = 'REEL' AND p.entityId = r.id) OR EXISTS (SELECT 1 FROM firebase_outbox o WHERE o.uid = r.userId AND o.kind IN ('reels', 'knowledge') AND o.id = r.id AND o.state != 'ACKED')")
                db.execSQL("INSERT INTO recovery_component SELECT userId, 'NOTE', id, 1, NULL FROM note n WHERE n.syncState != 'SYNCED' OR EXISTS (SELECT 1 FROM pending_mutation p WHERE p.userId = n.userId AND p.entityType = 'NOTE' AND p.entityId = n.id) OR EXISTS (SELECT 1 FROM firebase_outbox o WHERE o.uid = n.userId AND o.kind = 'knowledge' AND o.id = n.reelId AND o.state != 'ACKED')")
                db.execSQL("INSERT INTO recovery_manifest (userId, operationId, mappingState) SELECT uid, operationId, 'UNKNOWN' FROM firebase_outbox")
            }
        }

        /**
         * Phase I: additive recovery review/action/knowledge-observation storage.
         *
         * No historical row is rewritten and nothing is inferred: `recovery_review`,
         * `recovery_action` and `knowledge_remote_state` start empty. In particular, the migration
         * never copies `reel.remoteVersion` into `knowledge_remote_state` — a shared counter is not
         * evidence that a knowledge document was applied (T02/R09).
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `recovery_review` (`userId` TEXT NOT NULL, `reviewId` TEXT NOT NULL, `sourceReelId` TEXT NOT NULL, `status` TEXT NOT NULL, `conflictKeysJson` TEXT NOT NULL, `sourceToken` TEXT NOT NULL, `contentBlob` BLOB NOT NULL, `codec` TEXT NOT NULL, `decodedDigest` TEXT NOT NULL, `decodedBytes` INTEGER NOT NULL, `availabilityJson` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`userId`, `reviewId`))")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_recovery_review_userId_sourceReelId_reviewId` ON `recovery_review` (`userId`, `sourceReelId`, `reviewId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_recovery_review_userId_status` ON `recovery_review` (`userId`, `status`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `recovery_action` (`userId` TEXT NOT NULL, `actionId` TEXT NOT NULL, `reviewId` TEXT NOT NULL, `sourceReelId` TEXT NOT NULL, `targetReelId` TEXT NOT NULL, `noteIdMapJson` TEXT NOT NULL, `aliasPolicy` TEXT NOT NULL, `preparationManifestJson` TEXT, `state` TEXT NOT NULL, `errorCode` TEXT, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`userId`, `actionId`))")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_recovery_action_userId_reviewId` ON `recovery_action` (`userId`, `reviewId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_recovery_action_userId_targetReelId` ON `recovery_action` (`userId`, `targetReelId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_recovery_action_userId_sourceReelId` ON `recovery_action` (`userId`, `sourceReelId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_recovery_action_userId_state` ON `recovery_action` (`userId`, `state`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `knowledge_remote_state` (`userId` TEXT NOT NULL, `reelId` TEXT NOT NULL, `appliedRevision` INTEGER NOT NULL, `deleted` INTEGER NOT NULL, PRIMARY KEY(`userId`, `reelId`))")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_remote_state_userId_deleted` ON `knowledge_remote_state` (`userId`, `deleted`)")
            }
        }

        /**
         * Related links: one additive column on `reel`. Existing reels default to a not-analyzed, empty list;
         * no row is rewritten and nothing is inferred.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `reel` ADD COLUMN `linksJson` TEXT NOT NULL DEFAULT '${RelatedLinksStorage.NOT_RUN_JSON}'")
            }
        }

        fun create(context: Context): ReelioDatabase = builder(context.applicationContext, FILE_NAME)
            .addCallback(MEDIA_PUBLICATION_CONTAINMENT).build()

        /**
         * Opens a database file of the cloud tier (per-account, `no_backup/firebase-prod`).
         *
         * It shares [builder] with [create], so the migration chain can no longer drift between the two
         * open paths — the production start-up used to pass only 1→5 while [VERSION] is 6, which made
         * every existing file fail to open with "a migration from 5 to 6 was required but not found".
         *
         * The containment callback is deliberately NOT attached here: [MEDIA_PUBLICATION_CONTAINMENT]
         * aborts a direct write of `installationState='INSTALLED'`, and the only publisher that exists
         * today ([VerifiedMediaPublisher]) is debug-runtime-only and performs exactly that write through
         * its own permit protocol. Attaching the trigger to this file would therefore forbid the one
         * verified publication path instead of protecting it.
         */
        internal fun createCloud(context: Context, path: String): ReelioDatabase =
            builder(context.applicationContext, path).build()

        /**
         * Opens an emulator-tier per-owner database (`no_backup/firebase-stage5/<hash>.db`).
         *
         * It exists so the debug runtime cannot repeat the drift [createCloud] was written to end: that
         * runtime used to build its own Room instance with the migrations hand-listed up to 4→5 while
         * [VERSION] was already 6, so every existing emulator database failed to open with "A migration
         * from 1 to 6 was required but not found". A hand-maintained list is the defect; the callback is
         * the only thing this path is allowed to differ in.
         */
        internal fun createEmulator(
            context: Context,
            path: String,
            callback: RoomDatabase.Callback? = null
        ): ReelioDatabase = builder(context.applicationContext, path)
            .apply { if (callback != null) addCallback(callback) }
            .build()

        private fun builder(context: Context, name: String) =
            Room.databaseBuilder(context.applicationContext, ReelioDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
    }
}

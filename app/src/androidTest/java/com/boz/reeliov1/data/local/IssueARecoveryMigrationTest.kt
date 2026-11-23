package com.boz.reeliov1.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** M1 contract against a real v6 database; no destructive fallback or synthetic historical snapshot. */
@RunWith(AndroidJUnit4::class)
class IssueARecoveryMigrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val name = "issue-a-recovery-migration.db"
    @get:Rule val helper = MigrationTestHelper(instrumentation, ReelioDatabase::class.java)

    @After fun cleanup() { instrumentation.targetContext.deleteDatabase(name) }

    // Reflection keeps the red test compilable before the production migration exists.
    private fun migration(): Migration {
        val getter = try {
            ReelioDatabase.Companion.javaClass.getMethod("getMIGRATION_6_7")
        } catch (e: NoSuchMethodException) {
            throw AssertionError("M1 requires an explicit MIGRATION_6_7", e)
        }
        return (getter.invoke(ReelioDatabase.Companion) as Migration).also {
            assertEquals(6, it.startVersion)
            assertEquals(7, it.endVersion)
        }
    }

    private fun seed(db: SupportSQLiteDatabase) {
        for (owner in listOf("alice", "bob")) {
            db.execSQL("INSERT INTO reel(id,userId,platform,platformContentId,contentType,originalUrl,metadataJson,mediaJson,transcriptJson,processingJson,schemaVersion,revision,createdAtMs,updatedAtMs,syncState,remoteVersion,baseRemoteVersion) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>("reel-$owner", owner, "test", "content-$owner", "VIDEO", "url", "{\"title\":\"$owner\"}", "{}", "{}", "{}", 1, 31, 1, 2, "PENDING", 99, 98))
            db.execSQL("INSERT INTO note(id,reelId,userId,text,createdAtMs,updatedAtMs,deletedAtMs,syncState,remoteVersion,revision) VALUES(?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>("note-$owner", "reel-$owner", owner, "private-$owner", 1, 2, 3, "PENDING", 99, 31))
            db.execSQL("INSERT INTO note(id,reelId,userId,text,createdAtMs,updatedAtMs,syncState,remoteVersion,revision) VALUES(?,?,?,?,?,?,?,?,?)", arrayOf<Any?>("live-$owner", "reel-$owner", owner, "live-$owner", 1, 2, "PENDING", 99, 31))
            for (state in listOf("PENDING", "CLAIMED", "CONFLICT")) {
                db.execSQL("INSERT INTO firebase_outbox VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(owner, "shared-op-$state", "reels", "reel-$owner", "immutable-$owner", 1, state, 2, 123, null, null, 0, null, null))
            }
        }
    }

    private fun scalar(db: SupportSQLiteDatabase, sql: String): Long = db.query(sql).use {
        assertTrue(it.moveToFirst()); it.getLong(0)
    }

    @Test fun v6ToV7IsAdditiveAndHistoricalMappingsAreUnknown() {
        helper.createDatabase(name, 6).use { seed(it) }
        val migration = migration()
        // Validates the exported v7 schema too, including that no old table was dropped.
        helper.runMigrationsAndValidate(name, 7, true, migration).use { db ->
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM reel WHERE revision=31 AND remoteVersion=99 AND syncState='PENDING'"))
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM note WHERE text='private-' || userId AND deletedAtMs=3 AND revision=31"))
            assertEquals(6L, scalar(db, "SELECT COUNT(*) FROM firebase_outbox WHERE envelope='immutable-' || uid AND attempt=2"))
            for (owner in listOf("alice", "bob")) {
                for ((type, id) in listOf("REEL" to "reel-$owner", "NOTE" to "note-$owner", "NOTE" to "live-$owner")) {
                    db.query("SELECT localGeneration, ackedGeneration FROM recovery_component WHERE userId='$owner' AND componentType='$type' AND componentId='$id'").use { c ->
                        assertTrue("missing $owner/$type/$id", c.moveToFirst())
                        assertTrue("historical generation must be positive", c.getLong(0) > 0L)
                        assertTrue("historical acknowledgement must be unknown", c.isNull(1))
                        assertFalse(c.moveToNext())
                    }
                }
                for (state in listOf("PENDING", "CLAIMED", "CONFLICT")) {
                    assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM recovery_manifest WHERE userId='$owner' AND operationId='shared-op-$state' AND mappingState='UNKNOWN'"))
                }
            }
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM recovery_conflict"))
        }
    }

    @Test fun migrationDistinguishesCleanPendingOnlyAndOutboxOnlyRowsByOwner() {
        helper.createDatabase(name, 6).use { db ->
            seed(db)
            db.execSQL("UPDATE reel SET syncState='SYNCED', revision=98, remoteVersion=98")
            db.execSQL("UPDATE note SET syncState='SYNCED'")
            db.execSQL("DELETE FROM firebase_outbox WHERE uid='bob'")
            db.execSQL("INSERT INTO pending_mutation(mutationId,userId,entityType,entityId,op,payloadJson,baseVersion,attempts,nextAttemptAtMs,createdAtMs) VALUES(?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>("only-pending", "bob", "NOTE", "live-bob", "UPDATE", "{}", 0, 0, 0, 1))
        }
        helper.runMigrationsAndValidate(name, 7, true, migration()).use { db ->
            for ((owner, type, id) in listOf(Triple("alice", "REEL", "reel-alice"), Triple("bob", "NOTE", "live-bob"))) {
                db.query("SELECT localGeneration, ackedGeneration FROM recovery_component WHERE userId=? AND componentType=? AND componentId=?", arrayOf(owner, type, id)).use { c ->
                    assertTrue("missing $owner/$type/$id", c.moveToFirst())
                    assertTrue(c.getLong(0) > 0)
                    assertTrue(c.isNull(1))
                }
            }
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM recovery_component WHERE userId='bob' AND componentId IN ('reel-bob','note-bob')"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM recovery_component WHERE userId='alice' AND componentType='NOTE'"))
        }
    }

    @Test fun syncedRevisionMismatchesBackfillWithoutPendingOrOutbox() {
        helper.createDatabase(name, 6).use { db ->
            seed(db)
            db.execSQL("DELETE FROM firebase_outbox")
            db.execSQL("UPDATE reel SET syncState='SYNCED', revision=98, remoteVersion=98, baseRemoteVersion=98")
            db.execSQL("UPDATE reel SET revision=99 WHERE id='reel-alice'")
            db.execSQL("UPDATE reel SET remoteVersion=99 WHERE id='reel-bob'")
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM pending_mutation"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM firebase_outbox"))
        }
        helper.runMigrationsAndValidate(name, 7, true, migration()).use { db ->
            for (owner in listOf("alice", "bob")) {
                db.query("SELECT localGeneration, ackedGeneration FROM recovery_component WHERE userId=? AND componentType='REEL' AND componentId=?", arrayOf(owner, "reel-$owner")).use { c ->
                    assertTrue("missing revision-dirty reel for $owner", c.moveToFirst())
                    assertTrue(c.getLong(0) > 0)
                    assertTrue(c.isNull(1))
                    assertFalse(c.moveToNext())
                }
            }
        }
    }

    @Test fun interruptedWriteRollsBackContentAndGeneration() {
        helper.createDatabase(name, 6).use { seed(it) }
        helper.runMigrationsAndValidate(name, 7, true, migration()).use { db ->
            val generation = scalar(db, "SELECT localGeneration FROM recovery_component WHERE userId='alice' AND componentType='NOTE' AND componentId='live-alice'")
            db.beginTransaction()
            try {
                db.execSQL("UPDATE note SET text='changed' WHERE id='live-alice'")
                db.execSQL("UPDATE recovery_component SET localGeneration=localGeneration+1 WHERE userId='alice' AND componentType='NOTE' AND componentId='live-alice'")
            } finally { db.endTransaction() }
            assertEquals(generation, scalar(db, "SELECT localGeneration FROM recovery_component WHERE userId='alice' AND componentType='NOTE' AND componentId='live-alice'"))
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM note WHERE id='live-alice' AND text='live-alice'"))
        }
    }

    // --- Phase I T01: additive v8 recovery review/action/knowledge-state tables ---

    private fun migration7To8(): Migration {
        val getter = try {
            ReelioDatabase.Companion.javaClass.getMethod("getMIGRATION_7_8")
        } catch (e: NoSuchMethodException) {
            throw AssertionError("Phase I requires an explicit MIGRATION_7_8", e)
        }
        return (getter.invoke(ReelioDatabase.Companion) as Migration).also {
            assertEquals(7, it.startVersion)
            assertEquals(8, it.endVersion)
        }
    }

    private fun seedV7(db: SupportSQLiteDatabase) {
        seed(db)
        db.execSQL("INSERT INTO firebase_outbox VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>("alice", "ready-op", "knowledge", "reel-alice", "immutable-ready", 1, "READY", 0, 0, null, null, 0, null, null))
        db.execSQL("INSERT INTO firebase_outbox VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>("alice", "rejected-op", "knowledge", "reel-alice", "immutable-rejected", 1, "REJECTED", 3, 0, null, null, 0, null, "TERMINAL"))
        db.execSQL("INSERT INTO recovery_manifest(userId,operationId,mappingState,reelId,capturedReelGeneration,componentsJson,payloadDigest) VALUES(?,?,?,?,?,?,?)", arrayOf<Any?>("alice", "rejected-op", "UNKNOWN", "reel-alice", 4, null, null))
        db.execSQL("INSERT INTO recovery_conflict(userId,reelId,remoteRevision,remoteDeleted,reason,status,remoteEvidence,localSnapshot) VALUES(?,?,?,?,?,?,?,?)", arrayOf<Any?>("alice", "reel-alice", 99, 0, "KNOWLEDGE_CONFLICT", "COPY_PENDING_SYNC", "{}", "{}"))
        db.execSQL("INSERT INTO recovery_component(userId,componentType,componentId,localGeneration,ackedGeneration) VALUES(?,?,?,?,?)", arrayOf<Any?>("alice", "NOTE", "note-alice", 31, null))
    }

    @Test fun v7ToV8RetainsTwoOwnersAndUnknownOperations() {
        helper.createDatabase(name, 7).use { db -> seedV7(db) }
        // Validates the exported v8 schema too, including that no v7 table was dropped or rewritten.
        helper.runMigrationsAndValidate(name, 8, true, migration7To8()).use { db ->
            assertEquals(8, db.version)
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM reel WHERE revision=31 AND remoteVersion=99 AND syncState='PENDING'"))
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM note WHERE text='private-' || userId AND deletedAtMs=3 AND revision=31"))
            assertEquals(8L, scalar(db, "SELECT COUNT(*) FROM firebase_outbox WHERE envelope LIKE 'immutable-%'"))
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM firebase_outbox WHERE operationId='rejected-op' AND state='REJECTED' AND error='TERMINAL'"))
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM firebase_outbox WHERE operationId='ready-op' AND state='READY'"))
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM recovery_manifest WHERE operationId='rejected-op' AND mappingState='UNKNOWN'"))
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM recovery_conflict WHERE userId='alice' AND status='COPY_PENDING_SYNC'"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM recovery_component WHERE ackedGeneration IS NOT NULL"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM recovery_review"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM recovery_action"))
            // No historical acknowledgement or knowledge base is inferred by the additive migration.
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM knowledge_remote_state"))
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM note WHERE text LIKE 'live-%' AND deletedAtMs IS NULL"))
        }
    }

    private fun insertReview(db: SupportSQLiteDatabase, userId: String = "alice", reviewId: String = "review-1", source: String = "reel-alice") {
        db.execSQL(
            "INSERT INTO recovery_review(userId,reviewId,sourceReelId,status,conflictKeysJson,sourceToken,contentBlob,codec,decodedDigest,decodedBytes,availabilityJson,createdAtMs,updatedAtMs) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(userId, reviewId, source, "OPEN", "[]", "token", ByteArray(0), "PLAIN", "digest", 0L, "{}", 1L, 1L)
        )
    }

    private fun insertAction(
        db: SupportSQLiteDatabase,
        userId: String = "alice",
        actionId: String = "action-1",
        reviewId: String = "review-1",
        source: String = "reel-alice",
        target: String = "target-1"
    ) {
        db.execSQL(
            "INSERT INTO recovery_action(userId,actionId,reviewId,sourceReelId,targetReelId,noteIdMapJson,aliasPolicy,preparationManifestJson,state,errorCode,createdAtMs,updatedAtMs) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(userId, actionId, reviewId, source, target, "{}", "REQUIRE_AVAILABLE", null, "PREPARED", null, 1L, 1L)
        )
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected a database constraint rejection")
        } catch (expected: android.database.sqlite.SQLiteConstraintException) {
            // expected
        }
    }

    @Test fun migrationNeverInfersAppliedKnowledgeFromSharedVersion() {
        helper.createDatabase(name, 7).use { db -> seedV7(db) }
        helper.runMigrationsAndValidate(name, 8, true, migration7To8()).use { db ->
            // Two rows carry remoteVersion 99 from the shared metadata counter. Neither may be read as
            // an applied knowledge revision; migrated history is reconciled through the protected path.
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM reel WHERE remoteVersion=99"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM knowledge_remote_state"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM knowledge_remote_state WHERE appliedRevision > 0"))
        }
    }

    @Test fun duplicateReviewCannotAllocateAnotherTarget() {
        helper.createDatabase(name, 8).use { db ->
            insertReview(db)
            insertAction(db)
            // One review owns exactly one action identity; a repeated/rival action cannot allocate a second.
            assertRejected { insertAction(db, actionId = "action-2") }
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM recovery_action WHERE userId='alice'"))
            insertReview(db, reviewId = "review-2")
            // A fresh review still cannot allocate a target reel ID already reserved by another action.
            assertRejected { insertAction(db, actionId = "action-3", reviewId = "review-2", target = "target-1") }
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM recovery_action WHERE targetReelId='target-1'"))
            // Review identity is immutable: the same (userId,reviewId) cannot be rewritten.
            assertRejected { insertReview(db) }
        }
    }

    @Test fun failedActionTransitionRollsBackAllRows() {
        helper.createDatabase(name, 8).use { db ->
            var rejected = false
            db.beginTransaction()
            try {
                insertReview(db)
                insertAction(db)
                db.execSQL("UPDATE recovery_action SET state='LOCAL_COMMITTED', updatedAtMs=2 WHERE userId='alice' AND actionId='action-1' AND state='PREPARED' AND reviewId='review-1'")
                assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM recovery_action WHERE state='LOCAL_COMMITTED'"))
                insertReview(db, reviewId = "review-2")
                insertAction(db, actionId = "action-dup", reviewId = "review-2", target = "target-1")
            } catch (expected: android.database.sqlite.SQLiteConstraintException) {
                rejected = true
            } finally {
                db.endTransaction()
            }
            assertTrue(rejected)
            // The failed transition and every row written in the same transaction are gone together.
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM recovery_review"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM recovery_action"))
        }
    }

    @Test fun allDatabaseBuildersRegisterCurrentVersion() {
        val context = instrumentation.targetContext
        context.deleteDatabase("issue-a-cloud-v8.db")
        context.deleteDatabase("issue-a-emulator-v8.db")
        val normal = ReelioDatabase.create(context)
        val cloud = ReelioDatabase.createCloud(context, context.getDatabasePath("issue-a-cloud-v8.db").absolutePath)
        val emulator = ReelioDatabase.createEmulator(context, context.getDatabasePath("issue-a-emulator-v8.db").absolutePath)
        try {
            assertEquals("normal builder must share v9", ReelioDatabase.VERSION, normal.openHelper.writableDatabase.version)
            assertEquals("cloud builder must share v9", ReelioDatabase.VERSION, cloud.openHelper.writableDatabase.version)
            assertEquals("emulator builder must share v9", ReelioDatabase.VERSION, emulator.openHelper.writableDatabase.version)
        } finally {
            normal.close()
            cloud.close()
            emulator.close()
            context.deleteDatabase("issue-a-cloud-v8.db")
            context.deleteDatabase("issue-a-emulator-v8.db")
        }
    }

    @Test fun migrationRollsBackSchemaAndContentWhenTransactionAborts() {
        helper.createDatabase(name, 6).use { db ->
            seed(db)
            val migration = migration()
            db.beginTransaction()
            try {
                migration.migrate(db)
                assertEquals(6L, scalar(db, "SELECT COUNT(*) FROM recovery_component"))
                val generation = scalar(db, "SELECT localGeneration FROM recovery_component WHERE userId='alice' AND componentType='NOTE' AND componentId='live-alice'")
                db.execSQL("UPDATE note SET text='changed' WHERE id='live-alice'")
                db.execSQL("UPDATE recovery_component SET localGeneration=localGeneration+1 WHERE userId='alice' AND componentType='NOTE' AND componentId='live-alice'")
                assertEquals(generation + 1, scalar(db, "SELECT localGeneration FROM recovery_component WHERE userId='alice' AND componentType='NOTE' AND componentId='live-alice'"))
                // Simulate a failure after backfill; no successful transaction marker.
            } finally { db.endTransaction() }
            assertEquals(6, db.version)
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('recovery_component','recovery_manifest','recovery_conflict')"))
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM note WHERE text='private-' || userId AND deletedAtMs=3"))
            assertEquals(6L, scalar(db, "SELECT COUNT(*) FROM firebase_outbox WHERE envelope='immutable-' || uid"))
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM note WHERE id='live-alice' AND text='live-alice'"))
        }
    }
}

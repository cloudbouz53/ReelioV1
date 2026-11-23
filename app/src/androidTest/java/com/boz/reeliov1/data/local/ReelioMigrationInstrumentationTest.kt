package com.boz.reeliov1.data.local

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Validates the original export and the additive Stage 5 migration with real file-backed SQLite. */
@RunWith(AndroidJUnit4::class)
class ReelioMigrationInstrumentationTest {
    private val db = "stage2-migration.db"
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule val helper = MigrationTestHelper(instrumentation, ReelioDatabase::class.java)

    private fun exported(): JSONObject = JSONObject(
        instrumentation.context.assets.open("com.boz.reeliov1.data.local.ReelioDatabase/1.json").bufferedReader().use { it.readText() }
    ).getJSONObject("database")

    @Test fun exportedSchemaIsVersion1WithAllEntities() {
        val schema = exported()
        assertEquals(1, schema.getInt("version"))
        val tables = (0 until schema.getJSONArray("entities").length()).map { schema.getJSONArray("entities").getJSONObject(it).getString("tableName") }.toSet()
        assertEquals(setOf("reel", "category", "note", "membership", "reel_alias", "pending_mutation", "tombstone", "conflict", "sync_state"), tables)
    }

    @Test fun v1DatabaseCreatedFromExportedSchemaValidates() {
        helper.createDatabase(db, 1).use { it.execSQL("INSERT INTO category(id,userId,name,createdAtMs,updatedAtMs,deletedAtMs,syncState,remoteVersion,revision) VALUES('c','u','n',1,1,NULL,'SYNCED',0,1)") }
        helper.runMigrationsAndValidate(db, 1, true).use { database ->
            database.query("SELECT name FROM category WHERE id='c'").use { assertTrue(it.moveToFirst()); assertEquals("n", it.getString(0)) }
        }
    }

    @Test fun roomOpensHelperCreatedV1DatabaseAndIdentityHashMatchesExport() = runBlocking {
        helper.createDatabase(db, 1).close()
        val ctx = instrumentation.targetContext
        val room = Room.databaseBuilder(ctx, ReelioDatabase::class.java, db).addMigrations(ReelioDatabase.MIGRATION_1_2, ReelioDatabase.MIGRATION_2_3, ReelioDatabase.MIGRATION_3_4, ReelioDatabase.MIGRATION_4_5, ReelioDatabase.MIGRATION_5_6, ReelioDatabase.MIGRATION_6_7, ReelioDatabase.MIGRATION_7_8, ReelioDatabase.MIGRATION_8_9).openHelperFactory(FrameworkSQLiteOpenHelperFactory()).build()
        try {
            assertEquals(0, room.syncDao().pendingCount("u")) // opens, migrates and validates against the current exported schema
            room.openHelper.readableDatabase.query("SELECT identity_hash FROM room_master_table").use {
                assertTrue(it.moveToFirst()); assertEquals(JSONObject(instrumentation.context.assets.open("com.boz.reeliov1.data.local.ReelioDatabase/${ReelioDatabase.VERSION}.json").bufferedReader().use { reader -> reader.readText() }).getJSONObject("database").getString("identityHash"), it.getString(0))
            }
        } finally { room.close(); ctx.deleteDatabase(db) }
    }

    @Test fun migrationPreservesUnclaimedOwnersAndPendingPayloadsWithoutEnqueueingUploads() {
        helper.createDatabase(db, 1).use {
            it.execSQL("INSERT INTO category(id,userId,name,createdAtMs,updatedAtMs,deletedAtMs,syncState,remoteVersion,revision) VALUES('c','legacy-owner','original',1,1,NULL,'IMPORTED',0,1)")
            it.execSQL("INSERT INTO pending_mutation(seq,mutationId,userId,entityType,entityId,op,payloadJson,baseVersion,attempts,nextAttemptAtMs,lastError,createdAtMs) VALUES(1,'legacy-op','other-owner','CATEGORY','c','CREATE','{\"rev\":1}',0,2,123,'UNKNOWN',1)")
        }
        helper.runMigrationsAndValidate(db, 2, true, ReelioDatabase.MIGRATION_1_2).use {
            it.query("SELECT userId,name,syncState FROM category WHERE id='c'").use { c ->
                assertTrue(c.moveToFirst()); assertEquals("legacy-owner", c.getString(0)); assertEquals("original", c.getString(1)); assertEquals("IMPORTED", c.getString(2))
            }
            it.query("SELECT userId,payloadJson,attempts,lastError FROM pending_mutation WHERE mutationId='legacy-op'").use { c ->
                assertTrue(c.moveToFirst()); assertEquals("other-owner", c.getString(0)); assertEquals("{\"rev\":1}", c.getString(1)); assertEquals(2, c.getInt(2)); assertEquals("UNKNOWN", c.getString(3))
            }
            for (table in listOf("firebase_base", "firebase_draft", "firebase_outbox", "firebase_session")) {
                it.query("SELECT COUNT(*) FROM $table").use { c -> assertTrue(c.moveToFirst()); assertEquals(0, c.getInt(0)) }
            }
        }
    }

    @Test fun v2ToV3RetainsPendingMetadataAndDoesNotCreateLocalBodies() {
        helper.createDatabase(db, 2).use {
            it.execSQL("INSERT INTO firebase_draft VALUES('owner','categories','id',1,0,'{\"name\":\"held\"}',0,'REVIEW_REQUIRED')")
        }
        helper.runMigrationsAndValidate(db, 3, true, ReelioDatabase.MIGRATION_2_3).use {
            it.query("SELECT payload FROM firebase_draft WHERE uid='owner'").use { c -> assertTrue(c.moveToFirst()); assertEquals("{\"name\":\"held\"}", c.getString(0)) }
            it.query("SELECT COUNT(*) FROM firebase_local_note").use { c -> assertTrue(c.moveToFirst()); assertEquals(0, c.getInt(0)) }
        }
    }

    @Test fun v3ToV4PreservesEvidenceAndDoesNotClaimHistoricalContent() {
        helper.createDatabase(db, 3).use {
            it.execSQL("INSERT INTO firebase_draft VALUES('owner','categories','id',1,0,'{\"name\":\"held\"}',0,'REVIEW_REQUIRED')")
            it.execSQL("INSERT INTO firebase_local_note VALUES('owner','note','reel','private body','created','updated')")
            it.execSQL("INSERT INTO firebase_base VALUES('owner','reels','deleted',7,1,'{}')")
            it.execSQL("INSERT INTO firebase_outbox(uid,operationId,kind,id,envelope,draftVersion,state,attempt,nextAttemptMs,claim,process,leaseUntilMs,receipt,error) VALUES('owner','op','reels','deleted','immutable-envelope',1,'CONFLICT',3,99,NULL,NULL,0,'immutable-receipt','CONFLICT')")
        }
        helper.runMigrationsAndValidate(db, 4, true, ReelioDatabase.MIGRATION_3_4).use {
            it.query("SELECT payload,reason FROM firebase_draft WHERE uid='owner'").use { c -> assertTrue(c.moveToFirst()); assertEquals("{\"name\":\"held\"}", c.getString(0)); assertEquals("REVIEW_REQUIRED", c.getString(1)) }
            it.query("SELECT text FROM firebase_local_note WHERE uid='owner'").use { c -> assertTrue(c.moveToFirst()); assertEquals("private body", c.getString(0)) }
            it.query("SELECT envelope,receipt,state FROM firebase_outbox WHERE uid='owner'").use { c -> assertTrue(c.moveToFirst()); assertEquals("immutable-envelope", c.getString(0)); assertEquals("immutable-receipt", c.getString(1)); assertEquals("CONFLICT", c.getString(2)) }
            it.query("SELECT revision,deleted FROM firebase_base WHERE uid='owner'").use { c -> assertTrue(c.moveToFirst()); assertEquals(7, c.getInt(0)); assertEquals(1, c.getInt(1)) }
            it.query("SELECT COUNT(*) FROM completion_handoff").use { c -> assertTrue(c.moveToFirst()); assertEquals(0, c.getInt(0)) }
        }
    }

    @Test fun everySupportedVersionMigratesWithoutLosingCategory() {
        for (version in 1..4) {
            helper.createDatabase(db, version).use {
                it.execSQL("INSERT INTO category(id,userId,name,createdAtMs,updatedAtMs,deletedAtMs,syncState,remoteVersion,revision) VALUES('preserved','owner','name',1,1,NULL,'SYNCED',0,1)")
            }
            helper.runMigrationsAndValidate(db, 6, true, ReelioDatabase.MIGRATION_1_2, ReelioDatabase.MIGRATION_2_3, ReelioDatabase.MIGRATION_3_4, ReelioDatabase.MIGRATION_4_5, ReelioDatabase.MIGRATION_5_6).use {
                it.query("SELECT userId,name FROM category WHERE id='preserved'").use { c ->
                    assertTrue(c.moveToFirst()); assertEquals("owner", c.getString(0)); assertEquals("name", c.getString(1))
                }
            }
            instrumentation.targetContext.deleteDatabase(db)
        }
    }

    @Test fun indexesAndForeignKeysMatchDesign() {
        val schema = exported()
        val entities = schema.getJSONArray("entities")
        val byName = (0 until entities.length()).associate { entities.getJSONObject(it).let { e -> e.getString("tableName") to e } }
        assertTrue(byName.getValue("pending_mutation").getJSONArray("indices").toString().contains("\"unique\":true"))
        assertEquals("RESTRICT", byName.getValue("membership").getJSONArray("foreignKeys").getJSONObject(1).getString("onDelete"))
        assertEquals("CASCADE", byName.getValue("note").getJSONArray("foreignKeys").getJSONObject(0).getString("onDelete"))
        assertEquals(listOf("userId", "aliasHash"), byName.getValue("reel_alias").getJSONObject("primaryKey").getJSONArray("columnNames").let { a -> (0 until a.length()).map(a::getString) })
    }
}

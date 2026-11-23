package com.boz.reeliov1.data.local

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MediaLedgerAcceptanceInstrumentationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    @get:Rule val helper = MigrationTestHelper(instrumentation, ReelioDatabase::class.java)

    private fun rows(db: SupportSQLiteDatabase, sql: String): List<List<String?>> = db.query(sql).use { c ->
        buildList { while (c.moveToNext()) add((0 until c.columnCount).map { if (c.isNull(it)) null else c.getString(it) }) }
    }

    @Test fun schema4RecordsAndSchemaSurviveMigration() {
        val name = "media-migration-${UUID.randomUUID()}.db"
        val tables = listOf("reel", "category", "note", "membership", "reel_alias")
        lateinit var before: Map<String, List<List<String?>>>
        lateinit var schema: List<List<String?>>
        helper.createDatabase(name, 4).use { db ->
            db.execSQL("INSERT INTO reel(id,userId,platform,platformContentId,contentType,originalUrl,metadataJson,mediaJson,transcriptJson,processingJson,schemaVersion,revision,createdAtMs,updatedAtMs) VALUES('r','owner','test','p','video','url','{}','{}','{}','{}',1,7,1,2)")
            db.execSQL("INSERT INTO category(id,userId,name,createdAtMs,updatedAtMs) VALUES('c','owner','category',1,2)")
            db.execSQL("INSERT INTO note(id,reelId,userId,text,createdAtMs,updatedAtMs) VALUES('n','r','owner','body',1,2)")
            db.execSQL("INSERT INTO membership(reelId,userId,categoryId,updatedAtMs) VALUES('r','owner','c',2)")
            db.execSQL("INSERT INTO reel_alias(userId,aliasHash,reelId,kind,createdAtMs) VALUES('owner','alias','r','CANONICAL_URL',1)")
            before = tables.associateWith { rows(db, "SELECT * FROM `$it`") }
            schema = rows(db, "SELECT type,name,tbl_name,sql FROM sqlite_master WHERE type IN ('table','index') AND name NOT LIKE 'sqlite_%' AND name != 'room_master_table' ORDER BY type,name")
        }
        try {
            helper.runMigrationsAndValidate(name, 5, true, ReelioDatabase.MIGRATION_4_5).use { db ->
                assertEquals(before, tables.associateWith { rows(db, "SELECT * FROM `$it`") })
                assertEquals(schema, rows(db, "SELECT type,name,tbl_name,sql FROM sqlite_master WHERE type IN ('table','index') AND name NOT LIKE 'sqlite_%' AND name != 'room_master_table' AND tbl_name != 'media_ledger' ORDER BY type,name"))
                assertEquals(listOf(listOf("0")), rows(db, "SELECT COUNT(*) FROM media_ledger"))
                assertTrue(rows(db, "PRAGMA foreign_key_check").isEmpty())
            }
        } finally { instrumentation.targetContext.deleteDatabase(name) }
    }

    @Test fun persistedGenerationFenceRejectsStaleLedgerMutation() = runBlocking {
        val context = instrumentation.targetContext
        val name = "media-fence-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
        try {
            val old = FirebaseSyncStore(db, "owner", "old")
            val replacement = FirebaseSyncStore(db, "owner", "new")
            val entry = MediaLedgerEntry("m", "owner", "r", "video", "key", "a".repeat(64), 1, "PENDING", 1, 1)
            old.activate()
            old.guarded { db.mediaLedgerDao().insert(entry) }
            replacement.activate()
            val failure = runCatching { old.guarded { db.mediaLedgerDao().delete("owner", "m") } }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals("STALE_SESSION", failure?.message)
            assertEquals(entry, replacement.guarded { db.mediaLedgerDao().find("owner", "m") })
        } finally { db.close(); context.deleteDatabase(name) }
    }
}

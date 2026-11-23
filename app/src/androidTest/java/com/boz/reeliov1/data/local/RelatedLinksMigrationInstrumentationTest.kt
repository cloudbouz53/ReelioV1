package com.boz.reeliov1.data.local

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.RelatedLinksStorage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** v8 to v9 adds `reel.linksJson`: every existing reel and note survives and starts as not analyzed. */
@RunWith(AndroidJUnit4::class)
class RelatedLinksMigrationInstrumentationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val name = "related-links-migration.db"
    @get:Rule val helper = MigrationTestHelper(instrumentation, ReelioDatabase::class.java)

    @After fun cleanup() { instrumentation.targetContext.deleteDatabase(name) }

    private fun scalar(db: SupportSQLiteDatabase, sql: String): Long =
        db.query(sql).use { it.moveToFirst(); it.getLong(0) }

    @Test fun v8ToV9KeepsReelsAndNotesAndMarksReelsNotRun() {
        helper.createDatabase(name, 8).use { db ->
            for (owner in listOf("alice", "bob")) {
                db.execSQL("INSERT INTO reel(id,userId,platform,platformContentId,contentType,originalUrl,metadataJson,mediaJson,transcriptJson,processingJson,schemaVersion,revision,createdAtMs,updatedAtMs,syncState,remoteVersion,baseRemoteVersion) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>("reel-$owner", owner, "test", "content-$owner", "VIDEO", "url", "{\"title\":\"$owner\"}", "{}", "{}", "{}", 1, 7, 1, 2, "PENDING", 5, 4))
                db.execSQL("INSERT INTO note(id,reelId,userId,text,createdAtMs,updatedAtMs,syncState,remoteVersion,revision) VALUES(?,?,?,?,?,?,?,?,?)", arrayOf<Any?>("note-$owner", "reel-$owner", owner, "text-$owner", 1, 2, "PENDING", 5, 3))
            }
        }
        helper.runMigrationsAndValidate(name, 9, true, ReelioDatabase.MIGRATION_8_9).use { db ->
            assertEquals(9, db.version)
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM reel WHERE revision=7 AND remoteVersion=5 AND syncState='PENDING'"))
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM note WHERE text='text-' || userId AND revision=3"))
            assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM reel WHERE linksJson='${RelatedLinksStorage.NOT_RUN_JSON}'"))
        }
    }
}

package com.boz.reeliov1.data.local

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Synthetic SQL fixture only: it does not verify files or authorize application publication. */
@RunWith(AndroidJUnit4::class)
class CooperativePublicationProofInstrumentationTest {
    @Test fun exactPermitIsConsumedAndOrdinaryWritesAreBlocked() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "publication-proof-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, ReelioDatabase::class.java, name).allowMainThreadQueries().build()
        try {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("CREATE TABLE media_publication_permit (slot INTEGER PRIMARY KEY CHECK(slot=1), ownerUid TEXT NOT NULL, mediaId TEXT NOT NULL, reelId TEXT NOT NULL, mediaKind TEXT NOT NULL, relativeStorageKey TEXT NOT NULL, sha256 TEXT NOT NULL, byteLength INTEGER NOT NULL, createdAt INTEGER NOT NULL, oldUpdatedAt INTEGER NOT NULL, newUpdatedAt INTEGER NOT NULL, generation TEXT NOT NULL)")
            sql.execSQL("CREATE TRIGGER media_ledger_no_installed_insert BEFORE INSERT ON media_ledger WHEN NEW.installationState='INSTALLED' BEGIN SELECT RAISE(ABORT,'UNVERIFIED_MEDIA_PUBLICATION'); END")
            sql.execSQL("""CREATE TRIGGER media_ledger_no_installed_update BEFORE UPDATE ON media_ledger WHEN NEW.installationState='INSTALLED' AND NOT (
                OLD.installationState='PENDING' AND NEW.mediaId IS OLD.mediaId AND NEW.ownerUid IS OLD.ownerUid AND NEW.reelId IS OLD.reelId AND NEW.mediaKind IS OLD.mediaKind AND NEW.relativeStorageKey IS OLD.relativeStorageKey AND NEW.sha256 IS OLD.sha256 AND NEW.byteLength IS OLD.byteLength AND NEW.createdAt IS OLD.createdAt AND NEW.updatedAt >= OLD.createdAt AND EXISTS (
                SELECT 1 FROM media_publication_permit p JOIN firebase_session s ON s.uid=p.ownerUid AND s.generation=p.generation AND s.active=1 WHERE p.slot=1 AND p.ownerUid IS OLD.ownerUid AND p.mediaId IS OLD.mediaId AND p.reelId IS OLD.reelId AND p.mediaKind IS OLD.mediaKind AND p.relativeStorageKey IS OLD.relativeStorageKey AND p.sha256 IS OLD.sha256 AND p.byteLength IS OLD.byteLength AND p.createdAt IS OLD.createdAt AND p.oldUpdatedAt IS OLD.updatedAt AND p.newUpdatedAt IS NEW.updatedAt)) BEGIN SELECT RAISE(ABORT,'UNVERIFIED_MEDIA_PUBLICATION'); END""")
            sql.execSQL("CREATE TRIGGER consume_media_permit AFTER UPDATE ON media_ledger WHEN OLD.installationState='PENDING' AND NEW.installationState='INSTALLED' BEGIN DELETE FROM media_publication_permit WHERE slot=1; END")
            sql.execSQL("INSERT INTO firebase_session VALUES ('owner','gen',1)")
            sql.execSQL("INSERT INTO media_ledger VALUES ('m','owner','r','video','key','hash',1,'PENDING',1,1)")
            fun rejected(statement: String) { assertNotNull(runCatching { sql.execSQL(statement) }.exceptionOrNull()) }
            fun count(query: String): Int = sql.query(query).use { assertTrue(it.moveToFirst()); it.getInt(0) }
            rejected("UPDATE media_ledger SET installationState='INSTALLED', updatedAt=2 WHERE mediaId='m'")
            rejected("INSERT INTO media_ledger VALUES ('x','owner','r2','video','k2','hash',1,'INSTALLED',1,1)")
            rejected("INSERT OR REPLACE INTO media_ledger VALUES ('m','owner','r','video','key','hash',1,'INSTALLED',1,1)")
            // A permit and its consumption must both roll back with the publication.
            repeat(2) { injectedException ->
                try {
                    sql.beginTransaction()
                    try {
                        sql.execSQL("INSERT INTO media_publication_permit VALUES (1,'owner','m','r','video','key','hash',1,1,1,2,'gen')")
                        assertEquals(1, sql.compileStatement("UPDATE media_ledger SET installationState='INSTALLED', updatedAt=2 WHERE mediaId='m'").executeUpdateDelete())
                        assertEquals(0, count("SELECT count(*) FROM media_publication_permit"))
                        if (injectedException == 1) throw IllegalStateException("synthetic rollback")
                        // No setTransactionSuccessful: ordinary rollback.
                    } finally { sql.endTransaction() }
                } catch (failure: IllegalStateException) {
                    assertEquals("synthetic rollback", failure.message)
                    assertEquals(1, injectedException)
                }
                assertEquals(1, count("SELECT count(*) FROM media_ledger WHERE mediaId='m' AND installationState='PENDING' AND updatedAt=1"))
                assertEquals(0, count("SELECT count(*) FROM media_publication_permit"))
                rejected("UPDATE media_ledger SET installationState='INSTALLED', updatedAt=2 WHERE mediaId='m'")
            }
            sql.beginTransaction()
            try {
                sql.execSQL("INSERT INTO media_publication_permit VALUES (1,'owner','m','r','video','key','hash',1,1,1,2,'gen')")
                assertEquals(1, sql.compileStatement("UPDATE media_ledger SET installationState='INSTALLED', updatedAt=2 WHERE mediaId='m' AND installationState='PENDING'").executeUpdateDelete())
                assertEquals(0, count("SELECT count(*) FROM media_publication_permit"))
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
            assertEquals(1, count("SELECT count(*) FROM media_ledger WHERE mediaId='m' AND installationState='INSTALLED'"))
            rejected("UPDATE media_ledger SET updatedAt=3 WHERE mediaId='m'")
        } finally { db.close(); context.deleteDatabase(name) }
    }
}

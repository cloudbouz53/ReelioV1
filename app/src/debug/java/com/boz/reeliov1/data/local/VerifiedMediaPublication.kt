package com.boz.reeliov1.data.local

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/** Debug-only experiment. Same-UID SQL can forge a matching permit; never use for production containment. */
internal object VerifiedMediaPublicationPolicy : RoomDatabase.Callback() {
    override fun onOpen(db: SupportSQLiteDatabase) {
        db.beginTransaction()
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS media_publication_permit (slot INTEGER PRIMARY KEY CHECK(slot=1), ownerUid TEXT NOT NULL, mediaId TEXT NOT NULL, reelId TEXT NOT NULL, mediaKind TEXT NOT NULL, relativeStorageKey TEXT NOT NULL, sha256 TEXT NOT NULL, byteLength INTEGER NOT NULL, createdAt INTEGER NOT NULL, oldUpdatedAt INTEGER NOT NULL, newUpdatedAt INTEGER NOT NULL, generation TEXT NOT NULL)")
            db.query("SELECT count(*) FROM media_publication_permit").use { check(it.moveToFirst() && it.getInt(0) == 0) { "OUTSTANDING_MEDIA_PERMIT" } }
            db.execSQL("CREATE TRIGGER IF NOT EXISTS media_ledger_no_installed_insert BEFORE INSERT ON media_ledger WHEN NEW.installationState='INSTALLED' BEGIN SELECT RAISE(ABORT,'UNVERIFIED_MEDIA_PUBLICATION'); END")
            db.execSQL("DROP TRIGGER IF EXISTS media_ledger_no_installed_update")
            db.execSQL("""CREATE TRIGGER media_ledger_no_installed_update BEFORE UPDATE ON media_ledger WHEN NEW.installationState='INSTALLED' AND NOT (
                OLD.installationState='PENDING' AND NEW.mediaId IS OLD.mediaId AND NEW.ownerUid IS OLD.ownerUid AND NEW.reelId IS OLD.reelId AND NEW.mediaKind IS OLD.mediaKind AND NEW.relativeStorageKey IS OLD.relativeStorageKey AND NEW.sha256 IS OLD.sha256 AND NEW.byteLength IS OLD.byteLength AND NEW.createdAt IS OLD.createdAt AND NEW.updatedAt >= OLD.createdAt AND EXISTS (
                SELECT 1 FROM media_publication_permit p JOIN firebase_session s ON s.uid=p.ownerUid AND s.generation=p.generation AND s.active=1 WHERE p.slot=1 AND p.ownerUid IS OLD.ownerUid AND p.mediaId IS OLD.mediaId AND p.reelId IS OLD.reelId AND p.mediaKind IS OLD.mediaKind AND p.relativeStorageKey IS OLD.relativeStorageKey AND p.sha256 IS OLD.sha256 AND p.byteLength IS OLD.byteLength AND p.createdAt IS OLD.createdAt AND p.oldUpdatedAt IS OLD.updatedAt AND p.newUpdatedAt IS NEW.updatedAt)) BEGIN SELECT RAISE(ABORT,'UNVERIFIED_MEDIA_PUBLICATION'); END""")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS consume_media_permit AFTER UPDATE ON media_ledger WHEN OLD.installationState='PENDING' AND NEW.installationState='INSTALLED' BEGIN DELETE FROM media_publication_permit WHERE slot=1; END")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}


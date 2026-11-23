package com.boz.reeliov1.data.local

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MediaLedgerInstrumentationTest {
    @Test fun directInstalledInsertionMustBeRejected() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ReelioDatabase::class.java).build()
        try {
            val entry = MediaLedgerEntry("media", "A", "reel", "video", "opaque", "a".repeat(64), 42, "INSTALLED", 1, 1)
            assertTrue("unverified installed insertion must fail", runCatching { db.mediaLedgerDao().insert(entry) }.isFailure)
            assertNull(db.mediaLedgerDao().find("A", "media"))
        } finally { db.close() }
    }

    @Test fun existingInstalledRowsRemainReadable() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "media-existing-${UUID.randomUUID()}.db"
        val legacy = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
        try {
            legacy.openHelper.writableDatabase.execSQL("INSERT INTO media_ledger VALUES ('m','A','r','video','legacy','${"a".repeat(64)}',42,'INSTALLED',1,1)")
        } finally { legacy.close() }
        val contained = Room.databaseBuilder(context, ReelioDatabase::class.java, name)
            .addCallback(ReelioDatabase.MEDIA_PUBLICATION_CONTAINMENT).build()
        try {
            assertEquals("INSTALLED", contained.mediaLedgerDao().find("A", "m")!!.installationState)
            assertTrue(runCatching { contained.openHelper.writableDatabase.execSQL("UPDATE media_ledger SET mediaId='other' WHERE mediaId='m'") }.isFailure)
        } finally { contained.close(); context.deleteDatabase(name) }
    }

    @Test fun persistenceIsolationUniquenessAndTransitions() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "media-ledger-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, ReelioDatabase::class.java, name)
            .addCallback(ReelioDatabase.MEDIA_PUBLICATION_CONTAINMENT).build()
        val entry = MediaLedgerEntry("media", "A", "reel", "video", "opaque", "a".repeat(64), 42, "PENDING", 1, 1)
        var db = open()
        try {
            db.mediaLedgerDao().insert(entry)
            db.close()
            db = open()
            val dao = db.mediaLedgerDao()
            assertEquals(entry, dao.find("A", "media"))
            assertNull(dao.find("B", "media"))
            assertEquals(0, dao.delete("B", "media"))
            assertTrue(dao.storageKeyExists("opaque"))
            try {
                dao.insert(entry.copy(ownerUid = "B", mediaId = "other"))
                fail("duplicate storage key accepted")
            } catch (_: android.database.sqlite.SQLiteConstraintException) { }
            val installerKey = MediaStorageKey.fromAllocation("A", UUID.randomUUID().toString()).value
            val installerEntry = entry.copy(mediaId = "installed-key", reelId = "another", relativeStorageKey = installerKey)
            MediaLedgerValidation.requirePending("A", installerEntry)
            dao.insert(installerEntry)
            try {
                dao.insert(installerEntry.copy(mediaId = "duplicate", reelId = "third"))
                fail("duplicate installer key accepted")
            } catch (_: android.database.sqlite.SQLiteConstraintException) { }
            assertTrue(runCatching { dao.install("A", "media", 2) }.isFailure)
            val sql = db.openHelper.writableDatabase
            assertTrue(runCatching { sql.execSQL("UPDATE media_ledger SET installationState='INSTALLED' WHERE mediaId='media'") }.isFailure)
            assertTrue(runCatching { sql.execSQL("INSERT OR REPLACE INTO media_ledger SELECT mediaId,ownerUid,reelId,mediaKind,relativeStorageKey,sha256,byteLength,'INSTALLED',createdAt,updatedAt FROM media_ledger WHERE mediaId='media'") }.isFailure)
            sql.execSQL("UPDATE media_ledger SET updatedAt=2 WHERE mediaId='media'")
            assertEquals(entry.copy(updatedAt = 2), dao.findKind("A", "reel", "video"))
            assertEquals(2, dao.incomplete("A").size)
            db.close()
            db = open()
            assertTrue(runCatching { db.openHelper.writableDatabase.execSQL("UPDATE media_ledger SET installationState='INSTALLED' WHERE mediaId='media'") }.isFailure)
            assertEquals("PENDING", db.mediaLedgerDao().find("A", "media")!!.installationState)
        } finally { db.close(); context.deleteDatabase(name) }
    }
}

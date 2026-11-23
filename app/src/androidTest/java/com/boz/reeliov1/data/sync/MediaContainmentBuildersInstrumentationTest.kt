package com.boz.reeliov1.data.sync

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.local.MediaLedgerEntry
import com.boz.reeliov1.data.local.ReelioDatabase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MediaContainmentBuildersInstrumentationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    @get:Rule val helper = MigrationTestHelper(instrumentation, ReelioDatabase::class.java)

    private fun isolated() { check(context.packageName.endsWith(".validation")) }
    private fun unusedProductionName() {
        isolated()
        check(!context.getDatabasePath(ReelioDatabase.FILE_NAME).exists()) { "Refusing to overwrite existing validation database" }
    }

    private suspend fun checkContainment(db: ReelioDatabase, suffix: String) {
        val sql = db.openHelper.writableDatabase
        val names = mutableSetOf<String>()
        sql.query("SELECT name FROM sqlite_master WHERE type='trigger' AND tbl_name='media_ledger'").use {
            while (it.moveToNext()) names.add(it.getString(0))
        }
        assertTrue(names.containsAll(setOf("media_ledger_no_installed_insert", "media_ledger_no_installed_update")))
        val id = "pending-$suffix"
        val entry = MediaLedgerEntry(id, "owner", "reel-$suffix", "video", "key-$suffix", "a".repeat(64), 1, "PENDING", 1, 1)
        db.mediaLedgerDao().insert(entry)
        assertEquals(entry, db.mediaLedgerDao().find("owner", id))
        assertTrue(runCatching { db.mediaLedgerDao().insert(entry.copy(mediaId = "dao-$suffix", installationState = "INSTALLED")) }.isFailure)
        assertTrue(runCatching { db.mediaLedgerDao().install("owner", id, 2) }.isFailure)
        val values = "'direct-$suffix','owner','direct-reel-$suffix','video','direct-key-$suffix','hash',1,'INSTALLED',1,1"
        fun rejected(statement: String) {
            val error = runCatching { sql.execSQL(statement) }.exceptionOrNull()
            assertNotNull("accepted: $statement", error)
            assertTrue("unexpected error: $error", error.toString().contains("UNVERIFIED_MEDIA_PUBLICATION"))
        }
        suspend fun unchanged() {
            assertEquals(entry, db.mediaLedgerDao().find("owner", id))
        }
        rejected("INSERT INTO media_ledger VALUES ($values)")
        unchanged()
        sql.query("SELECT COUNT(*) FROM media_ledger WHERE mediaId='direct-$suffix'").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
        rejected("UPDATE media_ledger SET installationState='INSTALLED' WHERE mediaId='$id'")
        unchanged()
        rejected("INSERT OR REPLACE INTO media_ledger SELECT mediaId,ownerUid,reelId,mediaKind,relativeStorageKey,sha256,byteLength,'INSTALLED',createdAt,updatedAt FROM media_ledger WHERE mediaId='$id'")
        unchanged()
        sql.execSQL("UPDATE media_ledger SET updatedAt=2 WHERE mediaId='$id'")
        assertEquals("PENDING", db.mediaLedgerDao().find("owner", id)!!.installationState)
    }

    @Test fun productionBuilderFreshAndHistoricalReopen() = runBlocking {
        unusedProductionName()
        try {
            var db = ReelioDatabase.create(context)
            try { checkContainment(db, "fresh") } finally { db.close() }
            // An intentionally unconfigured fixture models a v5 database created before containment.
            context.deleteDatabase(ReelioDatabase.FILE_NAME)
            db = Room.databaseBuilder(context, ReelioDatabase::class.java, ReelioDatabase.FILE_NAME).build()
            try { db.openHelper.writableDatabase.execSQL("INSERT INTO media_ledger VALUES ('historic','owner','historic-reel','video','historic-key','hash',1,'INSTALLED',1,1)") } finally { db.close() }
            repeat(2) { index ->
                db = ReelioDatabase.create(context)
                try {
                    assertEquals("INSTALLED", db.mediaLedgerDao().find("owner", "historic")!!.installationState)
                    checkContainment(db, "historic-$index")
                } finally { db.close() }
            }
        } finally { context.deleteDatabase(ReelioDatabase.FILE_NAME) }
    }

    @Test fun productionBuilderRestoresR1OverPreviousCooperativePolicy() = runBlocking {
        unusedProductionName()
        try {
            val legacy = Room.databaseBuilder(context, ReelioDatabase::class.java, ReelioDatabase.FILE_NAME).build()
            try {
                legacy.openHelper.writableDatabase.execSQL("INSERT INTO media_ledger VALUES ('historic','owner','historic-reel','video','historic-key','hash',1,'INSTALLED',1,1)")
                legacy.openHelper.writableDatabase.execSQL("INSERT INTO media_ledger VALUES ('pending','owner','pending-reel','video','pending-key','hash',1,'PENDING',1,1)")
                legacy.openHelper.writableDatabase.execSQL("INSERT INTO firebase_session VALUES ('owner','generation',1)")
            } finally { legacy.close() }
            val experimental = Room.databaseBuilder(context, ReelioDatabase::class.java, ReelioDatabase.FILE_NAME)
                .addCallback(com.boz.reeliov1.data.local.VerifiedMediaPublicationPolicy).build()
            try {
                experimental.openHelper.writableDatabase.execSQL("INSERT INTO media_publication_permit VALUES (1,'owner','pending','pending-reel','video','pending-key','hash',1,1,1,2,'generation')")
            } finally { experimental.close() }
            repeat(2) {
                val db = ReelioDatabase.create(context)
                try {
                    val sql = db.openHelper.writableDatabase
                    val error = runCatching { sql.execSQL("UPDATE media_ledger SET installationState='INSTALLED',updatedAt=2 WHERE ownerUid='owner' AND mediaId='pending'") }.exceptionOrNull()
                    assertNotNull(error)
                    assertTrue(error.toString(), error.toString().contains("UNVERIFIED_MEDIA_PUBLICATION"))
                    assertEquals("PENDING", db.mediaLedgerDao().find("owner", "pending")!!.installationState)
                    assertEquals("INSTALLED", db.mediaLedgerDao().find("owner", "historic")!!.installationState)
                    sql.query("SELECT count(*) FROM media_publication_permit").use { cursor -> assertTrue(cursor.moveToFirst()); assertEquals(1, cursor.getInt(0)) }
                } finally { db.close() }
            }
        } finally { context.deleteDatabase(ReelioDatabase.FILE_NAME) }
    }

    @Test fun productionBuilderMigratesPopulatedVersionsOneThroughFour() = runBlocking {
        unusedProductionName()
        try {
            for (version in 1..4) {
                helper.createDatabase(ReelioDatabase.FILE_NAME, version).use {
                    it.execSQL("INSERT INTO category(id,userId,name,createdAtMs,updatedAtMs,deletedAtMs,syncState,remoteVersion,revision) VALUES('preserved','owner','name',1,1,NULL,'SYNCED',0,1)")
                }
                repeat(2) { iteration ->
                    val db = ReelioDatabase.create(context)
                    try {
                        val sql = db.openHelper.writableDatabase // actual Room migration and schema validation
                        sql.query("SELECT name FROM category WHERE id='preserved'").use { assertTrue(it.moveToFirst()); assertEquals("name", it.getString(0)) }
                        checkContainment(db, "v$version-$iteration")
                    } finally { db.close() }
                }
                context.deleteDatabase(ReelioDatabase.FILE_NAME)
            }
        } finally { context.deleteDatabase(ReelioDatabase.FILE_NAME) }
    }

    @Test fun emulatorRuntimeBuilderMigratesPopulatedVersionsOneThroughFour() = runBlocking {
        isolated()
        var runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        try {
            for (version in 1..4) {
                val uid = FirebaseAuth.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
                    .signInAnonymously().awaitResult().user!!.uid
                val hash = MessageDigest.getInstance("SHA-256").digest("demo-reelio-stage5:$uid".toByteArray()).joinToString("") { "%02x".format(it) }
                val path = File(context.noBackupFilesDir, "firebase-stage5/$hash.db")
                path.parentFile!!.mkdirs()
                check(!path.exists()) { "Refusing to overwrite existing owner database" }
                helper.createDatabase(path.absolutePath, version).use {
                    it.execSQL("INSERT INTO category(id,userId,name,createdAtMs,updatedAtMs,deletedAtMs,syncState,remoteVersion,revision) VALUES('preserved','owner','name',1,1,NULL,'SYNCED',0,1)")
                }
                val session = runtime.start()
                val sql = session.db.openHelper.writableDatabase
                sql.query("SELECT name FROM category WHERE id='preserved'").use { assertTrue(it.moveToFirst()); assertEquals("name", it.getString(0)) }
                checkContainment(session.db, "runtime-v$version")
                runtime.shutdown() // closes the migrated Room instance without signing out
                runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
                val reopened = runtime.start()
                assertEquals(uid, reopened.uid)
                assertNotSame(session.db, reopened.db)
                reopened.db.openHelper.writableDatabase.query("SELECT name FROM category WHERE id='preserved'").use {
                    assertTrue(it.moveToFirst()); assertEquals("name", it.getString(0))
                }
                checkContainment(reopened.db, "runtime-reopen-v$version")
                runtime.signOut()
                // Delete only the newly allocated synthetic owner's fixture.
                context.deleteDatabase(path.absolutePath)
            }
        } finally { runtime.signOut(); runtime.shutdown() }
    }

    @Test fun emulatorRuntimeBuilderPreservesHistoricalInstalledOnReopen() = runBlocking {
        isolated()
        var runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        var path: File? = null
        try {
            val uid = FirebaseAuth.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
                .signInAnonymously().awaitResult().user!!.uid
            val hash = MessageDigest.getInstance("SHA-256").digest("demo-reelio-stage5:$uid".toByteArray()).joinToString("") { "%02x".format(it) }
            val fixture = File(context.noBackupFilesDir, "firebase-stage5/$hash.db")
            fixture.parentFile!!.mkdirs()
            check(!fixture.exists())
            path = fixture
            val legacy = Room.databaseBuilder(context, ReelioDatabase::class.java, fixture.absolutePath).build()
            try {
                legacy.openHelper.writableDatabase.execSQL("INSERT INTO media_ledger VALUES ('historic','owner','historic-reel','video','historic-key','hash',1,'INSTALLED',1,1)")
            } finally { legacy.close() }
            val first = runtime.start()
            assertEquals("INSTALLED", first.db.mediaLedgerDao().find("owner", "historic")!!.installationState)
            runtime.shutdown()
            runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
            val reopened = runtime.start()
            assertNotSame(first.db, reopened.db)
            assertEquals("INSTALLED", reopened.db.mediaLedgerDao().find("owner", "historic")!!.installationState)
            checkContainment(reopened.db, "runtime-historic")
            assertEquals("INSTALLED", reopened.db.mediaLedgerDao().find("owner", "historic")!!.installationState)
        } finally {
            runtime.signOut()
            runtime.shutdown()
            path?.let { context.deleteDatabase(it.absolutePath) }
        }
    }

    @Test fun emulatorRuntimeBuilderFreshAndReopened() = runBlocking {
        isolated()
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        try {
            val session = runtime.start()
            checkContainment(session.db, UUID.randomUUID().toString())
            // shutdown closes the session database; restarting a session for the same owner reopens it.
            runtime.shutdown()
            val reopenedRuntime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
            try {
                val reopened = reopenedRuntime.start()
                assertEquals(session.uid, reopened.uid)
                checkContainment(reopened.db, UUID.randomUUID().toString())
            } finally { reopenedRuntime.signOut(); reopenedRuntime.shutdown() }
        } finally { runtime.shutdown() }
    }
}

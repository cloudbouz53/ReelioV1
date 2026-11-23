package com.boz.reeliov1.data.startup

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.AuthenticatedOwner
import com.boz.reeliov1.data.local.LocalSessionAdmission
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase C regression guards for the two start-up defects found on a real staging device.
 *
 * Both are about *which file* the cloud tier opens and *how* it opens it. Neither is visible to a unit
 * test, and both are silent: one loses the user's local library, the other refuses to open an existing
 * one, so they are pinned here against the production helpers rather than a reimplementation.
 */
@RunWith(AndroidJUnit4::class)
class CloudDatabaseStartupInstrumentationTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val files = mutableListOf<File>()

    @After
    fun tearDown() {
        files.forEach { file ->
            listOf(file, File("${file.path}-shm"), File("${file.path}-wal")).forEach { it.delete() }
        }
    }

    /**
     * The defect: `AbstractCloudStartup.install` opened one database for the uid that happened to be
     * signed in *at process start* (`null` on a first launch), and every later admission reused it. So a
     * first-launch sign-in wrote to `<sha256("unadmitted")>.db` while the next process start — which does
     * see the persisted principal — opened `<sha256(uid)>.db`, and the library read as empty.
     */
    @Test
    fun admissionUsesTheAdmittedAccountsOwnDatabaseFile() = runBlocking {
        val opened = mutableMapOf<String, ReelioDatabase>()
        val admission = LocalSessionAdmission({ uid ->
            opened.getOrPut(uid) {
                Room.inMemoryDatabaseBuilder(context, ReelioDatabase::class.java).allowMainThreadQueries().build()
            }
        }, AuthenticatedOwner { "owner-a" })

        val session = admission.admit()
        assertEquals("owner-a", session.uid)
        // The session must own the database of the account it admitted, not one captured earlier.
        assertSame(opened.getValue("owner-a"), session.db)
    }

    /** The file a uid maps to depends only on that uid — never on who was signed in at start-up. */
    @Test
    fun theAccountFileIsAPureFunctionOfTheUid() {
        val owner = "QUBWu9eox9NmgNpY9qgtaGUNaVl1"
        val expected = MessageDigest.getInstance("SHA-256").digest(owner.toByteArray())
            .joinToString("") { "%02x".format(it) }

        val first = AndroidCloudStartup.accountDatabaseFile(context, owner)
        val second = AndroidCloudStartup.accountDatabaseFile(context, owner)

        assertEquals(first, second)
        assertEquals("$expected.db", first.name)
        assertEquals("firebase-prod", first.parentFile?.name)
        assertNotEquals(
            first,
            AndroidCloudStartup.accountDatabaseFile(context, "unadmitted")
        )
    }

    /**
     * The defect: the cloud tier opened its files with migrations 1→5 only, while [ReelioDatabase.VERSION]
     * is 6 — so every database created by an earlier build threw
     * "A migration from 5 to 6 was required but not found" the first time it was reopened.
     *
     * This builds the v5 state faithfully (drop what 5→6 creates, set the version back) and then reopens
     * through the production helper, so a missing migration fails the test instead of the upgrade.
     */
    @Test
    fun aVersionFiveAccountFileUpgradesThroughTheCloudOpenPath() = runBlocking {
        val file = File(context.noBackupFilesDir, "firebase-prod/phase-c-upgrade-${System.nanoTime()}.db")
        file.parentFile?.mkdirs()
        files += file

        val uid = "owner-upgrade"
        val reelId = "77777777-0000-4000-8000-000000000777"

        // 1. A current file holding real rows.
        val before = ReelioDatabase.createCloud(context, file.absolutePath)
        try {
            before.libraryDao().insertReel(reel(uid, reelId))
        } finally {
            before.close()
        }
        // 2. Rewind it to the v5 shape: 5→6 adds exactly `firebase_object`.
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.execSQL("DROP TABLE IF EXISTS `firebase_object`")
            raw.version = 5
        }
        assertEquals(5, SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { it.version })

        // 3. The production open path must migrate instead of refusing.
        val reopened = ReelioDatabase.createCloud(context, file.absolutePath)
        try {
            assertTrue(
                "5→6 must have recreated firebase_object",
                reopened.openHelper.readableDatabase.query(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name='firebase_object'"
                ).use { it.moveToFirst() }
            )
            assertEquals("rows written before the upgrade must survive", reelId, reopened.libraryDao().reel(uid, reelId)?.id)
        } finally {
            reopened.close()
        }
    }

    private fun reel(uid: String, reelId: String) = ReelEntity(
        id = reelId,
        userId = uid,
        platform = "INSTAGRAM",
        platformContentId = "UPGRADE",
        canonicalIdentity = "instagram:UPGRADE",
        contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/UPGRADE",
        canonicalUrl = "https://www.instagram.com/reel/UPGRADE",
        metadataJson = "{}",
        mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"","segments":[]}""",
        processingJson = "{}",
        schemaVersion = 1,
        revision = 1,
        createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null,
        syncState = "LOCAL_ONLY",
        remoteVersion = 0,
        baseRemoteVersion = 0
    )
}

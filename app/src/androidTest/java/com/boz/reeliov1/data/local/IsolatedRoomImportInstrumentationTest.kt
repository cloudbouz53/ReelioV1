package com.boz.reeliov1.data.local

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.*
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IsolatedRoomImportInstrumentationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = File(app.cacheDir, "test-import-${System.currentTimeMillis()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private suspend fun signIn(runtime: EmulatorSyncRuntime, uid: String): AccountSession {
        runtime.signOut()
        val auth = com.google.firebase.auth.FirebaseAuth.getInstance(com.google.firebase.FirebaseApp.getInstance("reelio-stage5-emulator"))
        fun encode(s: String) = android.util.Base64.encodeToString(s.toByteArray(), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        val now = System.currentTimeMillis() / 1000
        val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(JSONObject().apply {
            put("iss", "stage7f@demo-reelio-stage5.iam.gserviceaccount.com")
            put("sub", "stage7f@demo-reelio-stage5.iam.gserviceaccount.com")
            put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit")
            put("iat", now); put("exp", now + 3600); put("uid", uid)
        }.toString()) + "."
        auth.signInWithCustomToken(token).awaitResult<com.google.firebase.auth.AuthResult>()
        return runtime.start()
    }

    private fun fixture(block: suspend (EmulatorSyncRuntime, AccountSession, OwnerArchiveAuthenticator, ImportJobJournal) -> Unit) = runBlocking {
        assumeTrue(args.getString("stage5Emulators") == "true")
        assertTrue(app.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        try {
            val uid = "user-" + java.util.UUID.randomUUID().toString().take(8)
            val session = signIn(runtime, uid)

            val authenticator = OwnerArchiveAuthenticator.capture(app, runtime, session)
            val journal = ImportJobJournal.open(app)
            try {
                block(runtime, session, authenticator, journal)
            } finally {
                journal.close()
            }
        } finally {
            runtime.signOut()
            runtime.shutdown()
        }
    }

    private fun encode(s: String) = android.util.Base64.encodeToString(
        s.toByteArray(Charsets.UTF_8),
        android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
    )

    private fun createValidPortableZip(
        ownerUid: String,
        categories: JSONArray = JSONArray(),
        reels: JSONArray = JSONArray(),
        notes: JSONArray = JSONArray(),
        memberships: JSONArray = JSONArray(),
        aliases: JSONArray = JSONArray()
    ): File {
        val data = JSONObject().apply {
            put("schema", 1)
            put("roomSchema", 4)
            put("categories", categories)
            put("reels", reels)
            put("notes", notes)
            put("memberships", memberships)
            put("aliases", aliases)
        }.toString().toByteArray(Charsets.UTF_8)

        val dataSha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }

        val manifest = JSONObject().apply {
            put("format", "reelio-room-portable")
            put("version", 1)
            put("projectionSchema", 1)
            put("roomSchema", 4)
            put("ownerUid", ownerUid)
            put("jobId", "00000000-0000-0000-0000-000000000001")
            put("snapshotId", "00000000-0000-0000-0000-000000000001")
            put("archiveId", "00000000-0000-0000-0000-000000000001")
            val entries = JSONArray().apply {
                put(JSONObject().apply {
                    put("name", "data.json")
                    put("bytes", data.size.toLong())
                    put("sha256", dataSha)
                })
            }
            put("entries", entries)
        }.toString().toByteArray(Charsets.UTF_8)

        val mSha = MessageDigest.getInstance("SHA-256").digest(manifest).joinToString("") { "%02x".format(it.toInt() and 255) }

        val mFile = File(tempDir, "manifest-${System.nanoTime()}.json").apply { writeBytes(manifest) }
        val dFile = File(tempDir, "data-${System.nanoTime()}.json").apply { writeBytes(data) }

        val entries = listOf(
            PortableZipBytes.Entry("manifest.json", mFile, mFile.length(), mSha),
            PortableZipBytes.Entry("data.json", dFile, dFile.length(), dataSha)
        )
        val zipFile = File(tempDir, "archive-${System.nanoTime()}.zip")
        PortableZipBytes.build(zipFile, entries) {}
        return zipFile
    }

    private suspend fun authenticateZip(
        auth: OwnerArchiveAuthenticator,
        zipFile: File,
        jobId: String = "00000000-0000-0000-0000-000000000001",
        snapshotId: String = "00000000-0000-0000-0000-000000000001",
        archiveId: String = "00000000-0000-0000-0000-000000000001"
    ): IsolatedRoomImportCoordinator.AuthenticatedCommitment {
        val digest = MessageDigest.getInstance("SHA-256")
        var len = 0L
        zipFile.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                len += n
                digest.update(buf, 0, n)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        val commitment = ExportArchiveCommitment(len, sha256, auth.bindingId)
        val identity = ExportJobIdentity(jobId, auth.evidence, snapshotId, archiveId)
        val tag = auth.authenticate(identity, commitment)
        return IsolatedRoomImportCoordinator.AuthenticatedCommitment(commitment, tag)
    }

    @Test
    fun validSameOwnerImportAppliesDataAtomicallyWithoutCloudBackfill() = fixture { runtime, session, auth, journal ->
        val catId = "cat-7f-1"
        val reelId = "reel-7f-1"
        val categories = JSONArray().put(JSONObject().apply {
            put("id", catId); put("name", "Imported Category"); put("createdAtMs", 1000L); put("updatedAtMs", 1000L)
        })
        val reels = JSONArray().put(JSONObject().apply {
            put("id", reelId); put("platform", "INSTAGRAM"); put("platformContentId", "reel123")
            put("primaryUrl", "https://instagram.com/reel/123"); put("title", "Imported Reel")
        })
        val zip = createValidPortableZip(auth.evidence.uid, categories = categories, reels = reels)
        val commitment = authenticateZip(auth, zip)

        val coordinator = IsolatedRoomImportCoordinator(app, runtime, session, auth, journal)
        val states = mutableListOf<ImportJobState>()
        val result = coordinator.executeImport(zip, commitment) { states.add(it) }

        assertEquals(1, result.categoriesImported)
        assertEquals(1, result.reelsImported)
        assertEquals(0, result.conflictsRecorded)

        // Verify state progression in journal
        assertTrue(states.contains(ImportJobState.CREATED))
        assertTrue(states.contains(ImportJobState.VERIFIED_PRIVATE))
        assertTrue(states.contains(ImportJobState.COMMITTING))
        assertTrue(states.contains(ImportJobState.COMPLETED))

        // Verify Room DB directly
        val libDao = session.db.libraryDao()
        val cat = libDao.category(auth.evidence.uid, catId)
        assertNotNull(cat)
        assertEquals("Imported Category", cat!!.name)
        assertEquals(SyncStates.IMPORTED, cat.syncState) // IMPORTED syncState, zero cloud backfill queue

        val reel = libDao.reel(auth.evidence.uid, reelId)
        assertNotNull(reel)
        assertEquals("Imported Reel", reel!!.metadataJson.let { JSONObject(it).optString("title") })
        assertEquals(SyncStates.IMPORTED, reel.syncState)

        // Confirm pending outbox / mutations remains zero (no cloud backfill)
        assertEquals(0, session.db.syncDao().pendingCount(auth.evidence.uid))
    }

    private fun generation(session: AccountSession, uid: String, type: String, id: String): Long? =
        session.db.openHelper.readableDatabase.query(
            "SELECT localGeneration FROM recovery_component WHERE userId = ? AND componentType = ? AND componentId = ?",
            arrayOf(uid, type, id)
        ).use { if (it.moveToFirst()) it.getLong(0) else null }

    @Test
    fun importGenerationIsScopedAndRepeatedImportDoesNotAdvanceIt() = fixture { runtime, session, auth, journal ->
        val uid = auth.evidence.uid
        val foreign = "foreign-generation-owner"
        val reelId = "generation-reel"
        val noteId = "generation-note"
        val reels = JSONArray().put(JSONObject().put("id", reelId).put("title", "Original"))
        val notes = JSONArray().put(JSONObject().put("id", noteId).put("reelId", reelId).put("text", "Note"))
        val zip = createValidPortableZip(uid, reels = reels, notes = notes)
        val commitment = authenticateZip(auth, zip)
        session.db.libraryDao().advanceRecoveryGeneration(foreign, "REEL", reelId)
        val coordinator = IsolatedRoomImportCoordinator(app, runtime, session, auth, journal)
        val first = coordinator.executeImport(zip, commitment)
        assertEquals(1, first.reelsImported)
        assertEquals(1, first.notesImported)
        assertNotNull(session.db.libraryDao().reel(uid, reelId))
        assertEquals("Note", session.db.libraryDao().note(uid, noteId)?.text)
        assertEquals(1L, generation(session, uid, "REEL", reelId))
        assertEquals(1L, generation(session, uid, "NOTE", noteId))
        assertEquals(1L, generation(session, foreign, "REEL", reelId))
        assertNull(generation(session, foreign, "NOTE", noteId))
        val second = coordinator.executeImport(zip, commitment)
        assertEquals(0, second.reelsImported)
        assertEquals(0, second.notesImported)
        assertEquals(1L, generation(session, uid, "REEL", reelId))
        assertEquals(1L, generation(session, uid, "NOTE", noteId))
        assertEquals(1L, generation(session, foreign, "REEL", reelId))
    }

    @Test
    fun failedNoteInsertRollsBackEarlierReelAndGeneration() = fixture { runtime, session, auth, journal ->
        val uid = auth.evidence.uid
        val reelId = "rollback-reel"
        val noteId = "rollback-note"
        val reels = JSONArray().put(JSONObject().put("id", reelId))
        val notes = JSONArray().put(JSONObject().put("id", noteId).put("reelId", reelId).put("text", "Fail"))
        val zip = createValidPortableZip(uid, reels = reels, notes = notes)
        val commitment = authenticateZip(auth, zip)
        val db = session.db.openHelper.writableDatabase
        db.execSQL("CREATE TRIGGER fail_import_note BEFORE INSERT ON note BEGIN SELECT RAISE(ABORT, 'forced import failure'); END")
        try {
            try {
                IsolatedRoomImportCoordinator(app, runtime, session, auth, journal).executeImport(zip, commitment)
                fail("Expected forced transaction failure")
            } catch (e: android.database.sqlite.SQLiteException) {
                assertTrue(e.message.orEmpty().contains("forced import failure"))
            }
        } finally {
            db.execSQL("DROP TRIGGER IF EXISTS fail_import_note")
        }
        assertNull(session.db.libraryDao().reel(uid, reelId))
        assertNull(session.db.libraryDao().note(uid, noteId))
        assertNull(generation(session, uid, "REEL", reelId))
        assertNull(generation(session, uid, "NOTE", noteId))
    }

    @Test
    fun wrongOwnerRejectionFailsClosedWithoutModifyingDatabase() = fixture { runtime, session, auth, journal ->
        val foreignUid = "foreign-attacker-uid"
        val foreignReelId = "foreign-reel-999"
        val reels = JSONArray().put(JSONObject().apply {
            put("id", foreignReelId); put("platform", "TIKTOK"); put("platformContentId", "tok999")
            put("primaryUrl", "https://tiktok.com/999")
        })
        val zip = createValidPortableZip(foreignUid, reels = reels)

        val coordinator = IsolatedRoomImportCoordinator(app, runtime, session, auth, journal)
        try {
            coordinator.executeImport(zip)
            fail("Expected wrong owner rejection")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("ARCHIVE_WRONG_OWNER"))
        }

        // Ensure foreign reel was never written to database
        assertNull(session.db.libraryDao().reel(auth.evidence.uid, foreignReelId))
        assertNull(session.db.libraryDao().reel(foreignUid, foreignReelId))
    }

    @Test
    fun duplicateAliasCreatesConflictRowWithoutOverwritingExistingReel() = fixture { runtime, session, auth, journal ->
        val libDao = session.db.libraryDao()
        val originalReelId = "original-reel-1"
        val collisionAliasHash = "hash-collision-abc"

        // Seed existing reel with alias
        session.db.runInTransaction {
            runBlocking {
                libDao.insertReel(ReelEntity(
                    id = originalReelId, userId = auth.evidence.uid, platform = "TIKTOK", platformContentId = "tok1",
                    canonicalIdentity = null, contentType = "video", originalUrl = "https://tiktok.com/1", canonicalUrl = null,
                    metadataJson = "{}", mediaJson = "{}", transcriptJson = "{}", processingJson = "{}", schemaVersion = 1,
                    revision = 1L, createdAtMs = 1000L, updatedAtMs = 1000L, deletedAtMs = null, syncState = SyncStates.SYNCED,
                    remoteVersion = 1L, baseRemoteVersion = 1L
                ))
                libDao.insertAlias(ReelAliasEntity(
                    userId = auth.evidence.uid, aliasHash = collisionAliasHash, reelId = originalReelId, kind = AliasKinds.KNOWN_ALIAS, createdAtMs = 1000L
                ))
            }
        }

        // Import another reel claiming the same aliasHash
        val importedReelId = "imported-reel-2"
        val reels = JSONArray().put(JSONObject().apply {
            put("id", importedReelId); put("platform", "TIKTOK"); put("platformContentId", "tok2")
            put("primaryUrl", "https://tiktok.com/2")
        })
        val aliases = JSONArray().put(JSONObject().apply {
            put("reelId", importedReelId); put("aliasHash", collisionAliasHash); put("kind", AliasKinds.KNOWN_ALIAS)
        })
        val zip = createValidPortableZip(auth.evidence.uid, reels = reels, aliases = aliases)
        val commitment = authenticateZip(auth, zip)

        val coordinator = IsolatedRoomImportCoordinator(app, runtime, session, auth, journal)
        val result = coordinator.executeImport(zip, commitment)

        assertEquals(1, result.reelsImported)
        assertEquals(0, result.aliasesImported) // Collision alias was not applied as an alias
        assertEquals(1, result.conflictsRecorded) // Recorded as a conflict row

        // Verify conflict row exists
        assertEquals(1, libDao.openConflictCount(auth.evidence.uid))
        // Verify original reel still owns the alias
        val aliasOwners = libDao.aliasesByHash(auth.evidence.uid, listOf(collisionAliasHash))
        assertEquals(1, aliasOwners.size)
        assertEquals(originalReelId, aliasOwners.first().reelId)
    }

    @Test
    fun missingCommitmentFailsClosedBeforeDatabaseMutation() = fixture { runtime, session, auth, journal ->
        val catId = "cat-missing-comm"
        val categories = JSONArray().put(JSONObject().apply {
            put("id", catId); put("name", "Cat"); put("createdAtMs", 1000L); put("updatedAtMs", 1000L)
        })
        val zip = createValidPortableZip(auth.evidence.uid, categories = categories)
        val coordinator = IsolatedRoomImportCoordinator(app, runtime, session, auth, journal)

        try {
            coordinator.executeImport(zip, explicitCommitment = null)
            fail("Expected rejection due to missing commitment")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("ARCHIVE_AUTHENTICATION_MISSING"))
        }

        // DB remains untouched
        assertNull(session.db.libraryDao().category(auth.evidence.uid, catId))
    }

    @Test
    fun forgedHmacCommitmentFailsClosedBeforeDatabaseMutation() = fixture { runtime, session, auth, journal ->
        val catId = "cat-forged-comm"
        val categories = JSONArray().put(JSONObject().apply {
            put("id", catId); put("name", "Cat"); put("createdAtMs", 1000L); put("updatedAtMs", 1000L)
        })
        val zip = createValidPortableZip(auth.evidence.uid, categories = categories)
        val legitCommitment = authenticateZip(auth, zip)
        val forgedCommitment = legitCommitment.copy(tag = "0".repeat(64))

        val coordinator = IsolatedRoomImportCoordinator(app, runtime, session, auth, journal)

        try {
            coordinator.executeImport(zip, explicitCommitment = forgedCommitment)
            fail("Expected rejection due to forged tag")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("ARCHIVE_AUTHENTICATION_FAILED"))
        }

        assertNull(session.db.libraryDao().category(auth.evidence.uid, catId))
    }

    @Test
    fun importRefusesToResurrectATombstonedReel() = fixture { runtime, session, auth, journal ->
        val uid = auth.evidence.uid
        val reelId = "tombstoned-reel"
        val noteId = "orphan-of-tombstone"
        val reels = JSONArray().put(JSONObject().apply {
            put("id", reelId); put("platform", "TIKTOK"); put("platformContentId", "tok-t")
            put("primaryUrl", "https://tiktok.com/tok-t")
        })
        val notes = JSONArray().put(JSONObject().put("id", noteId).put("reelId", reelId).put("text", "orphan"))
        val aliases = JSONArray().put(JSONObject().put("reelId", reelId).put("aliasHash", "tombstone-alias-hash"))
        val zip = createValidPortableZip(uid, reels = reels, notes = notes, aliases = aliases)
        val commitment = authenticateZip(auth, zip)

        val lib = session.db.libraryDao()
        session.db.runInTransaction {
            runBlocking { lib.putTombstone(TombstoneEntity(uid, EntityTypes.REEL, reelId, revision = 1L, deletedAtMs = 123L)) }
        }

        val result = IsolatedRoomImportCoordinator(app, runtime, session, auth, journal).executeImport(zip, commitment)

        // The tombstone outlives the row: the deletion was a user decision and an archive replay must
        // not silently undo it. Nothing is inserted, and nothing is dropped silently either.
        assertEquals(0, result.reelsImported)
        assertEquals(0, result.notesImported)
        assertEquals(0, result.aliasesImported)
        assertNull(lib.reel(uid, reelId))
        assertNull(lib.note(uid, noteId))
        assertTrue(lib.aliasesByHash(uid, listOf("tombstone-alias-hash")).isEmpty())
        assertTrue("every skipped entity must leave visible evidence", result.conflictsRecorded >= 2)
    }

    @Test
    fun archiveMutationBetweenStagingAndCommitRejects() = fixture { runtime, session, auth, journal ->
        val catId = "cat-tampered-1"
        val categories = JSONArray().put(JSONObject().apply {
            put("id", catId); put("name", "Tampered Cat"); put("createdAtMs", 1000L); put("updatedAtMs", 1000L)
        })
        val zip = createValidPortableZip(auth.evidence.uid, categories = categories)
        val commitment = authenticateZip(auth, zip)

        // Pass invalid commitment length/sha to simulate mutated archive
        val invalidCommitment = commitment.copy(
            commitment = commitment.commitment.copy(sha256 = "f".repeat(64))
        )
        val coordinator = IsolatedRoomImportCoordinator(app, runtime, session, auth, journal)

        try {
            coordinator.executeImport(zip, explicitCommitment = invalidCommitment)
            fail("Expected digest mismatch rejection")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("COMMITMENT_DIGEST_MISMATCH"))
        }

        assertNull(session.db.libraryDao().category(auth.evidence.uid, catId))
    }
}

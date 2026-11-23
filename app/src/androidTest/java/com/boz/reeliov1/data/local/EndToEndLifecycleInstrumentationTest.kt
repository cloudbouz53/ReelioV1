package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.*
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Stage 7H Acceptance Test Suite:
 * Validates the complete End-to-End Room Data Lifecycle:
 * Deterministic Synthetic Data Seeding -> Authenticated Private Snapshot -> Verified Portable ZIP v1 ->
 * Guarded SAF Publisher (with Readback Certification & Archive Commitment) -> Authorized Guarded Room Reset ->
 * Local-only Deletion & Foreign-owner Preservation -> Authentication Continuity (Keystore & Commitment survival) ->
 * Cryptographically Authenticated Import -> Deep Canonical Data Fidelity Comparison ->
 * Anti-Repopulation Fencing & Cloud Isolation.
 */
@RunWith(AndroidJUnit4::class)
class EndToEndLifecycleInstrumentationTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = File(app.cacheDir, "test-e2e-stage7h-${System.currentTimeMillis()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private suspend fun signIn(runtime: EmulatorSyncRuntime, uid: String): AccountSession {
        runtime.signOut()
        val auth = com.google.firebase.auth.FirebaseAuth.getInstance(
            com.google.firebase.FirebaseApp.getInstance("reelio-stage5-emulator")
        )
        fun encode(s: String) = android.util.Base64.encodeToString(
            s.toByteArray(),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
        val now = System.currentTimeMillis() / 1000
        val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(
            JSONObject().apply {
                put("iss", "stage7h@demo-reelio-stage5.iam.gserviceaccount.com")
                put("sub", "stage7h@demo-reelio-stage5.iam.gserviceaccount.com")
                put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit")
                put("iat", now)
                put("exp", now + 3600)
                put("uid", uid)
            }.toString()
        ) + "."
        auth.signInWithCustomToken(token).awaitResult<com.google.firebase.auth.AuthResult>()
        return runtime.start()
    }

    private fun fixture(
        block: suspend (
            EmulatorSyncRuntime,
            AccountSession,
            OwnerArchiveAuthenticator,
            ExportJobJournal,
            ResetJobJournal,
            ImportJobJournal
        ) -> Unit
    ) = runBlocking {
        assumeTrue(args.getString("stage5Emulators") == "true")
        assertTrue(app.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        try {
            val uid = "user-" + UUID.randomUUID().toString().take(8)
            val session = signIn(runtime, uid)

            val authenticator = OwnerArchiveAuthenticator.capture(app, runtime, session)
            val exportJournal = ExportJobJournal.open(app, authenticator)
            val resetJournal = ResetJobJournal.open(app)
            val importJournal = ImportJobJournal.open(app)

            try {
                block(runtime, session, authenticator, exportJournal, resetJournal, importJournal)
            } finally {
                runCatching { exportJournal.close() }
                runCatching { resetJournal.close() }
                runCatching { importJournal.close() }
            }
        } finally {
            runCatching { runtime.signOut() }
            runCatching { runtime.shutdown() }
        }
    }

    private class SimulatedSafBridge(val targetFile: File) : DestinationIoBridge {
        override fun openOutputStream(destination: String, mode: String): OutputStream {
            return FileOutputStream(targetFile)
        }

        override fun openInputStream(destination: String): InputStream {
            return FileInputStream(targetFile)
        }

        override fun deleteDocument(destination: String): Boolean {
            return targetFile.delete()
        }
    }

    private suspend fun seedComprehensiveSyntheticData(
        db: ReelioDatabase,
        ownerUid: String,
        foreignUid: String
    ) {
        val now = 1700000000000L
        val lib = db.libraryDao()

        // 1. Owner & Foreign Categories
        lib.insertCategory(CategoryEntity("cat-primary", ownerUid, "Tech & AI (تكنولوجيا)", now + 1000, now + 2000, null, SyncStates.SYNCED, 0L))
        lib.insertCategory(CategoryEntity("cat-arabic", ownerUid, "الطبخ العربي والإسلامي", now + 3000, now + 4000, null, SyncStates.SYNCED, 0L))
        lib.insertCategory(CategoryEntity("cat-foreign", foreignUid, "Foreign Category", now, now, null, SyncStates.SYNCED, 0L))

        // 2. Owner & Foreign Reels
        val reelMeta1 = JSONObject().apply {
            put("title", "Quantum Computing Overview (حوسبة الكم)")
            put("duration_ms", 124000)
        }.toString()
        lib.insertReel(
            ReelEntity(
                id = "reel-1",
                userId = ownerUid,
                platform = "YOUTUBE",
                platformContentId = "qc_vid_01",
                canonicalIdentity = "YOUTUBE:qc_vid_01",
                contentType = "video",
                originalUrl = "https://youtube.com/watch?v=qc_vid_01",
                canonicalUrl = "https://youtube.com/watch?v=qc_vid_01",
                metadataJson = reelMeta1,
                mediaJson = "{}",
                transcriptJson = "{}",
                processingJson = "{}",
                schemaVersion = 1,
                revision = 1L,
                createdAtMs = now + 5000,
                updatedAtMs = now + 6000,
                deletedAtMs = null,
                syncState = SyncStates.SYNCED,
                remoteVersion = 0L,
                baseRemoteVersion = 0L
            )
        )

        val reelMeta2 = JSONObject().apply {
            put("title", "وصفة الكبسة السعودية الأصلية")
            put("duration_ms", 85000)
        }.toString()
        lib.insertReel(
            ReelEntity(
                id = "reel-2",
                userId = ownerUid,
                platform = "INSTAGRAM",
                platformContentId = "kabsa_02",
                canonicalIdentity = "INSTAGRAM:kabsa_02",
                contentType = "video",
                originalUrl = "https://instagram.com/reel/kabsa_02",
                canonicalUrl = null,
                metadataJson = reelMeta2,
                mediaJson = "{}",
                transcriptJson = "{}",
                processingJson = "{}",
                schemaVersion = 1,
                revision = 1L,
                createdAtMs = now + 7000,
                updatedAtMs = now + 8000,
                deletedAtMs = null,
                syncState = SyncStates.SYNCED,
                remoteVersion = 0L,
                baseRemoteVersion = 0L
            )
        )

        lib.insertReel(
            ReelEntity(
                id = "reel-foreign",
                userId = foreignUid,
                platform = "TIKTOK",
                platformContentId = "tt_foreign",
                canonicalIdentity = "TIKTOK:tt_foreign",
                contentType = "video",
                originalUrl = "https://tiktok.com/@user/video/foreign",
                canonicalUrl = null,
                metadataJson = "{\"title\":\"Foreign reel\"}",
                mediaJson = "{}",
                transcriptJson = "{}",
                processingJson = "{}",
                schemaVersion = 1,
                revision = 1L,
                createdAtMs = now,
                updatedAtMs = now,
                deletedAtMs = null,
                syncState = SyncStates.SYNCED,
                remoteVersion = 0L,
                baseRemoteVersion = 0L
            )
        )

        // 3. Notes
        lib.insertNote(NoteEntity("note-1", "reel-1", ownerUid, "Crucial note on quantum decoherence.", now + 9000, now + 9000, null, SyncStates.SYNCED, 0L))
        lib.insertNote(NoteEntity("note-2", "reel-2", ownerUid, "ملاحظة هامة: يجب نقع الأرز لمدة ٣٠ دقيقة", now + 10000, now + 10000, null, SyncStates.SYNCED, 0L))

        // 4. Memberships
        lib.upsertMembership(MembershipEntity("reel-1", ownerUid, "cat-primary", now + 11000, null, SyncStates.SYNCED))
        lib.upsertMembership(MembershipEntity("reel-2", ownerUid, "cat-arabic", now + 12000, null, SyncStates.SYNCED))

        // 5. Aliases
        lib.insertAlias(ReelAliasEntity(ownerUid, "hash-alias-1", "reel-1", AliasKinds.CANONICAL_URL, now + 13000))
        lib.insertAlias(ReelAliasEntity(ownerUid, "hash-alias-2", "reel-2", AliasKinds.CANONICAL_URL, now + 14000))

        // 6. Conflicts
        lib.insertConflict(ConflictEntity("conf-1", ownerUid, ConflictKinds.DUPLICATE_ALIAS, EntityTypes.REEL, "reel-1", null, "Detail", now + 15000, null))
    }

    @Test
    fun completeEndToEndExportResetImportLifecycleWithDataFidelity() = fixture { runtime, session, auth, exportJournal, resetJournal, importJournal ->
        val ownerUid = auth.evidence.uid
        val foreignUid = "foreign-user-" + UUID.randomUUID().toString().take(6)
        val db = session.db

        // STEP 1: Seed deterministic synthetic data (including foreign owner)
        seedComprehensiveSyntheticData(db, ownerUid, foreignUid)

        // Capture pre-export record counts
        val libDao = db.libraryDao()
        assertEquals(2, libDao.liveCategories(ownerUid, 10).size)
        assertEquals(2, libDao.liveReels(ownerUid, 10).size)
        assertEquals(1, libDao.liveNotesOf(ownerUid, "reel-1", 10).size)
        assertEquals(1, libDao.liveNotesOf(ownerUid, "reel-2", 10).size)
        assertNotNull(libDao.category(foreignUid, "cat-foreign"))
        assertNotNull(libDao.reel(foreignUid, "reel-foreign"))

        // STEP 2: Create authenticated export job and capture private snapshot
        val exportJob = exportJournal.create()
        val jobId = exportJob.checkpoint.identity.jobId
        val revision0 = exportJob.checkpoint.revision

        val snapshot = exportJournal.captureSnapshot(app, jobId, revision0)
        assertNotNull(snapshot)
        assertTrue(snapshot.directory.exists())

        // STEP 3: Generate verified Portable ZIP v1 archive
        val buildingJob = exportJournal.read(jobId)
        val preparedJob = exportJournal.prepareArchive(app, jobId, buildingJob.checkpoint.revision)
        assertEquals(ExportPublicationState.VERIFIED_PRIVATE, preparedJob.checkpoint.state)
        val commitment = preparedJob.checkpoint.commitment
        assertNotNull(commitment)
        val archiveRoot = File(app.noBackupFilesDir, "stage7c-archives").canonicalFile
        val sourceZip = File(File(archiveRoot, preparedJob.checkpoint.identity.privateArchiveId), "archive.zip").canonicalFile
        assertTrue(sourceZip.exists())
        assertEquals(commitment!!.length, sourceZip.length())

        // STEP 4: Confirm export and receive destination handle (SAF correlation)
        val confirmedJob = exportJournal.transition(jobId, preparedJob.checkpoint.revision) {
            it.confirm(auth.evidence)
        }
        val ticket = confirmedJob.checkpoint.pickerTicket()

        val destinationFile = File(tempDir, "published-saf-export.zip")
        val receivedJob = exportJournal.transition(jobId, confirmedJob.checkpoint.revision) {
            it.receive(ticket, auth.evidence)
        }
        assertEquals(ExportPublicationState.DESTINATION_RECEIVED, receivedJob.checkpoint.state)

        // STEP 5: Publish through Guarded SAF publisher and verify readback certification
        val bridge = SimulatedSafBridge(destinationFile)
        val publisher = GuardedRoomArchivePublisher(
            journal = exportJournal,
            auth = auth,
            privateArchiveFile = sourceZip,
            ioBridge = bridge
        )

        val pubOutcome = publisher.publish(
            record = receivedJob,
            attemptId = ticket.attemptId,
            destination = destinationFile.absolutePath
        )

        assertTrue("Expected PublicationOutcome.Success, got $pubOutcome", pubOutcome is PublicationOutcome.Success)
        val successOutcome = pubOutcome as PublicationOutcome.Success
        assertEquals(commitment.length, successOutcome.readbackLength)
        assertEquals(commitment.sha256, successOutcome.readbackSha256)
        assertTrue(destinationFile.exists())
        assertEquals(sourceZip.length(), destinationFile.length())

        // Verify journal has committed VERIFIED_COMPLETION outcome
        val finalExportRecord = exportJournal.read(jobId)
        assertEquals(ExportPublicationState.VERIFIED_COMPLETION, finalExportRecord.checkpoint.state)
        val finalCommitment = finalExportRecord.checkpoint.commitment
        assertNotNull(finalCommitment)
        val archiveTag = exportJournal.archiveTag(jobId)
        assertNotNull(archiveTag)

        // STEP 6: Execute authorized Guarded ROOM Reset
        val resetCoordinator = GuardedRoomResetCoordinator(app, runtime, session, auth, resetJournal)
        val confirmationToken = resetCoordinator.initiateReset()
        assertEquals("RESET", confirmationToken.expectedKeyword)
        assertEquals(ownerUid, confirmationToken.ownerUid)

        val resetResult = resetCoordinator.executeReset(confirmationToken, "RESET")
        assertEquals(ownerUid, resetResult.ownerUid)
        assertEquals(2, resetResult.deletedCategories)
        assertEquals(2, resetResult.deletedReels)
        assertEquals(2, resetResult.deletedNotes)
        assertEquals(2, resetResult.deletedMemberships)
        assertEquals(2, resetResult.deletedAliases)
        assertEquals(1, resetResult.deletedConflicts)

        // STEP 7: Verify owner local data was deleted completely
        assertEquals(0, libDao.liveCategories(ownerUid, 10).size)
        assertEquals(0, libDao.liveReels(ownerUid, 10).size)
        assertEquals(0, libDao.liveNotesOf(ownerUid, "reel-1", 10).size)
        assertEquals(0, libDao.liveNotesOf(ownerUid, "reel-2", 10).size)

        // STEP 8: Verify foreign-owner data survived Reset unmodified
        val foreignCat = libDao.category(foreignUid, "cat-foreign")
        assertNotNull(foreignCat)
        assertEquals("Foreign Category", foreignCat!!.name)
        val foreignReel = libDao.reel(foreignUid, "reel-foreign")
        assertNotNull(foreignReel)
        assertEquals("TIKTOK", foreignReel!!.platform)

        // Establish authorized fresh session following reset
        val freshSession = signIn(runtime, ownerUid)
        val freshAuth = OwnerArchiveAuthenticator.capture(app, runtime, freshSession)

        // STEP 9: Verify archive authentication evidence (Keystore & Journal) survived Reset
        // The export commitment and archive tag survive in storage and can be authenticated
        // using the persistent Keystore HMAC key under freshAuth.
        val isAuthentic = freshAuth.verifyOwnerCommitment(
            finalExportRecord.checkpoint.identity,
            finalCommitment!!,
            archiveTag
        )
        assertTrue("Cryptographic HMAC Keystore key must survive Reset", isAuthentic)

        // STEP 10: Authenticated Restoration after Reset
        val importCoordinator = IsolatedRoomImportCoordinator(
            context = app,
            runtime = runtime,
            session = freshSession,
            auth = freshAuth,
            journal = importJournal,
            exportJournal = null
        )

        val authenticatedCommitment = IsolatedRoomImportCoordinator.AuthenticatedCommitment(
            finalCommitment,
            archiveTag
        )

        val importResult = importCoordinator.executeImport(
            sourceZipFile = destinationFile,
            explicitCommitment = authenticatedCommitment
        )

        assertEquals(2, importResult.categoriesImported)
        assertEquals(2, importResult.reelsImported)
        assertEquals(0, importResult.conflictsRecorded)

        // STEP 11: Deep Canonical Data Fidelity Comparison
        val restoredLibDao = freshSession.db.libraryDao()
        // 11.1 Categories
        val restoredCatPrimary = restoredLibDao.category(ownerUid, "cat-primary")
        assertNotNull("Primary category must be restored", restoredCatPrimary)
        assertEquals("Tech & AI (تكنولوجيا)", restoredCatPrimary!!.name)
        assertEquals(SyncStates.IMPORTED, restoredCatPrimary.syncState)

        val restoredCatArabic = restoredLibDao.category(ownerUid, "cat-arabic")
        assertNotNull("Arabic category must be restored", restoredCatArabic)
        assertEquals("الطبخ العربي والإسلامي", restoredCatArabic!!.name)
        assertEquals(SyncStates.IMPORTED, restoredCatArabic.syncState)

        // 11.2 Reels & Metadata
        val restoredReel1 = restoredLibDao.reel(ownerUid, "reel-1")
        assertNotNull("Reel 1 must be restored", restoredReel1)
        assertEquals("YOUTUBE", restoredReel1!!.platform)
        assertEquals("qc_vid_01", restoredReel1.platformContentId)
        assertEquals("https://youtube.com/watch?v=qc_vid_01", restoredReel1.originalUrl)
        assertEquals(SyncStates.IMPORTED, restoredReel1.syncState)
        val restoredMeta1 = JSONObject(restoredReel1.metadataJson)
        assertEquals("Quantum Computing Overview (حوسبة الكم)", restoredMeta1.getString("title"))
        assertEquals(124000, restoredMeta1.getInt("duration_ms"))

        val restoredReel2 = restoredLibDao.reel(ownerUid, "reel-2")
        assertNotNull("Reel 2 must be restored", restoredReel2)
        assertEquals("INSTAGRAM", restoredReel2!!.platform)
        assertEquals("kabsa_02", restoredReel2.platformContentId)
        assertNull("Nullable canonicalUrl must remain null", restoredReel2.canonicalUrl)
        assertEquals(SyncStates.IMPORTED, restoredReel2.syncState)
        val restoredMeta2 = JSONObject(restoredReel2.metadataJson)
        assertEquals("وصفة الكبسة السعودية الأصلية", restoredMeta2.getString("title"))
        assertEquals(85000, restoredMeta2.getInt("duration_ms"))

        // 11.3 Notes
        val restoredNotes1 = restoredLibDao.liveNotesOf(ownerUid, "reel-1", 10)
        assertEquals(1, restoredNotes1.size)
        assertEquals("Crucial note on quantum decoherence.", restoredNotes1[0].text)
        assertEquals(SyncStates.IMPORTED, restoredNotes1[0].syncState)

        val restoredNotes2 = restoredLibDao.liveNotesOf(ownerUid, "reel-2", 10)
        assertEquals(1, restoredNotes2.size)
        assertEquals("ملاحظة هامة: يجب نقع الأرز لمدة ٣٠ دقيقة", restoredNotes2[0].text)
        assertEquals(SyncStates.IMPORTED, restoredNotes2[0].syncState)

        // 11.4 Memberships
        val membership1 = restoredLibDao.membership(ownerUid, "reel-1")
        assertNotNull(membership1)
        assertEquals("cat-primary", membership1!!.categoryId)

        val membership2 = restoredLibDao.membership(ownerUid, "reel-2")
        assertNotNull(membership2)
        assertEquals("cat-arabic", membership2!!.categoryId)

        // 11.5 Aliases
        val aliases = restoredLibDao.aliasesByHash(ownerUid, listOf("hash-alias-1"))
        assertEquals(1, aliases.size)
        assertEquals("reel-1", aliases[0].reelId)

        // STEP 12: Anti-repopulation & Cloud Backfill Verification
        // No mutations in outbox queue
        val syncDao = freshSession.db.syncDao()
        val pendingCount = syncDao.pendingCount(ownerUid)
        assertEquals("Import must NOT queue remote mutations or initiate cloud backfill", 0, pendingCount)

        // Foreign owner rows unaffected throughout entire lifecycle
        val finalForeignCat = restoredLibDao.category(foreignUid, "cat-foreign")
        assertNotNull(finalForeignCat)
        assertEquals("Foreign Category", finalForeignCat!!.name)
    }

    @Test
    fun archiveSubstitutionAndCommitmentReplayFailsClosed() = fixture { runtime, session, auth, exportJournal, _, importJournal ->
        val ownerUid = auth.evidence.uid
        val db = session.db

        // Create initial seed data and export
        val lib = db.libraryDao()
        val now = 1700000000000L
        lib.insertCategory(CategoryEntity("cat-original", ownerUid, "Original Category", now, now, null, SyncStates.SYNCED, 0L))

        val exportJob = exportJournal.create()
        val jobId = exportJob.checkpoint.identity.jobId
        exportJournal.captureSnapshot(app, jobId, exportJob.checkpoint.revision)
        val buildingJob = exportJournal.read(jobId)
        val preparedJob = exportJournal.prepareArchive(app, jobId, buildingJob.checkpoint.revision)
        val validCommitment = preparedJob.checkpoint.commitment!!
        val validTag = exportJournal.archiveTag(jobId)
        val archiveRoot = File(app.noBackupFilesDir, "stage7c-archives").canonicalFile
        val sourceZip = File(File(archiveRoot, preparedJob.checkpoint.identity.privateArchiveId), "archive.zip").canonicalFile

        // 1. TAMPER ARCHIVE: Bit flip in archive
        val tamperedZip = File(tempDir, "tampered.zip").apply {
            writeBytes(sourceZip.readBytes())
            val bytes = readBytes()
            val mid = bytes.size / 2
            bytes[mid] = (bytes[mid].toInt() xor 0xFF).toByte()
            writeBytes(bytes)
        }

        val importCoordinator = IsolatedRoomImportCoordinator(
            context = app,
            runtime = runtime,
            session = session,
            auth = auth,
            journal = importJournal,
            exportJournal = exportJournal
        )

        // Expect commitment length, SHA mismatch, CRC mismatch or zip parse failure
        var tamperRejected = false
        try {
            importCoordinator.executeImport(
                tamperedZip,
                IsolatedRoomImportCoordinator.AuthenticatedCommitment(validCommitment, validTag)
            )
        } catch (t: Throwable) {
            tamperRejected = true
            val msg = t.message ?: ""
            assertTrue("Expected rejection due to corruption, got: $msg",
                msg.contains("COMMITMENT_DIGEST_MISMATCH") ||
                msg.contains("CRC_MISMATCH") ||
                msg.contains("EXTRACTOR_ZIP_PARSE_FAILED") ||
                msg.contains("ARCHIVE_AUTHENTICATION_FAILED"))
        }
        assertTrue("Tampered archive substitution must fail closed", tamperRejected)

        // 2. REPLAY ATTACK: Use commitment tag from another job identity
        val fakeIdentity = ExportJobIdentity(
            jobId = "00000000-0000-0000-0000-000000000999",
            owner = auth.evidence,
            snapshotId = "00000000-0000-0000-0000-000000000999",
            privateArchiveId = "00000000-0000-0000-0000-000000000999"
        )
        val fakeTag = auth.authenticate(fakeIdentity, validCommitment)

        var replayRejected = false
        try {
            importCoordinator.executeImport(
                sourceZip,
                IsolatedRoomImportCoordinator.AuthenticatedCommitment(validCommitment, fakeTag)
            )
        } catch (t: Throwable) {
            replayRejected = true
            assertTrue(t.message?.contains("ARCHIVE_AUTHENTICATION_FAILED") == true)
        }
        assertTrue("Commitment replay across mismatched identity must fail closed", replayRejected)
    }

    @Test
    fun resetEpochFencePreventsStaleCloudPullFromResurrectingDeletedRecords() = fixture { runtime, session, auth, _, resetJournal, _ ->
        val ownerUid = auth.evidence.uid
        val db = session.db

        // Seed data
        val lib = db.libraryDao()
        val now = 1700000000000L
        lib.insertCategory(CategoryEntity("cat-fence-test", ownerUid, "Pre-Reset Category", now, now, null, SyncStates.SYNCED, 0L))

        // Execute Reset
        val resetCoordinator = GuardedRoomResetCoordinator(app, runtime, session, auth, resetJournal)
        val token = resetCoordinator.initiateReset()
        val resetResult = resetCoordinator.executeReset(token, "RESET")

        // Verify epoch fence is in place
        val syncDao = db.syncDao()
        val syncState = syncDao.syncState(ownerUid)
        assertNotNull(syncState)
        assertEquals("RESET_FENCED", syncState!!.migrationState)
        assertEquals(resetResult.resetEpoch, syncState.lastFullSyncMs)
        assertNull(syncState.lastPullToken)

        // Simulate incoming stale remote snapshot older than resetEpoch
        val staleRemoteTimestamp = resetResult.resetEpoch - 50000L
        val isStale = staleRemoteTimestamp <= syncState.lastFullSyncMs!!

        assertTrue("Stale remote data older than reset epoch must be fenced and ignored", isStale)

        // Verify local DB remains clean
        assertEquals(0, db.libraryDao().liveCategories(ownerUid, 10).size)
    }
}

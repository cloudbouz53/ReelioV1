package com.boz.reeliov1.data.local

import android.content.Context
import android.util.Base64
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.processing.*
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.sync.*
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID

/** Actual account Room databases, private filesystem, Keystore and Auth Emulator; no backend. */
class PrivateRoomSnapshotInstrumentationTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun id() = UUID.randomUUID().toString()
    private val completedRoot get() = File(context.noBackupFilesDir, "stage6-completed")
    private suspend fun rejected(code: String? = null, block: suspend () -> Unit) {
        var rejected = false
        try { block() } catch (failure: Exception) {
            rejected = true
            if (code != null) assertEquals(code, failure.message)
        }
        assertTrue("Expected fail-closed rejection", rejected)
    }
    private suspend fun fixture(block: suspend (EmulatorSyncRuntime, AccountSession, OwnerArchiveAuthenticator, ExportJobJournal) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        val session = runtime.start()
        val auth = OwnerArchiveAuthenticator.capture(context, runtime, session)
        val journal = ExportJobJournal.open(context, auth)
        try { block(runtime, session, auth, journal) }
        finally { journal.close(); runtime.signOut(); runtime.shutdown() }
    }
    private fun reel(uid: String, id: String) = ReelEntity(id, uid, "YOUTUBE", id, "YOUTUBE:$id", "video", "https://example.com/$id", null,
        "{\"title\":\"Private title\"}", "{\"video\":{\"source_url\":\"https://example.com/signed?secret=excluded\"}}",
        "{\"text\":\"Private transcript\",\"segments\":[]}", "{\"status\":\"completed\",\"version\":1}", 1, 4, 100, 200, null, "LOCAL_ONLY", 0, 0)
    private suspend fun seed(runtime: EmulatorSyncRuntime, s: AccountSession): String {
        val id = id()
        runtime.access(s) { s.db.libraryDao().insertReel(reel(s.uid, id)) }
        return id
    }
    /** Shared synthetic completion fixture for process-separated restart instrumentation. */
    internal suspend fun completed(runtime: EmulatorSyncRuntime, s: AccountSession): Pair<String, File> {
        val request = id(); val url = "https://example.com/$request"
        val store = CompletedReelStore(completedRoot)
        val owner = runtime.access(s) { RoomCompletionStore(s.db, s.uid, s.generation).begin(request, url) }
        store.bindOwner(owner)
        val acquired = File(context.cacheDir, "snapshot-acquired-$request").apply { mkdirs() }
        val now = Instant.parse("2026-11-01T00:00:00Z")
        val result = LanguageResult("Private explanation", "Private summary", listOf("Point"), title = "Title")
        val media = AcquiredMedia(
            """{"platform":"YOUTUBE","platform_content_id":"$request","canonical_identity":"YOUTUBE:$request","content_type":"video","original_url":"$url","canonical_url":"$url","aliases":[]}""",
            "{\"title\":\"Title\",\"duration_ms\":1000}",
            File(acquired, "video.mp4").apply { writeText("synthetic owner video") }, "video/mp4",
            File(acquired, "audio.m4a").apply { writeText("audio") }, "audio/mp4", null, null, acquired)
        val entry = store.save(request, url, media, LocalTranscript("Private transcript", "en", JSONArray(), now, now.plusSeconds(1)), BilingualResult(result, result, "synthetic"), now)
        media.close()
        runtime.access(s) {
            val completion = RoomCompletionStore(s.db, s.uid, s.generation)
            completion.stage(owner, entry.localCandidate())
            completion.commit(owner, id())
        }
        return request to entry.video
    }

    @Test fun portableZipRoundTripCommitsOnlyVerifiedPrivateAndDoesNotPublish(): Unit = runBlocking {
        fixture { runtime, s, auth, journal ->
            completed(runtime, s)
            val before = s.db.firebaseSyncDao().operations(s.uid)
            val job = journal.create()
            journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0)
            val result = journal.prepareArchive(context, job.checkpoint.identity.jobId, 2)
            assertEquals(ExportPublicationState.VERIFIED_PRIVATE, result.checkpoint.state)
            assertEquals(4L, result.checkpoint.revision)
            assertEquals(before, s.db.firebaseSyncDao().operations(s.uid))
            val archive = File(context.noBackupFilesDir, "stage7c-archives/${job.checkpoint.identity.privateArchiveId}/archive.zip")
            val commitment = result.checkpoint.commitment!!
            assertEquals(archive.length(), commitment.length)
            assertEquals(PortableRoomProjection.digest(archive.readBytes()), commitment.sha256)
            val journalFile = File(context.noBackupFilesDir, "stage7c-export-jobs/${PortableRoomProjection.digest(s.uid.toByteArray())}.db")
            val durable = android.database.sqlite.SQLiteDatabase.openDatabase(journalFile.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
            val tag = durable.use { db ->
                assertEquals(3, db.version)
                db.rawQuery("SELECT tag, manifestBytes, manifestSha256 FROM archives WHERE jobId=?", arrayOf(job.checkpoint.identity.jobId)).use {
                    assertTrue(it.moveToFirst())
                    val manifest = File(archive.parentFile, "manifest.json").readBytes()
                    assertEquals(manifest.size.toLong(), it.getLong(1))
                    assertEquals(PortableRoomProjection.digest(manifest), it.getString(2))
                    it.getString(0)
                }
            }
            assertTrue(auth.verifyOwnerCommitment(job.checkpoint.identity, commitment, tag))
            assertFalse(auth.verifyOwnerCommitment(job.checkpoint.identity, commitment, "0".repeat(64)))
            java.util.zip.ZipFile(archive).use { zip ->
                val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).readBytes().toString(Charsets.UTF_8))
                assertEquals(s.uid, manifest.getString("ownerUid"))
                assertEquals("reelio-room-portable", manifest.getString("format"))
                assertEquals(manifest.getJSONArray("entries").length() + 1, zip.size())
                assertFalse(manifest.has("sessionId"))
            }
            val firestore = com.google.firebase.firestore.FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
            for (kind in listOf("reels", "notes", "categories", "memberships"))
                assertTrue(firestore.collection("users/${s.uid}/$kind").get(com.google.firebase.firestore.Source.SERVER).awaitResult().isEmpty)
            rejected { journal.prepareArchive(context, job.checkpoint.identity.jobId, 2) }
            auth.authorize()
        }
    }

    @Test fun retainedPrivateEvidenceIsNotCleanedOrRetriedAcrossAccounts(): Unit = runBlocking {
        fixture { runtime, a, _, journal ->
            completed(runtime, a)
            val job = journal.create(); val id = job.checkpoint.identity.jobId
            journal.captureSnapshot(context, id, 0)
            rejected {
                journal.prepareArchive(context, id, 2) {
                    if (it == "ZIP_CLOSED") throw CancellationException("synthetic interruption")
                }
            }
            val root = File(context.noBackupFilesDir, "stage7c-archives/${job.checkpoint.identity.privateArchiveId}")
            fun evidence() = root.walkTopDown().filter { it.isFile }.associate {
                it.relativeTo(root).path to PortableRoomProjection.digest(it.readBytes())
            }
            val retained = evidence()
            assertTrue(retained.containsKey("archive.zip"))
            val b = signIn(runtime, "retention-B-${id()}")
            val bAuth = OwnerArchiveAuthenticator.capture(context, runtime, b)
            ExportJobJournal.open(context, bAuth).use {
                rejected { it.read(id) }
                rejected { it.prepareArchive(context, id, 2) }
            }
            assertEquals(retained, evidence())
            signIn(runtime, a.uid)
            val fresh = OwnerArchiveAuthenticator.capture(context, runtime, runtime.session.value!!)
            ExportJobJournal.open(context, fresh).use {
                val recovered = it.read(id)
                assertEquals(ExportPublicationState.ABORTED_PRIVATE, recovered.checkpoint.state)
                rejected { it.prepareArchive(context, id, recovered.checkpoint.revision) }
                assertEquals(recovered, it.read(id)) // No automatic retry or authority resurrection.
            }
            assertEquals(retained, evidence())
        }
    }

    @Test fun portableZipOwnerABACannotResurrectVerificationAuthority(): Unit = runBlocking {
        fixture { runtime, a, _, journal ->
            val reelId = seed(runtime, a)
            val job = journal.create(); val id = job.checkpoint.identity.jobId
            journal.captureSnapshot(context, id, 0)
            rejected {
                journal.prepareArchive(context, id, 2) {
                    if (it == "VERIFYING_ZIP") {
                        val b = signIn(runtime, "zip-B-${id()}")
                        assertNull(b.db.libraryDao().reel(b.uid, reelId))
                        signIn(runtime, a.uid)
                    }
                }
            }
            val fresh = OwnerArchiveAuthenticator.capture(context, runtime, runtime.session.value!!)
            ExportJobJournal.open(context, fresh).use {
                assertEquals(ExportPublicationState.ABORTED_PRIVATE, it.read(id).checkpoint.state)
                rejected { it.prepareArchive(context, id, it.read(id).checkpoint.revision) }
            }
        }
    }

    @Test fun portableZipUsesSealedSnapshotDespiteLaterRoomAndCompletionWrites(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            seed(runtime, s)
            val job = journal.create(); val id = job.checkpoint.identity.jobId
            journal.captureSnapshot(context, id, 0)
            journal.prepareArchive(context, id, 2) { if (it == "ZIP_CLOSED") { seed(runtime, s); completed(runtime, s) } }
            val archive = File(context.noBackupFilesDir, "stage7c-archives/${job.checkpoint.identity.privateArchiveId}/archive.zip")
            java.util.zip.ZipFile(archive).use {
                val data = JSONObject(it.getInputStream(it.getEntry("data.json")).readBytes().toString(Charsets.UTF_8))
                assertEquals(1, data.getJSONArray("reels").length())
                assertEquals(2, it.size())
            }
        }
    }

    @Test fun portableZipCorruptionBeforeIndependentVerificationAborts(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            seed(runtime, s)
            val job = journal.create(); val id = job.checkpoint.identity.jobId
            journal.captureSnapshot(context, id, 0)
            rejected {
                journal.prepareArchive(context, id, 2) { phase ->
                    if (phase == "ZIP_CLOSED") {
                        val archive = File(context.noBackupFilesDir, "stage7c-archives/${job.checkpoint.identity.privateArchiveId}/archive.zip")
                        java.io.RandomAccessFile(archive, "rw").use { it.setLength(31) }
                    }
                }
            }
            assertEquals(ExportPublicationState.ABORTED_PRIVATE, journal.read(id).checkpoint.state)
            assertNull(journal.read(id).checkpoint.commitment)
        }
    }

    @Test fun portableZipCancellationDuringConstructionCannotSeal(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            completed(runtime, s)
            val job = journal.create(); val id = job.checkpoint.identity.jobId
            journal.captureSnapshot(context, id, 0)
            val child = launch {
                val originalCoroutine = currentCoroutineContext()
                var chunks = 0
                journal.prepareArchive(context, id, 2) { if (it == "BUILDING_CHUNK" && ++chunks == 4) originalCoroutine.cancel() }
            }
            child.join(); assertTrue(child.isCancelled)
            assertEquals(ExportPublicationState.ABORTED_PRIVATE, journal.read(id).checkpoint.state)
        }
    }

    @Test fun portableZipOriginalSessionCannotSurviveSignOutDuringVerification(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            seed(runtime, s)
            val job = journal.create(); val id = job.checkpoint.identity.jobId
            journal.captureSnapshot(context, id, 0)
            rejected { journal.prepareArchive(context, id, 2) { if (it == "VERIFYING_ZIP") runtime.signOut() } }
            rejected { journal.read(id) }
        }
    }

    @Test fun capturesCommittedWalOwnerRelationshipsNotesAliasesAndProtectiveContext(): Unit = runBlocking {
        fixture { runtime, s, auth, journal ->
            val reelId = seed(runtime, s); val category = id(); val note = id()
            runtime.access(s) {
                val dao = s.db.libraryDao()
                val saved = dao.reel(s.uid, reelId)!!
                dao.updateReel(saved.copy(metadataJson = JSONObject(saved.metadataJson).put("_legacy", JSONObject()
                    .put("created_at", "2026-11-01T00:00:00.123456789Z").put("updated_at", "2026-11-01T00:01:00Z")
                    .put("revision", 3).put("platform_content_id_null", true).put("aliases", JSONArray(listOf("https://example.com/original-alias")))).toString()))
                dao.insertCategory(CategoryEntity(category, s.uid, "Category", 10, 20, null, "LOCAL_ONLY", 0))
                dao.insertNote(NoteEntity(note, reelId, s.uid, "Private note", 30, 40, null, "LOCAL_ONLY", 0))
                dao.upsertMembership(MembershipEntity(reelId, s.uid, category, 50, null, "LOCAL_ONLY"))
                dao.insertAlias(ReelAliasEntity(s.uid, "alias-hash", reelId, AliasKinds.KNOWN_ALIAS, 60))
                dao.putTombstone(TombstoneEntity(s.uid, EntityTypes.REEL, "deleted-reel", 9, 70))
                dao.insertReel(reel("foreign-owner", id()))
                s.db.openHelper.readableDatabase.query("PRAGMA journal_mode").use { assertTrue(it.moveToFirst()); assertEquals("wal", it.getString(0)) }
            }
            assertTrue("committed WAL must exist before capture", File(s.db.openHelper.writableDatabase.path + "-wal").length() > 0)
            val before = s.db.firebaseSyncDao().operations(s.uid)
            val job = journal.create()
            val snapshot = journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0)
            assertEquals(job.checkpoint.identity, snapshot.identity)
            assertEquals(ExportPublicationState.BUILDING, journal.read(snapshot.identity.jobId).checkpoint.state)
            assertNull(journal.read(snapshot.identity.jobId).checkpoint.commitment)
            val inspected = PrivateRoomSnapshotCapture.inspect(context, auth, journal, snapshot.identity.jobId)
            assertEquals(snapshot, inspected)
            val data = JSONObject(File(snapshot.directory, "data.json").readText())
            assertEquals(1, data.getJSONArray("reels").length())
            assertEquals(reelId, data.getJSONArray("reels").getJSONObject(0).getString("id"))
            assertEquals("Private transcript", data.getJSONArray("reels").getJSONObject(0).getJSONObject("transcript").getString("text"))
            val archivedReel = data.getJSONArray("reels").getJSONObject(0)
            assertTrue(archivedReel.isNull("platformContentId"))
            assertEquals("2026-11-01T00:00:00.123456789Z", archivedReel.getJSONObject("legacyContext").getString("created_at"))
            assertEquals("https://example.com/original-alias", archivedReel.getJSONObject("legacyContext").getJSONArray("aliases").getString(0))
            assertEquals("Private note", data.getJSONArray("notes").getJSONObject(0).getString("text"))
            assertEquals(category, data.getJSONArray("memberships").getJSONObject(0).getString("categoryId"))
            assertEquals(1, data.getJSONArray("aliases").length())
            assertEquals(1, data.getJSONArray("tombstones").length())
            assertFalse(data.toString().contains("signed?secret"))
            assertTrue(data.toString().contains("MISSING_LOCAL"))
            assertEquals(before, s.db.firebaseSyncDao().operations(s.uid))
            assertTrue(s.db.firebaseSyncDao().readDrafts(s.uid).isEmpty())
            val firestore = com.google.firebase.firestore.FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
            for (kind in listOf("reels", "notes", "categories", "memberships"))
                assertTrue(firestore.collection("users/${s.uid}/$kind").get(com.google.firebase.firestore.Source.SERVER).awaitResult().isEmpty)
            rejected { journal.captureSnapshot(context, snapshot.identity.jobId, 0) }
        }
    }

    @Test fun roomTransactionIsCoherentWhileASecondConnectionWaitsToCommit(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            val reel = seed(runtime, s)
            val other = Room.databaseBuilder(context, ReelioDatabase::class.java, s.db.openHelper.writableDatabase.path)
                .addMigrations(ReelioDatabase.MIGRATION_1_2, ReelioDatabase.MIGRATION_2_3, ReelioDatabase.MIGRATION_3_4).build()
            try {
                other.libraryDao().reel(s.uid, reel) // open before testing contention
                val attempted = CompletableDeferred<Unit>()
                lateinit var writer: Deferred<Unit>
                runtime.access(s) {
                    val before = PortableRoomProjection.read(s.db, s.uid)
                    writer = async(Dispatchers.IO) {
                        attempted.complete(Unit)
                        other.withTransaction {
                            val dao = other.libraryDao()
                            dao.updateReel(dao.reel(s.uid, reel)!!.copy(revision = 55))
                        }
                        Unit
                    }
                    attempted.await()
                    delay(100)
                    assertFalse(writer.isCompleted)
                    assertEquals(before, PortableRoomProjection.read(s.db, s.uid))
                }
                withTimeout(10000) { writer.await() }
                val job = journal.create()
                val snapshot = journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0)
                assertEquals(55L, JSONObject(File(snapshot.directory, "data.json").readText()).getJSONArray("reels").getJSONObject(0).getLong("revision"))
            } finally { other.close() }
        }
    }

    @Test fun metadataOnlyAndDeviceNoteBodiesHaveExplicitAvailability(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            val reel = id(); val note = id()
            runtime.access(s) {
                val dao = s.db.firebaseSyncDao()
                dao.base(FirebaseBase(s.uid, "reels", reel, 7, false, """{"title":"Metadata only","originalUrl":"https://example.com/public","platform":"youtube"}"""))
                dao.base(FirebaseBase(s.uid, "notes", note, 8, false, """{"reelId":"$reel"}"""))
                dao.localNote(FirebaseLocalNote(s.uid, note, reel, "Local-only note", "original-created", "original-updated"))
                dao.base(FirebaseBase(s.uid, "categories", "deleted-category", 9, true, "{}"))
            }
            val job = journal.create()
            val snapshot = journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0)
            val data = JSONObject(File(snapshot.directory, "data.json").readText())
            assertEquals(0, data.getJSONArray("reels").length())
            assertEquals("Local-only note", data.getJSONArray("localNotes").getJSONObject(0).getString("text"))
            assertTrue(data.toString().contains("MISSING_LOCAL"))
            assertEquals(1, data.getJSONArray("remoteDeletionContext").length())
        }
    }

    @Test fun crossOwnerParentReferenceFailsInsteadOfExportingForeignContent(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            val foreignReel = id()
            runtime.access(s) {
                s.db.libraryDao().insertReel(reel("foreign", foreignReel))
                s.db.libraryDao().insertNote(NoteEntity(id(), foreignReel, s.uid, "Should not export", 1, 2, null, "LOCAL_ONLY", 0))
            }
            val job = journal.create()
            rejected("SNAPSHOT_BROKEN_REEL_REFERENCE") { journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) }
        }
    }

    @Test fun concurrentCommittedRoomWriteAbortsInsteadOfMixingRevisions(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            val reel = seed(runtime, s); val job = journal.create()
            rejected("SNAPSHOT_ROOM_CHANGED") {
                journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) { phase ->
                    if (phase == "PROJECTED") withContext(Dispatchers.IO) {
                        runtime.access(s) { val dao = s.db.libraryDao(); dao.updateReel(dao.reel(s.uid, reel)!!.copy(revision = 5)) }
                    }
                }
            }
            assertEquals(ExportPublicationState.ABORTED_PRIVATE, journal.read(job.checkpoint.identity.jobId).checkpoint.state)
        }
    }

    @Test fun completionCommitAfterProjectionFailsClosed(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            val job = journal.create()
            rejected("SNAPSHOT_ROOM_CHANGED") { journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) { if (it == "PROJECTED") completed(runtime, s) } }
            assertEquals(ExportPublicationState.ABORTED_PRIVATE, journal.read(job.checkpoint.identity.jobId).checkpoint.state)
        }
    }

    @Test fun capturesAllowlistedCompletionVideoAndIndependentlyRejectsCorruption(): Unit = runBlocking {
        fixture { runtime, s, auth, journal ->
            val (reel, _) = completed(runtime, s)
            val job = journal.create()
            val snapshot = journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0)
            val manifest = JSONObject(File(snapshot.directory, "manifest.json").readText())
            assertEquals(1, manifest.getJSONArray("entries").length())
            assertEquals(reel, manifest.getJSONArray("entries").getJSONObject(0).getString("reelId"))
            assertEquals("synthetic owner video", File(snapshot.directory, "content-0").readText())
            PrivateRoomSnapshotCapture.inspect(context, auth, journal, snapshot.identity.jobId)
            File(snapshot.directory, "content-0").writeText("corrupted")
            rejected { PrivateRoomSnapshotCapture.inspect(context, auth, journal, snapshot.identity.jobId) }
        }
    }

    @Test fun fileMutationAfterCopyAndCompletionDisappearanceAbort(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            val (_, video) = completed(runtime, s)
            val job = journal.create()
            rejected("SNAPSHOT_SOURCE_CHANGED") { journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) { if (it == "FILE_COPIED") video.writeText("mutated source") } }
            assertEquals(ExportPublicationState.ABORTED_PRIVATE, journal.read(job.checkpoint.identity.jobId).checkpoint.state)
            val second = journal.create()
            // A partial retained completion directory is inconsistent, not permission to invent content.
            video.delete()
            rejected { journal.captureSnapshot(context, second.checkpoint.identity.jobId, 0) }
        }
    }

    @Test fun previouslyMissingThumbnailAppearingDuringCaptureAborts(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            val (_, video) = completed(runtime, s)
            val job = journal.create()
            rejected("SNAPSHOT_SOURCE_CHANGED") {
                journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) {
                    if (it == "VALIDATING") File(video.parentFile, "thumbnail").writeText("new thumbnail")
                }
            }
            assertEquals(ExportPublicationState.ABORTED_PRIVATE, journal.read(job.checkpoint.identity.jobId).checkpoint.state)
        }
    }

    @Test fun completelyCleanedCompletionIsExplicitMissingContent(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            val (request, _) = completed(runtime, s)
            CompletedReelStore(completedRoot).remove(request)
            val job = journal.create()
            val snapshot = journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0)
            val data = JSONObject(File(snapshot.directory, "data.json").readText())
            assertEquals("MISSING_LOCAL", data.getJSONArray("reels").getJSONObject(0).getJSONObject("media").getString("video"))
        }
    }

    @Test fun cancellationCleansContentAndNeverSeals(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            seed(runtime, s)
            val job = journal.create()
            val projected = CompletableDeferred<Unit>()
            val capture = async(Dispatchers.IO) {
                journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) {
                    if (it == "PROJECTED") { projected.complete(Unit); awaitCancellation() }
                }
            }
            withTimeout(10000) { projected.await() }
            capture.cancelAndJoin()
            assertTrue(capture.isCancelled)
            assertEquals(ExportPublicationState.ABORTED_PRIVATE, journal.read(job.checkpoint.identity.jobId).checkpoint.state)
            rejected { journal.snapshotEvidence(job.checkpoint.identity.jobId) }
        }
    }

    @Test fun oversizedContentAndForeignCompletionOwnerAreRejected(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            val (request, video) = completed(runtime, s)
            java.io.RandomAccessFile(video, "rw").use { it.setLength(256L * 1024 * 1024 + 1) }
            var job = journal.create()
            rejected("SNAPSHOT_CONTENT_LIMIT") { journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) }
            video.writeText("synthetic owner video")
            val marker = File(File(completedRoot, ".owners"), request)
            val foreign = JSONObject(marker.readText()).put("uid", "other-owner")
            marker.writeText(foreign.toString())
            job = journal.create()
            rejected("SNAPSHOT_COMPLETION_OWNER") { journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) }
        }
    }

    private suspend fun signIn(runtime: EmulatorSyncRuntime, uid: String): AccountSession {
        runtime.signOut()
        fun encode(value: String) = Base64.encodeToString(value.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val now = System.currentTimeMillis() / 1000
        val payload = JSONObject().put("iss", "stage7c@demo-reelio-stage5.iam.gserviceaccount.com").put("sub", "stage7c@demo-reelio-stage5.iam.gserviceaccount.com")
            .put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit").put("iat", now).put("exp", now + 3600).put("uid", uid)
        val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(payload.toString()) + "."
        FirebaseAuth.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator")).signInWithCustomToken(token).awaitResult()
        return runtime.start()
    }

    @Test fun ownerABASameUidReplacementAndRevisionAreFenced(): Unit = runBlocking {
        fixture { runtime, a, original, journal ->
            seed(runtime, a)
            val job = journal.create(); val uid = a.uid
            signIn(runtime, "snapshot-B-${id()}")
            rejected { journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) }
            val again = signIn(runtime, uid)
            assertNotEquals(a.generation, again.generation)
            rejected { journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) }
            val fresh = OwnerArchiveAuthenticator.capture(context, runtime, again)
            ExportJobJournal.open(context, fresh).use { recovered ->
                assertEquals(ExportPublicationState.ABORTED_PRIVATE, recovered.read(job.checkpoint.identity.jobId).checkpoint.state)
                rejected { PrivateRoomSnapshotCapture.inspect(context, original, recovered, job.checkpoint.identity.jobId) }
                val next = recovered.create()
                again.db.firebaseSyncDao().session(FirebaseSessionRow(uid, id(), true))
                rejected { recovered.captureSnapshot(context, next.checkpoint.identity.jobId, 0) }
            }
        }
    }

    @Test fun signOutDuringFileCaptureDoesNotBlockAndCannotSeal(): Unit = runBlocking {
        fixture { runtime, s, _, journal ->
            completed(runtime, s)
            val job = journal.create()
            var copied = false
            rejected {
                journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0) {
                    if (it == "FILE_COPIED") { copied = true; withTimeout(5000) { runtime.signOut() } }
                }
            }
            assertTrue(copied)
            assertNull(runtime.session.value)
            val renewed = signIn(runtime, s.uid)
            val fresh = OwnerArchiveAuthenticator.capture(context, runtime, renewed)
            ExportJobJournal.open(context, fresh).use { recovered ->
                assertEquals(ExportPublicationState.ABORTED_PRIVATE, recovered.read(job.checkpoint.identity.jobId).checkpoint.state)
                rejected { recovered.snapshotEvidence(job.checkpoint.identity.jobId) }
            }
        }
    }

    @Test fun corruptManifestAndIncompleteStagingAreNeverAccepted(): Unit = runBlocking {
        fixture { runtime, s, auth, journal ->
            seed(runtime, s)
            val job = journal.create()
            val snapshot = journal.captureSnapshot(context, job.checkpoint.identity.jobId, 0)
            File(snapshot.directory, "data.json").appendText("corrupt")
            rejected { PrivateRoomSnapshotCapture.inspect(context, auth, journal, snapshot.identity.jobId) }
            File(snapshot.directory, "manifest.json").writeText("{}")
            rejected { PrivateRoomSnapshotCapture.inspect(context, auth, journal, snapshot.identity.jobId) }
        }
    }
}

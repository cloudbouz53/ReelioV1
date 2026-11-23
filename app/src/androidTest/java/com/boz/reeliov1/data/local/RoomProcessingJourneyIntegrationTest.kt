package com.boz.reeliov1.data.local

import com.boz.reeliov1.data.FakeCredentialOwner
import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.InMemoryCredentialStore
import com.boz.reeliov1.data.home.HomeProcessingStage
import com.boz.reeliov1.data.home.HomeViewModel
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.data.processing.*
import com.boz.reeliov1.data.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID

/** Real provider/Home/Library/Room + emulator identity. Only processing/R2 persistence is mocked. */
class RoomProcessingJourneyIntegrationTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private fun <T> DataResult<T>.ok() = (this as DataResult.Success).value
    private suspend fun fixture(block: suspend (EmulatorSyncRuntime, AccountSession, FirebaseLibraryRouter, CompletedReelStore, RoomCompletionHandoff) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        LibraryRepositoryProvider.deactivateRoom()
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        val s = runtime.start()
        val r = LibraryRepositoryProvider.create(app) as FirebaseLibraryRouter
        val root = File(app.noBackupFilesDir, "stage6-test-${UUID.randomUUID()}")
        try { block(runtime, s, r, CompletedReelStore(root), RoomCompletionHandoff { activeSyncRuntime() }) }
        finally { LibraryRepositoryProvider.deactivateRoom(); root.deleteRecursively() } // synthetic staging only
    }
    private suspend fun stage(store: CompletedReelStore, bridge: RoomCompletionHandoff, request: String, url: String): Pair<CompletionOwner, CompletedReel> {
        val owner = bridge.begin(request, url).ok()
        store.bindOwner(owner)
        val directory = File(app.cacheDir, "stage6-acquired-${UUID.randomUUID()}").apply { mkdirs() }
        val now = Instant.parse("2026-11-01T00:00:00Z")
        val result = LanguageResult("Private explanation شرح", "Private summary ملخص", listOf("Private point"), title = "Private AI title")
        val media = AcquiredMedia(
            """{"platform":"YOUTUBE","platform_content_id":"owned","canonical_identity":"YOUTUBE:owned","content_type":"video","original_url":"$url","canonical_url":"$url","aliases":[]}""",
            """{"title":"Source title","duration_ms":1000}""",
            File(directory, "video.mp4").apply { writeText("synthetic video") }, "video/mp4",
            File(directory, "audio.m4a").apply { writeText("synthetic audio") }, "audio/mp4", null, null, directory,
        )
        val entry = store.save(request, url, media, LocalTranscript("Private transcript", "en", JSONArray(), now, now.plusSeconds(1)),
            BilingualResult(result.copy(title = "عنوان عربي خاص"), result, "synthetic-model"), now)
        media.close()
        return owner to entry
    }
    private fun processing(store: CompletedReelStore, bridge: CompletionHandoff) = RemoteProcessingRepository(
        completed = store, completionHandoff = bridge, completionSink = RoomCompletionSink(bridge),
        acquisition = MediaAcquisition { _, _ -> error("Completed AI must not rerun") }, log = {},
    )

    @Test fun roomProcessingJourneyCommitsObservesReopensAndNeverPublishesPrivateContent(): Unit = runBlocking { fixture { runtime, s, r, store, bridge ->
        run {
            val request = UUID.randomUUID().toString()
            val url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
            val (owner, _) = stage(store, bridge, request, url)
            val processing = processing(store, bridge)
            val models = ViewModelStore()
            lateinit var home: HomeViewModel
            lateinit var library: LibraryViewModel
            withContext(Dispatchers.Main) {
                library = LibraryViewModel(r); models.put("library", library); library.openLibrary(); library.openCategory(UNFILED)
                home = HomeViewModel(app, SavedStateHandle(mapOf("home_request_id" to request, "home_input_url" to url)),
                    InMemoryCredentialStore(FakeCredentialOwner("test-uid")).apply { setOpenRouterApiKey("synthetic-key", "test-uid") },
                    object : ProcessingRepository by processing { override suspend fun syncPending() {} }, r)
                models.put("home", home)
                home.setUrl(url)
                assertTrue("synthetic source must satisfy the real input validator", home.validateUrl())
                home.startProcessing()
            }
            try {
                val done = withTimeout(10_000) { home.uiState.first { it.stage == HomeProcessingStage.COMPLETED || it.stage == HomeProcessingStage.FAILED } }
                assertEquals(done.toString(), HomeProcessingStage.COMPLETED, done.stage)
                assertEquals(request, done.completedReel!!.id)
                withTimeout(5_000) { library.uiState.first { it.categoryReels.any { card -> card.id == request } } }
                assertEquals("Private transcript", r.loadReel(request).ok().transcript!!.text)
                val card = r.searchLibrary("").ok().single()
                assertEquals("عنوان عربي خاص", card.displayTitle(com.boz.reeliov1.data.AppLanguage.ARABIC))
                assertEquals("Private AI title", card.displayTitle(com.boz.reeliov1.data.AppLanguage.ENGLISH))
                assertNull(store.find(request))
                assertEquals("COMMITTED", s.db.completionDao().find(s.uid, request)!!.state)
                assertEquals(0, s.db.firebaseSyncDao().pendingCount(s.uid))
                assertTrue(s.db.firebaseSyncDao().readBases(s.uid).isEmpty())
                assertTrue(s.db.firebaseSyncDao().readDrafts(s.uid).isEmpty())
                assertEquals(DataFailure.MEDIA_UNAVAILABLE, (r.resolveMedia(request, MediaKind.VIDEO) as DataResult.Failure).reason)
                assertEquals(request, processing.submitProcessing(url, request).ok().reelId)
                val category = UUID.randomUUID().toString()
                r.createCategory(category, "User category").ok()
                r.setCategory(request, category).ok()
                val note = UUID.randomUUID().toString()
                r.saveNote(request, note, "Private note body").ok()
                assertEquals(category, r.loadMembership(request).ok())
                assertEquals("Private note body", r.loadReel(request).ok().notes.single().text)
                assertTrue(s.db.firebaseSyncDao().operations(s.uid).all { it.kind == "categories" })
                runtime.run(s)
                assertNull(s.db.firebaseSyncDao().base(s.uid, "reels", request))
                // A completion made under an admitted owner is opted in, so its note body may publish; the
                // private source URL and transcript still must not. IMPORTED/LOCAL_ONLY rows keep the
                // stricter exclusion asserted by the projection/import suites.
                assertTrue(s.db.firebaseSyncDao().operations(s.uid).none { it.envelope.contains("watch?v=") })
                LibraryRepositoryProvider.deactivateRoom()
                val reopenedRuntime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
                val resumed = reopenedRuntime.start()
                val reopened = LibraryRepositoryProvider.create(app)
                assertEquals(s.uid, resumed.uid)
                assertEquals("Private transcript", reopened.loadReel(request).ok().transcript!!.text)
                assertEquals(owner, bridge.begin(request, url).ok())
            } finally { withContext(Dispatchers.Main) { models.clear() } }
        }
    } }

    @Test fun backgroundLocalCommitFailureRetainsTheExactCandidate(): Unit = runBlocking { fixture { runtime, s, r, store, bridge ->
        run {
            val request = UUID.randomUUID().toString(); val url = "https://example.com/owned"
            val (owner, _) = stage(store, bridge, request, url)
            val failure = object : CompletionHandoff by bridge {
                override suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob): DataResult<ProcessingJob> =
                    DataResult.Failure(DataFailure.PERSISTENCE, true)
            }
            processing(store, failure).syncPending()
            assertNotNull(store.find(request))
            val staged = s.db.completionDao().find(s.uid, request)!!
            assertEquals("STAGED", staged.state)
            processing(store, failure).syncPending()
            assertEquals(staged, s.db.completionDao().find(s.uid, request))
            assertNotNull(store.find(request))
            LibraryRepositoryProvider.deactivateRoom()
            val resumedRuntime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
            val resumed = resumedRuntime.start()
            assertEquals(owner.uid, resumed.uid)
            processing(store, bridge).syncPending()
            assertNull(store.find(request))
            assertEquals(staged.candidateHash, resumed.db.completionDao().find(resumed.uid, request)!!.candidateHash)
            val reopened = LibraryRepositoryProvider.create(app)
            assertEquals("Private transcript", reopened.loadReel(request).ok().transcript!!.text)
            assertEquals(1, resumed.db.libraryDao().liveReelCount(resumed.uid))
            assertEquals(0, resumed.db.firebaseSyncDao().pendingCount(resumed.uid))
        }
    } }

    @Test fun crashAfterRoomCommitBeforeCleanupReplaysWithoutAnotherCommit(): Unit = runBlocking { fixture { runtime, s, _, store, bridge ->
        run {
            val request = UUID.randomUUID().toString(); val url = "https://example.com/owned"
            stage(store, bridge, request, url)
            val crash = object : CompletionHandoff by bridge {
                override suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob): DataResult<ProcessingJob> {
                    val result = bridge.commit(owner, entry, acknowledgement)
                    assertTrue(result is DataResult.Success)
                    throw CancellationException("synthetic post-commit process-loss boundary")
                }
            }
            assertTrue(runCatching { processing(store, crash).syncPending() }.exceptionOrNull() is CancellationException)
            assertNotNull(store.find(request))
            assertEquals("COMMITTED", s.db.completionDao().find(s.uid, request)!!.state)
            LibraryRepositoryProvider.deactivateRoom()
            val restarted = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
            val session = restarted.start()
            processing(store, bridge).syncPending()
            assertNull(store.find(request))
            assertEquals(1, session.db.libraryDao().liveReelCount(session.uid))
            assertEquals("Private transcript", LibraryRepositoryProvider.create(app).loadReel(request).ok().transcript!!.text)
        }
    } }

    @Test fun switchingAccountsDuringTheCommitCannotRedirectTheCompletion(): Unit = runBlocking { fixture { runtime, s, r, store, bridge ->
        run {
            val received = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val request = UUID.randomUUID().toString(); val url = "https://example.com/owned"
            val (owner, _) = stage(store, bridge, request, url)
            val held = object : CompletionHandoff by bridge {
                override suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob): DataResult<ProcessingJob> {
                    received.complete(Unit)
                    release.await()
                    return bridge.commit(owner, entry, acknowledgement)
                }
            }
            val path = requireNotNull(s.db.openHelper.databaseName)
            val pending = async(Dispatchers.Default) { processing(store, held).syncPending() }
            try {
                withTimeout(5_000) { received.await() }
                runtime.signOut()
                val other = runtime.start()
                assertNotEquals(owner.uid, other.uid)
                release.complete(Unit)
                pending.await()
                assertNotNull(store.find(request))
                assertNull(other.db.libraryDao().reel(other.uid, request))
                assertNull(other.db.completionDao().find(other.uid, request))
                assertTrue(r.searchLibrary("").ok().isEmpty())
                val retained = androidx.room.Room.databaseBuilder(app, ReelioDatabase::class.java, path).build()
                try {
                    assertEquals("STAGED", retained.completionDao().find(owner.uid, request)!!.state)
                    assertNull(retained.libraryDao().reel(owner.uid, request))
                } finally { retained.close() }
            } finally { release.complete(Unit); pending.cancelAndJoin() }
        }
    } }

    @Test fun credentialLossBlocksPendingCompletionWithoutManufacturingAnOwner(): Unit = runBlocking { fixture { runtime, s, _, store, bridge ->
        val request = UUID.randomUUID().toString(); val url = "https://example.com/owned"
        val (owner, entry) = stage(store, bridge, request, url)
        bridge.stage(owner, entry).ok()
        com.google.firebase.auth.FirebaseAuth.getInstance(com.google.firebase.FirebaseApp.getInstance("reelio-stage5-emulator")).signOut()
        assertFalse(bridge.authorize(owner))
        assertTrue(bridge.commit(owner, entry, ProcessingJob(request, UUID.randomUUID().toString(),
            ReelProcessing(ProcessingStatus.COMPLETED))) is DataResult.Failure)
        assertTrue(runCatching { runtime.start() }.isFailure)
        assertEquals(SessionStatus.RecoveryRequired(s.uid), runtime.status.value)
        assertNull(runtime.session.value)
        assertNotNull(store.find(request))
        assertEquals(owner, store.readOwner(request))
    } }

    @Test fun backgroundPendingSyncCommitsOnlyForOriginalVerifiedOwner(): Unit = runBlocking { fixture { runtime, s, r, store, bridge ->
        run {
            val request = UUID.randomUUID().toString(); val url = "https://example.com/owned"
            val (owner, _) = stage(store, bridge, request, url)
            runtime.signOut()
            val other = runtime.start()
            assertNotEquals(s.uid, other.uid)
            val repo = processing(store, bridge)
            repo.syncPending()
            assertNotNull(store.find(request))
            assertFalse(bridge.authorize(owner))
            assertNull(other.db.libraryDao().reel(other.uid, request))
            assertTrue(r.searchLibrary("").ok().isEmpty())
        }
    } }
}

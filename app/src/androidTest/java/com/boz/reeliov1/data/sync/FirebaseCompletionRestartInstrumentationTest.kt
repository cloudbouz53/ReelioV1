package com.boz.reeliov1.data.sync

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.data.local.*
import com.boz.reeliov1.data.processing.RoomCompletionSink
import com.boz.reeliov1.data.processing.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID

/** Opt-in, three real process-separated phases. Never runs against production or real app records. */
class FirebaseCompletionRestartInstrumentationTest {
    private fun <T> DataResult<T>.ok(): T {
        // A three-phase test that fails on a bare ClassCastException tells the next reader nothing about
        // which phase broke or why; the failure it actually got is the whole diagnostic.
        require(this is DataResult.Success) { "unexpected failure in this phase: $this" }
        return value
    }
    @Test fun completionSurvivesBackendAckRoomCommitAndCleanupProcessBoundaries(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("stage5Emulators") == "true")
        val phase = requireNotNull(args.getString("stage6RestartPhase"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val marker = File(app.noBackupFilesDir, "stage6-restart-evidence.json")
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        if (phase == "stage") runtime.signOut()
        val session = runtime.start()
        val bridge = RoomCompletionHandoff { activeSyncRuntime() }
        val store = CompletedReelStore(File(app.noBackupFilesDir, "stage6-restart-staging"))
        val proof: JSONObject
        if (phase == "stage") {
            val request = UUID.randomUUID().toString(); val url = "https://example.com/restart-$request"
            val owner = bridge.begin(request, url).ok()
            store.bindOwner(owner)
            val directory = File(app.cacheDir, "stage6-media-$request").apply { mkdirs() }
            val media = AcquiredMedia("""{"platform":"YOUTUBE","platform_content_id":"$request","canonical_identity":"YOUTUBE:$request","original_url":"$url","canonical_url":"$url","aliases":[]}""",
                """{"title":"Local-only AI title"}""", File(directory, "video.mp4").apply { writeText("synthetic") }, "video/mp4",
                File(directory, "audio.m4a").apply { writeText("synthetic") }, "audio/mp4", null, null, directory)
            val now = Instant.now().minusSeconds(1)
            val language = LanguageResult("Private explanation", "Private summary", listOf("Private point"), title = "Local-only AI title")
            val entry = store.save(request, url, media, LocalTranscript("Retained restart transcript", "en", JSONArray(), now, now),
                BilingualResult(language, language, "synthetic"), now)
            media.close()
            bridge.stage(owner, entry).ok()
            proof = JSONObject().put("uid", session.uid).put("request", request).put("url", url)
                .put("candidateHash", session.db.completionDao().find(session.uid, request)!!.candidateHash)
                .put("originGeneration", owner.generation)
        } else proof = JSONObject(marker.readText())
        assertEquals(proof.getString("uid"), session.uid)
        val request = proof.getString("request")
        val owner = requireNotNull(store.readOwner(request))
        assertEquals(proof.getString("originGeneration"), owner.generation)
        assertEquals(proof.getString("candidateHash"), session.db.completionDao().find(session.uid, request)!!.candidateHash)
        run {
            val handoff = when (phase) {
                "stage" -> object : CompletionHandoff by bridge {
                    override suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob): DataResult<ProcessingJob> =
                        DataResult.Failure(DataFailure.PERSISTENCE, true)
                }
                "commit" -> object : CompletionHandoff by bridge {
                    override suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob): DataResult<ProcessingJob> {
                        bridge.commit(owner, entry, acknowledgement).ok()
                        throw CancellationException("synthetic boundary after durable Room commit")
                    }
                }
                "cleanup" -> bridge
                else -> error("UNKNOWN_PHASE")
            }
            val processing = RemoteProcessingRepository(
                completed = store, completionHandoff = handoff, completionSink = RoomCompletionSink(handoff),
                acquisition = MediaAcquisition { _, _ -> error("MUST_NOT_RERUN_AI") }, log = {},
            )
            if (phase == "commit") assertTrue(runCatching { processing.syncPending() }.exceptionOrNull() is CancellationException)
            else withTimeout(10_000) { processing.syncPending() }
            val row = session.db.completionDao().find(session.uid, request)!!
            if (phase == "stage") {
                assertEquals("STAGED", row.state); assertNotNull(store.find(request)); assertNull(session.db.libraryDao().reel(session.uid, request))
                java.io.FileOutputStream(marker).use { it.write(proof.toString().toByteArray()); it.fd.sync() }
                delay(2_000) // Normal-restart fixture only, not a production credential-persistence guarantee.
            } else {
                assertEquals("COMMITTED", row.state)
                assertEquals(1, session.db.libraryDao().liveReelCount(session.uid))
                assertEquals("Retained restart transcript", LibraryRepositoryProvider.create(app).loadReel(request).ok().transcript!!.text)
                if (phase == "commit") assertNotNull(store.find(request)) else assertNull(store.find(request))
            }
            assertEquals(0, session.db.firebaseSyncDao().pendingCount(session.uid))
            assertTrue(session.db.firebaseSyncDao().readDrafts(session.uid).isEmpty())
        }
        runtime.shutdown()
    }

    /**
     * The fourth durability boundary, and the one the three-phase fixture above cannot reach: sign-out.
     *
     * Three separate claims, deliberately not collapsed into one:
     *
     *  1. sign-out invalidates the session immediately, so a pending completion can no longer be committed;
     *  2. it does not destroy the bytes: the previous account's database is still on disk afterwards;
     *  3. re-login mints a *new* principal, and a new principal can never authorize a previous owner's
     *     attempt — which is the fence doing its job, not a rejection of a valid commit.
     */
    @Test
    fun signOutInvalidatesTheSessionButNotTheBytesAndReloginMintsANewPrincipal(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("stage5Emulators") == "true")
        assumeTrue(
            "explicit opt-in; run with -e stage6LogoutPhase true",
            args.getString("stage6LogoutPhase") == "true"
        )
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        try {
            val session = runtime.start()
            val bridge = RoomCompletionHandoff { activeSyncRuntime() }
            val request = UUID.randomUUID().toString()
            val owner = bridge.begin(request, "https://example.com/logout-$request").ok()
            assertTrue("a live session must authorize its own attempt", bridge.authorize(owner))
            val before = accountDatabases(app).size

            runtime.signOut()
            assertNull("sign-out must publish no session", runtime.session.value)
            assertFalse("a fenced session must not authorize a pending attempt", bridge.authorize(owner))

            val relogin = runtime.start()
            assertNotEquals(
                "re-login must mint a new principal, not resurrect the old one",
                session.uid, relogin.uid
            )
            assertFalse("a new principal must not authorize a previous owner's attempt", bridge.authorize(owner))
            assertNull(
                "the new principal must not inherit the previous attempt",
                relogin.db.completionDao().find(relogin.uid, request)
            )
            // The fence is about the session. The library is not collateral damage.
            val after = accountDatabases(app)
            assertTrue(
                "sign-out closed the account database, it must not have deleted it: ${after.map { it.name }}",
                after.size > before
            )
            android.util.Log.i("Stage6Restart", "LOGOUT uid=${session.uid} relogin=${relogin.uid} databases=${after.size} fenced=true")
        } finally { runtime.signOut(); runtime.shutdown() }
    }

    private fun accountDatabases(app: Application): List<File> =
        File(app.noBackupFilesDir, "firebase-stage5").listFiles()?.filter { it.name.endsWith(".db") }.orEmpty()
}

package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.FakeCredentialOwner
import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.BuildConfig
import com.boz.reeliov1.data.CredentialStore
import com.boz.reeliov1.data.EncryptedCredentialStore
import com.boz.reeliov1.data.auth.FirebaseAccount
import com.boz.reeliov1.data.auth.FirebaseIdentity
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.processing.ProcessingCompletionRouting
import com.boz.reeliov1.data.processing.ProcessingJob
import com.boz.reeliov1.data.processing.RemoteProcessingRepository
import com.boz.reeliov1.data.processing.SubmitPhase
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import com.boz.reeliov1.data.startup.CloudStartupState
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase G — real OpenRouter processing against staging.
 *
 * Opt-in, and only meaningful on the isolated staging artifact:
 *
 * ```
 * ./gradlew :app:connectedDebugAndroidTest -PREELIO_ISOLATED_VALIDATION=true \
 *     -Pandroid.testInstrumentationRunnerArguments.class=com.boz.reeliov1.data.sync.PhaseGStagingAcceptanceTest \
 *     -Pandroid.testInstrumentationRunnerArguments.phaseGStaging=true
 * ```
 *
 * Nothing here is mocked for the acceptance itself: the video is fetched from the real platform, the two
 * OpenRouter calls are the shipped [com.boz.reeliov1.data.processing.OpenRouterTranscriber] and
 * [com.boz.reeliov1.data.processing.OpenRouterGenerator] over the real network with the credential the
 * Settings screen stores, Room is the shipped per-account database, and the sync legs are the same
 * `MediaSync` / `KnowledgeRuntime` instances `AndroidCloudStartup` builds for the foreground loop.
 *
 * The one production leg this cannot reach is the LEGACY FastAPI acknowledgement inside
 * `RemoteProcessingRepository.sync()`: no staging backend exists, so the sync returns CONFIGURATION and
 * the paid result stays durable in `CompletedReelStore`. [reelIsProcessedEndToEnd] proves exactly that and
 * then drives the documented ROOM continuation (fenced commit + media adoption + cloud cycles) that
 * `submitOwned` would have performed had the backend answered. That gap is reported, not papered over.
 */
@RunWith(AndroidJUnit4::class)
class PhaseGStagingAcceptanceTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private val arguments
        get() = InstrumentationRegistry.getArguments()

    private val credential: CredentialStore
        get() = EncryptedCredentialStore(context, FakeCredentialOwner("test-uid"))

    private val marker: File
        get() = File(context.filesDir, "phase-g/last-run.json")

    @Before
    fun onlyTheIsolatedStagingArtifactMayRunThis() {
        assumeTrue(
            "Phase G acceptance requires -e phaseGStaging true",
            arguments.getString("phaseGStaging") == "true",
        )
        assertTrue(
            "the isolated staging flag must be set: -PREELIO_ISOLATED_VALIDATION=true",
            BuildConfig.REELIO_STAGING_ISOLATED,
        )
        assertEquals("this run may only touch reelio-staging", "reelio-staging", BuildConfig.FIREBASE_PROJECT_ID)
        assertTrue(
            "the Worker must be the staging Worker, was '${BuildConfig.REELIO_WORKER_URL}'",
            BuildConfig.REELIO_WORKER_URL.contains("reelio-r2-staging"),
        )
        assertEquals("com.boz.reeliov1.validation", context.packageName)
    }

    /** Every claim is printed as well as asserted, so the run log is evidence and not only a verdict. */
    private fun evidence(vararg parts: Any?) {
        val line = parts.joinToString(" | ")
        Log.i(TAG, line)
        println("$TAG: $line")
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Credential-independent preparation: the two models must be live, and the key must exist.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun preflightVerifiesBothModelsAreLiveAndTheCredentialIsPresent() {
        val client = OkHttpClient()
        val stt = catalogue(client, "$OPENROUTER_API/models?output_modalities=transcription")
        val scribe = stt.firstOrNull { it.optString("id") == TRANSCRIPTION_MODEL }
        assertNotNull(
            "OpenRouter no longer offers $TRANSCRIPTION_MODEL; the configured model must not be substituted silently",
            scribe,
        )
        evidence(
            "MODEL", "stage=transcription", "id=${scribe!!.optString("id")}",
            "name=${scribe.optString("name")}", "pricing=${scribe.optJSONObject("pricing")}",
            "catalogue=${stt.size}_stt_models",
        )

        val chat = catalogue(client, "$OPENROUTER_API/models")
        val qwen = chat.firstOrNull { it.optString("id") == GENERATION_MODEL }
        assertNotNull("OpenRouter no longer offers $GENERATION_MODEL", qwen)
        val architecture = qwen!!.optJSONObject("architecture")
        evidence(
            "MODEL", "stage=generation", "id=${qwen.optString("id")}", "name=${qwen.optString("name")}",
            "modality=${architecture?.optString("modality")}",
            "context_length=${qwen.optInt("context_length")}",
            "pricing=${qwen.optJSONObject("pricing")}",
            "catalogue=${chat.size}_models",
        )

        // The credential gate. The key itself is never printed, logged or asserted on — only whether one exists.
        val key = credential.current()?.key.orEmpty()
        evidence(
            "CREDENTIAL", "configured=${key.isNotBlank()}", "length=${key.length}",
            "source=EncryptedSharedPreferences/reelio_secure_credentials",
            "screen=Settings > Credentials & Security",
        )
        if (key.isBlank()) {
            fail(
                "BLOCKED — OPENROUTER KEY REQUIRED | both configured models are live " +
                    "(${TRANSCRIPTION_MODEL}, ${GENERATION_MODEL}) and every credential-independent " +
                    "preparation is complete, but no OpenRouter key is stored on this device. A key is " +
                    "entered in Settings > Credentials & Security; it is never passed through any channel " +
                    "other than that screen.",
            )
        }
    }

    private fun catalogue(client: OkHttpClient, url: String) =
        client.newCall(Request.Builder().url(url).header("Accept", "application/json").build())
            .execute().use { reply ->
                assertEquals("GET $url must succeed", 200, reply.code)
                val body = reply.body?.string().orEmpty()
                val data = JSONObject(body).getJSONArray("data")
                (0 until data.length()).map(data::getJSONObject)
            }

    // ---------------------------------------------------------------------------------------------
    // 2. The real acceptance: one public video through the shipped pipeline, into Room, into staging.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun reelIsProcessedEndToEnd() = runBlocking {
        val key = credential.current()?.key.orEmpty()
        if (key.isBlank()) fail("BLOCKED — OPENROUTER KEY REQUIRED")
        val uid = admitStagingOwner()
        val url = arguments.getString("phaseGVideoUrl") ?: DEFAULT_VIDEO_URL
        val requestId = UUID.randomUUID().toString()
        evidence("RUN", "request=$requestId", "url=$url", "uid=$uid", "project=${BuildConfig.FIREBASE_PROJECT_ID}")

        val repository = RemoteProcessingRepository(context)
        val phases = mutableListOf<Pair<SubmitPhase, Long>>()
        val startedAt = System.currentTimeMillis()
        val outcome = repository.submitProcessing(url, requestId, key) { phase ->
            phases += phase to System.currentTimeMillis()
            evidence("PHASE", "request=$requestId", "phase=$phase", "at_ms=${System.currentTimeMillis() - startedAt}")
        }
        val elapsed = System.currentTimeMillis() - startedAt
        evidence("TIMING", "request=$requestId", "total_ms=$elapsed", "boundary=$outcome")

        // The paid stages must have run; the sync leg is expected to stop at the missing legacy backend.
        assertTrue(
            "acquisition never reached generation: phases=$phases error=${repository.lastError}",
            phases.any { it.first == SubmitPhase.GENERATING },
        )
        assertTrue(
            "the run must end in a durable failure, not silence: $outcome",
            outcome is DataResult.Failure,
        )
        evidence(
            "SYNC_BOUNDARY", "request=$requestId",
            "outcome=${(outcome as DataResult.Failure).reason}",
            "retryable=${outcome.retryable}",
            "last_error=${repository.lastError?.code}/${repository.lastError?.stage}",
        )
        assertEquals(
            "in staging the only admissible sync boundary is the absent LEGACY backend",
            DataFailure.CONFIGURATION,
            outcome.reason,
        )

        val store = ProcessingCompletionRouting.store(context)
        val entry = withContext(Dispatchers.IO) { store.find(requestId) }
        assertNotNull("the paid result must survive the failed sync", entry)
        evidence(
            "STAGED", "request=$requestId", "video_bytes=${entry!!.video.length()}",
            "thumbnail_bytes=${entry.thumbnail?.length()}",
            "started=${entry.startedAt}", "completed=${entry.completedAt}",
        )

        // ---- the transcription really came from elevenlabs/scribe-v2 over the real audio ----------
        val transcript = entry.transcript
        evidence(
            "TRANSCRIPT", "chars=${transcript.text.length}", "language=${transcript.language}",
            "segments=${transcript.segments.length()}",
            "transcribe_ms=${transcript.completedAt.toEpochMilli() - transcript.startedAt.toEpochMilli()}",
        )
        assertTrue("the transcript is empty, so nothing real was transcribed", transcript.text.length >= 40)

        // ---- the generation really came from qwen/qwen3.8-27b with every required field ------------
        val en = entry.result.en
        val ar = entry.result.ar
        evidence(
            "GENERATION", "model=${entry.result.model}", "title=${entry.result.title}",
            "en_summary=${en.summary.length}c", "en_points=${en.keyPoints.size}", "en_tags=${en.tags.size}",
            "ar_summary=${ar.summary.length}c", "ar_points=${ar.keyPoints.size}",
            "generate_ms=${entry.completedAt.toEpochMilli() - transcript.completedAt.toEpochMilli()}",
        )
        assertEquals("the configured generation model must be the one that ran", GENERATION_MODEL, entry.result.model)
        assertTrue("en.title is required", en.title.orEmpty().isNotBlank())
        assertTrue("en.summary is required", en.summary.isNotBlank())
        assertTrue("en.key_points are required", en.keyPoints.isNotEmpty() && en.keyPoints.none(String::isBlank))
        assertTrue("ar.title is required", ar.title.orEmpty().isNotBlank())
        assertTrue("ar.summary is required", ar.summary.isNotBlank())
        assertTrue("ar.key_points are required", ar.keyPoints.isNotEmpty() && ar.keyPoints.none(String::isBlank))
        assertTrue("ar must be Arabic script, not the English payload copied over", ar.summary.any { it.code in 0x0600..0x06FF })
        assertFalse("ar must differ from en", ar.summary == en.summary)

        // ---- duplicate detection: re-submitting the same request must not pay again -----------------
        val repeatStartedAt = System.currentTimeMillis()
        val repeatPhases = mutableListOf<SubmitPhase>()
        val repeat = repository.submitProcessing(url, requestId, key) { repeatPhases += it }
        evidence(
            "DEDUPE", "request=$requestId", "repeat_ms=${System.currentTimeMillis() - repeatStartedAt}",
            "repeat_phases=$repeatPhases", "outcome=${repeat::class.simpleName}",
        )
        assertTrue(
            "a duplicate submission must not acquire, transcribe or generate again: $repeatPhases",
            repeatPhases.none { it in setOf(SubmitPhase.TRANSCRIBING, SubmitPhase.GENERATING) },
        )

        // ---- the documented ROOM continuation, built exactly as AndroidCloudStartup builds it -------
        val session = requireNotNull(AndroidCloudStartup.runtime()?.session?.value) { "NO_ADMITTED_SESSION" }
        val bridge = requireNotNull(ProcessingCompletionRouting.bridge(context)) {
            "the isolated staging build must route completions into Room"
        }
        val owner = (bridge.begin(requestId, url) as? DataResult.Success)?.value
            ?: throw AssertionError("the fence refused this request: ${bridge.begin(requestId, url)}")
        val acknowledgement = ProcessingJob(
            jobId = requestId,
            reelId = requestId,
            processing = ReelProcessing(
                status = ProcessingStatus.COMPLETED,
                completedAt = Instant.now().toString(),
            ),
        )
        val committed = bridge.commit(owner, entry, acknowledgement)
        if (committed is DataResult.Failure && committed.reason == DataFailure.CONFLICT) {
            // Real behaviour, measured: the same video is refused a second Reel *after* both paid calls.
            evidence(
                "DUPLICATE", "request=$requestId", "verdict=ALIAS_CONFLICT",
                "detail=this video is already committed under another reel id",
                "paid_calls_before_rejection=2 transcription+generation",
            )
            throw AssertionError(
                "DUPLICATE_VIDEO: $url is already committed in this account, so the alias check " +
                    "refused a second Reel — after paying for transcription and generation again " +
                    "(defect B-G2: no pre-flight canonical duplicate check). Re-run with " +
                    "-e phaseGFreshAccount=true or -e phaseGVideoUrl=<another video>.",
            )
        }
        assertTrue("the fenced Room commit failed: $committed", committed is DataResult.Success)
        val reelId = (committed as DataResult.Success).value.reelId ?: requestId
        evidence("ROOM_COMMIT", "request=$requestId", "reel=$reelId", "database=${session.store.uid}")

        val channels = requireNotNull(ProcessingCompletionRouting.mediaChannels(context)) { "NO_MEDIA_CHANNELS" }
        val sources = buildList {
            add(MediaSlot.VIDEO to LocalMediaFile(entry.video, entry.videoMime))
            entry.thumbnail?.let { add(MediaSlot.THUMBNAIL to LocalMediaFile(it, entry.thumbnailMime ?: "image/jpeg")) }
        }
        val adopted = channels.adopt(uid, requestId, sources)
        assertTrue("media adoption failed: $adopted", adopted is MediaAdoption.Stored)
        withContext(Dispatchers.IO) { store.remove(requestId) }

        val account = FirebaseAccount.from(requireNotNull(FirebaseIdentity.auth(context)))
        val transfer = requireNotNull(WorkerClient.transfer(account)) {
            "WORKER_NOT_CONFIGURED: build with -PreelioWorkerUrl=https://reelio-r2-staging.<account>.workers.dev"
        }
        // The three legs below are `AndroidCloudStartup.CloudSync.pass()`, step for step: drain the
        // outbox, upload the bytes the knowledge document will reference, publish knowledge, drain again.
        val firestore = requireNotNull(FirebaseIdentity.firestore(context))
        val engine = SyncEngine(session.store, FirestoreSyncTransport(firestore, uid))
        evidence("OUTBOX", "before=${engine.synchronize()}")
        val media = MediaSync(session.db, uid, transfer, channels).cycle()
        evidence(
            "R2", "uploaded=${media.uploaded}", "verified=${media.verified}", "skipped=${media.skipped}",
            "failed=${media.failed}", "reasons=${media.reasons}",
        )
        assertEquals("every media slot must reach a verified cloud reference: ${media.reasons}", 0, media.failed)
        assertTrue("nothing was uploaded, so nothing was verified", media.verified >= 1)

        val knowledge = KnowledgeRuntime(session.db, session.store, transfer)
        knowledge.prepare()
        val cycle = knowledge.cycle()
        evidence("KNOWLEDGE", "pulled=${cycle.pulled}", "published=${cycle.pushed}")
        evidence("OUTBOX", "after=${engine.synchronize()}")

        // ---- Room holds the completed reel, with the media reference the media tier created ---------
        val row = requireNotNull(session.db.libraryDao().reel(uid, requestId)) { "the reel is not in Room" }
        evidence("ROOM_READ", "reel=${row.id}", "title=${titleOf(row)}", "media=${row.mediaJson}")
        assertEquals(entry.result.title, titleOf(row))
        val videoKey = persistedKeyOrNull(row, "video")
        assertNotNull("Room must carry the persisted video reference: ${row.mediaJson}", videoKey)
        assertTrue(
            "the R2 read-back of ${videoKey!!.value} must retrieve the object",
            transfer.get(videoKey) is R2Transfer.Result.Retrieved,
        )

        // ---- staging Firestore holds the knowledge document ----------------------------------------
        val document = Tasks.await(
            firestore.collection("users").document(uid).collection("knowledge").document(requestId).get(),
            90, TimeUnit.SECONDS,
        )
        evidence(
            "FIRESTORE", "project=${document.reference.firestore.app.options.projectId}",
            "path=${document.reference.path}", "exists=${document.exists()}",
            "keys=${document.data?.keys}",
        )
        assertTrue("the knowledge document must exist in staging", document.exists())
        assertEquals("reelio-staging", document.reference.firestore.app.options.projectId)

        // ---- marker for the restart leg (separate process, after a real force-stop) ----------------
        val markerFile = marker.apply { parentFile?.mkdirs() }
        markerFile.writeText(
            JSONObject()
                .put("request_id", requestId)
                .put("url", url)
                .put("uid", uid)
                .put("title", titleOf(row))
                .put("en_summary", en.summary)
                .put("ar_summary", ar.summary)
                .put("model", entry.result.model)
                .toString(),
        )
        evidence("MARKER", "path=${markerFile.absolutePath}", "request=$requestId")
        evidence("RESULT", "verdict=PROCESSED", "request=$requestId", "reel=$reelId", "total_ms=$elapsed")
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Restart: a new process must read the same content back out of the same Room file.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun processedReelSurvivesAnApplicationRestart() = runBlocking {
        assumeTrue("no Phase G run to verify yet", marker.isFile)
        val recorded = JSONObject(marker.readText())
        val requestId = recorded.getString("request_id")
        val auth = requireNotNull(FirebaseIdentity.auth(context)) { "NO_FIREBASE_AUTH" }
        val uid = auth.currentUser?.uid ?: throw AssertionError("the staging session did not survive the restart")
        assertEquals("the restarted process must resume the same owner", recorded.getString("uid"), uid)
        evidence("RESTART", "uid=$uid", "request=$requestId", "process_started=true")

        val state = awaitReady()
        val session = requireNotNull(AndroidCloudStartup.runtime()?.session?.value) { "NO_ADMITTED_SESSION" }
        evidence("RESTART_STATE", "startup=$state", "admitted=${session.uid}")
        val db = session.db

        val row: ReelEntity? = withContext(Dispatchers.IO) { db.libraryDao().reel(uid, requestId) }
        assertNotNull("the processed reel is gone after the restart", row)
        evidence(
            "RESTART_ROOM", "reel=${row!!.id}", "title=${titleOf(row)}",
            "media=${row.mediaJson}",
        )
        assertEquals(recorded.getString("title"), titleOf(row))
        assertNotNull("the media reference did not survive the restart", persistedKeyOrNull(row, "video"))

        val firestore = requireNotNull(FirebaseIdentity.firestore(context))
        val document = Tasks.await(
            firestore.collection("users").document(uid).collection("knowledge").document(requestId).get(),
            90, TimeUnit.SECONDS,
        )
        assertTrue("the staging document is gone after the restart", document.exists())
        val payload = document.data?.get("payload")
        val payloadJson = JSONObject(org.json.JSONObject.wrap(payload).toString())
        val processing = payloadJson.optJSONObject("processing")
        val summary = payloadJson.optJSONObject("summary")
        val points = payloadJson.optJSONArray("key_points") ?: payloadJson.optJSONArray("keyPoints")
        val firstPoint = points?.optJSONObject(0)
        evidence(
            "RESTART_FIRESTORE", "path=${document.reference.path}", "exists=true",
            "title=${payloadJson.optString("title")}",
            "summary_en=${summary?.optString("en")?.length}c",
            "summary_ar=${summary?.optString("ar")?.length}c",
            "points=${points?.length()}", "tags=${payloadJson.optJSONArray("tags")?.length()}",
            "models=${processing?.optJSONObject("models")}",
            "status=${processing?.optString("status")}",
        )
        assertEquals("the cloud copy must carry the same title", recorded.getString("title"), payloadJson.optString("title"))
        assertEquals(
            "the cloud copy lost the Arabic summary",
            recorded.getString("ar_summary"),
            summary?.optString("ar"),
        )
        assertEquals(
            "the cloud copy lost the English summary",
            recorded.getString("en_summary"),
            summary?.optString("en"),
        )
        assertTrue("the cloud copy lost the key points", (points?.length() ?: 0) >= 3)
        assertTrue(
            "the key points must stay bilingual in the cloud copy",
            firstPoint != null && firstPoint.optString("ar").isNotBlank() && firstPoint.optString("en").isNotBlank(),
        )
        assertEquals(
            "the generation model must be recorded in the cloud copy",
            GENERATION_MODEL,
            processing?.optJSONObject("models")?.optString("en"),
        )
        evidence("RESULT", "verdict=RESTART_VERIFIED", "request=$requestId")
    }

    // ---------------------------------------------------------------------------------------------

    /**
     * Signs the real staging account in (email/password, no emulator) and waits for the shipped
     * coordinator to admit the fenced session. Nothing here constructs a session by hand: the owner,
     * the generation and the per-account Room file all come from [AndroidCloudStartup].
     */
    private suspend fun admitStagingOwner(): String {
        val auth = requireNotNull(FirebaseIdentity.auth(context)) {
            "NO_FIREBASE_AUTH: the isolated staging build must configure Firebase"
        }
        if (arguments.getString("phaseGFreshAccount") == "true" && auth.currentUser != null) {
            // A fresh owner gets a fresh per-account Room file, which is what makes the run reproducible:
            // the alias check in RoomCompletionStore would otherwise refuse a second Reel for this video.
            evidence("ACCOUNT", "signing_out=${auth.currentUser?.uid}")
            auth.signOut()
        }
        if (auth.currentUser == null) {
            val email = "reelio.phaseg.${UUID.randomUUID()}@example.com"
            Tasks.await(auth.createUserWithEmailAndPassword(email, "Ph4se-G-accept!"), 90, TimeUnit.SECONDS)
            evidence(
                "ACCOUNT", "created=$email", "uid=${auth.currentUser?.uid}",
                "project=${BuildConfig.FIREBASE_PROJECT_ID}",
            )
        }
        val ready = awaitReady()
        val session = requireNotNull(AndroidCloudStartup.runtime()?.session?.value) { "NO_ADMITTED_SESSION" }
        evidence("SESSION", "uid=${ready.uid}", "database=${session.store.uid}")
        assertEquals(ready.uid, session.uid)
        return ready.uid
    }

    /** Waits for the shipped coordinator's first admission in *this* process and returns it. */
    private suspend fun awaitReady(): CloudStartupState.Ready {
        val states = requireNotNull(AndroidCloudStartup.state()) {
            "STARTUP_NOT_INSTALLED: AndroidCloudStartup.install() did not run in this process"
        }
        val deadline = System.currentTimeMillis() + 180_000
        var current = states.value
        while (System.currentTimeMillis() < deadline) {
            current = states.value
            when (current) {
                is CloudStartupState.Ready -> return current
                is CloudStartupState.LocalDataNeedsConfirmation -> {
                    evidence("CONSENT", "uid=${current.uid}", "records=${current.records}")
                    AndroidCloudStartup.confirmLocalData(current.uid)
                }
                else -> delay(500)
            }
        }
        throw AssertionError("the shipped startup never admitted the staging session: $current")
    }

    /** The generated title as the knowledge tier persisted it into the row's metadata document. */
    private fun titleOf(reel: ReelEntity): String =
        runCatching { JSONObject(reel.metadataJson).optString("title") }.getOrDefault("")

    private fun persistedKeyOrNull(reel: ReelEntity, slot: String): R2ObjectKey? =
        runCatching { JSONObject(reel.mediaJson) }.getOrNull()
            ?.optJSONObject(slot)?.optJSONObject("persistent")
            ?.optString("object_key")?.takeIf { it.isNotBlank() }
            ?.let { runCatching { R2ObjectKey.parse(it) }.getOrNull() }

    private companion object {
        const val TAG = "PhaseGStaging"
        const val OPENROUTER_API = "https://openrouter.ai/api/v1"

        /** The configured models. Neither may be substituted; a change here is a product decision. */
        const val TRANSCRIPTION_MODEL = "elevenlabs/scribe-v2"
        const val GENERATION_MODEL = "qwen/qwen3.8-27b"

        /** The public short the repository's own real-pipeline test already uses. Override with -e phaseGVideoUrl. */
        const val DEFAULT_VIDEO_URL = "https://youtube.com/shorts/9Ohl-mjtBZU"
    }
}

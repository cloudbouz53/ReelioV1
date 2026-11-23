package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.FakeCredentialOwner
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.BuildConfig
import com.boz.reeliov1.MainActivity
import com.boz.reeliov1.R
import com.boz.reeliov1.data.EncryptedCredentialStore
import com.boz.reeliov1.data.auth.FirebaseAccount
import com.boz.reeliov1.data.auth.FirebaseIdentity
import com.boz.reeliov1.data.local.AliasInput
import com.boz.reeliov1.data.local.EntityTypes
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.processing.VideoIdentity
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import com.boz.reeliov1.data.startup.CloudStartupState
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * Phase H — a public video becomes a published, restart-surviving Reel through the **app's own UI and
 * production code path**, on the isolated staging artifact, with no FastAPI server anywhere.
 *
 * Real here: the Activity, the Compose home screen, the URL field and its button, `HomeViewModel`,
 * `RemoteProcessingRepository` (the same constructor the app uses), the platform extractor, both
 * OpenRouter calls, the per-account Room database, `CloudSync.pass()` for the R2 upload, and the staging
 * Firestore project. No test-only branch is taken: every assertion reads state the production path wrote.
 *
 * ```
 * adb shell am instrument -w -e phaseHStaging true \
 *   -e class com.boz.reeliov1.data.sync.PhaseHUiStagingAcceptanceTest \
 *   com.boz.reeliov1.validation.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class PhaseHUiStagingAcceptanceTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    private val marker: File
        get() = File(context.noBackupFilesDir, "phase-h/${BuildConfig.FIREBASE_PROJECT_ID}.json")

    private fun optIn() {
        assumeTrue("opt-in: -e phaseHStaging=true", args.getString("phaseHStaging") == "true")
        assumeTrue("isolated staging artifact only", BuildConfig.REELIO_STAGING_ISOLATED)
    }

    /**
     * Free diagnostic: drives the completion path that costs nothing (an already-processed video) and
     * dumps what the app is actually showing, so a UI assertion can be written against the real screen
     * instead of a guess.
     */
    @Test
    fun zz_diagCompletionUi() {
        optIn()
        assumeTrue("opt-in: -e phaseHDiagnostic=true", args.getString("phaseHDiagnostic") == "true")
        val url = args.getString("phaseHVideoUrl") ?: DEFAULT_VIDEO_URL
        val identity = requireNotNull(VideoIdentity.of(url))
        // The already-processed path is free and leads to the same post-completion screens.
        returnToHomeAndResubmit(url, identity)
        val started = System.currentTimeMillis()
        var last = ""
        while (System.currentTimeMillis() - started < 120_000) {
            val texts = uiTexts().toString()
            if (texts != last) {
                last = texts
                evidence("UI_DUMP", "t=${(System.currentTimeMillis() - started) / 1000}s nodes=$texts")
                screenshot("phase-h-diag-${(System.currentTimeMillis() - started) / 1000}s")
            }
            Thread.sleep(3_000)
        }
    }

    private fun collectTexts(node: SemanticsNode): List<String> {
        val own = buildList {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
            node.config.getOrNull(SemanticsProperties.TestTag)?.let { add("#$it") }
        }
        return own + node.children.flatMap { collectTexts(it) }
    }

    // ------------------------------------------------------------------ leg A, B, offline

    @Test
    fun a_uiProcessesVideoThenRefusesToPayTwiceThenFailsClosedOffline() {
        optIn()
        val uid = runBlocking { ensureOwner() }
        val url = args.getString("phaseHVideoUrl") ?: DEFAULT_VIDEO_URL
        val identity = requireNotNull(VideoIdentity.of(url)) { "the acceptance URL must be a supported video" }
        val key = EncryptedCredentialStore(context, FakeCredentialOwner("test-uid")).current()?.key.orEmpty()
        evidence("SETUP", "uid=$uid", "project=${BuildConfig.FIREBASE_PROJECT_ID}", "storage=ROOM")
        evidence("CREDENTIAL", "configured=${key.isNotBlank()}", "length=${key.length}")
        assumeTrue(
            "BLOCKED — an OpenRouter key must be configured in Settings > Credentials & Security",
            key.isNotBlank(),
        )

        // ============================ Offline: fail closed, and free ================================
        // First, because it is the only leg that must not succeed: if the emulator cannot actually be
        // taken offline, this is recorded as unverified instead of being reported as a pass.
        val offlineUrl = args.getString("phaseHOfflineVideoUrl") ?: OFFLINE_PROBE_URL
        val offlineIdentity = requireNotNull(VideoIdentity.of(offlineUrl))
        val offlineBefore = pipelineLog().size
        network(false)
        try {
            val stillOnline = networkReachable()
            evidence("OFFLINE_NETWORK", "reachable_after_toggle=$stillOnline")
            if (stillOnline) {
                evidence("OFFLINE", "verdict=UNVERIFIED reason=the emulator kept its network after the toggle")
            } else {
                submitThroughUi(offlineUrl)
                val settled = awaitOfflineSettled()
                val offlineLines = pipelineLog().drop(offlineBefore)
                evidence(
                    "OFFLINE", "settled=$settled", "path=ui",
                    *(offlineLines.filter { it.contains("failed") || it.contains("openrouter_usage") }).toTypedArray(),
                )
                assertTrue("an offline submission must terminate, not hang: ${uiTexts()}", settled)
                assertTrue(
                    "an offline submission must not reach a paid provider call",
                    offlineLines.none { it.contains("openrouter_usage") },
                )
                val offlineReel = runBlocking { awaitCompletedReel(uid, offlineIdentity, timeoutMs = 2_000) }
                assertEquals("an offline attempt must not commit a Reel", null, offlineReel)
            }
        } finally {
            network(true)
        }
        returnToHome()

        // ============================ B-G1: one genuine run through the app's own UI ================
        submitThroughUi(url)
        val reel = runBlocking { awaitCompletedReel(uid, identity, timeoutMs = 8 * 60_000) }
        assertNotNullReel(reel, "the app did not commit a completed Reel within 8 minutes")

        val usageOnly = pipelineLog { it.contains("openrouter_usage") }
        evidence(
            "UI_RUN", "url=$url", "reel=${reel!!.id}", "title=${titleOf(reel)}",
            "processing=${reel.processingJson}", "media=${reel.mediaJson}",
        )
        pipelineLog().filterNot { it.contains("openrouter_usage") }.takeLast(6)
            .forEach { evidence("PIPELINE_LOG", it) }
        usageOnly.forEach { evidence("USAGE", it) }
        assertEquals("both provider calls must have been made exactly once", 2, usageOnly.size)
        assertTrue(
            "the ROOM build must not post an acknowledgement to a backend",
            pipelineLog().none { it.contains("completion=legacy_backend") },
        )
        assertTrue(
            "the run must be acknowledged locally",
            pipelineLog().any { it.contains("completion=local_room") && it.contains("outcome=ok") },
        )
        assertTrue(
            "no OpenRouter cost may be reported as zero when the provider reported a price",
            usageOnly.all { !it.contains("cost_source=unavailable") },
        )

        // R2: the bytes the committed reference points at must exist in the staging bucket. The cloud pass
        // runs after the local commit, so this waits for the production continuation to finish rather than
        // sampling the row once.
        val account = FirebaseAccount.from(requireNotNull(FirebaseIdentity.auth(context)))
        val transfer = requireNotNull(WorkerClient.transfer(account)) { "WORKER_NOT_CONFIGURED" }
        val videoKey = runBlocking { awaitPersistedKey(uid, reel.id, "video") }
            ?: fail("MediaSync never persisted the R2 video reference for ${reel.id}")
        val published = runBlocking { withContext(Dispatchers.IO) { sessionOf(uid).db.libraryDao().reel(uid, reel.id) } }
            ?: fail("the reel disappeared while it was being published")
        evidence("MEDIA", "row=${published.mediaJson}")
        val fetched = runBlocking { transfer.get(videoKey) }
        evidence("R2", "key=${videoKey.value}", "result=${fetched::class.simpleName}")
        assertTrue("the uploaded video must be readable back from R2", fetched is R2Transfer.Result.Retrieved)

        // Firestore: the published knowledge document, under this owner only.
        val firestore = requireNotNull(FirebaseIdentity.firestore(context))
        val document = runBlocking { awaitKnowledgeDocument(firestore, uid, reel.id) }
        val payload = document?.data?.get("payload")?.let { JSONObject(org.json.JSONObject.wrap(it).toString()) }
        evidence(
            "FIRESTORE", "project=${document?.reference?.firestore?.app?.options?.projectId}",
            "path=${document?.reference?.path}", "exists=${document?.exists()}",
            "title=${payload?.optString("title")}",
            "summary_ar_chars=${payload?.optJSONObject("summary")?.optString("ar")?.length}",
            "summary_en_chars=${payload?.optJSONObject("summary")?.optString("en")?.length}",
            "models=${payload?.optJSONObject("processing")?.optJSONObject("models")}",
        )
        assertTrue("the knowledge document must exist in staging", document?.exists() == true)
        assertEquals("reelio-staging", document?.reference?.firestore?.app?.options?.projectId)
        assertEquals("the cloud copy must carry the same title", titleOf(reel), payload?.optString("title"))
        val settledRow = runBlocking { withContext(Dispatchers.IO) { sessionOf(uid).db.libraryDao().reel(uid, reel.id) } }
        evidence("MEDIA_FINAL", "row=${settledRow?.mediaJson}")
        assertNotNull(
            "the thumbnail reference must settle as well as the video: ${settledRow?.mediaJson}",
            settledRow?.let { persistedKeyOrNull(it, "thumbnail") },
        )

        // The UI must show the outcome, not just the database. Which screen the app shows first is the
        // app's choice (Home when it stays put, the category chooser when it advances), so the assertion
        // accepts any of them and then requires the generated title to be reachable from there.
        val shownTitle = titleOf(reel)
        val postScreen = awaitPostProcessingUi()
        evidence("UI_POST", "screen=$postScreen", "nodes=${uiTexts()}")
        screenshot("phase-h-post-$postScreen")
        assertTrue(
            "the saved reel must be reachable in the app with its generated title: $shownTitle",
            reachReel(shownTitle, reel.id, postScreen),
        )
        evidence("UI_VISIBLE", "title=$shownTitle", "screen=${uiTexts()}")
        screenshot("phase-h-reel")
        returnToHome()

        // ============================ B-G2: the same video again costs nothing ======================
        val before = pipelineLog().size
        val reelsBefore = runBlocking { withContext(Dispatchers.IO) { sessionOf(uid).db.libraryDao().liveReelCount(uid) } }
        returnToHomeAndResubmit(url, identity)
        // Two independent guards exist and either may answer first: the app's own lookup refuses to enable
        // the paid action, and the repository refuses to pay again if a submission reaches it anyway. Both
        // are observed; what must never happen is a provider call.
        val decided = awaitLog(45_000) { it.contains("duplicate=early") && it.contains("paid_calls=0") }
        val newLines = pipelineLog().drop(before)
        val existingOffered = compose.onAllNodesWithTag("home_existing_reel").fetchSemanticsNodes().isNotEmpty()
        val startEnabled = runCatching { compose.onNodeWithTag("start_processing_button").assertIsEnabled() }.isSuccess
        evidence(
            "DUPLICATE", "ui_offered_existing=$existingOffered", "start_enabled=$startEnabled",
            "repository_answered_early=$decided", "new_log_lines=${newLines.size}",
            *(newLines.filter {
                it.contains("duplicate") || it.contains("openrouter_usage") || it.contains("completion=")
            }).toTypedArray(),
        )
        assertTrue(
            "a duplicate submission must not spend money: ${newLines.filter { it.contains("openrouter_usage") }}",
            newLines.none { it.contains("openrouter_usage") },
        )
        assertTrue(
            "a duplicate must not acquire or transcribe anything",
            newLines.none { it.contains("provider=openrouter") },
        )
        if (decided) {
            assertTrue(
                "when the repository answers, it must resolve to the reel that already exists",
                newLines.any { it.contains("duplicate=early") && it.contains("reel=${reel.id}") },
            )
        } else {
            assertTrue(
                "when the app's own lookup answers, it must offer the existing reel instead of the paid action",
                existingOffered || !startEnabled,
            )
        }
        // The same reel, shown through the same UI: no second paid run, no second Reel.
        if (!decided && existingOffered) {
            compose.onAllNodesWithTag("home_existing_reel")[0].performClick()
            val opened = waitForText(titleOf(reel), 60_000)
            evidence("DUPLICATE_UI", "opened_existing_reel=$opened", "screen=${uiTexts()}")
            assertTrue("the duplicate must open the reel that already exists", opened)
        }
        returnToHome()
        val reelsAfter = runBlocking { withContext(Dispatchers.IO) { sessionOf(uid).db.libraryDao().liveReelCount(uid) } }
        assertEquals("a duplicate must not create a second Reel", reelsBefore, reelsAfter)
        returnToHome()

        returnToHome()

        marker.parentFile?.mkdirs()
        marker.writeText(
            JSONObject()
                .put("reel", reel.id)
                .put("uid", uid)
                .put("title", titleOf(reel))
                .put("video_key", videoKey.value)
                .put("project", BuildConfig.FIREBASE_PROJECT_ID)
                .toString(),
        )
        evidence("MARKER", "path=${marker.absolutePath}")
    }

    // ------------------------------------------------------------------ leg C: a real restart

    @Test
    fun b_completedReelSurvivesARealProcessRestart() {
        optIn()
        assumeTrue("must follow leg a", marker.exists())
        val record = JSONObject(marker.readText())
        val uid = record.getString("uid")
        val reelId = record.getString("reel")
        val session = requireNotNull(AndroidCloudStartup.runtime()?.session?.value) { "NO_ADMITTED_SESSION" }
        assertEquals("the same owner must be re-admitted", uid, session.uid)

        val reel = runBlocking { withContext(Dispatchers.IO) { session.db.libraryDao().reel(uid, reelId) } }
            ?: fail("the completed Reel must still be on disk after a force-stop")
        evidence(
            "RESTART_ROOM", "reel=${reel.id}", "title=${titleOf(reel)}", "media=${reel.mediaJson}",
            "tombstone=${runBlocking { session.db.libraryDao().tombstone(uid, EntityTypes.REEL, reelId) != null }}",
        )
        assertEquals("the stored title must be unchanged", record.getString("title"), titleOf(reel))

        val account = FirebaseAccount.from(requireNotNull(FirebaseIdentity.auth(context)))
        val transfer = requireNotNull(WorkerClient.transfer(account)) { "WORKER_NOT_CONFIGURED" }
        val key = persistedKeyOrNull(reel, "video") ?: fail("the R2 reference must survive: ${reel.mediaJson}")
        assertTrue(
            "the R2 object must still be readable after the restart",
            runBlocking { transfer.get(key) } is R2Transfer.Result.Retrieved,
        )

        val firestore = requireNotNull(FirebaseIdentity.firestore(context))
        val document = Tasks.await(
            firestore.collection("users").document(uid).collection("knowledge").document(reelId).get(),
            90, TimeUnit.SECONDS,
        )
        assertTrue("the cloud copy must survive the restart", document.exists())
        evidence(
            "RESTART_CLOUD", "path=${document.reference.path}", "exists=${document.exists()}",
            "project=${document.reference.firestore.app.options.projectId}",
        )

        // And the UI a user opens after the restart shows it: Home → Library → its category → the reel.
        awaitHome()
        val shown = openSavedReel(reelId)
        evidence("RESTART_UI", "home_reached=true", "reel_visible=$shown", "screen=${uiTexts()}")
        assertTrue("the reel must be visible in the app after a restart", shown)
        screenshot("phase-h-restart")
    }

    // ------------------------------------------------------------------ driving the production UI

    private fun submitThroughUi(url: String) {
        awaitHome()
        compose.onNodeWithTag("url_input_field").performClick()
        // The field is restored across process death, so a fresh submission must clear it first; appending
        // to the previous link is how a test accidentally submits a URL nobody typed.
        if (compose.onAllNodesWithTag("clear_url_button").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("clear_url_button").performClick()
        }
        compose.onNodeWithTag("url_input_field").performTextInput(url)
        // The button stays disabled until the app's own duplicate lookup settles, so waiting for it also
        // proves that the lookup the user sees runs before anything is spent.
        compose.waitUntil("the start button never became enabled for $url", 120_000) {
            runCatching { compose.onNodeWithTag("start_processing_button").assertIsEnabled() }.isSuccess
        }
        compose.onNodeWithTag("start_processing_button").performClick()
    }

    private fun returnToHome() {
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        repeat(5) {
            if (compose.onAllNodesWithTag("url_input_field").fetchSemanticsNodes().isNotEmpty()) return
            shell.executeShellCommand("input keyevent KEYCODE_BACK").close()
            Thread.sleep(800)
        }
        compose.waitUntil("the home screen did not come back", 60_000) {
            compose.onAllNodesWithTag("url_input_field").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun returnToHomeAndResubmit(url: String, identity: VideoIdentity) {
        returnToHome()
        compose.onNodeWithTag("url_input_field").performClick()
        if (compose.onAllNodesWithTag("clear_url_button").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("clear_url_button").performClick()
        }
        compose.onNodeWithTag("url_input_field").performTextInput(url)
        // Either the paid action becomes available (a new link) or the app offers the existing reel. Both
        // are terminal states of the app's own duplicate lookup; neither spends anything.
        compose.waitUntil("the duplicate lookup did not settle for ${identity.key}", 120_000) {
            val startReady = runCatching { compose.onNodeWithTag("start_processing_button").assertIsEnabled() }.isSuccess
            val existing = compose.onAllNodesWithTag("home_existing_reel").fetchSemanticsNodes().isNotEmpty()
            startReady || existing
        }
        if (compose.onAllNodesWithTag("start_processing_button").fetchSemanticsNodes().isNotEmpty()) {
            runCatching { compose.onNodeWithTag("start_processing_button").performClick() }
        }
    }

    /**
     * Waits until the app has left the processing screen, and reports which screen it settled on.
     */
    private fun awaitPostProcessingUi(timeoutMs: Long = 240_000): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (tagPresent("url_input_field")) return "home"
            if (tagPresent("video_details_media_card")) return "details"
            if (visible(context.getString(R.string.processing_parity_choose_category_heading))) return "category"
            if (visible(context.getString(R.string.processing_parity_screen_processing_failure))) return "failure"
            Thread.sleep(1_500)
        }
        fail("no post-processing screen appeared; screen=${uiTexts()}; log=${pipelineLog().takeLast(6)}")
    }

    /** From whichever screen the app settled on, reach the reel and prove the user can see it. */
    private fun reachReel(title: String, reelId: String, screen: String): Boolean = when (screen) {
        "details" -> waitForText(title, 60_000)
        "category" -> {
            tapSkipSaveUnfiled()
            waitForText(title, 90_000)
        }
        "failure" -> fail("the app showed its failure screen after a successful completion")
        else -> openSavedReel(reelId)
    }

    /**
     * Home → Library → the category the reel was filed in → the reel itself.
     *
     * The Library lists categories, not reels, so opening it and looking for a title is not enough; the
     * reel is one level deeper. The `reel-<id>` tag makes the last step unambiguous.
     */
    private fun openSavedReel(reelId: String): Boolean {
        awaitHome()
        openLibrary()
        if (tagPresent("reel-$reelId")) return true
        // A processed reel is saved unfiled unless the user picked a category.
        val unfiled = context.getString(R.string.library_unfiled)
        runCatching { compose.onAllNodesWithText(unfiled)[0].performClick() }
        return runCatching {
            compose.waitUntil("the saved reel never appeared in its category", 60_000) {
                tagPresent("reel-$reelId")
            }
        }.isSuccess
    }

    private fun openLibrary(): Boolean {
        val label = context.getString(R.string.nav_library)
        return runCatching {
            // The bottom bar only labels the selected tab, so the others are reached by content description.
            if (compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()) {
                compose.onAllNodesWithText(label)[0].performClick()
            } else {
                compose.onAllNodesWithContentDescription(label)[0].performClick()
            }
        }.isSuccess
    }

    private fun tagPresent(tag: String): Boolean =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /**
     * The finished reel has to be reachable by a user: Home → Library → its category → the reel.
     */
    private fun assertReelInLibrary(reelId: String): Boolean {
        awaitHome()
        openLibrary()
        return tagPresent("reel-$reelId")
    }

    private fun tapSkipSaveUnfiled() {
        val skip = context.getString(R.string.processing_parity_skip_save_unfiled)
        runCatching { compose.onAllNodesWithText(skip)[0].performClick() }
    }

    private fun visible(text: String): Boolean =
        text.isNotBlank() && compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun uiTexts(): List<String> = runCatching {
        collectTexts(compose.onRoot(useUnmergedTree = true).fetchSemanticsNode())
            .filter { it.isNotBlank() }.take(40)
    }.getOrDefault(emptyList())

    private fun awaitHome() {
        val ready = runCatching {
            compose.waitUntil("the app never reached its home screen", 180_000) {
                compose.onAllNodesWithTag("url_input_field").fetchSemanticsNodes().isNotEmpty()
            }
        }.isSuccess
        if (!ready) {
            fail("BLOCKED — no Home screen (state=${AndroidCloudStartup.state()?.value}); screen=${uiTexts()}")
        }
    }

    /**
     * The completion UI the shipped app actually shows: `ProcessingScreen` navigates here when the submit
     * returns a completed job. Asserting on it is what makes this an application run rather than a data run.
     */
    private fun awaitChooseCategoryScreen() {
        val heading = context.getString(R.string.processing_parity_choose_category_heading)
        val ok = runCatching {
            compose.waitUntil("the completion screen never appeared", 180_000) {
                compose.onAllNodesWithText(heading).fetchSemanticsNodes().isNotEmpty()
            }
        }.isSuccess
        if (!ok) {
            val failure = context.getString(R.string.processing_parity_screen_processing_failure)
            val failed = compose.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty()
            fail("the run did not reach the completion screen (failure_screen=$failed); last log lines=${pipelineLog().takeLast(8)}")
        }
        compose.onAllNodesWithText(heading)[0].assertIsDisplayed()
    }

    /** Taps the app's own "skip" affordance, which opens the reel that was just saved. */
    private fun openProcessedReel() {
        val skip = context.getString(R.string.processing_parity_skip_save_unfiled)
        val clicked = runCatching { compose.onAllNodesWithText(skip)[0].performClick() }.isSuccess
        if (!clicked) fail("the completion screen offered no way to open the saved reel")
        compose.waitUntil("the saved reel never opened", 90_000) {
            compose.onAllNodesWithTag("video_details_media_card").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitFailureScreen(): Boolean = runCatching {
        val title = context.getString(R.string.processing_parity_screen_processing_failure)
        compose.waitUntil("the failure screen never appeared", 120_000) {
            compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
        }
    }.isSuccess

    /** Offline: either the failure screen, or the app stayed on/returned to Home. Never "still processing". */
    private fun awaitOfflineSettled(timeoutMs: Long = 180_000): Boolean {
        val failure = context.getString(R.string.processing_parity_screen_processing_failure)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (visible(failure) || tagPresent("url_input_field")) return true
            Thread.sleep(1_500)
        }
        return false
    }

    private fun waitForText(text: String, timeoutMs: Long): Boolean = runCatching {
        compose.waitUntil("text never appeared: ${text.take(24)}", timeoutMs) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }.isSuccess

    // ------------------------------------------------------------------ production state, read only

    private suspend fun ensureOwner(): String {
        val auth = FirebaseIdentity.auth(context) ?: fail("NO_FIREBASE_AUTH")
        if (args.getString("phaseHFreshAccount") == "true" && auth.currentUser != null) {
            // A fresh owner owns a fresh per-account Room file. That is what makes a re-run of the *same*
            // video reproducible (the alias table of the previous owner is not consulted), and it is also
            // how the isolation half of this phase is demonstrated.
            evidence("ACCOUNT", "signing_out=${auth.currentUser?.uid}")
            auth.signOut()
            delay(1_500)
        }
        if (auth.currentUser == null) {
            val suffix = System.currentTimeMillis().toString().takeLast(6)
            val email = "phase-h-$suffix@reelio-staging.test"
            Tasks.await(auth.createUserWithEmailAndPassword(email, "PhaseH!$suffix"), 90, TimeUnit.SECONDS)
            evidence("SIGN_IN", "account=created", "uid=${auth.currentUser?.uid}")
        }
        val ready = awaitReady()
        val session = requireNotNull(AndroidCloudStartup.runtime()?.session?.value) { "NO_ADMITTED_SESSION" }
        assertEquals("the admitted session must belong to the signed-in account", ready.uid, session.uid)
        val reels = runBlocking { withContext(Dispatchers.IO) { session.db.libraryDao().liveReelCount(session.uid) } }
        evidence("OWNER", "uid=${ready.uid}", "database=${session.store.uid}", "reels_in_this_owner=$reels")
        return ready.uid
    }

    private suspend fun awaitReady(): CloudStartupState.Ready {
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < 180_000) {
            when (val state = AndroidCloudStartup.state()?.value) {
                is CloudStartupState.Ready -> return state
                is CloudStartupState.Blocked -> fail("BLOCKED — ${state.code}")
                else -> delay(500)
            }
        }
        fail("the staging app never became Ready (state=${AndroidCloudStartup.state()?.value})")
    }

    private fun awaitCompletedReel(uid: String, identity: VideoIdentity, timeoutMs: Long) =
        runBlocking { withTimeoutOrNull(timeoutMs) {
            while (true) {
                val session = AndroidCloudStartup.runtime()?.session?.value
                if (session?.uid == uid) {
                    val reel = withContext(Dispatchers.IO) {
                        val match = LocalWriteStore(session.db)
                            .findDuplicates(uid, identity.aliases.map { AliasInput(it.first, it.second) })
                            .firstOrNull() ?: return@withContext null
                        session.db.libraryDao().reel(uid, match.existingReelId)?.takeIf { it.deletedAtMs == null }
                    }
                    if (reel != null) return@withTimeoutOrNull reel
                }
                delay(1_000)
            }
            @Suppress("UNREACHABLE_CODE") null
        } }

    private suspend fun awaitPersistedKey(uid: String, reelId: String, slot: String, timeoutMs: Long = 3 * 60_000): R2ObjectKey? =
        withTimeoutOrNull(timeoutMs) {
            while (true) {
                val session = AndroidCloudStartup.runtime()?.session?.value
                if (session?.uid == uid) {
                    val row = withContext(Dispatchers.IO) { session.db.libraryDao().reel(uid, reelId) }
                    val key = row?.let { persistedKeyOrNull(it, slot) }
                    if (key != null) return@withTimeoutOrNull key
                }
                delay(1_000)
            }
            @Suppress("UNREACHABLE_CODE") null
        }

    private suspend fun awaitKnowledgeDocument(
        firestore: com.google.firebase.firestore.FirebaseFirestore,
        uid: String,
        reelId: String,
        timeoutMs: Long = 3 * 60_000,
    ): com.google.firebase.firestore.DocumentSnapshot? = withTimeoutOrNull(timeoutMs) {
        val reference = firestore.collection("users").document(uid).collection("knowledge").document(reelId)
        while (true) {
            val snapshot = runCatching { Tasks.await(reference.get(), 30, TimeUnit.SECONDS) }.getOrNull()
            if (snapshot?.exists() == true) return@withTimeoutOrNull snapshot
            delay(2_000)
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    private fun sessionOf(uid: String) =
        requireNotNull(AndroidCloudStartup.runtime()?.session?.value?.takeIf { it.uid == uid }) { "NO_SESSION_FOR_$uid" }

    // ------------------------------------------------------------------ evidence helpers

    /** The shipped pipeline sink, read from the device's log buffer. Never the credential. */
    private fun pipelineLog(predicate: (String) -> Boolean = { true }): List<String> = runCatching {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("logcat -d -s ReelioPipeline:I")
        val text = FileInputStream(fd.fileDescriptor).bufferedReader().use { it.readText() }
        runCatching { fd.close() }
        text.lines().filter { it.contains("ReelioPipeline") && predicate(it) }
    }.getOrDefault(emptyList())

    /** Polls the device log for a line, so an assertion never races the code that writes it. */
    private fun awaitLog(timeoutMs: Long, predicate: (String) -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (pipelineLog(predicate).isNotEmpty()) return true
            Thread.sleep(1_000)
        }
        return false
    }

    private fun network(enabled: Boolean) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val commands = if (enabled) {
            listOf(
                "svc wifi enable", "svc data enable", "settings put global airplane_mode_on 0",
                "cmd connectivity airplane-mode disable",
            )
        } else {
            listOf(
                "svc wifi disable", "svc data disable", "settings put global airplane_mode_on 1",
                "cmd connectivity airplane-mode enable",
            )
        }
        for (command in commands) {
            runCatching { automation.executeShellCommand(command).close() }
        }
        Log.i(TAG, "network enabled=$enabled")
        Thread.sleep(5_000)
    }

    /**
     * Whether the process can still reach the internet. An "offline" acceptance run is worthless unless
     * this is false, so it is measured through the app's own sandbox rather than assumed from a toggle.
     */
    private fun networkReachable(): Boolean = runCatching {
        val url = java.net.URL("https://openrouter.ai/api/v1/models")
        val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            requestMethod = "HEAD"
        }
        try {
            connection.responseCode in 200..499
        } finally {
            runCatching { connection.disconnect() }
        }
    }.getOrDefault(false)

    private fun screenshot(name: String) {
        runCatching {
            val dir = File(context.getExternalFilesDir(null), "phase-h").apply { mkdirs() }
            val target = File(dir, "$name.png")
            val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            evidence("SCREENSHOT", "path=${target.absolutePath}", "bytes=${target.length()}")
        }
    }

    /** The generated title as the knowledge tier persisted it into the row's metadata document. */
    private fun titleOf(reel: ReelEntity): String =
        runCatching { JSONObject(reel.metadataJson).optString("title") }.getOrDefault("")

    private fun persistedKeyOrNull(reel: ReelEntity, slot: String): R2ObjectKey? =
        runCatching { JSONObject(reel.mediaJson) }.getOrNull()
            ?.optJSONObject(slot)?.optJSONObject("persistent")
            ?.optString("object_key")?.takeIf { it.isNotBlank() }
            ?.let { runCatching { R2ObjectKey.parse(it) }.getOrNull() }

    private fun assertNotNullReel(reel: ReelEntity?, message: String) {
        if (reel == null) fail(message)
    }

    private fun fail(message: String): Nothing {
        Log.e(TAG, message)
        throw AssertionError(message)
    }

    private fun evidence(tag: String, vararg parts: String) {
        Log.i(TAG, "$tag | " + parts.joinToString(" ").take(900))
    }

    private companion object {
        const val TAG = "PhaseHStaging"

        /** "Me at the zoo" — 19 seconds, public, the smallest real transcription cost available. */
        const val DEFAULT_VIDEO_URL = "https://www.youtube.com/watch?v=jNQXAC9IVRw"

        /** Never processed: used only to prove an offline attempt stops before any paid call. */
        const val OFFLINE_PROBE_URL = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"
    }
}

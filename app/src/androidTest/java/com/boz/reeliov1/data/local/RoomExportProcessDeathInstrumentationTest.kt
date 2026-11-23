package com.boz.reeliov1.data.local

import android.app.Application
import android.util.Base64
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.TestReelioActivity
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.*
import com.boz.reeliov1.navigation.ReelioDestinations
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue

/** Run phases separately; the host force-stops the target between them while DocumentsUI is open. */
class RoomExportProcessDeathInstrumentationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val args get() = InstrumentationRegistry.getArguments()
    private val marker get() = File(app.noBackupFilesDir, "c2-process-death-synthetic-job")
    private val uid = "c2-process-death-synthetic"

    private suspend fun signIn(runtime: EmulatorSyncRuntime): AccountSession {
        runtime.signOut()
        val auth = FirebaseAuth.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
        fun encode(s: String) = Base64.encodeToString(s.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val now = System.currentTimeMillis() / 1000
        val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(buildJsonObject {
            put("iss", "stage7c@demo-reelio-stage5.iam.gserviceaccount.com")
            put("sub", "stage7c@demo-reelio-stage5.iam.gserviceaccount.com")
            put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit")
            put("iat", now); put("exp", now + 3600); put("uid", uid)
        }.toString()) + "."
        auth.signInWithCustomToken(token).awaitResult()
        return runtime.start()
    }

    @Test fun phasePrepare(): Unit = runBlocking {
        assumeTrue(args.getString("stage5Emulators") == "true" && args.getString("c2ProcessPhase") == "prepare")
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        signIn(runtime)
        RoomExportCoordination.preparedJobObserver = { marker.writeText(it) }
        val vm = DataManagementProvider.create(app)
        TestReelioActivity.startDestination = ReelioDestinations.DATA_MANAGEMENT
        TestReelioActivity.dataManagementViewModelProvider = { vm }
        ActivityScenario.launch(TestReelioActivity::class.java).also {
            compose.onNodeWithText("Export Data").performClick()
            compose.waitUntil(30_000) { vm.state.value.privateConfirmation != null }
            compose.onNodeWithText("Choose destination").performClick()
            compose.waitUntil(10_000) { vm.state.value.privatePickerAttempt != null }
            val deadline = System.currentTimeMillis() + 20_000
            while (instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() !in
                setOf("com.google.android.documentsui", "com.android.documentsui")) {
                check(System.currentTimeMillis() < deadline) { "DocumentsUI did not open" }
                Thread.sleep(100)
            }
            assertTrue(marker.isFile)
        }
        // Do not sign out, clear the VM, or close the journal. The host must kill this process now.
    }

    @Test fun phaseRestart(): Unit = runBlocking {
        assumeTrue(args.getString("stage5Emulators") == "true" && args.getString("c2ProcessPhase") == "restart")
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        try {
            val session = signIn(runtime)
            val id = marker.readText()
            val fresh = OwnerArchiveAuthenticator.capture(app, runtime, session)
            assertNotEquals(id, "")
            ExportJobJournal.open(app, fresh).use { journal ->
                val recovered = journal.read(id)
                assertEquals(ExportPublicationState.DESTINATION_MAY_EXIST, recovered.checkpoint.state)
                assertTrue(recovered.history.last().recovered)
                try {
                    journal.transition(id, recovered.checkpoint.revision) { it.confirm(fresh.evidence) }
                    fail("Recovered picker attempt resurrected authority")
                } catch (_: IllegalStateException) { }
            }
            val vm = DataManagementProvider.create(app)
            assertNull(vm.state.value.privatePickerAttempt)
            assertNull(vm.state.value.privateConfirmation)
            marker.delete()
        } finally {
            runtime.signOut(); runtime.shutdown(); TestReelioActivity.reset()
        }
    }
}

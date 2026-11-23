package com.boz.reeliov1.data.local

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.TestReelioActivity
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.*
import com.boz.reeliov1.navigation.ReelioDestinations
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith

/** Real production route + Activity Result + DocumentsUI. No destination writer is installed. */
@RunWith(AndroidJUnit4::class)
class RoomExportPickerInstrumentationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private lateinit var runtime: EmulatorSyncRuntime

    @Before fun setup() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        assertTrue(app.packageName.endsWith(".validation"))
        runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        runtime.signOut()
        RoomExportCoordination.pickerResultObserver = null
        TestReelioActivity.reset()
        TestReelioActivity.startDestination = ReelioDestinations.DATA_MANAGEMENT
    }

    @After fun tearDown() = runBlocking {
        TestReelioActivity.reset()
        RoomExportCoordination.pickerResultObserver = null
        runtime.signOut()
        runtime.shutdown()
    }

    private fun id() = UUID.randomUUID().toString()
    private suspend fun signIn(uid: String): AccountSession {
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
        assertEquals(uid, auth.signInWithCustomToken(token).awaitResult().user!!.uid)
        return runtime.start().also { assertEquals(uid, it.uid) }
    }

    private fun launch(vm: DataManagementViewModel): ActivityScenario<TestReelioActivity> {
        TestReelioActivity.dataManagementViewModelProvider = { vm }
        return ActivityScenario.launch(TestReelioActivity::class.java)
    }
    private suspend fun prepare(vm: DataManagementViewModel) {
        compose.onNodeWithText("Export Data").performClick()
        compose.waitUntil(30_000) { vm.state.value.privateConfirmation != null || vm.state.value.issue != null }
        assertNull("Private preparation failed", vm.state.value.issue)
        assertNotNull(vm.state.value.privateConfirmation)
        compose.onNodeWithText("Verified account:", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Archive: reelio-room-portable", substring = true).assertIsDisplayed()
    }
    private suspend fun confirm(vm: DataManagementViewModel) {
        compose.onNodeWithText("Choose destination").performClick()
        compose.waitUntil(10_000) { vm.state.value.privatePickerAttempt != null || vm.state.value.issue != null }
        assertNull(vm.state.value.issue)
        assertNotNull(vm.state.value.privatePickerAttempt)
        pickerVisible()
    }
    private suspend fun idle(vm: DataManagementViewModel) {
        withTimeout(20_000) { while (vm.state.value.busy) delay(20) }
    }
    private fun waitFor(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(100)
        }
        error(message)
    }
    private fun pickerVisible() = waitFor("Real DocumentsUI did not open; foreground=" +
        instrumentation.uiAutomation.rootInActiveWindow?.packageName) {
        instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() in
            setOf("com.google.android.documentsui", "com.android.documentsui")
    }
    private fun save() {
        var openedRoots = false
        var choseDownloads = false
        waitFor("DocumentsUI Save unavailable") {
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@waitFor false
            val nodes = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }.let { pending ->
                buildList {
                    while (pending.isNotEmpty()) {
                        val node = pending.removeFirst(); add(node)
                        for (index in 0 until node.childCount) node.getChild(index)?.let(pending::add)
                    }
                }
            }
            fun click(node: AccessibilityNodeInfo): Boolean {
                var button: AccessibilityNodeInfo? = node
                while (button != null && !button.isClickable) button = button.parent
                return button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
            val save = nodes.firstOrNull {
                it.text?.toString().equals("Save", true) || it.contentDescription?.toString().equals("Save", true)
            }
            if (save != null && save.isEnabled) return@waitFor click(save)
            if (!openedRoots) {
                val roots = nodes.firstOrNull { it.contentDescription?.toString() == "Show roots" }
                if (roots != null && click(roots)) { openedRoots = true; return@waitFor false }
            } else if (!choseDownloads) {
                val downloads = nodes.firstOrNull { it.text?.toString() == "Downloads" }
                if (downloads != null && click(downloads)) { choseDownloads = true; return@waitFor false }
            }
            false
        }
    }
    private fun back() {
        val now = android.os.SystemClock.uptimeMillis()
        instrumentation.uiAutomation.injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true)
        instrumentation.uiAutomation.injectInputEvent(KeyEvent(now, now + 1, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true)
    }
    private suspend fun cancelPicker(vm: DataManagementViewModel) {
        back(); delay(300)
        if (vm.state.value.privatePickerAttempt != null) back()
        waitFor("Picker cancellation was not consumed") { vm.state.value.privatePickerAttempt == null && !vm.state.value.busy }
        assertNull(vm.state.value.privatePickerAttempt)
        assertFalse(vm.state.value.privateDestinationReceived)
        assertNull(vm.state.value.issue)
    }
    private fun bytes(uri: Uri): ByteArray {
        assertTrue(uri.authority in setOf("com.android.providers.downloads.documents", "com.android.externalstorage.documents"))
        return checkNotNull(app.contentResolver.openInputStream(uri)).use { it.readBytes() }
    }
    private fun delete(uri: Uri) { DocumentsContract.deleteDocument(app.contentResolver, uri) }

    @Test fun confirmationCancelThenRealSelectionAndDuplicateResultWriteZeroApplicationBytes(): Unit = runBlocking {
        val a = signIn("c2-selection-${id()}")
        val vm = DataManagementProvider.create(app)
        launch(vm).use {
            prepare(vm)
            compose.onNodeWithText("Cancel").performClick(); idle(vm)
            assertNull(vm.state.value.privateConfirmation)
            assertNull(vm.state.value.privatePickerAttempt)
            prepare(vm); confirm(vm)
            var selected: Uri? = null
            RoomExportCoordination.pickerResultObserver = { selected = it }
            save(); waitFor("Real destination result was not consumed") {
                vm.state.value.privateDestinationReceived && !vm.state.value.busy
            }
            assertTrue(vm.state.value.privateDestinationReceived)
            val uri = checkNotNull(selected)
            try {
                assertArrayEquals("Provider document must remain empty", byteArrayOf(), bytes(uri))
                vm.privatePickerResult(uri); idle(vm) // duplicate real-route callback input
                assertEquals(DataIssue.FILE, vm.state.value.issue)
                assertArrayEquals(byteArrayOf(), bytes(uri))
            } finally { delete(uri) }
        }
        assertNotNull(a)
    }

    @Test fun realPickerCancellationRecordsPossibleProviderEffectWithoutRetry(): Unit = runBlocking {
        signIn("c2-cancel-${id()}")
        val vm = DataManagementProvider.create(app)
        launch(vm).use { prepare(vm); confirm(vm); cancelPicker(vm) }
        assertNull(vm.state.value.privatePickerAttempt)
        assertFalse(vm.state.value.exported)
    }

    @Test fun accountSwitchAndABAReturnRejectOriginalAttemptAndLeaveEmptyDocument(): Unit = runBlocking {
        val a = "c2-aba-A-${id()}"; val b = "c2-aba-B-${id()}"
        for (returnToA in listOf(false, true)) {
            signIn(a)
            val vm = DataManagementProvider.create(app)
            launch(vm).use {
                prepare(vm); confirm(vm)
                signIn(b)
                if (returnToA) signIn(a)
                var selected: Uri? = null
                RoomExportCoordination.pickerResultObserver = { selected = it }
                save(); waitFor("Switched-account result was not consumed") {
                    vm.state.value.issue != null && !vm.state.value.busy
                }
                assertTrue(vm.state.value.issue in setOf(DataIssue.AUTH, DataIssue.FILE))
                assertFalse(vm.state.value.privateDestinationReceived)
                val uri = checkNotNull(selected)
                try { assertArrayEquals(byteArrayOf(), bytes(uri)) } finally { delete(uri) }
            }
        }
    }

    @Test fun sameUidGenerationReplacementRejectsDelayedRealPickerResult(): Unit = runBlocking {
        val session = signIn("c2-generation-${id()}")
        val vm = DataManagementProvider.create(app)
        launch(vm).use {
            prepare(vm); confirm(vm)
            session.db.firebaseSyncDao().session(FirebaseSessionRow(session.uid, id(), true))
            var selected: Uri? = null
            RoomExportCoordination.pickerResultObserver = { selected = it }
            save(); waitFor("Generation-replaced result was not consumed") {
                vm.state.value.issue != null && !vm.state.value.busy
            }
            assertTrue(vm.state.value.issue in setOf(DataIssue.AUTH, DataIssue.FILE))
            val uri = checkNotNull(selected)
            try { assertArrayEquals(byteArrayOf(), bytes(uri)) } finally { delete(uri) }
        }
    }

    @Test fun replacementAccountCannotConfirmPreparedArchive(): Unit = runBlocking {
        signIn("c2-before-A-${id()}")
        val vm = DataManagementProvider.create(app)
        launch(vm).use {
            prepare(vm)
            signIn("c2-before-B-${id()}")
            compose.onNodeWithText("Choose destination").performClick(); idle(vm)
            assertTrue(vm.state.value.issue in setOf(DataIssue.AUTH, DataIssue.FILE))
            assertNull(vm.state.value.privatePickerAttempt)
            assertNotEquals("com.google.android.documentsui", instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString())
        }
    }

    @Test fun activityRecreationRetainsConfirmationAndOutstandingAttemptWithoutRelaunch(): Unit = runBlocking {
        signIn("c2-recreate-${id()}")
        val vm = DataManagementProvider.create(app)
        launch(vm).use { scenario ->
            prepare(vm); scenario.recreate()
            compose.onNodeWithText("Verified account:", substring = true).assertIsDisplayed()
            lateinit var host: TestReelioActivity
            scenario.onActivity { host = it }
            confirm(vm); val attempt = vm.state.value.privatePickerAttempt
            instrumentation.runOnMainSync { host.recreate() }
            pickerVisible()
            assertEquals(attempt, vm.state.value.privatePickerAttempt)
            var selected: Uri? = null
            RoomExportCoordination.pickerResultObserver = { selected = it }
            save(); waitFor("Recreated-host result was not consumed") {
                vm.state.value.privateDestinationReceived && !vm.state.value.busy
            }
            val uri = checkNotNull(selected)
            try { assertArrayEquals(byteArrayOf(), bytes(uri)) } finally { delete(uri) }
        }
    }

}

package com.boz.reeliov1.data.local

import android.app.Application
import android.net.Uri
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.PublicationProbeActivity
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.EmulatorEndpoints
import com.boz.reeliov1.data.sync.EmulatorSyncRuntime
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Actual DocumentsUI + local DocumentsProvider. No backend or Room archive implementation. */
@RunWith(AndroidJUnit4::class)
class ExportPublicationInstrumentationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val resolver get() = app.contentResolver

    private fun waitFor(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(100)
        }
        error(message)
    }
    private fun pickerVisible() {
        waitFor("Real system DocumentsUI did not open") {
            instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()?.let {
                it == "com.google.android.documentsui" || it == "com.android.documentsui"
            } == true
        }
    }
    private fun save() {
        waitFor("System picker Save action unavailable") {
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@waitFor false
            val nodes = root.findAccessibilityNodeInfosByText("Save")
            nodes.any { node ->
                if (!node.text?.toString().equals("Save", ignoreCase = true)) return@any false
                var button: AccessibilityNodeInfo? = node
                while (button != null && !button.isClickable) button = button.parent
                button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
        }
    }
    private fun back() {
        val now = android.os.SystemClock.uptimeMillis()
        assertTrue(instrumentation.uiAutomation.injectInputEvent(
            KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true))
        assertTrue(instrumentation.uiAutomation.injectInputEvent(
            KeyEvent(now, now + 1, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true))
    }
    private fun launchPicker(
        result: CompletableDeferred<Uri?>,
        capture: (PublicationProbeActivity) -> Unit = {}
    ): ActivityScenario<PublicationProbeActivity> {
        PublicationProbeActivity.result = { result.complete(it) }
        return ActivityScenario.launch(PublicationProbeActivity::class.java).also { scenario ->
            scenario.onActivity { capture(it); it.pick("stage7-${UUID.randomUUID()}.zip") }
            pickerVisible()
        }
    }
    private suspend fun idle(vm: DataManagementViewModel) {
        withTimeout(20_000) { while (vm.state.value.busy) delay(10) }
    }
    private suspend fun fixture(block: suspend (EmulatorSyncRuntime) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        assertTrue(app.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        runtime.signOut()
        try { block(runtime) } finally {
            PublicationProbeActivity.result = null
            runtime.signOut(); runtime.shutdown()
        }
    }
    private fun bytes(uri: Uri): ByteArray {
        assertTrue("Expected the emulator's local DocumentsProvider, got ${uri.authority}",
            uri.authority in setOf("com.android.providers.downloads.documents", "com.android.externalstorage.documents"))
        return checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
    }
    private fun delete(uri: Uri) { android.provider.DocumentsContract.deleteDocument(resolver, uri) }
    @Test fun realPickerCancellationAndHostRecreation(): Unit = runBlocking {
        fixture { runtime ->
            runtime.start()
            val vm = withContext(Dispatchers.Main) { DataManagementProvider.create(app) }
            val result = CompletableDeferred<Uri?>()
            val before = PublicationProbeActivity.creations
            lateinit var host: PublicationProbeActivity
            launchPicker(result, capture = { host = it }).use { scenario ->
                // Recreate the actual host while DocumentsUI owns the foreground. Depending
                // on picker window/transitions the host can be PAUSED or STOPPED; use the
                // exact instance captured before launch, not a guessed lifecycle bucket.
                instrumentation.runOnMainSync { host.recreate() }
                waitFor("Host was not recreated") { PublicationProbeActivity.creations > before + 1 }
                pickerVisible()
                back() // First Back can dismiss the filename IME rather than DocumentsUI.
                delay(300)
                if (!result.isCompleted) back()
                waitFor("Cancellation callback absent; foreground=" +
                    instrumentation.uiAutomation.rootInActiveWindow?.packageName) { result.isCompleted }
                assertNull(result.await())
                scenario.onActivity { vm.cancelExport() }
                assertFalse(vm.state.value.exported)
            }
        }
    }

}

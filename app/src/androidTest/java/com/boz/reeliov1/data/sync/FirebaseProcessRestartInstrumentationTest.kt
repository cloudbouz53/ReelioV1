package com.boz.reeliov1.data.sync

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/** Invoked twice by the runner in separate instrumentation processes, while the emulators stay alive. */
@RunWith(AndroidJUnit4::class)
class FirebaseProcessRestartInstrumentationTest {
    @Test fun immediateForceStopNeverCreatesReplacementOwner() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stage5Emulators") == "true")
        val phase = args.getString("stage5RestartPhase")
        assumeTrue(phase == "immediate-seed" || phase == "immediate-restore")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        val file = File(context.noBackupFilesDir, "stage5-immediate-kill-ready")
        if (phase == "immediate-seed") {
            runtime.signOut()
            val s = runtime.start()
            java.io.FileOutputStream(file).use { it.write(s.uid.toByteArray()); it.fd.sync() }
            // External runner force-stops on this marker. No credential-settling sleep.
            kotlinx.coroutines.delay(60_000)
            error("EXTERNAL_FORCE_STOP_REQUIRED")
        } else {
            val expected = file.readText()
            try {
                val result = runCatching { runtime.start() }
                if (result.isSuccess) {
                    assertEquals(expected, result.getOrThrow().uid)
                    println("IMMEDIATE_KILL_RESULT=SAME_UID")
                } else {
                    assertEquals("AUTH_RECOVERY_REQUIRED", result.exceptionOrNull()?.message)
                    assertNull(runtime.session.value)
                    println("IMMEDIATE_KILL_RESULT=RECOVERY_REQUIRED")
                }
                assertEquals(expected, File(context.noBackupFilesDir, "stage5-auth-owner").readText())
            } finally { runtime.signOut(); runtime.shutdown(); file.delete() }
        }
    }
    @Test fun processRestartRetainsSdkUidAndReclaimsDurableMutation() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stage5Emulators") == "true")
        val phase = args.getString("stage5RestartPhase")
        assumeTrue(phase == "seed" || phase == "restore")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        val file = File(context.noBackupFilesDir, "stage5-synthetic-restart-fixture.json")
        if (phase == "seed") {
            runtime.signOut()
            val s = runtime.start()
            val operation = runtime.edit(s, "categories", "process-${UUID.randomUUID()}", buildJsonObject { put("name", "Process restart") })
            val claim = s.store.claim(SystemClock.elapsedRealtime())!!
            // Server commits, but deliberately discard the acknowledgement before any Room receipt apply.
            val request = Request.Builder().url("http://127.0.0.1:8787/mutations")
                .header("Authorization", "Bearer ${runtime.token(s.uid)}")
                .post(claim.envelope.toByteArray().toRequestBody("application/json".toMediaType())).build()
            OkHttpClient.Builder().callTimeout(5, java.util.concurrent.TimeUnit.SECONDS).followRedirects(false).build()
                .newCall(request).execute().use { assertEquals(200, it.code) }
            file.writeText(buildJsonObject { put("uid", s.uid); put("operation", operation); put("envelope", claim.envelope); put("process", claim.process); put("pid", android.os.Process.myPid()) }.toString())
            // Model a normal restart after SDK asynchronous preference persistence has settled.
            // Immediate kill during first credential creation is a separate durability limit, not a normal restart.
            kotlinx.coroutines.delay(2_000)
            // Intentionally do not sign out or fence: process termination must recover the unknown claimed request.
        } else {
            val expected = Json.parseToJsonElement(file.readText()).jsonObject
            assertNotEquals(expected.getValue("pid").jsonPrimitive.int, android.os.Process.myPid())
            val s = runtime.start()
            try {
                assertEquals(expected.getValue("uid").jsonPrimitive.content, s.uid)
                val operation = expected.getValue("operation").jsonPrimitive.content
                val before = s.db.firebaseSyncDao().operation(s.uid, operation)!!
                assertEquals("CLAIMED", before.state)
                assertEquals(expected.getValue("envelope").jsonPrimitive.content, before.envelope)
                runtime.run(s)
                val after = s.db.firebaseSyncDao().operation(s.uid, operation)!!
                assertEquals("ACKED", after.state)
                assertEquals(1L, s.db.firebaseSyncDao().base(s.uid, "categories", after.id)!!.revision)
                assertNotEquals(expected.getValue("process").jsonPrimitive.content, after.process)
            } finally { runtime.signOut(); runtime.shutdown(); file.delete() }
        }
    }
}

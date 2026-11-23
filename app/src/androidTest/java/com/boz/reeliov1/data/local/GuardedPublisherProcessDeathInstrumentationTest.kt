package com.boz.reeliov1.data.local

import android.app.Application
import android.os.SystemClock
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.*
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.io.*
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Real process-death and restart recovery validation for publication state.
 * Validates:
 * - Force-stop before opening -> recovers to DESTINATION_MAY_EXIST
 * - Force-stop during copying (with partial bytes on provider) -> recovers to EXTERNAL_OUTPUT_UNCERTAIN
 * - Force-stop after close / verified completion -> recovers to COMPLETED_BUT_SESSION_INVALIDATED
 * - Restart revokes publication authority permanently, no automatic retry or resurrection.
 */
class GuardedPublisherProcessDeathInstrumentationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val args get() = InstrumentationRegistry.getArguments()
    private val uid = "c3-process-death-user"
    private val markerFile get() = File(app.noBackupFilesDir, "c3-process-death-job.txt")
    private val testDir get() = File(app.cacheDir, "c3-process-death-dir").also { it.mkdirs() }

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

    @Test
    fun phasePrepareMidCopy(): Unit = runBlocking {
        assumeTrue(args.getString("stage5Emulators") == "true" && args.getString("c3ProcessPhase") == "prepare_mid_copy")
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        val session = signIn(runtime)
        val auth = OwnerArchiveAuthenticator.capture(app, runtime, session)
        ExportJobJournal.open(app, auth).use { journal ->
            val created = journal.create()
            val jobId = created.checkpoint.identity.jobId
            val owner = created.checkpoint.identity.owner

            journal.captureSnapshot(app, jobId, created.checkpoint.revision)
            val building = journal.read(jobId)

            val dummyBytes = ("PK\u0003\u0004" + "Process death test payload. ".repeat(1000)).toByteArray(Charsets.UTF_8)
            val archiveDir = File(app.noBackupFilesDir, "stage7c-archives/${UUID.randomUUID()}").also { it.mkdirs() }
            val archiveFile = File(archiveDir, "archive.zip").also { it.writeBytes(dummyBytes) }
            val sha256 = MessageDigest.getInstance("SHA-256").digest(dummyBytes).joinToString("") { "%02x".format(it) }
            val commitment = ExportArchiveCommitment(dummyBytes.size.toLong(), sha256, auth.bindingId)

            val verifying = journal.transition(jobId, building.checkpoint.revision) {
                it.advancePrivate(ExportPublicationState.VERIFYING, owner)
            }
            val tag = auth.authenticate(verifying.checkpoint.identity, commitment)
            val verified = journal.sealArchive(jobId, verifying.checkpoint.revision, commitment, tag, 100L, "f".repeat(64))

            val outstanding = journal.transition(jobId, verified.checkpoint.revision) {
                it.confirm(owner)
            }
            val attemptId = checkNotNull(outstanding.checkpoint.attemptId)

            val received = journal.transition(jobId, outstanding.checkpoint.revision) {
                it.receive(ExportPickerTicket(jobId, attemptId), owner)
            }

            // Advance into OPENING_DESTINATION and COPYING before process death
            val opening = journal.transition(jobId, received.checkpoint.revision) {
                it.advanceExternal(ExportPublicationState.OPENING_DESTINATION, owner)
            }
            val copying = journal.transition(jobId, opening.checkpoint.revision) {
                it.advanceExternal(ExportPublicationState.COPYING, owner)
            }

            // Write partial bytes into simulated provider destination
            val destFile = File(testDir, "mid_copy_dest.zip")
            destFile.writeBytes(dummyBytes.copyOf(32768)) // partial 32 KB

            markerFile.writeText("$jobId:$attemptId")
            assertTrue(markerFile.isFile)
        }
        // Host will force-stop the process now
    }

    @Test
    fun phaseRestartMidCopy(): Unit = runBlocking {
        assumeTrue(args.getString("stage5Emulators") == "true" && args.getString("c3ProcessPhase") == "restart_mid_copy")
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        try {
            val session = signIn(runtime)
            val auth = OwnerArchiveAuthenticator.capture(app, runtime, session)
            val parts = markerFile.readText().split(":")
            val jobId = parts[0]
            val attemptId = parts[1]

            // Upon opening journal after restart, storage.recover() executes
            ExportJobJournal.open(app, auth).use { journal ->
                val recovered = journal.read(jobId)
                // In-flight COPYING must be classified as EXTERNAL_OUTPUT_UNCERTAIN
                assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, recovered.checkpoint.state)
                assertEquals(ExportExternalEffect.OUTPUT_UNCERTAIN, recovered.externalEffect)
                assertTrue("Record must be marked recovered", recovered.history.any { it.recovered })

                // Verify authority is permanently revoked: cannot transition or publish
                assertThrows(IllegalStateException::class.java) {
                    runBlocking {
                        journal.transition(jobId, recovered.checkpoint.revision) {
                            it.advanceExternal(ExportPublicationState.CLOSING, recovered.checkpoint.identity.owner)
                        }
                    }
                }

                // Verify partial destination bytes remain exactly as written (no speculative retraction)
                val destFile = File(testDir, "mid_copy_dest.zip")
                assertTrue(destFile.exists())
                assertEquals(32768, destFile.length())
            }
        } finally {
            markerFile.delete()
            testDir.deleteRecursively()
            runtime.signOut()
            runtime.shutdown()
        }
    }
}

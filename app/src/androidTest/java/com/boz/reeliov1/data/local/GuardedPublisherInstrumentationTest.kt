package com.boz.reeliov1.data.local

import android.app.Application
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Isolated debug instrumentation test suite for GuardedRoomArchivePublisher.
 * Tests:
 * A. Successful publication with exact verified byte transfer and readback verification.
 * B. Authorization races: A -> B, A -> B -> A, same-UID session generation replacement.
 * C. Hostile provider scenarios: partial writes, stream failure, readback corruption, cleanup refusal.
 * D. Destination byte inspection directly through ContentResolver / filesystem.
 */
@RunWith(AndroidJUnit4::class)
class GuardedPublisherInstrumentationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val args get() = InstrumentationRegistry.getArguments()
    private val resolver get() = app.contentResolver

    private suspend fun signIn(runtime: EmulatorSyncRuntime, uid: String): AccountSession {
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

    private fun fixture(block: suspend (EmulatorSyncRuntime) -> Unit) = runBlocking {
        assumeTrue(args.getString("stage5Emulators") == "true")
        assertTrue(app.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        try {
            block(runtime)
        } finally {
            runtime.signOut()
            runtime.shutdown()
        }
    }

    /**
     * Fault-injectable DestinationIoBridge backed by isolated disk files under app.cacheDir.
     */
    private class HostileTestBridge(val baseDir: File) : DestinationIoBridge {
        var failAtOpenOutput: Throwable? = null
        var failAtOpenInput: Throwable? = null
        var failDuringWrite: Throwable? = null
        var failAtClose: Throwable? = null
        var failAtDelete: Boolean = false
        var maxBytesBeforeFailure: Long = Long.MAX_VALUE
        val deletedDestinations = mutableListOf<String>()

        private fun fileFor(destination: String): File {
            val name = destination.substringAfterLast("/")
            return File(baseDir, name)
        }

        override fun openOutputStream(destination: String, mode: String): OutputStream {
            failAtOpenOutput?.let { throw it }
            val file = fileFor(destination)
            val fos = FileOutputStream(file)
            return object : OutputStream() {
                var written = 0L
                override fun write(b: Int) {
                    checkLimit(1)
                    fos.write(b)
                    written++
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    checkLimit(len)
                    fos.write(b, off, len)
                    written += len
                }
                private fun checkLimit(len: Int) {
                    if (written + len > maxBytesBeforeFailure) {
                        throw (failDuringWrite ?: IOException("HOSTILE_DISK_FULL"))
                    }
                }
                override fun flush() = fos.flush()
                override fun close() {
                    failAtClose?.let { throw it }
                    fos.close()
                }
            }
        }

        override fun openInputStream(destination: String): InputStream {
            failAtOpenInput?.let { throw it }
            val file = fileFor(destination)
            if (!file.exists()) throw FileNotFoundException("Missing file: $file")
            return FileInputStream(file)
        }

        override fun deleteDocument(destination: String): Boolean {
            deletedDestinations.add(destination)
            if (failAtDelete) return false
            return fileFor(destination).delete()
        }

        fun readDestinationBytes(destination: String): ByteArray {
            val f = fileFor(destination)
            return if (f.exists()) f.readBytes() else ByteArray(0)
        }
    }

    private suspend fun setupVerifiedJob(
        journal: ExportJobJournal,
        auth: OwnerArchiveAuthenticator,
        archiveFile: File,
        payloadSize: Int = 131072
    ): Pair<ExportJobRecord, String> {
        val created = journal.create()
        val jobId = created.checkpoint.identity.jobId
        val owner = created.checkpoint.identity.owner

        // Advance to BUILDING
        val snapshot = journal.captureSnapshot(app, jobId, created.checkpoint.revision)
        val building = journal.read(jobId)

        // Write synthetic valid ZIP to archiveFile
        val dummyBytes = ("PK\u0003\u0004" + "Guarded publisher instrumentation ZIP test payload. ".repeat(payloadSize / 50))
            .toByteArray(Charsets.UTF_8)
        archiveFile.parentFile?.mkdirs()
        archiveFile.writeBytes(dummyBytes)
        val sha256 = MessageDigest.getInstance("SHA-256").digest(dummyBytes).joinToString("") { "%02x".format(it) }
        val commitment = ExportArchiveCommitment(dummyBytes.size.toLong(), sha256, auth.bindingId)

        // Advance to VERIFYING then seal
        val verifying = journal.transition(jobId, building.checkpoint.revision) {
            it.advancePrivate(ExportPublicationState.VERIFYING, owner)
        }
        val tag = auth.authenticate(verifying.checkpoint.identity, commitment)
        val verified = journal.sealArchive(jobId, verifying.checkpoint.revision, commitment, tag, 100L, "f".repeat(64))

        // Confirm
        val outstanding = journal.transition(jobId, verified.checkpoint.revision) {
            it.confirm(owner)
        }
        val attemptId = checkNotNull(outstanding.checkpoint.attemptId)

        // Receive
        val received = journal.transition(jobId, outstanding.checkpoint.revision) {
            it.receive(ExportPickerTicket(jobId, attemptId), owner)
        }
        return Pair(received, attemptId)
    }

    @Test
    fun successfulPublicationCopiesExactBytesAndVerifiesReadback() = fixture { runtime ->
        val session = signIn(runtime, "test-user-success")
        val auth = OwnerArchiveAuthenticator.capture(app, runtime, session)
        ExportJobJournal.open(app, auth).use { journal ->
            val archiveDir = File(app.noBackupFilesDir, "stage7c-archives/${UUID.randomUUID()}").also { it.mkdirs() }
            val archiveFile = File(archiveDir, "archive.zip")
            val (record, attemptId) = setupVerifiedJob(journal, auth, archiveFile)

            val hostileDir = File(app.cacheDir, "hostile-test-${UUID.randomUUID()}").also { it.mkdirs() }
            val bridge = HostileTestBridge(hostileDir)
            val destination = "content://synthetic.provider/documents/test_target.zip"

            val publisher = GuardedRoomArchivePublisher(
                journal = journal,
                auth = auth,
                privateArchiveFile = archiveFile,
                ioBridge = bridge
            )

            val outcome = publisher.publish(record, attemptId, destination)
            assertTrue("Expected Success, got $outcome", outcome is PublicationOutcome.Success)
            val success = outcome as PublicationOutcome.Success
            assertEquals(archiveFile.length(), success.submittedBytes)
            assertEquals(archiveFile.length(), success.readbackLength)

            // Inspect actual destination bytes
            val destinationBytes = bridge.readDestinationBytes(destination)
            assertEquals(archiveFile.length(), destinationBytes.size.toLong())
            assertArrayEquals(archiveFile.readBytes(), destinationBytes)

            // Verify journal state
            val finalRecord = journal.read(record.checkpoint.identity.jobId)
            assertEquals(ExportPublicationState.VERIFIED_COMPLETION, finalRecord.checkpoint.state)
            assertEquals(ExportExternalEffect.VERIFIED_OUTPUT, finalRecord.externalEffect)
        }
    }

    @Test
    fun accountSwitchDuringCopyStopsWritesAndRecordsUncertainty() = fixture { runtime ->
        val sessionA = signIn(runtime, "user-A")
        val authA = OwnerArchiveAuthenticator.capture(app, runtime, sessionA)
        ExportJobJournal.open(app, authA).use { journalA ->
            val archiveDir = File(app.noBackupFilesDir, "stage7c-archives/${UUID.randomUUID()}").also { it.mkdirs() }
            val archiveFile = File(archiveDir, "archive.zip")
            val (recordA, attemptIdA) = setupVerifiedJob(journalA, authA, archiveFile, payloadSize = 262144) // 256 KB

            val hostileDir = File(app.cacheDir, "hostile-switch-${UUID.randomUUID()}").also { it.mkdirs() }
            val bridge = HostileTestBridge(hostileDir)
            val destination = "content://synthetic.provider/documents/switch_target.zip"

            // Setup bridge to switch account to B after first 64 KB chunk
            val customBridge = object : DestinationIoBridge {
                var written = 0L
                override fun openOutputStream(dest: String, mode: String): OutputStream {
                    val realOut = bridge.openOutputStream(dest, mode)
                    return object : OutputStream() {
                        override fun write(b: Int) {
                            realOut.write(b)
                            written++
                        }
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            realOut.write(b, off, len)
                            written += len
                            if (written >= 65536) {
                                // Switch account to B while publisher is running
                                runBlocking { signIn(runtime, "user-B") }
                            }
                        }
                        override fun flush() = realOut.flush()
                        override fun close() = realOut.close()
                    }
                }
                override fun openInputStream(dest: String): InputStream = bridge.openInputStream(dest)
                override fun deleteDocument(dest: String): Boolean = bridge.deleteDocument(dest)
            }

            val publisher = GuardedRoomArchivePublisher(
                journal = journalA,
                auth = authA,
                privateArchiveFile = archiveFile,
                ioBridge = customBridge
            )

            val outcome = publisher.publish(recordA, attemptIdA, destination, allowBestEffortCleanup = false)
            assertTrue("Expected AuthorizationRevoked, got $outcome", outcome is PublicationOutcome.AuthorizationRevoked)
            val revoked = outcome as PublicationOutcome.AuthorizationRevoked
            assertEquals("SESSION_INVALID_DURING_COPY", revoked.reason)
            assertTrue(revoked.submittedBytes in 65536L..131072L)

            // Inspect actual destination bytes: partial bytes exist because cleanup was disallowed
            val destinationBytes = bridge.readDestinationBytes(destination)
            assertEquals(revoked.submittedBytes, destinationBytes.size.toLong())

            // Signing back into A allows inspecting journal
            val restoredA = signIn(runtime, "user-A")
            val freshAuthA = OwnerArchiveAuthenticator.capture(app, runtime, restoredA)
            ExportJobJournal.open(app, freshAuthA).use { journalA2 ->
                val finalRecord = journalA2.read(recordA.checkpoint.identity.jobId)
                assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, finalRecord.checkpoint.state)
                assertEquals(ExportExternalEffect.OUTPUT_UNCERTAIN, finalRecord.externalEffect)
            }
        }
    }

    @Test
    fun sameUidGenerationReplacementRejectsPublication() = fixture { runtime ->
        val sessionA = signIn(runtime, "user-generation-test")
        val authA = OwnerArchiveAuthenticator.capture(app, runtime, sessionA)
        ExportJobJournal.open(app, authA).use { journalA ->
            val archiveDir = File(app.noBackupFilesDir, "stage7c-archives/${UUID.randomUUID()}").also { it.mkdirs() }
            val archiveFile = File(archiveDir, "archive.zip")
            val (record, attemptId) = setupVerifiedJob(journalA, authA, archiveFile)

            val hostileDir = File(app.cacheDir, "hostile-gen-${UUID.randomUUID()}").also { it.mkdirs() }
            val bridge = HostileTestBridge(hostileDir)
            val destination = "content://synthetic.provider/documents/gen_target.zip"

            // Replace generation under the same UID
            val sessionA2 = signIn(runtime, "user-generation-test")
            assertNotEquals(sessionA.generation, sessionA2.generation)

            val publisher = GuardedRoomArchivePublisher(
                journal = journalA,
                auth = authA,
                privateArchiveFile = archiveFile,
                ioBridge = bridge
            )

            val outcome = publisher.publish(record, attemptId, destination)
            assertTrue("Expected AuthorizationRevoked, got $outcome", outcome is PublicationOutcome.AuthorizationRevoked)
            val revoked = outcome as PublicationOutcome.AuthorizationRevoked
            assertEquals("SESSION_INVALID_AT_ENTRY", revoked.reason)
            assertEquals(0L, revoked.submittedBytes)
            assertEquals(0, bridge.readDestinationBytes(destination).size)
        }
    }

    @Test
    fun hostileProviderWriteFailureAndCleanupRefusalLeavesPartialBytesAndRecordsUncertainty() = fixture { runtime ->
        val session = signIn(runtime, "test-user-hostile")
        val auth = OwnerArchiveAuthenticator.capture(app, runtime, session)
        ExportJobJournal.open(app, auth).use { journal ->
            val archiveDir = File(app.noBackupFilesDir, "stage7c-archives/${UUID.randomUUID()}").also { it.mkdirs() }
            val archiveFile = File(archiveDir, "archive.zip")
            val (record, attemptId) = setupVerifiedJob(journal, auth, archiveFile, payloadSize = 196608)

            val hostileDir = File(app.cacheDir, "hostile-fail-${UUID.randomUUID()}").also { it.mkdirs() }
            val bridge = HostileTestBridge(hostileDir)
            bridge.maxBytesBeforeFailure = 65536 // Fail after 1 chunk
            bridge.failAtDelete = true // Provider refuses delete
            val destination = "content://synthetic.provider/documents/hostile_fail.zip"

            val publisher = GuardedRoomArchivePublisher(
                journal = journal,
                auth = auth,
                privateArchiveFile = archiveFile,
                ioBridge = bridge
            )

            val outcome = publisher.publish(record, attemptId, destination, allowBestEffortCleanup = true)
            assertTrue("Expected ProviderFailure, got $outcome", outcome is PublicationOutcome.ProviderFailure)
            val failure = outcome as PublicationOutcome.ProviderFailure
            assertTrue(failure.submittedBytes in 65536L..131072L)
            assertTrue(failure.cleanupAttempted)
            assertFalse(failure.cleanupSucceeded)

            // Inspect actual destination bytes
            val destinationBytes = bridge.readDestinationBytes(destination)
            assertEquals(failure.submittedBytes, destinationBytes.size.toLong())

            val finalRecord = journal.read(record.checkpoint.identity.jobId)
            assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, finalRecord.checkpoint.state)
            assertEquals(ExportExternalEffect.OUTPUT_UNCERTAIN, finalRecord.externalEffect)
        }
    }

    @Test
    fun readbackDigestMismatchDetectsCorruptionAndRecordsUncertainty() = fixture { runtime ->
        val session = signIn(runtime, "test-user-corrupt-readback")
        val auth = OwnerArchiveAuthenticator.capture(app, runtime, session)
        ExportJobJournal.open(app, auth).use { journal ->
            val archiveDir = File(app.noBackupFilesDir, "stage7c-archives/${UUID.randomUUID()}").also { it.mkdirs() }
            val archiveFile = File(archiveDir, "archive.zip")
            val (record, attemptId) = setupVerifiedJob(journal, auth, archiveFile)

            val hostileDir = File(app.cacheDir, "hostile-corrupt-${UUID.randomUUID()}").also { it.mkdirs() }
            val bridge = HostileTestBridge(hostileDir)
            val destination = "content://synthetic.provider/documents/corrupt_readback.zip"

            val corruptingBridge = object : DestinationIoBridge {
                override fun openOutputStream(dest: String, mode: String): OutputStream = bridge.openOutputStream(dest, mode)
                override fun openInputStream(dest: String): InputStream {
                    // Corrupt the file on disk right before readback opens it
                    val file = File(hostileDir, dest.substringAfterLast("/"))
                    val data = file.readBytes()
                    data[data.size / 2] = (data[data.size / 2].toInt() xor 0xFF).toByte()
                    file.writeBytes(data)
                    return FileInputStream(file)
                }
                override fun deleteDocument(dest: String): Boolean = bridge.deleteDocument(dest)
            }

            val publisher = GuardedRoomArchivePublisher(
                journal = journal,
                auth = auth,
                privateArchiveFile = archiveFile,
                ioBridge = corruptingBridge
            )

            val outcome = publisher.publish(record, attemptId, destination, allowBestEffortCleanup = true)
            assertTrue("Expected ReadbackFailed, got $outcome", outcome is PublicationOutcome.ReadbackFailed)
            val readbackFailed = outcome as PublicationOutcome.ReadbackFailed
            assertTrue(readbackFailed.reason.contains("DIGEST_MISMATCH"))

            val finalRecord = journal.read(record.checkpoint.identity.jobId)
            assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, finalRecord.checkpoint.state)
            assertEquals(ExportExternalEffect.OUTPUT_UNCERTAIN, finalRecord.externalEffect)
        }
    }
}

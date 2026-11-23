package com.boz.reeliov1.data.management

import java.io.*
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * JVM unit tests for GuardedRoomArchivePublisher:
 * - State machine transitions
 * - Bounded writes & chunking
 * - Session fencing & authorization revocation at each boundary
 * - Partial writes and provider failure modes
 * - Readback length/hash verification
 * - Conservative journal uncertainty recording
 */
class GuardedRoomArchivePublisherTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private val owner = ExportSessionEvidence("synthetic-A", "session-A", "gen-A", "proc-A")
    private val bindingId = "binding-UUID-1234"
    private lateinit var archiveFile: File
    private lateinit var testBytes: ByteArray
    private lateinit var testSha256: String
    private var testLength: Long = 0

    // Fake controllable DestinationIoBridge
    private class FakeDestinationBridge : DestinationIoBridge {
        val storage = mutableMapOf<String, ByteArrayOutputStream>()
        var failAtOpenOutput: Throwable? = null
        var failAtOpenInput: Throwable? = null
        var failDuringWrite: Throwable? = null
        var failAtClose: Throwable? = null
        var failAtDelete: Boolean = false
        val deleteCalledFor = mutableListOf<String>()
        var maxBytesAllowedBeforeWriteFailure: Long = Long.MAX_VALUE

        override fun openOutputStream(destination: String, mode: String): OutputStream {
            failAtOpenOutput?.let { throw it }
            val buffer = storage.getOrPut(destination) { ByteArrayOutputStream() }
            return object : OutputStream() {
                var bytesWritten = 0L
                override fun write(b: Int) {
                    checkFailure(1)
                    buffer.write(b)
                    bytesWritten++
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    checkFailure(len)
                    buffer.write(b, off, len)
                    bytesWritten += len
                }
                private fun checkFailure(incoming: Int) {
                    if (bytesWritten + incoming > maxBytesAllowedBeforeWriteFailure) {
                        throw (failDuringWrite ?: IOException("DISK_FULL_INJECTED"))
                    }
                }
                override fun close() {
                    failAtClose?.let { throw it }
                    super.close()
                }
            }
        }

        override fun openInputStream(destination: String): InputStream {
            failAtOpenInput?.let { throw it }
            val data = storage[destination]?.toByteArray() ?: throw FileNotFoundException("URI not found: $destination")
            return ByteArrayInputStream(data)
        }

        override fun deleteDocument(destination: String): Boolean {
            deleteCalledFor.add(destination)
            if (failAtDelete) return false
            storage.remove(destination)
            return true
        }

        fun getBytes(destination: String): ByteArray? = storage[destination]?.toByteArray()
    }

    private class TestGuardedJournal(
        var record: ExportJobRecord,
        val expectedTag: String = "valid-tag"
    ) : GuardedPublisherJournal {
        val transitions = mutableListOf<ExportPublicationState>()
        var simulateCasFailure = false

        override suspend fun read(jobId: String): ExportJobRecord = record

        override suspend fun transition(
            jobId: String,
            revision: Long,
            change: (ExportPublicationCheckpoint) -> ExportPublicationCheckpoint
        ): ExportJobRecord {
            if (simulateCasFailure) error("CAS_CONFLICT")
            val current = record
            val owner = current.checkpoint.identity.owner
            val updated = current.advance(revision, owner, current.updatedAt + 1, change)
            record = updated
            transitions.add(updated.checkpoint.state)
            return updated
        }

        override suspend fun archiveTag(jobId: String): String = expectedTag
    }

    @Before fun setUp() {
        archiveFile = tempFolder.newFile("test_archive.zip")
        testBytes = ("PK\u0003\u0004" + "Synthetic ZIP content for guarded publisher testing. ".repeat(2000)).toByteArray(Charsets.UTF_8)
        archiveFile.writeBytes(testBytes)
        testLength = testBytes.size.toLong()
        val md = MessageDigest.getInstance("SHA-256")
        testSha256 = md.digest(testBytes).joinToString("") { "%02x".format(it) }
    }

    private fun createPreparedRecord(): ExportJobRecord {
        var r = ExportJobRecord.create(owner, 100)
        for (s in listOf(ExportPublicationState.SNAPSHOTTING, ExportPublicationState.BUILDING, ExportPublicationState.VERIFYING)) {
            r = r.advance(r.checkpoint.revision, owner, 101) { it.advancePrivate(s, owner) }
        }
        val commitment = ExportArchiveCommitment(testLength, testSha256, bindingId)
        r = r.advance(3, owner, 102) { it.verified(commitment, owner) }
        r = r.advance(4, owner, 103) { it.confirm(owner) }
        val attemptId = r.checkpoint.attemptId!!
        r = r.advance(5, owner, 104) { it.receive(ExportPickerTicket(r.checkpoint.identity.jobId, attemptId), owner) }
        return r
    }

    private val destinationId = "content://test.authority/document/1"

    @Test fun successfulPublicationCopiesExactBytesAndEnforcesReadback() = runBlocking {
        val record = createPreparedRecord()
        val attemptId = record.checkpoint.attemptId!!
        val journal = TestGuardedJournal(record)
        val bridge = FakeDestinationBridge()

        val publisher = GuardedRoomArchivePublisher(
            journal = journal,
            sessionAuthorizer = { true },
            commitmentVerifier = { _, _, tag -> tag == "valid-tag" },
            ownerBindingId = bindingId,
            privateArchiveFile = archiveFile,
            ioBridge = bridge
        )

        val outcome = publisher.publish(record, attemptId, destinationId)
        assertTrue(outcome is PublicationOutcome.Success)
        val success = outcome as PublicationOutcome.Success
        assertEquals(destinationId, success.destinationUri)
        assertEquals(testLength, success.submittedBytes)
        assertEquals(testLength, success.readbackLength)
        assertEquals(testSha256, success.readbackSha256)

        // Verify destination has identical bytes
        val publishedBytes = bridge.getBytes(destinationId)
        assertNotNull(publishedBytes)
        assertArrayEquals(testBytes, publishedBytes)

        // Verify exact journal state sequence
        assertEquals(
            listOf(
                ExportPublicationState.OPENING_DESTINATION,
                ExportPublicationState.COPYING,
                ExportPublicationState.CLOSING,
                ExportPublicationState.READBACK,
                ExportPublicationState.VERIFIED_COMPLETION
            ),
            journal.transitions
        )
        assertEquals(ExportPublicationState.VERIFIED_COMPLETION, journal.record.checkpoint.state)
        assertEquals(ExportExternalEffect.VERIFIED_OUTPUT, journal.record.externalEffect)
    }

    @Test fun staleAttemptIdIsRejectedWithoutOpeningOrModifyingJournal() = runBlocking {
        val record = createPreparedRecord()
        val journal = TestGuardedJournal(record)
        val bridge = FakeDestinationBridge()

        val publisher = GuardedRoomArchivePublisher(
            journal = journal,
            sessionAuthorizer = { true },
            commitmentVerifier = { _, _, _ -> true },
            ownerBindingId = bindingId,
            privateArchiveFile = archiveFile,
            ioBridge = bridge
        )

        assertThrows(IllegalStateException::class.java) {
            runBlocking { publisher.publish(record, UUID.randomUUID().toString(), destinationId) }
        }
        assertEquals(0, journal.transitions.size)
        assertTrue(bridge.storage.isEmpty())
    }

    @Test fun sessionInvalidAtEntryFailsClosedWithoutExternalSideEffects() = runBlocking {
        val record = createPreparedRecord()
        val attemptId = record.checkpoint.attemptId!!
        val journal = TestGuardedJournal(record)
        val bridge = FakeDestinationBridge()

        val publisher = GuardedRoomArchivePublisher(
            journal = journal,
            sessionAuthorizer = { false }, // Invalid session
            commitmentVerifier = { _, _, _ -> true },
            ownerBindingId = bindingId,
            privateArchiveFile = archiveFile,
            ioBridge = bridge
        )

        val outcome = publisher.publish(record, attemptId, destinationId)
        assertTrue(outcome is PublicationOutcome.AuthorizationRevoked)
        val revoked = outcome as PublicationOutcome.AuthorizationRevoked
        assertEquals("SESSION_INVALID_AT_ENTRY", revoked.reason)
        assertEquals(0L, revoked.submittedBytes)
        assertTrue(bridge.storage.isEmpty())
        // Since state was DESTINATION_RECEIVED, failure produces DESTINATION_MAY_EXIST
        assertEquals(ExportPublicationState.DESTINATION_MAY_EXIST, journal.record.checkpoint.state)
    }

    @Test fun corruptedPrivateSourceRejectsWithoutOpeningDestination() = runBlocking {
        val record = createPreparedRecord()
        val attemptId = record.checkpoint.attemptId!!
        val journal = TestGuardedJournal(record)
        val bridge = FakeDestinationBridge()

        // Tamper with private archive
        archiveFile.writeBytes(testBytes + byteArrayOf(1, 2, 3))

        val publisher = GuardedRoomArchivePublisher(
            journal = journal,
            sessionAuthorizer = { true },
            commitmentVerifier = { _, _, _ -> true },
            ownerBindingId = bindingId,
            privateArchiveFile = archiveFile,
            ioBridge = bridge
        )

        val outcome = publisher.publish(record, attemptId, destinationId)
        assertTrue(outcome is PublicationOutcome.ProviderFailure)
        assertTrue(bridge.storage.isEmpty())
        assertEquals(ExportPublicationState.DESTINATION_MAY_EXIST, journal.record.checkpoint.state)
    }

    @Test fun sessionInvalidBeforeFirstWriteStopsWithZeroBytesAndRecordsUncertainty() = runBlocking {
        val record = createPreparedRecord()
        val attemptId = record.checkpoint.attemptId!!
        val journal = TestGuardedJournal(record)
        val bridge = FakeDestinationBridge()

        var authCount = 0
        val publisher = GuardedRoomArchivePublisher(
            journal = journal,
            sessionAuthorizer = {
                authCount++
                authCount <= 2 // Allow entry check and pre-open check, then invalidate before first write
            },
            commitmentVerifier = { _, _, _ -> true },
            ownerBindingId = bindingId,
            privateArchiveFile = archiveFile,
            ioBridge = bridge
        )

        val outcome = publisher.publish(record, attemptId, destinationId, allowBestEffortCleanup = true)
        assertTrue(outcome is PublicationOutcome.AuthorizationRevoked)
        val revoked = outcome as PublicationOutcome.AuthorizationRevoked
        assertEquals("SESSION_INVALID_BEFORE_FIRST_WRITE", revoked.reason)
        assertEquals(0L, revoked.submittedBytes)
        assertTrue(revoked.cleanupAttempted)
        assertTrue(revoked.cleanupSucceeded)
        // External output uncertain recorded in journal
        assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, journal.record.checkpoint.state)
        assertEquals(ExportExternalEffect.OUTPUT_UNCERTAIN, journal.record.externalEffect)
    }

    @Test fun midStreamWriteFailureRecordsUncertaintyAndRetainsPartialBytesWhenCleanupRefused() = runBlocking {
        val record = createPreparedRecord()
        val attemptId = record.checkpoint.attemptId!!
        val journal = TestGuardedJournal(record)
        val bridge = FakeDestinationBridge()

        bridge.maxBytesAllowedBeforeWriteFailure = 65536 // Fail after 1 chunk
        bridge.failAtDelete = true // Refuse cleanup

        val publisher = GuardedRoomArchivePublisher(
            journal = journal,
            sessionAuthorizer = { true },
            commitmentVerifier = { _, _, _ -> true },
            ownerBindingId = bindingId,
            privateArchiveFile = archiveFile,
            ioBridge = bridge
        )

        val outcome = publisher.publish(record, attemptId, destinationId, allowBestEffortCleanup = true)
        assertTrue(outcome is PublicationOutcome.ProviderFailure)
        val failure = outcome as PublicationOutcome.ProviderFailure
        assertTrue(failure.submittedBytes in 65536L..131072L)
        assertTrue(failure.cleanupAttempted)
        assertFalse(failure.cleanupSucceeded) // Cleanup refused
        // Partial bytes remain in destination storage
        val observedBytes = bridge.getBytes(destinationId)
        assertNotNull(observedBytes)
        assertEquals(failure.submittedBytes, observedBytes!!.size.toLong())
        // Journal is conservative
        assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, journal.record.checkpoint.state)
    }

    @Test fun readbackCorruptionDetectsMismatchAndRecordsUncertainty() = runBlocking {
        val record = createPreparedRecord()
        val attemptId = record.checkpoint.attemptId!!
        val journal = TestGuardedJournal(record)
        val bridge = FakeDestinationBridge()

        // Intercept destination storage before readback to corrupt a byte
        val publisher = GuardedRoomArchivePublisher(
            journal = journal,
            sessionAuthorizer = { true },
            commitmentVerifier = { _, _, _ -> true },
            ownerBindingId = bindingId,
            privateArchiveFile = archiveFile,
            ioBridge = object : DestinationIoBridge {
                override fun openOutputStream(destination: String, mode: String): OutputStream = bridge.openOutputStream(destination, mode)
                override fun openInputStream(destination: String): InputStream {
                    val raw = bridge.getBytes(destination)!!
                    raw[100] = (raw[100].toInt() xor 0xFF).toByte() // Corrupt destination
                    return ByteArrayInputStream(raw)
                }
                override fun deleteDocument(destination: String): Boolean = bridge.deleteDocument(destination)
            }
        )

        val outcome = publisher.publish(record, attemptId, destinationId, allowBestEffortCleanup = true)
        assertTrue(outcome is PublicationOutcome.ReadbackFailed)
        val readbackFailed = outcome as PublicationOutcome.ReadbackFailed
        assertTrue(readbackFailed.reason.contains("DIGEST_MISMATCH"))
        assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, journal.record.checkpoint.state)
    }

    @Test fun sessionInvalidAfterReadbackTransitionsToCompletedButSessionInvalidated() = runBlocking {
        val record = createPreparedRecord()
        val attemptId = record.checkpoint.attemptId!!
        val journal = TestGuardedJournal(record)
        val bridge = FakeDestinationBridge()

        var revokeAtFinalStep = false
        val publisher = GuardedRoomArchivePublisher(
            journal = journal,
            sessionAuthorizer = {
                !revokeAtFinalStep
            },
            commitmentVerifier = { _, _, _ -> true },
            ownerBindingId = bindingId,
            privateArchiveFile = archiveFile,
            ioBridge = object : DestinationIoBridge {
                override fun openOutputStream(destination: String, mode: String): OutputStream = bridge.openOutputStream(destination, mode)
                override fun openInputStream(destination: String): InputStream {
                    // Trigger revocation right after readback succeeds
                    return bridge.openInputStream(destination).also {
                        revokeAtFinalStep = true
                    }
                }
                override fun deleteDocument(destination: String): Boolean = bridge.deleteDocument(destination)
            }
        )

        val outcome = publisher.publish(record, attemptId, destinationId)
        assertTrue(outcome is PublicationOutcome.AuthorizationRevoked)
        val revoked = outcome as PublicationOutcome.AuthorizationRevoked
        assertEquals("SESSION_INVALID_AFTER_READBACK", revoked.reason)
        // Journal must be in COMPLETED_BUT_SESSION_INVALIDATED state
        assertEquals(ExportPublicationState.COMPLETED_BUT_SESSION_INVALIDATED, journal.record.checkpoint.state)
        assertEquals(ExportExternalEffect.VERIFIED_OUTPUT, journal.record.externalEffect)
    }
}

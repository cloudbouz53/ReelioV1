package com.boz.reeliov1.data.management

import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class ArchiveCommitmentEncodingTest {
    private fun id() = UUID.randomUUID().toString()
    private val identity = ExportJobIdentity(id(), ExportSessionEvidence("owner-A", "session", "generation", "process"), id(), id())
    private val commitment = ExportArchiveCommitment(123, "a".repeat(64), id())
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "HmacSHA256") // Synthetic JVM key, not Android owner evidence.
    private fun tag(i: ExportJobIdentity = identity, c: ExportArchiveCommitment = commitment): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(key); doFinal(ArchiveCommitmentEncoding.encode(i, c)) }

    @Test fun everyArchiveAndOwnerFieldChangesAuthenticatedBytes() {
        val expected = tag()
        for (changed in listOf(identity.copy(jobId = id()), identity.copy(snapshotId = id()),
            identity.copy(privateArchiveId = id()), identity.copy(owner = identity.owner.copy(uid = "owner-B")))) {
            assertFalse(expected.contentEquals(tag(changed)))
        }
        for (changed in listOf(commitment.copy(length = 124), commitment.copy(sha256 = "b".repeat(64)),
            commitment.copy(ownerEvidenceId = id()))) assertFalse(expected.contentEquals(tag(c = changed)))
    }

    @Test fun localSessionEvidenceDoesNotBecomeArchiveAuthenticationOrRevivePublication() {
        val replaced = identity.owner.copy(sessionId = "other-session", generation = "other-generation", processId = "other-process")
        // Owner authentication persists across sessions, publication authority does not.
        assertArrayEquals(tag(), tag(identity.copy(owner = replaced)))
        assertThrows(IllegalStateException::class.java) { ExportPublicationCheckpoint(identity).requireSession(replaced) }
    }

    @Test fun encodingIsDeterministicLengthPrefixedAndDomainSeparated() {
        val bytes = ArchiveCommitmentEncoding.encode(identity, commitment)
        assertArrayEquals(bytes, ArchiveCommitmentEncoding.encode(identity, commitment))
        val input = java.io.DataInputStream(bytes.inputStream())
        val domain = ByteArray(input.readInt()).also { input.readFully(it) }.toString(Charsets.UTF_8)
        assertEquals("reelio.stage7c.owner-archive-commitment.v1", domain)
        assertFalse(bytes.contentEquals(identity.owner.uid.toByteArray()))
        assertEquals(32, tag().size)
    }
}

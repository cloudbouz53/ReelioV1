package com.boz.reeliov1.data.management

import org.junit.Assert.*
import org.junit.Test

class ExportJobJournalTest {
    private val owner = ExportSessionEvidence("owner", "session", "generation", "process")
    private fun initial() = ExportJobRecord.create(owner, 100)

    @Test fun creationRetainsRandomImmutableIdentityAndTimestamps() {
        val a = initial(); val b = initial()
        assertNotEquals(a.checkpoint.identity.jobId, b.checkpoint.identity.jobId)
        assertEquals(owner, a.checkpoint.identity.owner)
        assertEquals(100L, a.createdAt)
        assertEquals(a, ExportJobRecord.decode(a.encode()))
    }
    @Test fun ownerGenerationAndProcessReplacementCannotTransition() {
        for (replacement in listOf(owner.copy(uid = "B"), owner.copy(generation = "new"), owner.copy(processId = "new"), owner.copy(sessionId = "A-B-A"))) {
            assertThrows(IllegalStateException::class.java) { initial().advance(0, replacement, 101) { it.advancePrivate(ExportPublicationState.SNAPSHOTTING, replacement) } }
        }
    }
    @Test fun revisionRejectsConcurrentAndStaleTransitions() {
        val next = initial().advance(0, owner, 101) { it.advancePrivate(ExportPublicationState.SNAPSHOTTING, owner) }
        assertThrows(IllegalStateException::class.java) { next.advance(0, owner, 102) { it.advancePrivate(ExportPublicationState.BUILDING, owner) } }
        assertEquals(2, next.history.size)
    }
    @Test fun invalidTransitionAndIdentityReplacementFailClosed() {
        assertThrows(IllegalStateException::class.java) { initial().advance(0, owner, 101) { it.advancePrivate(ExportPublicationState.BUILDING, owner) } }
        assertThrows(IllegalStateException::class.java) { initial().advance(0, owner, 101) { it.copy(identity = initial().checkpoint.identity, revision = 1) } }
    }
    @Test fun corruptedAndTrailingJournalBytesFailClosed() {
        val bytes = initial().encode()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) { ExportJobRecord.decode(bytes) }
        assertThrows(Exception::class.java) { ExportJobRecord.decode(initial().encode() + byteArrayOf(1)) }
        assertThrows(Exception::class.java) { ExportJobRecord.decode(initial().encode().copyOf(12)) }
    }
    @Test fun restartNeverResumesPrivateWork() {
        val recovered = initial().recover(101)
        assertEquals(ExportPublicationState.ABORTED_PRIVATE, recovered.checkpoint.state)
        assertEquals(recovered, recovered.recover(102))
        assertThrows(IllegalStateException::class.java) { recovered.advance(1, owner, 103) { it.confirm(owner) } }
    }
    private fun prepared(): ExportJobRecord {
        var r = initial()
        for (s in listOf(ExportPublicationState.SNAPSHOTTING, ExportPublicationState.BUILDING, ExportPublicationState.VERIFYING)) {
            r = r.advance(r.checkpoint.revision, owner, 101) { it.advancePrivate(s, owner) }
        }
        return r.advance(3, owner, 102) { it.verified(ExportArchiveCommitment(12, "a".repeat(64), "binding"), owner) }
    }
    @Test fun stalePublicationAttemptCannotMutateJob() {
        val r = prepared().advance(4, owner, 103) { it.confirm(owner) }
        assertThrows(IllegalStateException::class.java) { r.advance(5, owner, 104) { it.receive(ExportPickerTicket(initial().checkpoint.identity.jobId, it.attemptId!!), owner) } }
    }
    @Test fun restartConservativelyClassifiesExternalEffects() {
        var r = prepared().advance(4, owner, 103) { it.confirm(owner) }
        assertEquals(ExportExternalEffect.DESTINATION_MAY_EXIST, r.recover(104).externalEffect)
        r = r.advance(5, owner, 104) { it.receive(it.pickerTicket(), owner) }
        r = r.advance(6, owner, 105) { it.advanceExternal(ExportPublicationState.OPENING_DESTINATION, owner) }
        val recovered = r.recover(106)
        assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, recovered.checkpoint.state)
        assertEquals(ExportExternalEffect.OUTPUT_UNCERTAIN, recovered.externalEffect)
    }
}

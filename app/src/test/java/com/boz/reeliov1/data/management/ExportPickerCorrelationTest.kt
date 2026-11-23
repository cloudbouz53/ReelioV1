package com.boz.reeliov1.data.management

import org.junit.Assert.*
import org.junit.Test

class ExportPickerCorrelationTest {
    private val owner = ExportSessionEvidence("A", "capture", "generation", "process")
    private fun prepared(): ExportJobRecord {
        var record = ExportJobRecord.create(owner, 1)
        for (state in listOf(ExportPublicationState.SNAPSHOTTING, ExportPublicationState.BUILDING, ExportPublicationState.VERIFYING)) {
            record = record.advance(record.checkpoint.revision, owner, 2) { it.advancePrivate(state, owner) }
        }
        return record.advance(record.checkpoint.revision, owner, 3) {
            it.verified(ExportArchiveCommitment(10, "a".repeat(64), "binding"), owner)
        }
    }
    private fun confirmed() = prepared().let { r -> r.advance(r.checkpoint.revision, owner, 4) { it.confirm(owner) } }
    private fun rejects(block: () -> Unit) = assertThrows(IllegalStateException::class.java, block)

    @Test fun cannotCaptureBeforeExplicitConfirmation() {
        rejects { ExportPickerCorrelation.capture(prepared(), owner) }
        rejects { ExportPickerCorrelation.capture(ExportJobRecord.create(owner, 1), owner) }
    }
    @Test fun capturesAllOriginalIdentityAndArchiveEvidence() {
        val record = confirmed()
        val correlation = ExportPickerCorrelation.capture(record, owner)
        assertEquals(record.checkpoint.identity, correlation.identity)
        assertEquals(record.checkpoint.commitment, correlation.commitment)
        assertEquals(record.checkpoint.pickerTicket(), correlation.ticket)
        assertEquals(record.checkpoint.revision, correlation.revision)
        assertEquals(ExportPublicationState.DESTINATION_RECEIVED, correlation.receive(record, owner).state)
    }
    @Test fun accountAndSessionReplacementsRejectCaptureAndReceive() {
        val record = confirmed()
        val correlation = ExportPickerCorrelation.capture(record, owner)
        for (replacement in listOf(owner.copy(uid = "B"), owner.copy(sessionId = "A-B-A"),
            owner.copy(generation = "same-uid-sign-in"), owner.copy(processId = "restart"))) {
            rejects { ExportPickerCorrelation.capture(record, replacement) }
            rejects { correlation.receive(record, replacement) }
            rejects { correlation.cancel(record, replacement) }
        }
    }
    @Test fun anotherJobNeverAdoptsAnOldResult() {
        val record = confirmed()
        val correlation = ExportPickerCorrelation.capture(record, owner)
        rejects { correlation.receive(confirmed(), owner) }
    }
    @Test fun sameJobDifferentAttemptRejected() {
        val prepared = prepared()
        val first = prepared.advance(prepared.checkpoint.revision, owner, 4) { it.confirm(owner) }
        val second = prepared.advance(prepared.checkpoint.revision, owner, 4) { it.confirm(owner) }
        val correlation = ExportPickerCorrelation.capture(first, owner)
        assertNotEquals(first.checkpoint.attemptId, second.checkpoint.attemptId)
        rejects { correlation.receive(second, owner) }
    }
    @Test fun duplicateResultRejectedByConsumedJournalRevision() {
        val record = confirmed()
        val correlation = ExportPickerCorrelation.capture(record, owner)
        val consumed = record.advance(record.checkpoint.revision, owner, 5) { correlation.receive(record, owner) }
        rejects { correlation.receive(consumed, owner) }
        rejects { correlation.cancel(consumed, owner) }
        assertEquals(ExportExternalEffect.DESTINATION_MAY_EXIST, consumed.externalEffect)
    }
    @Test fun cancellationIsTerminalAndConservativelyRecordsProviderEffects() {
        val record = confirmed()
        val correlation = ExportPickerCorrelation.capture(record, owner)
        val canceled = record.advance(record.checkpoint.revision, owner, 5) { correlation.cancel(record, owner) }
        assertEquals(ExportPublicationState.DESTINATION_MAY_EXIST, canceled.checkpoint.state)
        assertEquals(ExportExternalEffect.DESTINATION_MAY_EXIST, canceled.externalEffect)
        rejects { correlation.receive(canceled, owner) }
        rejects { ExportPickerCorrelation.capture(canceled, owner) }
    }
    @Test fun recoveredEvidenceNeverRestoresCorrelationAuthority() {
        val record = confirmed()
        val correlation = ExportPickerCorrelation.capture(record, owner)
        val recovered = ExportJobRecord.decode(record.recover(5).encode())
        rejects { correlation.receive(recovered, owner) }
        rejects { ExportPickerCorrelation.capture(recovered, owner) }
    }
    @Test fun changedArchiveCommitmentRejectedEvenWithValidRecordChecksum() {
        val record = confirmed()
        val correlation = ExportPickerCorrelation.capture(record, owner)
        val encoded = record.encode()
        val payload = encoded.copyOf(encoded.size - 32)
        // Same-length UTF payload mutation, then recompute the non-authenticating record checksum.
        val original = "a".repeat(64).toByteArray()
        val offsets = payload.indices.filter { start ->
            start + original.size <= payload.size && original.indices.all { payload[start + it] == original[it] }
        }
        assertTrue(offsets.isNotEmpty())
        offsets.forEach { "b".repeat(64).toByteArray().copyInto(payload, it) }
        val altered = ExportJobRecord.decode(payload + java.security.MessageDigest.getInstance("SHA-256").digest(payload))
        assertNotEquals(record.checkpoint.commitment, altered.checkpoint.commitment)
        rejects { correlation.receive(altered, owner) }
    }
    @Test fun corruptedRecordCannotBeUsedAsCorrelationEvidence() {
        val bytes = confirmed().encode()
        bytes[20] = (bytes[20].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) { ExportJobRecord.decode(bytes) }
    }
}

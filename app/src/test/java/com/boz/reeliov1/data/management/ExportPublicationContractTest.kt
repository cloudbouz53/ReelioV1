package com.boz.reeliov1.data.management

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class ExportPublicationContractTest {
    private val owner = ExportSessionEvidence("synthetic-owner-A", "session-A", "generation-A", "process-A")
    private fun id() = UUID.randomUUID().toString()
    private fun job() = ExportJobIdentity(id(), owner, id(), id())
    private val commitment = ExportArchiveCommitment(12, "a".repeat(64), "synthetic-evidence")

    @Test fun sameUidWithReplacedSessionGenerationOrProcessCannotAuthorizeOldJob() {
        val checkpoint = ExportPublicationCheckpoint(job())
        checkpoint.requireSession(owner)
        for (replacement in listOf(
            owner.copy(uid = "synthetic-owner-B"),
            owner.copy(sessionId = "session-A-after-B"),
            owner.copy(generation = "generation-A-after-signout"),
            owner.copy(processId = "process-after-restart")
        )) assertThrows(IllegalStateException::class.java) { checkpoint.requireSession(replacement) }
    }

    @Test fun oldPickerResultCannotAdoptNewJobEvenWhenAttemptIdAndOwnerMatch() {
        val old = job()
        val attempt = id()
        val newer = ExportPublicationCheckpoint(job(), ExportPublicationState.PICKER_OUTSTANDING, commitment, attempt)
        assertThrows(IllegalStateException::class.java) {
            newer.requirePickerResult(ExportPickerTicket(old.jobId, attempt), owner)
        }
    }

    @Test fun replayAndWrongAttemptCannotConsumePickerResult() {
        val identity = job()
        val attempt = id()
        val waiting = ExportPublicationCheckpoint(identity, ExportPublicationState.PICKER_OUTSTANDING, commitment, attempt)
        waiting.requirePickerResult(ExportPickerTicket(identity.jobId, attempt), owner)
        assertThrows(IllegalStateException::class.java) {
            waiting.requirePickerResult(ExportPickerTicket(identity.jobId, id()), owner)
        }
        assertThrows(IllegalStateException::class.java) {
            waiting.copy(state = ExportPublicationState.DESTINATION_RECEIVED)
                .requirePickerResult(ExportPickerTicket(identity.jobId, attempt), owner)
        }
    }

    @Test fun restartNeverConvertsPossibleExternalEffectsIntoPrivateCancellation() {
        for (state in listOf(ExportPublicationState.PICKER_OUTSTANDING, ExportPublicationState.DESTINATION_RECEIVED)) {
            val checkpoint = ExportPublicationCheckpoint(job(), state, commitment, id())
            assertEquals(ExportPublicationState.DESTINATION_MAY_EXIST, checkpoint.afterProcessDeath().state)
        }
        for (state in listOf(ExportPublicationState.OPENING_DESTINATION, ExportPublicationState.COPYING,
            ExportPublicationState.CLOSING, ExportPublicationState.READBACK)) {
            val checkpoint = ExportPublicationCheckpoint(job(), state, commitment, id())
            assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, checkpoint.afterProcessDeath().state)
        }
    }

    @Test fun confirmationIsSeparateAndEveryPublicationBoundaryIsOrdered() {
        var checkpoint = ExportPublicationCheckpoint(job())
        for (next in listOf(ExportPublicationState.SNAPSHOTTING, ExportPublicationState.BUILDING,
            ExportPublicationState.VERIFYING)) checkpoint = checkpoint.advancePrivate(next, owner)
        checkpoint = checkpoint.verified(commitment, owner)
        assertNull(checkpoint.attemptId)
        assertThrows(IllegalStateException::class.java) { checkpoint.pickerTicket() }
        checkpoint = checkpoint.confirm(owner)
        assertThrows(IllegalStateException::class.java) { checkpoint.confirm(owner) }
        val ticket = checkpoint.pickerTicket()
        checkpoint = checkpoint.receive(ticket, owner)
        assertThrows(IllegalStateException::class.java) { checkpoint.receive(ticket, owner) }
        for (next in listOf(ExportPublicationState.OPENING_DESTINATION, ExportPublicationState.COPYING,
            ExportPublicationState.CLOSING, ExportPublicationState.READBACK)) {
            val previous = checkpoint
            checkpoint = checkpoint.advanceExternal(next, owner)
            assertEquals(previous.revision + 1, checkpoint.revision)
            assertEquals(previous.identity, checkpoint.identity)
            assertEquals(previous.commitment, checkpoint.commitment)
            assertEquals(previous.attemptId, checkpoint.attemptId)
        }
        val completed = checkpoint.completeReadback(commitment.length, commitment.sha256, owner)
        assertEquals(ExportPublicationState.VERIFIED_COMPLETION, completed.state)
        assertEquals(completed, completed.afterProcessDeath())
        assertEquals(ExportPublicationState.COMPLETED_BUT_SESSION_INVALIDATED, completed.invalidated().state)
    }

    @Test fun copyReturnDoesNotEstablishSuccessAndReadbackMustMatchExactly() {
        val identity = job()
        val copying = ExportPublicationCheckpoint(identity, ExportPublicationState.COPYING, commitment, id())
        assertThrows(IllegalStateException::class.java) {
            copying.completeReadback(commitment.length, commitment.sha256, owner)
        }
        val readback = copying.advanceExternal(ExportPublicationState.CLOSING, owner)
            .advanceExternal(ExportPublicationState.READBACK, owner)
        assertThrows(IllegalStateException::class.java) {
            readback.completeReadback(commitment.length - 1, commitment.sha256, owner)
        }
        assertThrows(IllegalStateException::class.java) {
            readback.completeReadback(commitment.length, "b".repeat(64), owner)
        }
        assertEquals(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN, readback.failed().state)
    }

    @Test fun cancellationAndInvalidationPreserveExternalUncertaintyAtEveryBoundary() {
        for (state in ExportPublicationState.entries) {
            val attempt = if (state in listOf(ExportPublicationState.CAPTURED, ExportPublicationState.SNAPSHOTTING,
                ExportPublicationState.BUILDING, ExportPublicationState.VERIFYING, ExportPublicationState.VERIFIED_PRIVATE,
                ExportPublicationState.ABORTED_PRIVATE)) null else id()
            val checkpoint = ExportPublicationCheckpoint(job(), state, commitment, attempt)
            if (state != ExportPublicationState.VERIFIED_COMPLETION) assertEquals(checkpoint.failed(), checkpoint.invalidated())
            assertEquals(checkpoint.failed(), checkpoint.failed().failed())
            assertEquals(checkpoint.failed(), checkpoint.afterProcessDeath())
        }
    }

    @Test fun everyStateChangingActionRejectsReplacementSession() {
        val replacement = owner.copy(generation = "replacement")
        val base = ExportPublicationCheckpoint(job())
        val waiting = base.copy(state = ExportPublicationState.PICKER_OUTSTANDING, commitment = commitment, attemptId = id())
        val readback = waiting.copy(state = ExportPublicationState.READBACK)
        for (action in listOf<() -> Unit>(
            { base.advancePrivate(ExportPublicationState.SNAPSHOTTING, replacement) },
            { base.copy(state = ExportPublicationState.VERIFYING).verified(commitment, replacement) },
            { base.copy(state = ExportPublicationState.VERIFIED_PRIVATE, commitment = commitment).confirm(replacement) },
            { waiting.receive(waiting.pickerTicket(), replacement) },
            { waiting.copy(state = ExportPublicationState.DESTINATION_RECEIVED)
                .advanceExternal(ExportPublicationState.OPENING_DESTINATION, replacement) },
            { readback.completeReadback(commitment.length, commitment.sha256, replacement) }
        )) assertThrows(IllegalStateException::class.java) { action() }
    }

    @Test fun invalidAndSkippedTransitionsFailClosed() {
        val base = ExportPublicationCheckpoint(job())
        assertThrows(IllegalStateException::class.java) { base.advancePrivate(ExportPublicationState.VERIFYING, owner) }
        assertThrows(IllegalStateException::class.java) { base.verified(commitment, owner) }
        assertThrows(IllegalStateException::class.java) { base.confirm(owner) }
        assertThrows(IllegalArgumentException::class.java) { base.copy(state = ExportPublicationState.VERIFIED_PRIVATE) }
        assertThrows(IllegalArgumentException::class.java) {
            base.copy(state = ExportPublicationState.COPYING, commitment = commitment)
        }
        val failed = base.failed()
        assertThrows(IllegalStateException::class.java) { failed.confirm(owner) }
        assertThrows(IllegalStateException::class.java) { failed.advancePrivate(ExportPublicationState.SNAPSHOTTING, owner) }
    }

    @Test fun malformedIdentitiesAndCommitmentsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { job().copy(jobId = "../archive") }
        assertThrows(IllegalArgumentException::class.java) { job().copy(kind = "reelio-backup") }
        assertThrows(IllegalArgumentException::class.java) { job().copy(version = 2) }
        assertThrows(IllegalArgumentException::class.java) { owner.copy(uid = " ") }
        assertThrows(IllegalArgumentException::class.java) { commitment.copy(length = 0) }
        assertThrows(IllegalArgumentException::class.java) { commitment.copy(sha256 = "unsigned-owner") }
        assertThrows(IllegalArgumentException::class.java) { commitment.copy(ownerEvidenceId = "") }
    }

    @Test fun restartAbortsPrivateWorkAndNeverOffersAutomaticPublication() {
        for (state in listOf(ExportPublicationState.CAPTURED, ExportPublicationState.SNAPSHOTTING,
            ExportPublicationState.BUILDING, ExportPublicationState.VERIFYING, ExportPublicationState.VERIFIED_PRIVATE)) {
            val checkpoint = ExportPublicationCheckpoint(job(), state,
                if (state == ExportPublicationState.VERIFIED_PRIVATE) commitment else null)
            val recovered = checkpoint.afterProcessDeath()
            assertEquals(ExportPublicationState.ABORTED_PRIVATE, recovered.state)
            assertEquals(checkpoint.identity, recovered.identity)
            assertEquals(recovered, recovered.afterProcessDeath())
        }
    }
}

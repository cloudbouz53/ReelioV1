package com.boz.reeliov1.data.management

import java.util.UUID

/** Private journal evidence, NOT a credential or a replacement for runtime.access(originalSession). */
internal data class ExportSessionEvidence(
    val uid: String,
    val sessionId: String,
    val generation: String,
    val processId: String
) {
    init { require(listOf(uid, sessionId, generation, processId).all { it.isNotBlank() }) }
}

internal data class ExportJobIdentity(
    val jobId: String,
    val owner: ExportSessionEvidence,
    val snapshotId: String,
    val privateArchiveId: String,
    val kind: String = "reelio-room-portable",
    val version: Int = 1
) {
    init {
        require(listOf(jobId, snapshotId, privateArchiveId).all { UUID.fromString(it).toString() == it })
        require(kind == "reelio-room-portable" && version == 1)
    }
}

/** Local evidence reference only; C1 must independently authenticate the commitment and source. */
internal data class ExportArchiveCommitment(val length: Long, val sha256: String, val ownerEvidenceId: String) {
    init {
        require(length > 0)
        require(sha256.matches(Regex("[0-9a-f]{64}")))
        require(ownerEvidenceId.isNotBlank())
    }
}

internal enum class ExportPublicationState {
    CAPTURED, SNAPSHOTTING, BUILDING, VERIFYING, VERIFIED_PRIVATE,
    PICKER_OUTSTANDING, DESTINATION_RECEIVED, OPENING_DESTINATION, COPYING, CLOSING, READBACK,
    VERIFIED_COMPLETION, ABORTED_PRIVATE, DESTINATION_MAY_EXIST, EXTERNAL_OUTPUT_UNCERTAIN,
    COMPLETED_BUT_SESSION_INVALIDATED
}

internal data class ExportPickerTicket(val jobId: String, val attemptId: String)

/** Pure C0 contract. No persistence, archive verification, URI access, or publication capability. */
internal data class ExportPublicationCheckpoint(
    val identity: ExportJobIdentity,
    val state: ExportPublicationState = ExportPublicationState.CAPTURED,
    val commitment: ExportArchiveCommitment? = null,
    val attemptId: String? = null,
    val revision: Long = 0
) {
    init {
        require(revision >= 0)
        attemptId?.let { require(UUID.fromString(it).toString() == it) }
        if (state in preparedStates) require(commitment != null)
        if (state in externalStates || state == ExportPublicationState.VERIFIED_COMPLETION ||
            state == ExportPublicationState.COMPLETED_BUT_SESSION_INVALIDATED) {
            require(commitment != null && attemptId != null)
        }
        if (state in privateStates) require(attemptId == null)
    }

    fun requireSession(current: ExportSessionEvidence) {
        check(identity.owner == current) { "STALE_EXPORT_SESSION" }
    }

    fun requirePickerResult(ticket: ExportPickerTicket, current: ExportSessionEvidence) {
        requireSession(current)
        check(state == ExportPublicationState.PICKER_OUTSTANDING) { "EXPORT_RESULT_CONSUMED" }
        check(identity.jobId == ticket.jobId && attemptId == ticket.attemptId) { "STALE_EXPORT_ATTEMPT" }
    }

    fun advancePrivate(next: ExportPublicationState, current: ExportSessionEvidence): ExportPublicationCheckpoint {
        requireSession(current)
        val expected = when (state) {
            ExportPublicationState.CAPTURED -> ExportPublicationState.SNAPSHOTTING
            ExportPublicationState.SNAPSHOTTING -> ExportPublicationState.BUILDING
            ExportPublicationState.BUILDING -> ExportPublicationState.VERIFYING
            else -> error("INVALID_EXPORT_TRANSITION")
        }
        check(next == expected) { "INVALID_EXPORT_TRANSITION" }
        return changed(next)
    }

    /** Caller must have authenticated and independently verified the complete private source. */
    fun verified(verified: ExportArchiveCommitment, current: ExportSessionEvidence): ExportPublicationCheckpoint {
        requireSession(current)
        check(state == ExportPublicationState.VERIFYING) { "INVALID_EXPORT_TRANSITION" }
        return copy(state = ExportPublicationState.VERIFIED_PRIVATE, commitment = verified, revision = nextRevision())
    }

    /** Only called in response to explicit confirmation, never from preparation completion. */
    fun confirm(current: ExportSessionEvidence): ExportPublicationCheckpoint {
        requireSession(current)
        check(state == ExportPublicationState.VERIFIED_PRIVATE) { "INVALID_EXPORT_TRANSITION" }
        return copy(state = ExportPublicationState.PICKER_OUTSTANDING,
            attemptId = UUID.randomUUID().toString(), revision = nextRevision())
    }

    fun pickerTicket(): ExportPickerTicket {
        check(state == ExportPublicationState.PICKER_OUTSTANDING) { "INVALID_EXPORT_TRANSITION" }
        return ExportPickerTicket(identity.jobId, checkNotNull(attemptId))
    }

    fun receive(ticket: ExportPickerTicket, current: ExportSessionEvidence): ExportPublicationCheckpoint {
        requirePickerResult(ticket, current)
        return changed(ExportPublicationState.DESTINATION_RECEIVED)
    }

    /** Persist the returned checkpoint BEFORE invoking the corresponding provider operation. */
    fun advanceExternal(next: ExportPublicationState, current: ExportSessionEvidence): ExportPublicationCheckpoint {
        requireSession(current)
        val expected = when (state) {
            ExportPublicationState.DESTINATION_RECEIVED -> ExportPublicationState.OPENING_DESTINATION
            ExportPublicationState.OPENING_DESTINATION -> ExportPublicationState.COPYING
            ExportPublicationState.COPYING -> ExportPublicationState.CLOSING
            ExportPublicationState.CLOSING -> ExportPublicationState.READBACK
            else -> error("INVALID_EXPORT_TRANSITION")
        }
        check(next == expected) { "INVALID_EXPORT_TRANSITION" }
        return changed(next)
    }

    /** Copy return alone cannot call this: successful close and full destination readback are required. */
    fun completeReadback(length: Long, sha256: String, current: ExportSessionEvidence): ExportPublicationCheckpoint {
        requireSession(current)
        check(state == ExportPublicationState.READBACK) { "INVALID_EXPORT_TRANSITION" }
        check(commitment?.let { it.length == length && it.sha256 == sha256 } == true) { "EXPORT_READBACK_MISMATCH" }
        return changed(ExportPublicationState.VERIFIED_COMPLETION)
    }

    /** Cancellation is NOT rollback. A failed open may already have truncated a document. */
    fun failed(): ExportPublicationCheckpoint = when (state) {
        in privateStates -> changed(ExportPublicationState.ABORTED_PRIVATE)
        ExportPublicationState.PICKER_OUTSTANDING, ExportPublicationState.DESTINATION_RECEIVED ->
            changed(ExportPublicationState.DESTINATION_MAY_EXIST)
        ExportPublicationState.OPENING_DESTINATION, ExportPublicationState.COPYING,
        ExportPublicationState.CLOSING, ExportPublicationState.READBACK ->
            changed(ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN)
        else -> this
    }

    fun invalidated(): ExportPublicationCheckpoint = if (state == ExportPublicationState.VERIFIED_COMPLETION)
        changed(ExportPublicationState.COMPLETED_BUT_SESSION_INVALIDATED) else failed()

    /** Recovery is classification only. It NEVER produces a resumable external operation. */
    fun afterProcessDeath(): ExportPublicationCheckpoint = failed()

    private fun nextRevision() = Math.addExact(revision, 1L)
    private fun changed(next: ExportPublicationState) = copy(state = next, revision = nextRevision())

    companion object {
        private val privateStates = setOf(ExportPublicationState.CAPTURED, ExportPublicationState.SNAPSHOTTING,
            ExportPublicationState.BUILDING, ExportPublicationState.VERIFYING, ExportPublicationState.VERIFIED_PRIVATE)
        private val preparedStates = setOf(ExportPublicationState.VERIFIED_PRIVATE)
        private val externalStates = setOf(ExportPublicationState.PICKER_OUTSTANDING,
            ExportPublicationState.DESTINATION_RECEIVED, ExportPublicationState.OPENING_DESTINATION,
            ExportPublicationState.COPYING, ExportPublicationState.CLOSING, ExportPublicationState.READBACK,
            ExportPublicationState.DESTINATION_MAY_EXIST, ExportPublicationState.EXTERNAL_OUTPUT_UNCERTAIN)
    }
}

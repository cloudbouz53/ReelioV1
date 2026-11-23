package com.boz.reeliov1.data.management

enum class ResetJobState {
    CREATED,
    OWNER_VERIFIED,
    CONFIRMATION_PENDING,
    QUIESCING_SYNC,
    READY_TO_RESET,
    RESETTING,
    DATABASE_RESET_COMMITTED,
    CACHE_CLEANUP_PENDING,
    COMPLETED,
    INTERRUPTED,
    FAILED
}

internal data class ResetJobIdentity(
    val resetJobId: String,
    val owner: ExportSessionEvidence
)

internal data class ResetJobCheckpoint(
    val state: ResetJobState,
    val revision: Long,
    val session: ExportSessionEvidence
)

internal data class ResetJobRecord(
    val identity: ResetJobIdentity,
    val checkpoint: ResetJobCheckpoint,
    val resetEpoch: Long?,
    val deletedReelsCount: Int?,
    val deletedCategoriesCount: Int?,
    val deletedNotesCount: Int?,
    val deletedMembershipsCount: Int?,
    val deletedAliasesCount: Int?,
    val deletedConflictsCount: Int?,
    val deletedMutationsCount: Int?,
    val deletedTombstonesCount: Int?,
    val deletedSyncBasesCount: Int?,
    val deletedSyncDraftsCount: Int?,
    val deletedSyncOutboxCount: Int?,
    val deletedLocalNotesCount: Int?,
    val deletedCompletionsCount: Int?,
    val cleanedFilesCount: Int?,
    val failureReason: String?
) {
    fun advance(nextState: ResetJobState, evidence: ExportSessionEvidence): ResetJobRecord {
        check(evidence == checkpoint.session) { "RESET_SESSION_REVOKED" }
        return copy(
            checkpoint = ResetJobCheckpoint(nextState, checkpoint.revision + 1, evidence)
        )
    }

    fun failed(reason: String): ResetJobRecord =
        copy(
            checkpoint = ResetJobCheckpoint(ResetJobState.FAILED, checkpoint.revision + 1, checkpoint.session),
            failureReason = reason
        )

    fun interrupted(reason: String): ResetJobRecord =
        copy(
            checkpoint = ResetJobCheckpoint(ResetJobState.INTERRUPTED, checkpoint.revision + 1, checkpoint.session),
            failureReason = reason
        )
}

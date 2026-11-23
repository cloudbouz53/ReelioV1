package com.boz.reeliov1.data.management

enum class ImportJobState {
    CREATED,
    STAGING,
    VERIFYING,
    VERIFIED_PRIVATE,
    CONFLICT_CHECK,
    READY_TO_COMMIT,
    COMMITTING,
    COMPLETED,
    FAILED,
    CANCELLED
}

internal data class ImportJobIdentity(
    val importJobId: String,
    val owner: ExportSessionEvidence,
    val stagingDirId: String
)

internal data class ImportJobCheckpoint(
    val state: ImportJobState,
    val revision: Long,
    val session: ExportSessionEvidence
)

internal data class ImportJobRecord(
    val identity: ImportJobIdentity,
    val checkpoint: ImportJobCheckpoint,
    val sourceUriString: String?,
    val stagingZipSha256: String?,
    val stagingZipLength: Long?,
    val parsedEntriesCount: Int?,
    val failureReason: String?
) {
    fun advance(nextState: ImportJobState, evidence: ExportSessionEvidence): ImportJobRecord {
        check(evidence == checkpoint.session) { "IMPORT_SESSION_REVOKED" }
        return copy(
            checkpoint = ImportJobCheckpoint(nextState, checkpoint.revision + 1, evidence)
        )
    }

    fun failed(reason: String): ImportJobRecord =
        copy(
            checkpoint = ImportJobCheckpoint(ImportJobState.FAILED, checkpoint.revision + 1, checkpoint.session),
            failureReason = reason
        )

    fun cancelled(): ImportJobRecord =
        copy(
            checkpoint = ImportJobCheckpoint(ImportJobState.CANCELLED, checkpoint.revision + 1, checkpoint.session)
        )
}

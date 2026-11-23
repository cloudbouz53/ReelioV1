package com.boz.reeliov1.data.management

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class ResetJobRecordTest {

    private fun sampleEvidence(uid: String = "user-123"): ExportSessionEvidence =
        ExportSessionEvidence(
            uid = uid,
            sessionId = "session-abc",
            generation = "gen-1",
            processId = "proc-1"
        )

    @Test
    fun advanceIncrementsRevisionAndUpdatesState() {
        val evidence = sampleEvidence()
        val identity = ResetJobIdentity("job-1", evidence)
        val initial = ResetJobRecord(
            identity = identity,
            checkpoint = ResetJobCheckpoint(ResetJobState.CREATED, 1L, evidence),
            resetEpoch = null,
            deletedReelsCount = null,
            deletedCategoriesCount = null,
            deletedNotesCount = null,
            deletedMembershipsCount = null,
            deletedAliasesCount = null,
            deletedConflictsCount = null,
            deletedMutationsCount = null,
            deletedTombstonesCount = null,
            deletedSyncBasesCount = null,
            deletedSyncDraftsCount = null,
            deletedSyncOutboxCount = null,
            deletedLocalNotesCount = null,
            deletedCompletionsCount = null,
            cleanedFilesCount = null,
            failureReason = null
        )

        val advanced = initial.advance(ResetJobState.OWNER_VERIFIED, evidence)
        assertEquals(ResetJobState.OWNER_VERIFIED, advanced.checkpoint.state)
        assertEquals(2L, advanced.checkpoint.revision)
        assertEquals(evidence, advanced.checkpoint.session)
    }

    @Test
    fun advanceRejectsMismatchedEvidence() {
        val evidence1 = sampleEvidence("user-1")
        val evidence2 = sampleEvidence("user-2")
        val identity = ResetJobIdentity("job-1", evidence1)
        val initial = ResetJobRecord(
            identity = identity,
            checkpoint = ResetJobCheckpoint(ResetJobState.CREATED, 1L, evidence1),
            resetEpoch = null,
            deletedReelsCount = null,
            deletedCategoriesCount = null,
            deletedNotesCount = null,
            deletedMembershipsCount = null,
            deletedAliasesCount = null,
            deletedConflictsCount = null,
            deletedMutationsCount = null,
            deletedTombstonesCount = null,
            deletedSyncBasesCount = null,
            deletedSyncDraftsCount = null,
            deletedSyncOutboxCount = null,
            deletedLocalNotesCount = null,
            deletedCompletionsCount = null,
            cleanedFilesCount = null,
            failureReason = null
        )

        val err = assertThrows(IllegalStateException::class.java) {
            initial.advance(ResetJobState.OWNER_VERIFIED, evidence2)
        }
        assertTrue(err.message!!.contains("RESET_SESSION_REVOKED"))
    }

    @Test
    fun advanceRejectsSameUidDifferentGeneration() {
        val evidence1 = ExportSessionEvidence("user-1", "session-1", "gen-1", "proc-1")
        val evidence2 = ExportSessionEvidence("user-1", "session-1", "gen-2", "proc-1")
        val identity = ResetJobIdentity("job-1", evidence1)
        val initial = ResetJobRecord(
            identity = identity,
            checkpoint = ResetJobCheckpoint(ResetJobState.CREATED, 1L, evidence1),
            resetEpoch = null,
            deletedReelsCount = null,
            deletedCategoriesCount = null,
            deletedNotesCount = null,
            deletedMembershipsCount = null,
            deletedAliasesCount = null,
            deletedConflictsCount = null,
            deletedMutationsCount = null,
            deletedTombstonesCount = null,
            deletedSyncBasesCount = null,
            deletedSyncDraftsCount = null,
            deletedSyncOutboxCount = null,
            deletedLocalNotesCount = null,
            deletedCompletionsCount = null,
            cleanedFilesCount = null,
            failureReason = null
        )

        val err = assertThrows(IllegalStateException::class.java) {
            initial.advance(ResetJobState.OWNER_VERIFIED, evidence2)
        }
        assertTrue(err.message!!.contains("RESET_SESSION_REVOKED"))
    }

    @Test
    fun failureRecordsReasonAndIncrementsRevision() {
        val evidence = sampleEvidence()
        val identity = ResetJobIdentity("job-1", evidence)
        val initial = ResetJobRecord(
            identity = identity,
            checkpoint = ResetJobCheckpoint(ResetJobState.RESETTING, 5L, evidence),
            resetEpoch = 123456L,
            deletedReelsCount = null,
            deletedCategoriesCount = null,
            deletedNotesCount = null,
            deletedMembershipsCount = null,
            deletedAliasesCount = null,
            deletedConflictsCount = null,
            deletedMutationsCount = null,
            deletedTombstonesCount = null,
            deletedSyncBasesCount = null,
            deletedSyncDraftsCount = null,
            deletedSyncOutboxCount = null,
            deletedLocalNotesCount = null,
            deletedCompletionsCount = null,
            cleanedFilesCount = null,
            failureReason = null
        )

        val failed = initial.failed("SQLITE_IO_ERROR")
        assertEquals(ResetJobState.FAILED, failed.checkpoint.state)
        assertEquals(6L, failed.checkpoint.revision)
        assertEquals("SQLITE_IO_ERROR", failed.failureReason)
    }

    @Test
    fun interruptedRecordsReasonAndIncrementsRevision() {
        val evidence = sampleEvidence()
        val identity = ResetJobIdentity("job-1", evidence)
        val initial = ResetJobRecord(
            identity = identity,
            checkpoint = ResetJobCheckpoint(ResetJobState.QUIESCING_SYNC, 3L, evidence),
            resetEpoch = 123456L,
            deletedReelsCount = null,
            deletedCategoriesCount = null,
            deletedNotesCount = null,
            deletedMembershipsCount = null,
            deletedAliasesCount = null,
            deletedConflictsCount = null,
            deletedMutationsCount = null,
            deletedTombstonesCount = null,
            deletedSyncBasesCount = null,
            deletedSyncDraftsCount = null,
            deletedSyncOutboxCount = null,
            deletedLocalNotesCount = null,
            deletedCompletionsCount = null,
            cleanedFilesCount = null,
            failureReason = null
        )

        val interrupted = initial.interrupted("PROCESS_DEATH_DETECTED")
        assertEquals(ResetJobState.INTERRUPTED, interrupted.checkpoint.state)
        assertEquals(4L, interrupted.checkpoint.revision)
        assertEquals("PROCESS_DEATH_DETECTED", interrupted.failureReason)
    }
}

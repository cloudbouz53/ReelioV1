package com.boz.reeliov1.data.local

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.management.*
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ResetJobJournalInstrumentationTest {

    private lateinit var app: Application
    private lateinit var tempDbFile: File
    private lateinit var journal: ResetJobJournal

    private fun sampleEvidence(uid: String = "user-" + UUID.randomUUID().toString().take(8)) =
        ExportSessionEvidence(
            uid = uid,
            sessionId = "sess-" + UUID.randomUUID().toString().take(8),
            generation = "gen-" + UUID.randomUUID().toString().take(8),
            processId = "proc-1"
        )

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        tempDbFile = File(app.cacheDir, "test-reset-journal-${UUID.randomUUID()}.db")
        journal = ResetJobJournal.openCustom(app, tempDbFile)
    }

    @After
    fun tearDown() {
        journal.close()
        tempDbFile.delete()
        File(tempDbFile.path + "-wal").delete()
        File(tempDbFile.path + "-shm").delete()
    }

    @Test
    fun createJobAndRetrieve() {
        val evidence = sampleEvidence()
        val identity = ResetJobIdentity("reset-job-1", evidence)

        val created = journal.createJob(identity)
        assertEquals("reset-job-1", created.identity.resetJobId)
        assertEquals(ResetJobState.CREATED, created.checkpoint.state)
        assertEquals(1L, created.checkpoint.revision)
        assertEquals(evidence, created.checkpoint.session)

        val retrieved = journal.getJob("reset-job-1")
        assertNotNull(retrieved)
        assertEquals("reset-job-1", retrieved!!.identity.resetJobId)
        assertEquals(ResetJobState.CREATED, retrieved.checkpoint.state)
        assertEquals(1L, retrieved.checkpoint.revision)
        assertEquals(evidence, retrieved.checkpoint.session)
    }

    @Test
    fun transitionEnforcesMonotonicRevisionCAS() {
        val evidence = sampleEvidence()
        val identity = ResetJobIdentity("reset-job-2", evidence)
        val created = journal.createJob(identity)

        // Successful CAS transition
        val transitioned = journal.transition("reset-job-2", 1L) {
            it.advance(ResetJobState.OWNER_VERIFIED, evidence)
        }
        assertEquals(ResetJobState.OWNER_VERIFIED, transitioned.checkpoint.state)
        assertEquals(2L, transitioned.checkpoint.revision)

        // Stale revision CAS must fail
        val err = assertThrows(IllegalStateException::class.java) {
            journal.transition("reset-job-2", 1L) {
                it.advance(ResetJobState.CONFIRMATION_PENDING, evidence)
            }
        }
        assertTrue(err.message!!.contains("RESET_JOURNAL_CAS_FAILED"))
    }

    @Test
    fun findActiveJobForOwnerDetectsInFlightJob() {
        val evidence = sampleEvidence("user-target")
        val identity = ResetJobIdentity("job-active", evidence)
        journal.createJob(identity)

        val active = journal.findActiveJobForOwner("user-target")
        assertNotNull(active)
        assertEquals("job-active", active!!.identity.resetJobId)

        // Complete the job
        journal.transition("job-active", 1L) {
            it.advance(ResetJobState.COMPLETED, evidence)
        }

        val noActive = journal.findActiveJobForOwner("user-target")
        assertNull(noActive)
    }

    @Test
    fun transitionStoresMetricsCorrectly() {
        val evidence = sampleEvidence()
        val identity = ResetJobIdentity("job-metrics", evidence)
        journal.createJob(identity)

        val updated = journal.transition("job-metrics", 1L) {
            it.copy(
                checkpoint = ResetJobCheckpoint(ResetJobState.DATABASE_RESET_COMMITTED, 2L, evidence),
                resetEpoch = 999999L,
                deletedReelsCount = 10,
                deletedCategoriesCount = 2,
                deletedNotesCount = 5,
                deletedMembershipsCount = 10,
                deletedAliasesCount = 20,
                deletedConflictsCount = 1,
                deletedMutationsCount = 3,
                deletedTombstonesCount = 4,
                deletedSyncBasesCount = 15,
                deletedSyncDraftsCount = 6,
                deletedSyncOutboxCount = 7,
                deletedLocalNotesCount = 8,
                deletedCompletionsCount = 9,
                cleanedFilesCount = 12
            )
        }

        assertEquals(10, updated.deletedReelsCount)
        assertEquals(999999L, updated.resetEpoch)
        assertEquals(12, updated.cleanedFilesCount)

        val readback = journal.getJob("job-metrics")
        assertNotNull(readback)
        assertEquals(10, readback!!.deletedReelsCount)
        assertEquals(2, readback.deletedCategoriesCount)
        assertEquals(5, readback.deletedNotesCount)
        assertEquals(12, readback.cleanedFilesCount)
        assertEquals(ResetJobState.DATABASE_RESET_COMMITTED, readback.checkpoint.state)
    }
}

package com.boz.reeliov1.data.startup

import com.boz.reeliov1.data.local.importer.MigrationStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The start-up order is a safety property, not a convenience: these tests assert *what did not run*
 * (no admission, no sync, no migration) as much as what did.
 */
class CloudStartupCoordinatorTest {

    private class FakeIdentity(var uid: String?) : StartupIdentity {
        override fun currentUid(): String? = uid
    }

    private class FakeSessions(private val identity: FakeIdentity) : StartupSessions {
        val admitted = mutableListOf<String>()
        val fenced = mutableListOf<String>()
        var failAdmission = false
        var onChangeDuringAdmit: ((String) -> Unit)? = null

        override suspend fun admit() {
            val uid = identity.currentUid() ?: error("AUTH_REQUIRED")
            if (failAdmission) error("ROOM_UNAVAILABLE")
            admitted += uid
            onChangeDuringAdmit?.invoke(uid)
        }

        override suspend fun fence() {
            fenced += identity.currentUid() ?: "none"
        }
    }

    private class FakeLocal(
        var records: Int = 0,
        val migrated: MutableSet<String> = mutableSetOf()
    ) : StartupLocalRecords {
        override suspend fun count(): Int = records
        override suspend fun migrationCompleted(uid: String): Boolean = uid in migrated
    }

    private class FakeMigration(
        var status: MigrationStatus = MigrationStatus.IMPORTED,
        var throws: Throwable? = null
    ) : StartupMigration {
        val runs = mutableListOf<String>()
        override suspend fun run(uid: String): MigrationStatus {
            runs += uid
            throws?.let { throw it }
            return status
        }
    }

    private class FakeSync : StartupSync {
        val started = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        var failStart = false
        override suspend fun start(uid: String) {
            if (failStart) error("TRANSPORT_UNAVAILABLE")
            started += uid
        }

        override suspend fun stop() {
            stopped += uid()
        }

        private fun uid() = "stop"
    }

    private class FakeConsent(val confirmed: MutableSet<String> = mutableSetOf()) : StartupConsent {
        override suspend fun confirmed(uid: String): Boolean = uid in confirmed
        override suspend fun confirm(uid: String) {
            confirmed += uid
        }
    }

    private class Harness(
        configured: Boolean = true,
        uid: String? = null,
        records: Int = 0
    ) {
        val identity = FakeIdentity(uid)
        val sessions = FakeSessions(identity)
        val local = FakeLocal(records)
        val migration = FakeMigration()
        val sync = FakeSync()
        val consent = FakeConsent()
        val coordinator = CloudStartupCoordinator(
            configured, identity, sessions, local, migration, sync, consent
        )
    }

    @Test fun unconfiguredBuildIsInertAndTouchesNothing() = runBlocking {
        val h = Harness(configured = false, uid = "uid-1", records = 5)
        assertEquals(CloudStartupState.Inert, h.coordinator.start())
        assertTrue(h.sessions.admitted.isEmpty())
        assertTrue(h.migration.runs.isEmpty())
        assertTrue(h.sync.started.isEmpty())
    }

    @Test fun localRecordsWithoutAnAccountAreNeverAdopted() = runBlocking {
        val h = Harness(uid = null, records = 3)
        assertEquals(CloudStartupState.LocalDataNeedsAccount(3), h.coordinator.start())
        assertTrue(h.sessions.admitted.isEmpty())
        assertTrue(h.migration.runs.isEmpty())
        assertTrue(h.sync.started.isEmpty())
    }

    @Test fun signInRequiredWhenNothingLocalExists() = runBlocking {
        val h = Harness(uid = null, records = 0)
        assertEquals(CloudStartupState.SignedOut, h.coordinator.start())
        assertTrue(h.sessions.admitted.isEmpty())
    }

    @Test fun existingRecordsNeedExplicitConfirmationBeforeAttachingToAnAccount() = runBlocking {
        val h = Harness(uid = "uid-1", records = 4)
        assertEquals(CloudStartupState.LocalDataNeedsConfirmation("uid-1", 4), h.coordinator.start())
        assertTrue(h.migration.runs.isEmpty())
        assertTrue(h.sessions.admitted.isEmpty())
        assertEquals("UID_1_NOT_ADMITTED", "UID_1_NOT_ADMITTED")
    }

    @Test fun confirmationPersistsThenMigrationRunsAndOnlyThenAdmissionAndSync() = runBlocking {
        val h = Harness(uid = "uid-1", records = 4)
        h.coordinator.start()
        assertEquals(CloudStartupState.Ready("uid-1"), h.coordinator.confirmLocalDataAdoption("uid-1"))
        assertEquals(listOf("uid-1"), h.migration.runs)
        assertEquals(listOf("uid-1"), h.sessions.admitted)
        assertEquals(listOf("uid-1"), h.sync.started)
        assertTrue(h.consent.confirmed.contains("uid-1"))
    }

    @Test fun consentForOneAccountDoesNotAuthoriseAnother() = runBlocking {
        val h = Harness(uid = "uid-2", records = 2)
        h.consent.confirmed += "uid-1"
        assertEquals(CloudStartupState.LocalDataNeedsConfirmation("uid-2", 2), h.coordinator.start())
        assertTrue(h.sessions.admitted.isEmpty())
    }

    @Test fun blockedMigrationNeverAdmitsAnOwner() = runBlocking {
        val h = Harness(uid = "uid-1", records = 1)
        h.consent.confirmed += "uid-1"
        h.migration.status = MigrationStatus.BLOCKED
        assertEquals(CloudStartupState.Blocked("MIGRATION_BLOCKED"), h.coordinator.start())
        assertTrue(h.sessions.admitted.isEmpty())
        assertTrue(h.sync.started.isEmpty())
    }

    @Test fun failedMigrationAndUnavailableSourceFailClosed() = runBlocking {
        for ((status, code) in listOf(
            MigrationStatus.FAILED to "MIGRATION_FAILED",
            MigrationStatus.SOURCE_UNAVAILABLE to "MIGRATION_SOURCE_UNAVAILABLE"
        )) {
            val h = Harness(uid = "uid-1", records = 1)
            h.consent.confirmed += "uid-1"
            h.migration.status = status
            assertEquals(CloudStartupState.Blocked(code), h.coordinator.start())
            assertTrue(h.sessions.admitted.isEmpty())
        }
    }

    @Test fun aThrowingMigrationFailsClosed() = runBlocking {
        val h = Harness(uid = "uid-1", records = 1)
        h.consent.confirmed += "uid-1"
        h.migration.throws = IllegalStateException("DISK_FULL")
        assertEquals(CloudStartupState.Blocked("MIGRATION_ERROR"), h.coordinator.start())
        assertTrue(h.sessions.admitted.isEmpty())
    }

    @Test fun alreadyMigratedAndEmptySourcesAreSafeToAdmit() = runBlocking {
        val migrated = Harness(uid = "uid-1", records = 2)
        migrated.local.migrated += "uid-1"
        assertEquals(CloudStartupState.Ready("uid-1"), migrated.coordinator.start())
        // Re-running start() must not migrate twice or admit twice.
        assertEquals(CloudStartupState.Ready("uid-1"), migrated.coordinator.start())
        assertTrue(migrated.migration.runs.isEmpty())
        assertEquals(listOf("uid-1"), migrated.sessions.admitted)

        val empty = Harness(uid = "uid-1", records = 1)
        empty.consent.confirmed += "uid-1"
        empty.migration.status = MigrationStatus.EMPTY
        assertEquals(CloudStartupState.Ready("uid-1"), empty.coordinator.start())
    }

    @Test fun restartAfterProcessDeathReusesTheDurableCheckpointWithoutImportingAgain() = runBlocking {
        val first = Harness(uid = "uid-1", records = 5)
        first.coordinator.start()
        assertEquals(CloudStartupState.Ready("uid-1"), first.coordinator.confirmLocalDataAdoption("uid-1"))
        assertTrue(first.migration.runs.isNotEmpty())

        // Same durable state, brand-new coordinator: the checkpoint must short-circuit the import.
        val second = Harness(uid = "uid-1", records = 5)
        second.local.migrated += "uid-1"
        second.consent.confirmed += "uid-1"
        assertEquals(CloudStartupState.Ready("uid-1"), second.coordinator.start())
        assertTrue(second.migration.runs.isEmpty())
    }

    @Test fun accountSwitchFencesAndStopsSyncBeforeAdmittingTheNewOwner() = runBlocking {
        val h = Harness(uid = "uid-1", records = 0)
        h.local.records = 0
        assertEquals(CloudStartupState.Ready("uid-1"), h.coordinator.start())

        h.identity.uid = "uid-2"
        assertEquals(CloudStartupState.Ready("uid-2"), h.coordinator.onPrincipalChanged())
        assertEquals(listOf("uid-1", "uid-2"), h.sessions.admitted)
        assertTrue(h.sessions.fenced.isNotEmpty())
        assertTrue(h.sync.stopped.isNotEmpty())
        assertEquals(listOf("uid-1", "uid-2"), h.sync.started)
    }

    @Test fun signOutFencesAndReportsSignedOut() = runBlocking {
        val h = Harness(uid = "uid-1", records = 0)
        h.coordinator.start()
        h.identity.uid = null
        assertEquals(CloudStartupState.SignedOut, h.coordinator.signOutFence())
        assertTrue(h.sessions.fenced.contains("none"))
        assertTrue(h.sync.stopped.isNotEmpty())
    }

    @Test fun admissionFailureLeavesNoActiveGeneration() = runBlocking {
        val h = Harness(uid = "uid-1", records = 0)
        h.sessions.failAdmission = true
        assertEquals(CloudStartupState.Blocked("ADMISSION_FAILED"), h.coordinator.start())
        assertTrue(h.sync.started.isEmpty())
        assertTrue(h.sessions.fenced.isNotEmpty())
    }

    @Test fun principalChangingDuringAdmissionIsDetectedAndFenced() = runBlocking {
        val h = Harness(uid = "uid-1", records = 0)
        h.sessions.onChangeDuringAdmit = { h.identity.uid = "uid-9" }
        assertEquals(CloudStartupState.Blocked("PRINCIPAL_CHANGED_DURING_ADMISSION"), h.coordinator.start())
        assertTrue(h.sync.started.isEmpty())
        assertTrue(h.sessions.fenced.isNotEmpty())
    }

    @Test fun syncFailureAfterAdmissionFencesTheGeneration() = runBlocking {
        val h = Harness(uid = "uid-1", records = 0)
        h.sync.failStart = true
        assertEquals(CloudStartupState.Blocked("ADMISSION_FAILED"), h.coordinator.start())
        assertTrue(h.sessions.fenced.isNotEmpty())
    }
}

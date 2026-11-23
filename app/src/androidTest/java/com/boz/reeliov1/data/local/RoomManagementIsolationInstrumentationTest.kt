package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.EmulatorEndpoints
import com.boz.reeliov1.data.sync.EmulatorSyncRuntime
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real SDK identities, disposable emulator only. Archive operations remain deliberately disabled. */
@RunWith(AndroidJUnit4::class)
class RoomManagementIsolationInstrumentationTest {
    @Test fun authenticatedFactoryPinsOwnerAcrossPickerCopyAndSignOut(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        val directory = File(app.cacheDir, "stage7-isolation-${UUID.randomUUID()}").also { check(it.mkdirs()) }
        runtime.signOut()
        try {
            val unverified = DataManagementModeRouting.create(app)
            val alice = runtime.start()
            val aliceRepository = DataManagementModeRouting.create(app)
            aliceRepository.validateAccess()
            denied { unverified.validateAccess() } // Opening before verification cannot adopt Alice.
            val marker = reel("private-${UUID.randomUUID()}").copy(userId = alice.uid)
            alice.db.libraryDao().insertReel(marker)
            runtime.access(alice) { assertEquals(marker, alice.db.libraryDao().reel(alice.uid, marker.id)) }
            // Until independently implemented, all archive/reset paths reject even a verified owner.
            val destination = File(directory, "export.zip")
            blocked(DataIssue.BUSY) { aliceRepository.export(destination) }
            blocked(DataIssue.INVALID_BACKUP) { aliceRepository.importBackup(destination) }
            blocked(DataIssue.BUSY) { aliceRepository.reset() }
            assertFalse(destination.exists())

            val vm = withContext(Dispatchers.Main) { DataManagementProvider.create(app) }
            val copied = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) {
                vm.selectBackup(directory, "alice.zip") {
                    it.writeText("synthetic owner A input")
                    copied.complete(Unit)
                    resume.await() // Copy finished, final owner authorization has not run.
                }
            }
            withTimeout(10_000) { copied.await() }
            runtime.signOut()
            denied { aliceRepository.validateAccess() }
            val bob = runtime.start()
            assertNotEquals(alice.uid, bob.uid)
            val bobRepository = DataManagementModeRouting.create(app)
            bobRepository.validateAccess()
            denied { aliceRepository.validateAccess() }
            blocked(DataIssue.AUTH) { aliceRepository.export(destination) }
            assertFalse(destination.exists())
            assertNull(bob.db.libraryDao().reel(bob.uid, marker.id))
            denied { runtime.access(alice) { Unit } }
            resume.complete(Unit)
            withTimeout(10_000) { while (vm.state.value.busy) delay(10) }
            assertEquals(DataIssue.AUTH, vm.state.value.issue)
            assertNull(vm.state.value.selectedName)
            assertTrue(directory.listFiles()!!.isEmpty())
            // A picker result delivered after switch must fail before calling the copy callback.
            withContext(Dispatchers.Main) {
                vm.selectBackup(directory, "late.zip") { fail("Stale picker copied bytes") }
            }
            withTimeout(10_000) { while (vm.state.value.busy) delay(10) }
            assertEquals(DataIssue.AUTH, vm.state.value.issue)
            assertTrue(directory.listFiles()!!.isEmpty())
            // Delayed worker callbacks cannot dispatch Bob's pending work with Alice's owner/generation.
            val pending = runtime.edit(bob, "categories", "pending-${UUID.randomUUID()}",
                kotlinx.serialization.json.buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive("Bob")) })
            for ((uid, generation) in listOf(alice.uid to alice.generation, bob.uid to alice.generation)) {
                val worker = TestListenableWorkerBuilder<com.boz.reeliov1.data.sync.EmulatorSyncWorker>(app)
                    .setInputData(Data.Builder().putString("uid", uid).putString("generation", generation)
                        .putString("process", FirebaseSyncStore.PROCESS).build()).build()
                assertEquals(ListenableWorker.Result.success(), worker.doWork())
                assertEquals("READY", bob.db.firebaseSyncDao().operation(bob.uid, pending)!!.state)
            }
            // A persisted generation fence rejects an otherwise still-current SDK identity.
            bob.db.firebaseSyncDao().session(FirebaseSessionRow(bob.uid, "replacement-generation", true))
            denied { bobRepository.validateAccess() }
            assertNull(bob.db.libraryDao().reel(bob.uid, marker.id))
            runtime.signOut()
            denied { bobRepository.validateAccess() }
            // Synthetic lost-credential evidence, not credential export or ownership transfer.
            File(app.noBackupFilesDir, "stage5-auth-owner").writeText(bob.uid)
            denied { runtime.start() }
            assertEquals(com.boz.reeliov1.data.sync.SessionStatus.RecoveryRequired(bob.uid), runtime.status.value)
            denied { DataManagementModeRouting.create(app).validateAccess() }
            assertTrue(directory.listFiles()!!.isEmpty())
        } finally {
            runtime.signOut()
            runtime.shutdown()
            directory.deleteRecursively()
        }
    }

    private suspend fun denied(block: suspend () -> Unit) {
        try { block(); fail("Expected rejection") }
        catch (failure: Exception) { /* AssertionError is intentionally not accepted as rejection. */ }
    }
    private suspend fun blocked(issue: DataIssue, block: suspend () -> Unit) {
        try { block(); fail("Disabled capability succeeded") }
        catch (failure: DataManagementException) { assertEquals(issue, failure.issue) }
    }
}

package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.EmulatorSyncRuntime
import com.google.firebase.FirebaseApp
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** No Firebase service or backend is contacted. Run in its own fresh instrumentation process. */
@RunWith(AndroidJUnit4::class)
class DataManagementRoutingInstrumentationTest {
    @Test fun managementNeverInitializesFirebaseAndRoomFailsClosedWithoutOwner(): Unit = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        assertNull(EmulatorSyncRuntime.current())
        // A package-wide run shares this process with earlier tests, so assert that creating management
        // adds no Firebase app rather than that none exists (identical check in a fresh process).
        val firebaseApps = FirebaseApp.getApps(app).map { it.name }.toSet()
        val repository = DataManagementModeRouting.create(app)
        DataManagementProvider.create(app)
        assertEquals(firebaseApps, FirebaseApp.getApps(app).map { it.name }.toSet())
        assertTrue(repository is RoomDataManagementRepository)
        val destination = File(app.cacheDir, "stage7-routing-${java.util.UUID.randomUUID()}.zip")
        try {
            for (operation in listOf<suspend () -> Unit>(
                { repository.validateAccess() }, { repository.export(destination) },
                { repository.importBackup(destination) }, { repository.reset() }
            )) {
                try { operation(); fail("Unverified ROOM operation succeeded") }
                catch (failure: DataManagementException) { assertEquals(DataIssue.AUTH, failure.issue) }
            }
            assertFalse(destination.exists())
        } finally { destination.delete() }
        assertNull(EmulatorSyncRuntime.current())
        assertEquals(firebaseApps, FirebaseApp.getApps(app).map { it.name }.toSet())
    }
}

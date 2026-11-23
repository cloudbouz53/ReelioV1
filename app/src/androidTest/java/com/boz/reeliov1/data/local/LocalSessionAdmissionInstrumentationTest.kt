package com.boz.reeliov1.data.local

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Primitive tests only: the identity source here is not Firebase authentication. */
class LocalSessionAdmissionInstrumentationTest {
    @Test fun failedAdmissionFencesCommittedGenerationImmediately() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "admission-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
        try {
            var observations = 0
            val admission = LocalSessionAdmission({ db }, AuthenticatedOwner {
                if (++observations == 1) "owner-a" else null
            })
            assertTrue(runCatching { admission.admit() }.isFailure)
            val persisted = db.firebaseSyncDao().session("owner-a")
            assertNotNull(persisted)
            assertFalse(persisted!!.active)
            admission.invalidate()
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun persistedFenceOwnerSwitchAndRollback() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "admission-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
        try {
            var uid: String? = "owner-a"
            val admission = LocalSessionAdmission({ db }, AuthenticatedOwner { uid })
            val first = admission.admit()
            assertEquals(FirebaseSessionRow("owner-a", first.generation, true), db.firebaseSyncDao().session("owner-a"))
            admission.guarded(first) { db.firebaseSyncDao().session(FirebaseSessionRow("other", "marker", true)) }
            uid = "owner-b"
            assertTrue(runCatching { admission.guarded(first) {} }.isFailure)
            val second = admission.admit()
            assertFalse(db.firebaseSyncDao().session("owner-a")!!.active)
            assertEquals("owner-b", second.uid)
            assertTrue(runCatching { admission.guarded(first) {} }.isFailure)
            assertTrue(runCatching {
                admission.guarded(second) {
                    db.firebaseSyncDao().session(FirebaseSessionRow("other", "changed", true))
                    uid = null
                }
            }.isFailure)
            assertEquals("marker", db.firebaseSyncDao().session("other")!!.generation)
            admission.invalidate()
            assertFalse(db.firebaseSyncDao().session("owner-b")!!.active)
            uid = "owner-a"
            val third = admission.admit()
            assertNotEquals(first.generation, third.generation)
            assertTrue(runCatching { admission.guarded(first) {} }.isFailure)
            admission.invalidate()
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}

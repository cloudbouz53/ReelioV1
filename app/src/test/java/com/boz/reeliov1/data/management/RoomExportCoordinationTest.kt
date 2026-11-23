package com.boz.reeliov1.data.management

import android.net.Uri
import com.boz.reeliov1.data.local.LocalSessionAdmission
import com.boz.reeliov1.data.sync.AccountSession
import com.boz.reeliov1.data.sync.SyncRuntime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class RoomExportCoordinationTest {
    private class FakeRuntime(admitted: AccountSession?) : SyncRuntime {
        override val session: StateFlow<AccountSession?> = MutableStateFlow(admitted)
        override suspend fun <T> access(s: AccountSession, block: suspend () -> T): T = block()
        override fun schedule(s: AccountSession, periodic: Boolean) = Unit
        override suspend fun start(): AccountSession = error("not used")
        override suspend fun foreground(started: Boolean) = Unit
        override suspend fun deactivate() = Unit
    }

    private object FakeController : PrivateExportController {
        override suspend fun prepare() = PrivateExportConfirmation("uid", "reelio-room-portable")
        override suspend fun confirm() = "attempt"
        override suspend fun cancelConfirmation() = Unit
        override suspend fun receivePickerResult(uri: Uri?) = Unit
        override suspend fun publish(uri: Uri) = PrivateExportUiStage.VERIFIED_COMPLETION
        override fun close() = Unit
    }

    /** Session carries a database and store that a JVM test cannot build; identity is all that is checked. */
    private fun fakeSession(): AccountSession {
        val field = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        return (field.get(null) as sun.misc.Unsafe).allocateInstance(LocalSessionAdmission.Session::class.java)
            as AccountSession
    }

    private fun select(enabled: Boolean = true, runtime: SyncRuntime?) =
        RoomExportCoordination.select(enabled, runtime) { _, _ -> FakeController }

    @Test fun controllerExistsWithAdmittedSession() {
        assertSame(FakeController, select(runtime = FakeRuntime(fakeSession())))
        assertNotNull(select(runtime = FakeRuntime(fakeSession())))
    }

    @Test fun noControllerWithoutSessionRuntimeOrGate() {
        assertNull(select(runtime = FakeRuntime(null)))
        assertNull(select(runtime = null))
        assertNull(select(enabled = false, runtime = FakeRuntime(fakeSession())))
    }
}

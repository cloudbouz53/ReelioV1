package com.boz.reeliov1.data.auth

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Firebase Authentication acceptance against the Auth emulator.
 *
 * These tests exercise the real SDK against `127.0.0.1:9099`, never a mock: session persistence,
 * password reset, token refresh and — the part that matters for local data — that switching accounts
 * produces a different uid so local rows can be isolated.
 */
@RunWith(AndroidJUnit4::class)
class FirebaseAccountInstrumentationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var app: FirebaseApp
    private lateinit var auth: FirebaseAuth
    private lateinit var account: FirebaseAccount

    @Before fun setUp() {
        app = FirebaseApp.getApps(context).firstOrNull { it.name == "account-test" }
            ?: FirebaseApp.initializeApp(context, FirebaseOptions.Builder()
                .setProjectId("demo-reelio-stage5")
                .setApiKey("emulator-only")
                .setApplicationId("1:1:android:reelio")
                .build(), "account-test")!!
        auth = FirebaseAuth.getInstance(app).apply { useEmulator("127.0.0.1", 9099) }
        account = FirebaseAccount.from(auth)
        auth.signOut()
    }

    @After fun tearDown() {
        auth.signOut()
    }

    private fun email() = "user-${UUID.randomUUID().toString().take(8)}@reelio.test"
    private val password = "Example-Test-Password-9428!"

    @Test fun signUpSignInAndOwnership() = runBlocking {
        val address = email()
        val uid = account.signUp(address, password)
        assertTrue(account.owns(uid))
        assertFalse(account.owns("someone-else"))
        assertEquals(uid, account.currentUid())

        // Session survives a UI-level restart: the SDK still holds the principal.
        auth.currentUser!!.reload()
        assertEquals(uid, account.currentUid())

        account.signOut()
        assertNull(account.currentUid())
        assertEquals(uid, account.signIn(address, password))
    }

    @Test fun aWrongPasswordIsNotATerminalAccountFailure() = runBlocking {
        val address = email()
        account.signUp(address, password)
        account.signOut()
        try {
            account.signIn(address, password + "-wrong")
            fail("expected the emulator to reject a wrong password")
        } catch (error: Throwable) {
            assertFalse("wrong password must be retryable, not terminal", account.isTerminal(error))
        }
        assertNull(account.currentUid())
    }

    @Test fun passwordResetIsRequestableForARecoverableAccount() = runBlocking {
        val address = email()
        account.signUp(address, password)
        account.signOut()
        // The emulator accepts the request; delivery is out of scope for a local test.
        account.sendPasswordReset(address)
    }

    @Test fun tokensCanBeForceRefreshedAndRemainForTheSameUid() = runBlocking {
        val uid = account.signUp(email(), password)
        val first = account.idToken()
        val refreshed = account.idToken(forceRefresh = true)
        assertTrue(first.isNotEmpty())
        assertTrue(refreshed.isNotEmpty())
        assertEquals(uid, account.currentUid())
    }

    @Test fun switchingAccountsYieldsADifferentUidForLocalIsolation() = runBlocking {
        val first = account.signUp(email(), password)
        account.signOut()
        val second = account.signUp(email(), password)
        assertNotEquals(first, second)
        assertEquals(second, account.currentUid())
        assertFalse(account.owns(first))
    }

    @Test fun linkingConvertsTheAnonymousPrincipalInPlaceOnly() = runBlocking {
        val anonymous = com.google.android.gms.tasks.Tasks.await(auth.signInAnonymously()).user!!.uid
        assertEquals(anonymous, account.currentUid())
        // Linking keeps the same uid, which is what preserves ownership of migrated local records.
        val linked = account.linkCurrentAnonymous(email(), password)
        assertEquals(anonymous, linked)
        assertFalse(auth.currentUser!!.isAnonymous)
    }

    @Test fun anUnrecoverableClaimCannotBePresentedAsRecoverable() = runBlocking {
        account.signUp(email(), password)
        try {
            account.linkCurrentAnonymous(email(), password)
            fail("a real account is already recoverable; linking it again must be refused")
        } catch (error: IllegalArgumentException) {
            assertEquals("ACCOUNT_ALREADY_RECOVERABLE", error.message)
        }
    }
}

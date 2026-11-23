package com.boz.reeliov1

import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.auth.GoogleSignIn
import com.boz.reeliov1.data.auth.GoogleSignInCoordinator
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Reproduces the real hang on a many-Google-account device using the OLD bottom-sheet option, in test
 * code only, and asserts the real coordinator recovers. It is device-gated and opt-in:
 *
 *   -Pandroid.testInstrumentationRunnerArguments.googleStallRepro=true
 *
 * Without that argument it is skipped by an assumption. It never calls Firebase and never logs or
 * stores a token: the only assertions are on the outcome type.
 */
@RunWith(AndroidJUnit4::class)
class GoogleStallRecoveryInstrumentationTest {

    @Test
    fun theRealHangWithTheOldOptionIsRecoveredAsUnavailable() {
        assumeTrue(
            "opt-in: pass googleStallRepro=true on a many-account device",
            InstrumentationRegistry.getArguments().getString("googleStallRepro") == "true"
        )
        val serverClientId = GoogleSignIn.webClientId()
        assumeTrue("Google provider not configured in this build", serverClientId != null)

        val outcome = AtomicReference<GoogleSignIn.Result?>()
        val done = CountDownLatch(1)
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val coordinator = GoogleSignInCoordinator(scope)
                val report = {
                    coordinator.onHostInteractive(
                        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            activity.hasWindowFocus()
                    )
                }
                activity.lifecycle.addObserver(LifecycleEventObserver { _, _ -> report() })
                report()
                coordinator.start(
                    request = { oldOptionRequest(activity, serverClientId!!) },
                    onOutcome = { outcome.set(it); done.countDown() }
                )
            }
            // LAUNCH_DEADLINE (30 s) + RETURN_GRACE (5 s) plus margin.
            val finished = done.await(60, TimeUnit.SECONDS)
            scope.cancel()
            assertTrue("coordinator never reported an outcome", finished)
        }

        assertNotNull(outcome.get())
        assertEquals(GoogleSignIn.Result.Failure(GoogleSignIn.Code.UNAVAILABLE), outcome.get())
    }

    /** The pre-fix request: one chooser entry per account. Test-only; production no longer uses it. */
    private suspend fun oldOptionRequest(
        activity: android.app.Activity,
        serverClientId: String
    ): GoogleSignIn.Result = try {
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(
                GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setServerClientId(serverClientId)
                    .setAutoSelectEnabled(false)
                    .build()
            )
            .build()
        GoogleSignIn.resultFor(CredentialManager.create(activity).getCredential(activity, request).credential)
    } catch (_: GetCredentialCancellationException) {
        GoogleSignIn.Result.Cancelled
    } catch (_: NoCredentialException) {
        GoogleSignIn.Result.Failure(GoogleSignIn.Code.NO_ACCOUNT)
    } catch (_: GetCredentialException) {
        GoogleSignIn.Result.Failure(GoogleSignIn.Code.UNAVAILABLE)
    }
}

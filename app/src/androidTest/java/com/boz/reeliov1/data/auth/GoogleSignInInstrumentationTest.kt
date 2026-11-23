package com.boz.reeliov1.data.auth

import androidx.credentials.CredentialManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Credential Manager surface must ship and fail closed.
 *
 * The interactive Google chooser cannot run here: the production Firebase project has no OAuth
 * client registered for this package/fingerprint yet, and this emulator has no Google account. What
 * *is* verifiable is the boundary — the provider is packaged and callable, and an unprovisioned build
 * refuses before any credential UI is shown or any network request is made.
 */
@RunWith(AndroidJUnit4::class)
class GoogleSignInInstrumentationTest {
    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun theCredentialManagerProviderIsPackaged() {
        assertNotNull(CredentialManager.create(context))
    }

    @Test
    fun anUnprovisionedBuildRefusesWithoutPresentingAChooser() = runBlocking {
        val result = GoogleSignIn.requestIdToken(context)
        assertTrue("expected a closed failure, got $result", result is GoogleSignIn.Result.Failure)
        // Which of the two closed reasons applies depends on the artifact under test: the default
        // debug build has no client id at all, while a run scaffold may still ship one without a
        // Google-backed account. Neither may surface a provider message.
        assertTrue(result is GoogleSignIn.Result.Failure &&
            result.code in setOf(GoogleSignIn.Code.NOT_CONFIGURED, GoogleSignIn.Code.NO_ACCOUNT))
    }
}
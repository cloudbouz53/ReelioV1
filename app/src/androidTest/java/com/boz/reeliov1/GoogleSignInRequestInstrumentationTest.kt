package com.boz.reeliov1

import android.os.Bundle
import androidx.credentials.CustomCredential
import androidx.credentials.PasswordCredential
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.auth.GoogleSignIn
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Request construction and credential parsing for "Continue with Google". These use Android `Bundle`
 * types, so they run on a device. Only synthetic placeholder values are used; no real token or
 * account is involved.
 */
@RunWith(AndroidJUnit4::class)
class GoogleSignInRequestInstrumentationTest {

    private val serverClientId = "synthetic-client.apps.googleusercontent.com"

    @Test
    fun requestHoldsExactlyOneSignInWithGoogleOptionCarryingTheServerClientId() {
        val options = GoogleSignIn.buildRequest(serverClientId).credentialOptions

        assertEquals(1, options.size)
        val option = options.single()
        assertTrue(option is GetSignInWithGoogleOption)
        assertEquals(serverClientId, (option as GetSignInWithGoogleOption).serverClientId)
    }

    @Test
    fun requestContainsNoBottomSheetGoogleIdOption() {
        val options = GoogleSignIn.buildRequest(serverClientId).credentialOptions
        assertFalse(options.any { it is GetGoogleIdOption })
    }

    @Test
    fun aGoogleIdTokenCredentialMapsToTheTokenResult() {
        val data = GoogleIdTokenCredential.Builder()
            .setId("synthetic@example.test")
            .setIdToken("synthetic-id-token")
            .build()
            .data
        val credential = CustomCredential(GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL, data)

        assertEquals(GoogleSignIn.Result.Token("synthetic-id-token"), GoogleSignIn.resultFor(credential))
    }

    @Test
    fun aNonGoogleCredentialMapsToUnavailable() {
        val credential = PasswordCredential("synthetic-user", "synthetic-password")

        assertEquals(
            GoogleSignIn.Result.Failure(GoogleSignIn.Code.UNAVAILABLE),
            GoogleSignIn.resultFor(credential)
        )
    }

    @Test
    fun malformedGoogleDataMapsToUnavailable() {
        val credential = CustomCredential(GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL, Bundle())

        assertEquals(
            GoogleSignIn.Result.Failure(GoogleSignIn.Code.UNAVAILABLE),
            GoogleSignIn.resultFor(credential)
        )
    }
}

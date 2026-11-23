package com.boz.reeliov1.data.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The closed code set the account screen localises. A raw provider message must never reach the UI,
 * and an identity already attached elsewhere must be reported rather than merged.
 */
class GoogleSignInTest {

    @Test
    fun anIdentityAttachedToAnotherAccountIsAConflictNotASignIn() {
        assertEquals(
            GoogleSignIn.Code.ACCOUNT_CONFLICT,
            GoogleSignIn.firebaseFailureCode("ERROR_CREDENTIAL_ALREADY_IN_USE")
        )
        assertEquals(
            GoogleSignIn.Code.ACCOUNT_CONFLICT,
            GoogleSignIn.firebaseFailureCode("ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL")
        )
    }

    @Test
    fun aDisabledProviderIsReportedAsConfigurationRatherThanAGenericFailure() {
        assertEquals(
            GoogleSignIn.Code.NOT_CONFIGURED,
            GoogleSignIn.firebaseFailureCode("ERROR_OPERATION_NOT_ALLOWED")
        )
    }

    @Test
    fun transientAndTerminalFailuresKeepTheirExistingCodes() {
        assertEquals("NETWORK_UNAVAILABLE", GoogleSignIn.firebaseFailureCode("ERROR_NETWORK_REQUEST_FAILED"))
        assertEquals("TOO_MANY_REQUESTS", GoogleSignIn.firebaseFailureCode("ERROR_TOO_MANY_REQUESTS"))
        assertEquals("USER_DISABLED", GoogleSignIn.firebaseFailureCode("ERROR_USER_DISABLED"))
    }

    @Test
    fun anUnknownFailureFallsBackToTheGenericCode() {
        assertEquals(GoogleSignIn.Code.UNAVAILABLE, GoogleSignIn.firebaseFailureCode(null))
        assertEquals(GoogleSignIn.Code.UNAVAILABLE, GoogleSignIn.firebaseFailureCode("ERROR_SOMETHING_NEW"))
    }

    @Test
    fun anUnconfiguredBuildHasNoAudienceToRequest() {
        // The default debug build embeds no Web OAuth client id. A blank or malformed value must fail
        // closed instead of asking Google for a token Firebase would reject.
        assertNull(GoogleSignIn.webClientId())
        assertEquals(false, GoogleSignIn.isConfigured())
    }
}
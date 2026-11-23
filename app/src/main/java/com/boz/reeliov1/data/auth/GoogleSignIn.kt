package com.boz.reeliov1.data.auth

import android.content.Context
import androidx.credentials.Credential
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.boz.reeliov1.BuildConfig
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException

/**
 * The Google ID-token leg of authentication, through Credential Manager.
 *
 * Credential Manager is the supported replacement for the retired `GoogleSignInClient`: the app never
 * holds a Google access token and never talks to Google itself. It receives one short-lived ID token
 * whose audience is the Firebase project's **Web** OAuth client, and hands that to
 * [FirebaseAccount.signInWithGoogle], which exchanges it for a Firebase principal using the same
 * `FirebaseAuth` instance every other path uses.
 *
 * The request uses [GetSignInWithGoogleOption], Google's option for an explicit "Sign in with Google"
 * button. The bottom-sheet option (`GetGoogleIdOption`) is deliberately not used: it returns one
 * chooser entry per Google account, and on a device with many accounts the launch payload exceeds the
 * Binder limit (`TransactionTooLargeException`), so the chooser never opens. The button option returns a
 * single entry and lists the accounts inside Google's own UI.
 *
 * Nothing here logs. The token is returned to the caller and never stored, so no credential can leak
 * through an analytics, crash or logging surface.
 */
object GoogleSignIn {

    /** Stable, non-sensitive codes; the screen localises them and never shows a provider message. */
    object Code {
        const val NOT_CONFIGURED = "GOOGLE_NOT_CONFIGURED"
        const val NO_ACCOUNT = "GOOGLE_NO_ACCOUNT"
        const val UNAVAILABLE = "GOOGLE_UNAVAILABLE"
        const val ACCOUNT_CONFLICT = "GOOGLE_ACCOUNT_CONFLICT"
    }

    sealed interface Result {
        data class Token(val idToken: String) : Result
        /** The user dismissed the account chooser: not an error, so the screen shows nothing. */
        data object Cancelled : Result
        data class Failure(val code: String) : Result
    }

    /**
     * The Web OAuth client id configured at build time, or null when the operator has not provisioned
     * the Google provider. A malformed value is treated as absent so no request can be attempted
     * against an audience Firebase will reject.
     */
    fun webClientId(): String? = BuildConfig.GOOGLE_WEB_CLIENT_ID.trim()
        .takeIf { it.isNotBlank() && it.endsWith(".apps.googleusercontent.com") }

    fun isConfigured(): Boolean = webClientId() != null

    /** The single-option request for the explicit button; pure so it can be asserted on a device. */
    internal fun buildRequest(serverClientId: String): GetCredentialRequest =
        GetCredentialRequest.Builder()
            .addCredentialOption(GetSignInWithGoogleOption.Builder(serverClientId).build())
            .build()

    /** Maps the provider's credential onto [Result]; anything that is not a Google ID token is unavailable. */
    internal fun resultFor(credential: Credential): Result {
        if (credential !is CustomCredential ||
            credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            return Result.Failure(Code.UNAVAILABLE)
        }
        return try {
            Result.Token(GoogleIdTokenCredential.createFrom(credential.data).idToken)
        } catch (_: GoogleIdTokenParsingException) {
            Result.Failure(Code.UNAVAILABLE)
        }
    }

    /**
     * Shows the account chooser and returns the ID token.
     *
     * [context] should be an Activity so the Credential Manager UI has a window; the application
     * context is accepted by the API but cannot present the chooser on older Play Services versions.
     */
    suspend fun requestIdToken(context: Context): Result {
        val serverClientId = webClientId() ?: return Result.Failure(Code.NOT_CONFIGURED)
        return try {
            val response = CredentialManager.create(context).getCredential(context, buildRequest(serverClientId))
            resultFor(response.credential)
        } catch (_: GetCredentialCancellationException) {
            Result.Cancelled
        } catch (_: NoCredentialException) {
            Result.Failure(Code.NO_ACCOUNT)
        } catch (_: GetCredentialException) {
            Result.Failure(Code.UNAVAILABLE)
        }
    }

    /**
     * Maps a Firebase failure from the Google exchange onto the closed code set.
     *
     * `ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL` and `ERROR_CREDENTIAL_ALREADY_IN_USE` both mean
     * the Google identity is already attached to another principal. They are reported, never resolved
     * by signing out the other session or silently linking, because either would move ownership of
     * local records without consent.
     */
    internal fun firebaseFailureCode(errorCode: String?): String = when (errorCode) {
        "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL",
        "ERROR_CREDENTIAL_ALREADY_IN_USE" -> Code.ACCOUNT_CONFLICT
        // The project has no Google provider (or has disabled it): configuration, not a user error.
        "ERROR_OPERATION_NOT_ALLOWED", "ERROR_ADMIN_RESTRICTED_OPERATION" -> Code.NOT_CONFIGURED
        "ERROR_USER_DISABLED" -> "USER_DISABLED"
        "ERROR_NETWORK_REQUEST_FAILED" -> "NETWORK_UNAVAILABLE"
        "ERROR_TOO_MANY_REQUESTS" -> "TOO_MANY_REQUESTS"
        else -> Code.UNAVAILABLE
    }
}
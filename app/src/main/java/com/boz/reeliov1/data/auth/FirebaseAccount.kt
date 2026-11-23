package com.boz.reeliov1.data.auth

import android.content.Context
import com.boz.reeliov1.data.sync.await
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser

/**
 * Recoverable account operations on top of one [FirebaseAuth] instance.
 *
 * Kept separate from [FirebaseIdentity] so it can be pointed at an emulator-backed instance in a test
 * without inventing a configuration source. Every method either returns the uid it established or
 * throws: there is no partial sign-in and no silent fallback to an anonymous principal.
 *
 * Anonymous identity is deliberately *not* offered here. An anonymous principal cannot be recovered on
 * another device, so attaching an existing library to one would strand that data — exactly the outcome
 * the migration exists to prevent. [linkCurrentAnonymous] is the only path that keeps an existing
 * anonymous principal, and it converts it into a recoverable one in place.
 */
class FirebaseAccount(private val auth: FirebaseAuth) {

    fun currentUid(): String? = auth.currentUser?.uid

    /** The address shown on the account screen, or null when nobody is signed in. */
    fun email(): String? = auth.currentUser?.email

    /** Explicit ownership test. Never infer ownership from a local row. */
    fun owns(uid: String): Boolean = currentUid() == uid

    /** Creates a recoverable account. Fails if the session is already a non-anonymous principal. */
    suspend fun signUp(email: String, password: String): String {
        val credential = auth.createUserWithEmailAndPassword(email.trim(), password).await()
        return requireNotNull(credential.user).uid
    }

    /** Signs in to an existing account. The uid is the authority for everything that follows. */
    suspend fun signIn(email: String, password: String): String {
        val credential = auth.signInWithEmailAndPassword(email.trim(), password).await()
        return requireNotNull(credential.user).uid
    }

    /**
     * Exchanges a Google ID token for a Firebase principal.
     *
     * The same call serves sign-in and sign-up: Firebase creates the user when no account is attached
     * to that Google identity and signs in to the existing one otherwise. When this installation still
     * holds an *anonymous* principal, the credential is linked to it instead of replacing it, so local
     * records keep their owner. A Google identity already attached to another account is refused by
     * Firebase (`ERROR_CREDENTIAL_ALREADY_IN_USE`) and is never merged implicitly.
     */
    suspend fun signInWithGoogle(idToken: String): String {
        val credential = com.google.firebase.auth.GoogleAuthProvider.getCredential(idToken, null)
        val current = auth.currentUser
        val result = if (current != null && current.isAnonymous) {
            current.linkWithCredential(credential).await()
        } else {
            auth.signInWithCredential(credential).await()
        }
        return requireNotNull(result.user).uid
    }

    /**
     * Upgrades the current anonymous principal in place so already-migrated local data keeps its owner.
     * Returns the uid after linking. If linking fails the anonymous session is left untouched.
     */
    suspend fun linkCurrentAnonymous(email: String, password: String): String {
        val user = requireNotNull(auth.currentUser) { "AUTH_REQUIRED" }
        require(user.isAnonymous) { "ACCOUNT_ALREADY_RECOVERABLE" }
        val credential = user.linkWithCredential(
            com.google.firebase.auth.EmailAuthProvider.getCredential(email.trim(), password)
        ).await()
        return requireNotNull(credential.user).uid
    }

    suspend fun sendPasswordReset(email: String) {
        auth.sendPasswordResetEmail(email.trim()).await()
    }

    /**
     * Returns an ID token, refreshing it when asked. Sensitive calls (an R2 transfer, an account
     * switch) use `forceRefresh = true` so a revoked or expired session cannot be replayed from cache.
     */
    suspend fun idToken(forceRefresh: Boolean = false): String {
        val user = requireNotNull(auth.currentUser) { "AUTH_REQUIRED" }
        return requireNotNull(user.getIdToken(forceRefresh).await().token) { "TOKEN_UNAVAILABLE" }
    }

    /** True when the failure means "this principal can never be used again", not "try later". */
    fun isTerminal(error: Throwable): Boolean = when ((error as? FirebaseAuthException)?.errorCode) {
        "ERROR_USER_DISABLED", "ERROR_USER_NOT_FOUND", "ERROR_INVALID_CREDENTIAL" -> true
        else -> false
    }

    fun signOut() = auth.signOut()

    companion object {
        /** The account surface for this process, or null when no Firebase project is configured. */
        fun of(context: Context): FirebaseAccount? =
            FirebaseIdentity.auth(context)?.let(::FirebaseAccount)

        /** Used by tests and by any caller that already resolved the SDK instance. */
        fun from(auth: FirebaseAuth): FirebaseAccount = FirebaseAccount(auth)

        internal fun user(auth: FirebaseAuth): FirebaseUser? = auth.currentUser
    }
}

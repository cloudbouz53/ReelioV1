package com.boz.reeliov1.data

import android.content.Context
import com.boz.reeliov1.data.auth.FirebaseIdentity
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow

/** The authenticated principal that owns credentials. The uid is resolved on every call, never cached. */
interface CredentialOwner {
    /** The current Firebase uid, or null when nobody is authenticated. Blank is null. */
    fun currentUid(): String?

    /** Emits the uid now and on every change, without repeats. Null means signed out. */
    val uidChanges: Flow<String?>
}

class FirebaseCredentialOwner(private val context: Context) : CredentialOwner {
    override fun currentUid(): String? =
        FirebaseIdentity.auth(context)?.currentUser?.uid?.takeIf { it.isNotBlank() }

    override val uidChanges: Flow<String?> = callbackFlow {
        val auth = FirebaseIdentity.auth(context)
        if (auth == null) {
            trySend(null)
            awaitClose { }
            return@callbackFlow
        }
        val listener = FirebaseAuth.AuthStateListener { trySend(it.currentUser?.uid?.takeIf { uid -> uid.isNotBlank() }) }
        auth.addAuthStateListener(listener)
        awaitClose { auth.removeAuthStateListener(listener) }
    }.distinctUntilChanged()
}

/** An owner that is never authenticated. Used where no principal can exist. */
object NoCredentialOwner : CredentialOwner {
    override fun currentUid(): String? = null
    override val uidChanges: Flow<String?> = emptyFlow()
}

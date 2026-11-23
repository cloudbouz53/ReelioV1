package com.boz.reeliov1.data.local

import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reads the current authenticated principal from the real identity provider. This is
 * an adapter contract, not an identity store. No production adapter is wired yet.
 */
internal fun interface AuthenticatedOwner {
    fun currentUid(): String?
}

/**
 * Local admission/fencing primitive. The identity adapter and every account change,
 * sign-out and database close must be owned by the same lifecycle coordinator.
 * This class does not initialize Firebase, sign users in, or listen for SDK changes.
 *
 * The database is resolved *from the admitted uid*, never captured at construction. Capturing it was a
 * real data-loss defect: `AndroidCloudStartup.install` runs in `Application.onCreate`, where the owner is
 * still unknown on a first launch, so the file was opened as `unadmitted` — and the next process start,
 * which does see the persisted principal, opened the uid-named file instead and every local record the
 * user had written appeared to vanish. Resolution is per uid, so a restored session and a fresh
 * sign-in land in exactly one file, and two accounts still never share one.
 */
internal class LocalSessionAdmission(
    private val databaseFor: (String) -> ReelioDatabase,
    private val identity: AuthenticatedOwner
) {
    internal class Session internal constructor(
        val uid: String,
        val generation: String,
        internal val store: FirebaseSyncStore,
        /** The per-account database this generation owns. One generation never spans two files. */
        internal val db: ReelioDatabase
    )

    private val mutex = Mutex()
    private var active: Session? = null
    // If a fence fails, retain the exact generation and retry before any admission.
    private var unfenced: Session? = null

    private suspend fun fenceLocked() {
        val old = unfenced ?: active ?: return
        active = null
        unfenced = old
        old.store.fence()
        unfenced = null
    }

    /** Admits only the currently observed authenticated UID; never creates identity. */
    suspend fun admit(): Session = withContext(NonCancellable + Dispatchers.IO) {
        mutex.withLock {
            fenceLocked()
            val uid = identity.currentUid()?.takeIf { it.isNotBlank() } ?: error("AUTH_REQUIRED")
            val database = databaseFor(uid)
            val store = FirebaseSyncStore(database, uid, UUID.randomUUID().toString())
            val session = Session(uid, store.generation, store, database)
            // Retain the generation even if the post-activation identity check fails.
            unfenced = session
            try {
                store.activate()
                check(identity.currentUid() == uid) { "STALE_SESSION" }
                active = session
                unfenced = null
                session
            } catch (failure: Throwable) {
                // Activation may have committed before the failure was observed.
                // Try to retire that generation now, retaining it on fence failure.
                try { fenceLocked() } catch (fenceFailure: Throwable) {
                    failure.addSuppressed(fenceFailure)
                }
                throw failure
            }
        }
    }

    /** Fence before the identity coordinator signs out, switches owner, or closes Room. */
    suspend fun invalidate() = withContext(NonCancellable + Dispatchers.IO) {
        mutex.withLock { fenceLocked() }
    }

    /** A guarded Room transaction; identity is checked again before the commit. */
    suspend fun <T> guarded(session: Session, block: suspend () -> T): T = mutex.withLock {
        fun requireCurrent() {
            check(active === session && identity.currentUid() == session.uid) { "STALE_SESSION" }
        }
        requireCurrent()
        session.store.guarded {
            requireCurrent()
            block().also { requireCurrent() }
        }
    }
}

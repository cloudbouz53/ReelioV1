package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.LocalSessionAdmission
import kotlinx.coroutines.flow.StateFlow

/**
 * The one thing the library boundary needs from *whichever* sync runtime is active.
 *
 * A port rather than a concrete class because two runtimes exist and they must not be confused: the
 * debug emulator runtime (Firestore emulator on loopback, demo project) and the real cloud runtime
 * installed by [com.boz.reeliov1.data.startup.AndroidCloudStartup] (a real Firebase project). The
 * library layer only ever sees an admitted [LocalSessionAdmission.Session], so it cannot tell them
 * apart — and, more importantly, cannot accidentally read from one while writing to the other.
 *
 * Every implementation serves exactly one admitted owner: [session] is null whenever nothing is
 * admitted, and a stale session must never be revived.
 */
internal interface SyncRuntime {
    /** The currently admitted owner, or null. Cleared before the SDK principal changes. */
    val session: StateFlow<LocalSessionAdmission.Session?>

    /** Runs [block] under the runtime's owner lock, refusing a stale or fenced session. */
    suspend fun <T> access(s: LocalSessionAdmission.Session, block: suspend () -> T): T

    /** Requests a sync pass for [s]; never performs the pass on the caller's thread. */
    fun schedule(s: LocalSessionAdmission.Session, periodic: Boolean = false)

    /** Admits the signed-in owner and returns the session that was admitted. */
    suspend fun start(): LocalSessionAdmission.Session

    /** Listener hint only — never deletion authority. */
    suspend fun foreground(started: Boolean)

    /** Fences the visible session and stops sync. Owned records stay on disk. */
    suspend fun deactivate()
}

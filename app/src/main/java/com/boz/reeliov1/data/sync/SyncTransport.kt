package com.boz.reeliov1.data.sync

import kotlinx.serialization.json.JsonObject

/**
 * The only boundary between the durable protocol core ([com.boz.reeliov1.data.local.FirebaseSyncStore])
 * and a remote authority.
 *
 * Keeping this an interface lets the same engine drive a real Firebase project in production and the
 * Firebase Emulator Suite in tests, without the engine knowing which one it has.
 */
interface SyncTransport {
    /** Applies one op envelope and returns the durable receipt, exactly as the protocol defines it. */
    suspend fun push(envelope: String): PushOutcome

    /** Bounded, current-state read of one collection. Absence never implies a deletion. */
    suspend fun pull(kind: String, limit: Int, cursorId: String?): PullOutcome

    val supportsPull: Boolean get() = true
}

sealed interface PushOutcome {
    /** The remote returned a receipt. Any accepted/conflict evidence is preserved verbatim. */
    data class Receipt(val receipt: JsonObject) : PushOutcome

    /**
     * The operation was not applied. [auth] asks for a re-authenticated session before retrying,
     * [terminal] records a permanent rejection instead of an unbounded retry loop.
     */
    data class Refused(val code: String, val auth: Boolean = false, val terminal: Boolean = false) : PushOutcome
}

sealed interface PullOutcome {
    data class Collection(val rows: List<JsonObject>, val complete: Boolean) : PullOutcome
    /** No remote authority can be read right now. Existing local data is untouched. */
    data class Refused(val code: String, val auth: Boolean = false) : PullOutcome
}

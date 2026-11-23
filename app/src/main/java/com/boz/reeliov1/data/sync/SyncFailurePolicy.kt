package com.boz.reeliov1.data.sync

import android.database.sqlite.SQLiteException

/**
 * A receipt or manifest that does not match the immutable request it claims to answer.
 *
 * This is the only failure class that may retire an operation: the bytes themselves were proven
 * wrong, not merely a local write or a transport status. It is a typed exception so that no generic
 * `IllegalStateException`, SQLite error or message substring can ever be mistaken for integrity
 * evidence (`SyncFailurePolicy` classifies by type, never by guessing from text).
 */
class ReceiptIntegrityFailure(message: String) : IllegalStateException(message)

/** A stale claim or operation handle: the old attempt must stop, never reject replacement work. */
class StaleAttemptFailure(message: String) : IllegalStateException(message)

/** The admitted session changed or was reset while this attempt was suspended. */
class SessionFencedFailure(message: String) : IllegalStateException(message)

/**
 * T03 failure classification matrix.
 *
 * The governing rule: only an explicit integrity violation is terminal. A storage fault, an unknown
 * local error, a transport status, or a stale owner never proves the user's request was bad — the
 * server may already have accepted it.
 */
object SyncFailurePolicy {

    sealed interface Decision {
        /** Keep the identical operation/envelope retryable. */
        data class Retry(val code: String) : Decision

        /** Explicit immutable evidence violation: retain bytes, mark terminal REJECTED. */
        data class Terminal(val code: String) : Decision

        /** Stop the old attempt; it must not mutate the replacement owner's operation. */
        data class StopAttempt(val code: String) : Decision

        /** Local persistence fault: try to mark RETRY; if that also fails the claim stays for reclaim. */
        data class Persistence(val code: String) : Decision
    }

    private const val MAX_CODE = 64

    private fun code(error: Throwable, fallback: String): String =
        (error.message?.takeIf { it.isNotBlank() } ?: fallback).take(MAX_CODE)

    /**
     * Typed receipt-failure classification.
     *
     * The default is [Decision.Retry]: an unrecognised local exception is not evidence that the
     * server rejected the operation, and retiring it would lose a request the cloud may hold.
     */
    fun classifyReceiptFailure(error: Throwable): Decision = when (error) {
        is ReceiptIntegrityFailure -> Decision.Terminal(code(error, "INTEGRITY_FAILURE"))
        is SessionFencedFailure -> Decision.StopAttempt(code(error, "STALE_SESSION"))
        is StaleAttemptFailure -> Decision.StopAttempt(code(error, "STALE_CLAIM"))
        is SQLiteException -> Decision.Persistence(code(error, "LOCAL_STORAGE_FAILURE"))
        else -> Decision.Retry(code(error, "RECEIPT_FAILURE_${error.javaClass.simpleName}"))
    }

    /**
     * Firestore status -> durable outcome. ABORTED/FAILED_PRECONDITION are explicitly *not* terminal:
     * one transport status does not establish malformed user work (R08). AUTH-requiring statuses keep
     * the operation intact for an explicit session resumption. Unknown codes are retryable.
     */
    fun transportRefusal(code: String): PushOutcome.Refused = when (code) {
        "PERMISSION_DENIED", "UNAUTHENTICATED" -> PushOutcome.Refused("AUTH_REQUIRED", auth = true)
        "INVALID_ENVELOPE", "OPERATION_ID_REUSED" -> PushOutcome.Refused(code, terminal = true)
        // ABORTED, FAILED_PRECONDITION, UNAVAILABLE, DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED and every
        // unknown status: retain the work and expose the code. Never a destructive retirement.
        else -> PushOutcome.Refused(code)
    }
}

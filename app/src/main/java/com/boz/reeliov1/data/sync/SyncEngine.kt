package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.FirebaseSyncStore
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Drives the durable outbox through a [SyncTransport], then reconciles the remote current state back
 * into the local base table.
 *
 * The engine is deliberately small because every durability rule already lives in [FirebaseSyncStore]:
 * this class only claims an operation, hands over its envelope, and converts the outcome into a
 * receipt or a bounded retry. It never invents a receipt, never clears a draft the store did not
 * clear, and never treats "absent from the remote snapshot" as a deletion.
 */
class SyncEngine(
    private val store: FirebaseSyncStore,
    private val transport: SyncTransport,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxOperationsPerRun: Int = 64,
    private val pageSize: Int = 200
) {
    data class Outcome(
        val pushed: Int = 0,
        val accepted: Int = 0,
        val conflicted: Int = 0,
        val failed: Int = 0,
        val pulled: Int = 0,
        val authRequired: Boolean = false,
        val failure: String? = null,
        /** A storage/session fault made this drain unsafe to continue; stop after the current op. */
        val stopDrain: Boolean = false
    ) {
        val retryLater: Boolean get() = failure != null || authRequired
    }

    /** Pushes until the outbox is empty, capped by [maxOperationsPerRun] so a worker run stays bounded. */
    suspend fun pushOnce(): Outcome {
        var outcome = Outcome()
        repeat(maxOperationsPerRun) {
            val operation = try {
                store.claim(now())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: IllegalStateException) {
                // A fenced/reset session is not a failure to retry: stop and report.
                return outcome.copy(failure = error.message ?: "STALE_SESSION")
            } ?: return outcome

            outcome = outcome.copy(pushed = outcome.pushed + 1)
            val result = try {
                transport.push(operation.envelope)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                // A transport exception is retryable. If even recording the retry fails, the claim is
                // left for lease/process reclaim and the drain stops rather than losing the failure.
                val code = error.javaClass.simpleName.take(64)
                val marked = persistFailure(operation, code, terminal = false)
                return outcome.copy(failed = outcome.failed + 1, failure = code, stopDrain = !marked)
            }

            outcome = when (result) {
                is PushOutcome.Receipt -> applyReceipt(operation, result, outcome)
                is PushOutcome.Refused -> {
                    val marked = persistFailure(operation, result.code, terminal = result.terminal, auth = result.auth)
                    if (result.auth) return outcome.copy(failed = outcome.failed + 1, authRequired = true, failure = result.code)
                    // A terminal refusal is retained evidence; a non-terminal one is a retry. Neither
                    // is a reason to stop draining other operations unless RETRY itself failed.
                    outcome.copy(failed = outcome.failed + 1, stopDrain = !marked)
                }
            }
            if (outcome.authRequired || outcome.stopDrain) return outcome
        }
        return outcome
    }

    /**
     * Records a failure without letting a second storage/session fault erase the first one.
     * Returns false when the state could not be persisted; the caller then leaves the claim intact
     * for lease/process reclaim and stops the drain.
     */
    private suspend fun persistFailure(
        operation: com.boz.reeliov1.data.local.FirebaseOperation,
        code: String,
        terminal: Boolean,
        auth: Boolean = false
    ): Boolean = try {
        store.fail(operation, now(), code, terminal = terminal, auth = auth)
        true
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (secondary: Exception) {
        false
    }

    private suspend fun applyReceipt(
        operation: com.boz.reeliov1.data.local.FirebaseOperation,
        result: PushOutcome.Receipt,
        outcome: Outcome
    ): Outcome = try {
        store.receipt(operation, result.receipt)
        val accepted = result.receipt["status"]?.jsonPrimitive?.contentOrNull == "ACCEPTED"
        if (accepted) outcome.copy(accepted = outcome.accepted + 1) else outcome.copy(conflicted = outcome.conflicted + 1)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        // The classification, not the exception type name, decides whether the user's work survives.
        // Only an explicit immutable-evidence violation is terminal; storage faults and stale owners
        // keep the same operation retryable or leave it claimed for reclaim (T03).
        when (val decision = SyncFailurePolicy.classifyReceiptFailure(error)) {
            is SyncFailurePolicy.Decision.Terminal -> {
                val marked = persistFailure(operation, decision.code, terminal = true)
                outcome.copy(failed = outcome.failed + 1, stopDrain = !marked)
            }
            is SyncFailurePolicy.Decision.Persistence -> {
                // The pass must not claim success: this operation did not settle.
                val marked = persistFailure(operation, decision.code, terminal = false)
                outcome.copy(failed = outcome.failed + 1, failure = decision.code, stopDrain = !marked)
            }
            is SyncFailurePolicy.Decision.Retry -> {
                val marked = persistFailure(operation, decision.code, terminal = false)
                outcome.copy(failed = outcome.failed + 1, failure = decision.code, stopDrain = !marked)
            }
            is SyncFailurePolicy.Decision.StopAttempt ->
                outcome.copy(failed = outcome.failed + 1, failure = decision.code, stopDrain = true)
        }
    }

    /**
     * Reconciles every collection. Rows are applied one kind at a time inside the store's transaction,
     * so a partial pull can never leave a half-applied collection.
     */
    suspend fun pullAll(): Outcome {
        if (!transport.supportsPull) return Outcome()
        var outcome = Outcome()
        for (kind in FirebaseSyncStore.KINDS) {
            var cursor: String? = null
            var total = 0
            while (true) {
                val page = try {
                    transport.pull(kind, pageSize, cursor)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    return outcome.copy(failure = error.javaClass.simpleName)
                }
                when (page) {
                    is PullOutcome.Refused -> return outcome.copy(
                        authRequired = page.auth,
                        failure = page.code
                    )
                    is PullOutcome.Collection -> {
                        if (page.rows.isNotEmpty()) {
                            try {
                                store.inbound(kind, page.rows)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (error: IllegalStateException) {
                                return outcome.copy(failure = error.message ?: "REJECTED_SNAPSHOT")
                            }
                            total += page.rows.size
                        }
                        if (page.complete || page.rows.isEmpty()) break
                        cursor = page.rows.lastOrNull()?.get("id")?.toString()?.trim('"')
                        if (cursor == null) break
                    }
                }
            }
            outcome = outcome.copy(pulled = outcome.pulled + total)
            if (total >= MAX_ROWS_PER_PULL) break
        }
        return outcome
    }

    /** One full synchronization pass: authoritative local writes first, then remote reconciliation. */
    suspend fun synchronize(): Outcome {
        val push = pushOnce()
        if (push.authRequired) return push
        val pull = pullAll()
        return Outcome(
            pushed = push.pushed, accepted = push.accepted, conflicted = push.conflicted,
            failed = push.failed + pull.failed, pulled = pull.pulled,
            authRequired = push.authRequired || pull.authRequired,
            failure = push.failure ?: pull.failure
        )
    }

    private companion object {
        /** Bound on one pass so a pathological remote cannot exhaust memory or the worker's budget. */
        const val MAX_ROWS_PER_PULL = 5_000
    }
}

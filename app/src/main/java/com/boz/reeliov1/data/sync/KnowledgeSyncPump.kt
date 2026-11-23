package com.boz.reeliov1.data.sync

import kotlinx.serialization.json.JsonObject

/**
 * Drives [KnowledgeSyncBridge] in both directions, one bounded batch at a time.
 *
 * Everything durable already lives elsewhere: the bridge decides *what* a record becomes, the outbox
 * decides *when* a mutation is retried, and [SyncEngine] decides *how* it reaches Firestore. What was
 * missing is the thing that repeatedly asks "which local records still owe the cloud a publish" and
 * "which pulled documents has Room not applied yet". That is the whole job here, deliberately:
 *
 *  - **Bounded.** Every call takes a limit and never iterates the library. A first sync of a large
 *    library is therefore a sequence of runs, not one long transaction.
 *  - **Non-wedging.** A single record that cannot be mapped (an unknown schema, a missing object)
 *    increments a counter and the batch continues. Aborting on the first problem is how a queue stops
 *    draining forever.
 *  - **Not a retry loop.** A failed publish is not retried here; the durable outbox owns attempts and
 *    backoff. The pump only decides that this record needs one attempt in this run.
 *  - **Idempotent.** Publishing a settled record and applying a stale document are both no-ops, so
 *    calling [push] or [pull] repeatedly cannot create a write amplification loop between Room and
 *    Firestore.
 */
class KnowledgeSyncPump(
    private val bridge: Channel,
    private val pending: PendingKnowledge,
    private val inbound: InboundKnowledge,
    private val now: () -> Long = System::currentTimeMillis
) {
    /**
     * The three bridge decisions the pump schedules. Narrow on purpose: the pump must not be able to
     * publish bytes, touch Room directly, or read the outbox, so its only possible effect is to ask the
     * bridge for a decision on one record.
     */
    interface Channel {
        suspend fun publish(uid: String, id: String): KnowledgeSyncBridge.Publish
        suspend fun applyRemote(uid: String, id: String, payload: JsonObject, revision: Long, nowMs: Long): KnowledgeSyncBridge.Apply
        suspend fun applyRemoteDelete(uid: String, id: String, revision: Long, nowMs: Long): KnowledgeSyncBridge.Apply
    }
    /** Local records that may owe the cloud a publish. Implementations must be owner-scoped. */
    fun interface PendingKnowledge {
        suspend fun ids(uid: String, limit: Int): List<String>
    }

    /** Documents already pulled into the local base table, in any order. */
    fun interface InboundKnowledge {
        suspend fun rows(uid: String, limit: Int): List<Row>
    }

    /** One pulled document. [deleted] is a tombstone, never an omission. */
    data class Row(val id: String, val revision: Long, val deleted: Boolean, val payload: JsonObject)

    data class Push(val published: Int, val rejected: Int, val failed: Int, val held: Int = 0, val lastRejection: String? = null) {
        val attempted: Int get() = published + rejected + failed + held
    }

    data class Pull(val applied: Int, val deleted: Int, val rejected: Int, val failed: Int, val lastRejection: String? = null) {
        val attempted: Int get() = applied + deleted + rejected + failed
    }

    suspend fun push(uid: String, limit: Int = DEFAULT_LIMIT): Push {
        var published = 0
        var rejected = 0
        var failed = 0
        var lastRejection: String? = null
        // A held record is not a failure: the outbox is waiting for a conflict to be reviewed.
        var held = 0
        for (id in pending.ids(uid, limit)) {
            // An account mismatch is a bug in the caller, not a data problem: propagate it rather than
            // recording a failure that would let a foreign write be retried under the wrong owner.
            // Every other IllegalArgumentException is a per-record refusal (for example a document
            // that exceeds the wire budget); it must be counted and the batch must continue.
            val outcome = try {
                bridge.publish(uid, id)
            } catch (mismatch: IllegalArgumentException) {
                if (mismatch.message == "ACCOUNT_MISMATCH") throw mismatch
                failed += 1
                lastRejection = mismatch.message
                continue
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // Cancellation is not a per-record failure. Absorbing it (it extends
                // IllegalStateException) would count the remaining batch as failed, keep calling a
                // suspended coroutine's bridge, and report a cancelled pass as an ordinary drain.
                throw cancelled
            } catch (_: Exception) {
                failed += 1
                continue
            }
            when (outcome) {
                is KnowledgeSyncBridge.Publish.Enqueued -> published += 1
                // The store kept the draft but queued nothing: waiting for review, not an error.
                KnowledgeSyncBridge.Publish.Held -> held += 1
                // Nothing to do is a success: the record is already acknowledged, not rejected.
                KnowledgeSyncBridge.Publish.Unchanged -> Unit
                // Objects are still local. The outbox is untouched, so this is retried once the bytes
                // are stored; counting it as rejected would hide a pending transfer.
                is KnowledgeSyncBridge.Publish.Pending -> failed += 1
                is KnowledgeSyncBridge.Publish.Rejected -> {
                    rejected += 1
                    // Kept so a caller can say *why* a record is not travelling. "rejected: 1" alone is
                    // indistinguishable from a bug, and a record that never travels is silent data loss
                    // from the user's point of view.
                    lastRejection = outcome.code
                }
            }
        }
        return Push(published = published, rejected = rejected, failed = failed, held = held, lastRejection = lastRejection)
    }

    suspend fun pull(uid: String, limit: Int = DEFAULT_LIMIT): Pull {
        var applied = 0
        var deleted = 0
        var rejected = 0
        var failed = 0
        var lastRejection: String? = null
        for (row in inbound.rows(uid, limit)) {
            val outcome = try {
                if (row.deleted) {
                    bridge.applyRemoteDelete(uid, row.id, row.revision, now())
                } else {
                    bridge.applyRemote(uid, row.id, row.payload, row.revision, now())
                }
            } catch (mismatch: IllegalArgumentException) {
                if (mismatch.message == "ACCOUNT_MISMATCH") throw mismatch
                failed += 1
                lastRejection = mismatch.message
                continue
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed += 1
                continue
            }
            when (outcome) {
                is KnowledgeSyncBridge.Apply.Applied -> if (row.deleted) deleted += 1 else applied += 1
                // Stale or superseded by local work: correct outcomes, nothing to report as failure.
                KnowledgeSyncBridge.Apply.IgnoredStale, KnowledgeSyncBridge.Apply.KeptLocal -> Unit
                is KnowledgeSyncBridge.Apply.UnsupportedSchema -> {
                    rejected += 1
                    lastRejection = "UNSUPPORTED_SCHEMA_${outcome.version}"
                }
                is KnowledgeSyncBridge.Apply.Rejected -> {
                    rejected += 1
                    lastRejection = outcome.code
                }
            }
        }
        return Pull(applied = applied, deleted = deleted, rejected = rejected, failed = failed, lastRejection = lastRejection)
    }

    companion object {
        /**
         * Small enough that one run finishes inside a WorkManager window and a foreground pass, large
         * enough that a typical library drains in a handful of runs.
         */
        const val DEFAULT_LIMIT = 64

        /** Binds the pump to the real bridge. The only place the two meet. */
        fun of(bridge: KnowledgeSyncBridge, pending: PendingKnowledge, inbound: InboundKnowledge, now: () -> Long = System::currentTimeMillis) =
            KnowledgeSyncPump(object : Channel {
                override suspend fun publish(uid: String, id: String) = bridge.publish(uid, id)
                override suspend fun applyRemote(uid: String, id: String, payload: JsonObject, revision: Long, nowMs: Long) =
                    bridge.applyRemote(uid, id, payload, revision, nowMs)
                override suspend fun applyRemoteDelete(uid: String, id: String, revision: Long, nowMs: Long) =
                    bridge.applyRemoteDelete(uid, id, revision, nowMs)
            }, pending, inbound, now)
    }
}

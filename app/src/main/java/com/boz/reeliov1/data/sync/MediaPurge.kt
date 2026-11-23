package com.boz.reeliov1.data.sync

/**
 * Whether a cloud object may be destroyed, decided apart from any storage call.
 *
 * Why this lives outside [MediaSync]: the key is `u/<ownerScope>/<kind>/<sha256>.<ext>`
 * ([MediaSync.keyFor]) — **the object is addressed by its bytes, not by a reel**. Two reels of one
 * account that hold identical bytes share one object, and so does a live reel and a tombstoned one
 * whose deletion is still owed to the cloud. Deleting the object while purging one reel therefore
 * destroys the other reel's only cloud copy. Nothing on the Worker side protects against this:
 * `remove()` in `worker/src/index.mjs` deletes whatever the authenticated owner scope names, with no
 * reference check and no fence, so the client is the only party that can know a reference exists.
 *
 * A client-side enumeration is still only *this device's* view. Another device of the same account
 * can hold a reference this database has never seen, and a tombstone row is recoverable until its
 * deletion is acknowledged and garbage-collected. So:
 *
 *  1. deletion is planned **only** when every proposed key is provably unshared here, the reference
 *     index is known to be complete, and the caller has opted in ([remoteDeleteAuthorized]);
 *  2. the decision is **all-or-nothing per reel** — a half-purged reference set is strictly worse
 *     than a wholly retained one, because it leaves a row pointing at bytes that are already gone;
 *  3. a delete is only a success when the transport **confirms** it, and the local reference is
 *     cleared only after every delete in the batch was confirmed. Anything else leaves the work
 *     item untouched and retryable.
 *
 * Uncertainty is a reason to retain, never a reason to delete.
 */
internal object MediaPurge {
    /** Stable codes. They are logged and asserted; none of them may imply a delete that did not happen. */
    const val NOTHING_TO_PURGE = "NOTHING_TO_PURGE"
    const val WORKER_UNCONFIGURED = "WORKER_UNCONFIGURED"
    /** This account holds no such row: nothing was enumerated, deleted or cleared. */
    const val NO_REEL = "MEDIA_PURGE_NO_REEL"
    /** Remote deletion is not authorized: no device can prove the absence of a reference elsewhere. */
    const val DEFERRED = "MEDIA_PURGE_DEFERRED"
    /** Another row of this owner still names the object. */
    const val SHARED = "MEDIA_OBJECT_SHARED"
    /** The key belongs to a different account: it is not ours to destroy. */
    const val FOREIGN_OWNER = "MEDIA_OBJECT_FOREIGN_OWNER"
    /** The index hit its row cap, so sharing cannot be ruled out. */
    const val INDEX_INCOMPLETE = "MEDIA_REFERENCE_INDEX_INCOMPLETE"
    /**
     * The row that names the objects cannot have its reference rewritten, so destroying the objects
     * would leave a permanent dangling reference — in this database and in the acknowledged cloud
     * document. A tombstone is exactly this case: the mutation ledger refuses to update a deleted row.
     */
    const val REFERENCE_UNCLEARABLE = "MEDIA_REFERENCE_UNCLEARABLE"
    /** A delete came back without confirmation. */
    const val DELETE_UNCONFIRMED = "MEDIA_DELETE_UNCONFIRMED"
    /** Objects are confirmed absent but Room refused the reference clear. */
    const val CLEAR_REFUSED = "MEDIA_REFERENCE_CLEAR_REFUSED"
    /** An object was deliberately kept after a failed upload or a mismatching read-back. */
    const val OBJECT_RETAINED = "MEDIA_OBJECT_RETAINED"

    sealed interface Plan {
        /** The reel carries no persisted reference: there is nothing to destroy and nothing to clear. */
        data object Empty : Plan

        /** Every object is provably unshared on a complete index and remote deletion was authorized. */
        data class Delete(val keys: List<R2ObjectKey>) : Plan

        /** At least one object must be kept, so the whole purge is held back. */
        data class Retain(val keys: List<R2ObjectKey>, val reasons: List<String>) : Plan
    }

    /**
     * @param proposed the objects this reel references, in slot order.
     * @param otherReferences key -> ids of *other* rows of this owner that reference it, live or tombstoned.
     * @param indexComplete false when the reference scan was truncated or its row count is unknown.
     * @param remoteDeleteAuthorized the caller's opt-in; false unless a storage-wide retention policy exists.
     * @param referenceClearPossible false when the referencing row cannot durably lose its reference.
     */
    fun plan(
        uid: String,
        proposed: List<R2ObjectKey>,
        otherReferences: Map<R2ObjectKey, List<String>>,
        indexComplete: Boolean,
        remoteDeleteAuthorized: Boolean,
        referenceClearPossible: Boolean = true
    ): Plan {
        val keys = proposed.distinct()
        if (keys.isEmpty()) return Plan.Empty
        val reasons = linkedSetOf<String>()
        for (key in keys) {
            if (!key.sameOwnerAs(uid)) reasons += FOREIGN_OWNER
            if (otherReferences[key]?.isNotEmpty() == true) reasons += SHARED
        }
        if (!indexComplete) reasons += INDEX_INCOMPLETE
        if (!referenceClearPossible) reasons += REFERENCE_UNCLEARABLE
        if (!remoteDeleteAuthorized) reasons += DEFERRED
        return if (reasons.isEmpty()) Plan.Delete(keys) else Plan.Retain(keys, reasons.toList())
    }

    sealed interface Outcome {
        /** Nothing was proposed. */
        data object Nothing : Outcome

        /** Every object was confirmed absent and the references were cleared by a committed write. */
        data class Cleared(val keys: List<R2ObjectKey>) : Outcome

        /** Objects were kept. No storage call was made and no local record changed, so this stays queued. */
        data class Retained(val keys: List<R2ObjectKey>, val reasons: List<String>) : Outcome

        /** A delete was not confirmed: nothing was cleared, and a retry can still converge. */
        data class Unconfirmed(val keys: List<R2ObjectKey>, val reasons: List<String>) : Outcome

        /**
         * Objects are confirmed absent but the reference clear was refused, so the references now name
         * bytes that are gone. Nothing local is dropped in this state and the sweep is retryable, but
         * recovery of *those bytes* from this device is no longer possible: re-acquisition has to go
         * through the source URL. This is why [MediaSync] only reaches it after a confirmed delete.
         */
        data class ClearRefused(val keys: List<R2ObjectKey>) : Outcome
    }

    /**
     * A command-id discriminator for the reference clear: a digest of exactly which references this
     * batch removes. Without it, a still-unacknowledged earlier `media-purge:<reelId>` mutation would
     * make a *later*, different clear replay as `AlreadyApplied` — reported as success while the row
     * still named the very objects the sweep had just destroyed. The clear must be idempotent for the
     * same reference set and never for another one.
     */
    fun clearToken(reelId: String, references: List<R2ObjectKey>): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update("media-purge\n$reelId\n".toByteArray(Charsets.UTF_8))
        for (key in references.distinct()) { md.update(key.value.toByteArray(Charsets.UTF_8)); md.update(0) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Runs a [Plan]. The callbacks are the seams that make this testable without a device, a database
     * or a network: [delete] must only return [R2Transfer.Result.Gone] for a confirmed absence, and
     * [discardLocal] is called once, after the reference clear committed.
     */
    suspend fun execute(
        plan: Plan,
        delete: suspend (R2ObjectKey) -> R2Transfer.Result,
        clearReferences: suspend () -> Boolean,
        discardLocal: () -> Unit,
        log: (String) -> Unit
    ): Outcome = when (plan) {
        Plan.Empty -> Outcome.Nothing

        is Plan.Retain -> {
            log("media purge retained objects=${plan.keys.size} ${plan.reasons.joinToString(" ")}")
            Outcome.Retained(plan.keys, plan.reasons)
        }

        is Plan.Delete -> {
            val reasons = mutableListOf<String>()
            for (key in plan.keys) {
                // A transport is a boundary. One delete that throws must not abort the sweep and must
                // never be counted as a deletion: an exception tells us nothing about the object.
                // Cancellation is not a transport condition: it propagates, work item intact.
                val result = runCatching { delete(key) }
                result.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                if (result.isFailure) {
                    val name = result.exceptionOrNull()?.javaClass?.simpleName.orEmpty()
                    reasons += "$DELETE_UNCONFIRMED:${name.ifBlank { "TRANSPORT_ERROR" }}"
                    continue
                }
                when (val outcome = result.getOrThrow()) {
                    // Idempotent by contract: already-absent is the confirmed end state we want.
                    R2Transfer.Result.Gone -> Unit
                    is R2Transfer.Result.Refused -> reasons += "$DELETE_UNCONFIRMED:${outcome.code}"
                    is R2Transfer.Result.Retryable -> reasons += "$DELETE_UNCONFIRMED:HTTP_${outcome.status}"
                    R2Transfer.Result.AuthRequired -> reasons += "$DELETE_UNCONFIRMED:AUTH_REQUIRED"
                    else -> reasons += "$DELETE_UNCONFIRMED:UNEXPECTED"
                }
            }
            if (reasons.isNotEmpty()) {
                // Never report a deletion we could not confirm, and never clear the reference that makes
                // this object findable again: the whole batch is retried, and a retried delete is Gone.
                log("media purge unconfirmed objects=${plan.keys.size} ${reasons.joinToString(" ")}")
                return Outcome.Unconfirmed(plan.keys, reasons)
            }
            if (!clearReferences()) {
                log("media purge clear refused objects=${plan.keys.size} $CLEAR_REFUSED")
                return Outcome.ClearRefused(plan.keys)
            }
            // Local bytes last: they are the only copy that could still be re-uploaded, and they are
            // worthless once the reference that named them is gone.
            discardLocal()
            Outcome.Cleared(plan.keys)
        }
    }
}

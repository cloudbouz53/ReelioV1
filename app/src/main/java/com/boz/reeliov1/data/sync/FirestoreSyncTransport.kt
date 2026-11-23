package com.boz.reeliov1.data.sync

import com.google.android.gms.tasks.Task
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Transaction
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*

/**
 * Production [SyncTransport] talking straight to Firebase Firestore.
 *
 * Every mutation is applied inside one Firestore transaction that reads the operation receipt, the
 * target document and its parents, so a retried or concurrent operation can never apply twice and can
 * never write a stale revision. Security Rules enforce the same invariants server-side, which is what
 * makes a client-computed receipt trustworthy: the client cannot commit anything the rules reject.
 *
 * There is no application backend in this path.
 */
class FirestoreSyncTransport(
    private val firestore: FirebaseFirestore,
    private val uid: String
) : SyncTransport {

    private fun user(): DocumentReference = firestore.collection("users").document(uid)

    private fun collection(kind: String): com.google.firebase.firestore.CollectionReference {
        require(kind in MutationProtocol.COLLECTIONS) { "UNKNOWN_COLLECTION" }
        return user().collection(kind)
    }

    private fun receiptRef(operationId: String): DocumentReference =
        user().collection(RECEIPTS).document(operationId)

    override suspend fun push(envelope: String): PushOutcome {
        val mutation = MutationProtocol.parse(envelope).getOrElse {
            // A malformed envelope will never become valid; retrying it would be an infinite loop.
            return PushOutcome.Refused("INVALID_ENVELOPE", terminal = true)
        }
        // Android's Transaction exposes only get(DocumentReference), so the cross-document guard runs
        // as a bounded pre-check. It fails closed, and the per-document compare-and-set below remains
        // the authority for revision safety.
        val deleteCategory = mutation.kind == DELETE && mutation.entityType == CATEGORIES
        val liveMembership = try {
            // An operation that already has a receipt is replayed, never re-decided: a reference that
            // appeared after its acceptance must not turn a settled deletion into a permanent wait.
            // CAS is evaluated before the reference wait (integrity plan §5 inv. 9): a stale,
            // tombstoned or missing target goes straight to the transaction, whose compare-and-set
            // records the CONFLICT receipt for review instead of waiting forever. The transaction stays
            // the authority; this read only decides whether a wait is meaningful.
            deleteCategory && !receiptRef(mutation.operationId).get().await().exists() &&
                categoryDeleteCasEligible(mutation) &&
                liveMembershipExists(mutation.entityId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            return PushOutcome.Refused("REFERENCE_CHECK_FAILED")
        }
        if (liveMembership) {
            // A category DELETE that still has a live reference is an ordering wait, not a refusal
            // (C5). Writing a CONFLICT receipt here permanently retired the user's deletion because the
            // detach had not been delivered yet; no receipt is written, so the immutable operation is
            // simply retried and `MutationProtocol.decide` stays fail-closed for any live reference
            // that still exists when the wait clears.
            return PushOutcome.Refused("REFERENCES_PENDING")
        }
        return try {
            firestore.runTransaction(Transaction.Function { transaction ->
                commit(transaction, mutation)
            }).await()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (denied: FirebaseFirestoreException) {
            // One transport status never proves the request was malformed (T03/R08). ABORTED is a
            // contention/retry signal; FAILED_PRECONDITION is ambiguous and retained. Both stay
            // retryable instead of silently retiring work the server may have committed.
            SyncFailurePolicy.transportRefusal(denied.code.name)
        } catch (error: Exception) {
            PushOutcome.Refused(error.javaClass.simpleName)
        }
    }

    /** Whether the stored category is live at exactly the DELETE's base revision. Absent means no. */
    private suspend fun categoryDeleteCasEligible(mutation: MutationProtocol.Mutation): Boolean {
        val snapshot = collection(CATEGORIES).document(mutation.entityId).get().await()
        if (!snapshot.exists()) return false
        val current = decode(snapshot, CATEGORIES)
        return !current.deleted && current.revision == mutation.baseRevision
    }

    private suspend fun liveMembershipExists(categoryId: String): Boolean =
        !collection(MEMBERSHIPS)
            .whereEqualTo("payload.categoryId", categoryId)
            .whereEqualTo("deleted", false)
            .limit(1)
            .get().await()
            .isEmpty

    private fun commit(
        transaction: Transaction,
        mutation: MutationProtocol.Mutation
    ): PushOutcome {
        val existingReceipt = transaction.get(receiptRef(mutation.operationId))
        if (existingReceipt.exists()) {
            val recorded = requireNotNull(existingReceipt.data).toJson().jsonObject
            // An operation id is an idempotency key: same request replays, a different one is a defect.
            if (recorded["request"] != mutation.raw) return PushOutcome.Refused("OPERATION_ID_REUSED", terminal = true)
            return PushOutcome.Receipt(MutationProtocol.decodeReceipt(recorded))
        }

        val reference = collection(mutation.entityType).document(mutation.entityId)
        val currentSnapshot = transaction.get(reference)
        val current = currentSnapshot.takeIf { it.exists() }?.let { decode(it, mutation.entityType) }
        val references = resolveReferences(transaction, mutation)

        // Ordering is not a conflict. A membership can legitimately be enqueued before the parent it
        // references has been delivered (the same pass publishes knowledge, and a category may still
        // be retrying). A CONFLICT receipt would permanently retire the user's move, so an absent
        // parent is reported as a retryable refusal and the immutable operation stays queued.
        if (membershipParentPending(mutation, references)) return PushOutcome.Refused("PARENT_PENDING")

        return when (val decision = MutationProtocol.decide(mutation, current, uid, references)) {
            is MutationProtocol.Decision.Accepted -> {
                transaction.set(reference, requireNotNull(decision.entity.toJson().toWire()))
                transaction.set(receiptRef(mutation.operationId), requireNotNull(decision.receipt.toWire()))
                PushOutcome.Receipt(decision.receipt)
            }
            is MutationProtocol.Decision.Conflict -> {
                transaction.set(receiptRef(mutation.operationId), requireNotNull(decision.receipt.toWire()))
                PushOutcome.Receipt(decision.receipt)
            }
            is MutationProtocol.Decision.OperationIdReused -> PushOutcome.Refused("OPERATION_ID_REUSED", terminal = true)
            is MutationProtocol.Decision.Invalid -> PushOutcome.Refused(decision.code, terminal = true)
        }
    }

    private fun resolveReferences(
        transaction: Transaction,
        mutation: MutationProtocol.Mutation
    ): MutationProtocol.References {
        if (mutation.entityType !in REFERENCED) return MutationProtocol.References()
        val reelId = mutation.payload["reelId"]?.jsonPrimitive?.contentOrNull
        val reel = reelId?.let { id ->
            transaction.get(collection(REELS).document(id)).takeIf { it.exists() }?.let { decode(it, REELS) }
        }
        var category: MutationProtocol.Entity? = null
        // A canonical production reel is published whole under `knowledge/{reelId}` and may never have
        // a metadata `reels` document. Resolve it only when the metadata document is absent, so a
        // tombstoned metadata reel stays authoritative.
        var knowledge: MutationProtocol.Entity? = null
        if (mutation.entityType == MEMBERSHIPS) {
            val categoryId = mutation.payload["categoryId"]?.jsonPrimitive?.contentOrNull
            if (categoryId != null) {
                category = transaction.get(collection(CATEGORIES).document(categoryId))
                    .takeIf { it.exists() }?.let { decode(it, CATEGORIES) }
            }
            if (reel == null && reelId != null) {
                knowledge = transaction.get(collection(KNOWLEDGE).document(reelId))
                    .takeIf { it.exists() }?.let { decode(it, KNOWLEDGE) }
            }
        }
        return MutationProtocol.References(reel = reel, category = category, knowledge = knowledge)
    }

    override suspend fun pull(kind: String, limit: Int, cursorId: String?): PullOutcome {
        if (kind !in MutationProtocol.COLLECTIONS) return PullOutcome.Refused("UNKNOWN_COLLECTION")
        return try {
            var query: Query = collection(kind).orderBy(FieldPath.documentId()).limit(limit.toLong())
            if (cursorId != null) query = query.startAfter(cursorId)
            val snapshot = query.get().await()
            val documents = snapshot.documents
            PullOutcome.Collection(
                rows = documents.mapNotNull { document -> document.data?.toJson() as? JsonObject },
                complete = documents.size < limit
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (denied: FirebaseFirestoreException) {
            PullOutcome.Refused(
                code = denied.code.name,
                auth = denied.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                    denied.code == FirebaseFirestoreException.Code.UNAUTHENTICATED
            )
        } catch (error: Exception) {
            PullOutcome.Refused(error.javaClass.simpleName)
        }
    }

    private fun decode(snapshot: DocumentSnapshot, entityType: String): MutationProtocol.Entity =
        MutationProtocol.decode(uid, requireNotNull(snapshot.data).toJson().jsonObject, entityType)

    private companion object {
        const val RECEIPTS = "receipts"
        const val REELS = "reels"
        const val CATEGORIES = "categories"
        const val MEMBERSHIPS = MEMBERSHIP_ENTITY
        const val KNOWLEDGE = "knowledge"
        const val DELETE = DELETE_KIND
        val REFERENCED = setOf("notes", MEMBERSHIPS)
    }
}

/** The only metadata child kind whose parent may live outside the metadata projection. */
private const val MEMBERSHIP_ENTITY = "memberships"

/** A membership tombstone carries an empty payload; it is a CAS transition, never an ordering wait. */
private const val DELETE_KIND = "DELETE"

/**
 * Whether a membership operation is merely early, not refused.
 *
 * Only a live CREATE/UPDATE may wait for a parent. Three shapes are deliberately *not* pending,
 * because each one has a real decision to record:
 *
 *  - **DELETE.** The request carries an empty payload by protocol, so it names no parent at all.
 *    Waiting here retired nothing and retried forever; the CAS/tombstone decision must run.
 *  - **A delivered tombstone.** Non-null metadata (or, when no metadata exists, canonical knowledge)
 *    covers both live and tombstoned parents. A tombstone is a decision for
 *    [MutationProtocol.decide] and produces the conflict receipt; absence is the only ordering gap,
 *    because reels are never hard-deleted.
 *  - **A resolved category.** Likewise live-or-tombstoned; only a missing category document is a
 *    publish-order gap.
 *
 * Only genuinely absent required parents return `true`, which leaves the immutable envelope queued
 * with no receipt and no mutation.
 */
internal fun membershipParentPending(
    mutation: MutationProtocol.Mutation,
    references: MutationProtocol.References
): Boolean {
    if (mutation.entityType != MEMBERSHIP_ENTITY) return false
    if (mutation.kind == DELETE_KIND) return false
    if (mutation.payload["reelId"]?.jsonPrimitive?.contentOrNull == null) return true
    // The metadata document, when present, is authoritative; resolveReferences only consults
    // `knowledge/{reelId}` when the metadata document is absent.
    if (references.reel == null && references.knowledge == null) return true
    val categoryId = mutation.payload["categoryId"]?.jsonPrimitive?.contentOrNull ?: return false
    return references.category == null
}

/** Firestore <-> JSON conversion. Only protocol-legal value types survive. */
internal fun JsonElement.toWire(): Any? = when (this) {
    is JsonNull -> null
    is JsonPrimitive -> when {
        isString -> content
        booleanOrNull != null -> booleanOrNull
        longOrNull != null -> longOrNull
        doubleOrNull != null -> doubleOrNull
        else -> content
    }
    is JsonObject -> entries.associate { it.key to it.value.toWire() }
    is JsonArray -> map { it.toWire() }
}

internal fun Any?.toJson(): JsonElement = when (this) {
    null -> JsonNull
    is JsonElement -> this
    is String -> JsonPrimitive(this)
    is Boolean -> JsonPrimitive(this)
    is Number -> JsonPrimitive(this)
    is Map<*, *> -> JsonObject(
        entries.associate {
            require(it.key is String) { "UNSUPPORTED_WIRE_VALUE" }
            it.key as String to it.value.toJson()
        }
    )
    is List<*> -> JsonArray(map { it.toJson() })
    else -> error("UNSUPPORTED_WIRE_VALUE")
}

internal suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (!continuation.isActive) return@addOnCompleteListener
        if (task.isSuccessful) continuation.resume(task.result as T)
        else continuation.resumeWithException(task.exception ?: IllegalStateException("SDK_TASK_FAILED"))
    }
}

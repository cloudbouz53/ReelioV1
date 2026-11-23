package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.RecoveryActionStates
import com.boz.reeliov1.data.local.RecoveryCodecs
import com.boz.reeliov1.data.local.RecoveryReviewStatuses
import com.boz.reeliov1.data.local.ReelioDatabase
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException

/** One durable class of history this phase deliberately retains, with its observable count. */
data class RetentionReason(val reason: String, val count: Int)

/**
 * What the retention policy would keep and what it may losslessly compact.
 *
 * [retained] never lists an eviction: this phase has no destructive GC. The counts exist so storage
 * growth is reportable; the only write this policy performs is a representation change on a resolved
 * review.
 */
data class RetentionPlan(
    val retained: List<RetentionReason>,
    val compactableReviews: List<String>,
    val retainedReviewDecodedBytes: Long,
    val incompleteMediaReferences: Int,
    /** Non-null when retained review bytes exceed the reporting bound; nothing is evicted. */
    val storageBlock: String? = null
)

sealed interface CompactionOutcome {
    data class Compacted(val reviewId: String, val originalBytes: Int, val storedBytes: Int) : CompactionOutcome
    /** Nothing needed to change (unresolved, already compact, or no accepted target). */
    data class Skipped(val reviewId: String, val code: String) : CompactionOutcome
    /** The original representation is still in place and readable. */
    data class Failed(val reviewId: String, val code: String) : CompactionOutcome
}

/**
 * T11 retention: retain unresolved/unknown history indefinitely and compact only the storage
 * representation of reviews whose target was accepted.
 *
 * What is never eligible here: unresolved reviews/actions/conflicts, held drafts, unresolved or
 * terminal operations, UNKNOWN manifests, note tombstones, receipts and media. That is not an
 * oversight to be "completed" later; destructive retention requires a separate design and
 * authorization. This class therefore exposes no delete API at all.
 *
 * Compaction is lossless by construction: the decoded bytes, their SHA-256, the source token, the
 * review id and the action identity are unchanged; only `PLAIN` bytes become the same bytes in a
 * `GZIP` stream. A failure of any check leaves the original blob untouched.
 */
class RecoveryRetentionPolicy(
    private val db: ReelioDatabase,
    private val uid: String,
    private val access: RecoveryOwnerAccess,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxCompactBatch: Int = MAX_COMPACT_BATCH
) {
    suspend fun plan(): RetentionPlan = access.access {
        val recovery = db.recoveryDao()
        val retained = buildList {
            add(RetentionReason("REVIEW_OPEN", recovery.reviewCountByStatus(uid, RecoveryReviewStatuses.OPEN)))
            add(RetentionReason("REVIEW_BLOCKED", recovery.reviewCountByStatus(uid, RecoveryReviewStatuses.BLOCKED)))
            add(RetentionReason("REVIEW_COPY_PENDING_SYNC", recovery.reviewCountByStatus(uid, RecoveryReviewStatuses.COPY_PENDING_SYNC)))
            add(RetentionReason("ACTION_PREPARED", recovery.actionCountByState(uid, RecoveryActionStates.PREPARED)))
            add(RetentionReason("ACTION_BLOCKED", recovery.actionCountByState(uid, RecoveryActionStates.BLOCKED)))
            add(RetentionReason("ACTION_LOCAL_COMMITTED", recovery.actionCountByState(uid, RecoveryActionStates.LOCAL_COMMITTED)))
            add(RetentionReason("CONFLICT_OPEN", recovery.conflictCountByStatus(uid, "OPEN")))
            add(RetentionReason("CONFLICT_BLOCKED", recovery.conflictCountByStatus(uid, "BLOCKED")))
            add(RetentionReason("CONFLICT_COPY_PENDING_SYNC", recovery.conflictCountByStatus(uid, "COPY_PENDING_SYNC")))
            add(RetentionReason("HELD_KNOWLEDGE_DRAFT", recovery.knowledgeDraftCount(uid)))
            add(RetentionReason("UNRESOLVED_KNOWLEDGE_OPERATION", recovery.knowledgeOperationCountByState(uid, "READY") +
                recovery.knowledgeOperationCountByState(uid, "RETRY") +
                recovery.knowledgeOperationCountByState(uid, "CLAIMED") +
                recovery.knowledgeOperationCountByState(uid, "AUTH_REQUIRED")))
            add(RetentionReason("TERMINAL_REJECTED_OPERATION", recovery.knowledgeOperationCountByState(uid, "REJECTED")))
            add(RetentionReason("UNKNOWN_MANIFEST", recovery.unknownManifestCount(uid)))
            add(RetentionReason("DELETED_NOTE_HISTORY", recovery.deletedNoteHistoryCount(uid)))
            add(RetentionReason("INCOMPLETE_MEDIA_LEDGER", db.mediaLedgerDao().incomplete(uid).size))
        }.filter { it.count > 0 }
        val decodedBytes = recovery.retainedReviewDecodedBytes(uid) ?: 0L
        RetentionPlan(
            retained = retained,
            compactableReviews = recovery.compactableReviewIds(uid, maxCompactBatch),
            retainedReviewDecodedBytes = decodedBytes,
            incompleteMediaReferences = db.mediaLedgerDao().incomplete(uid).size,
            storageBlock = if (decodedBytes > MAX_RETAINED_REVIEW_BYTES) "REVIEW_STORAGE_PRESSURE" else null
        )
    }

    /**
     * Compacts one resolved review from `PLAIN` to `GZIP`, verifying the exact decoded bytes inside
     * the same owner transaction as the representation write.
     */
    suspend fun compactReview(reviewId: String): CompactionOutcome {
        val review = access.access { db.recoveryDao().review(uid, reviewId) }
            ?: return CompactionOutcome.Skipped(reviewId, "REVIEW_NOT_FOUND")
        if (review.status != RecoveryReviewStatuses.RESOLVED) {
            return CompactionOutcome.Skipped(reviewId, "UNRESOLVED_REVIEW")
        }
        if (review.codec == RecoveryCodecs.GZIP) return CompactionOutcome.Skipped(reviewId, "ALREADY_COMPACTED")
        if (review.codec != RecoveryCodecs.PLAIN) return CompactionOutcome.Skipped(reviewId, "UNKNOWN_REVIEW_CODEC")
        val action = access.access { db.recoveryDao().actionForReview(uid, reviewId) }
            ?: return CompactionOutcome.Skipped(reviewId, "NO_ACCEPTED_TARGET")
        if (action.state != RecoveryActionStates.ACKED) {
            return CompactionOutcome.Skipped(reviewId, "TARGET_NOT_ACKNOWLEDGED")
        }
        val bytes = try {
            RecoveryReviewCodec.decodeBytes(review)
        } catch (failure: RecoveryRefused) {
            return CompactionOutcome.Failed(reviewId, failure.code)
        }
        val compressed = try {
            java.io.ByteArrayOutputStream().use { buffer ->
                GZIPOutputStream(buffer).use { it.write(bytes) }
                buffer.toByteArray()
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return CompactionOutcome.Failed(reviewId, "COMPRESSION_FAILED")
        }
        return try {
            access.access {
                val current = db.recoveryDao().review(uid, reviewId)
                    ?: throw RecoveryRefused("REVIEW_CHANGED")
                if (current.codec != RecoveryCodecs.PLAIN || current.decodedDigest != review.decodedDigest ||
                    current.decodedBytes != review.decodedBytes
                ) throw RecoveryRefused("REVIEW_CHANGED")
                val updated = db.recoveryDao().replaceReviewRepresentation(
                    uid, reviewId, RecoveryCodecs.PLAIN, review.decodedDigest, review.decodedBytes,
                    compressed, RecoveryCodecs.GZIP, nowMs()
                )
                if (updated != 1) throw RecoveryRefused("REVIEW_CHANGED")
                // Verify in the same transaction: a damaged codec/digest must roll the write back,
                // not leave an unreadable snapshot. Identity and provenance fields must be unchanged.
                val stored = db.recoveryDao().review(uid, reviewId)
                    ?: throw RecoveryRefused("REVIEW_CHANGED")
                if (stored.reviewId != review.reviewId || stored.sourceReelId != review.sourceReelId ||
                    stored.sourceToken != review.sourceToken || stored.decodedDigest != review.decodedDigest ||
                    stored.decodedBytes != review.decodedBytes || stored.conflictKeysJson != review.conflictKeysJson ||
                    stored.availabilityJson != review.availabilityJson
                ) throw RecoveryRefused("COMPACTION_PROVENANCE_MISMATCH")
                if (!RecoveryReviewCodec.decodeBytes(stored).contentEquals(bytes)) {
                    throw RecoveryRefused("COMPACTION_BYTES_MISMATCH")
                }
            }
            CompactionOutcome.Compacted(reviewId, bytes.size, compressed.size)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RecoveryRefused) {
            // The owner transaction rolled back; the original PLAIN blob is still readable.
            CompactionOutcome.Failed(reviewId, failure.code)
        } catch (failure: Exception) {
            CompactionOutcome.Failed(reviewId, "COMPACTION_FAILED")
        }
    }

    companion object {
        /** One plan page bounds the work a caller can be asked to review. */
        const val MAX_COMPACT_BATCH = 200

        /** Reporting bound only: crossing it reports pressure; nothing is deleted. */
        const val MAX_RETAINED_REVIEW_BYTES = 256L * 1024 * 1024
    }
}

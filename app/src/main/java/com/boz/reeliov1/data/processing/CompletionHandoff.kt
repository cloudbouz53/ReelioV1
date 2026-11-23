package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.library.DataResult

/** Immutable attempt provenance, captured before acquisition; contains no credential. */
internal data class CompletionOwner(
    val uid: String,
    val generation: String,
    val requestId: String,
    val url: String,
)

/**
 * Room completion boundary.
 * Implementations must fence the authenticated owner and commit content + replay evidence atomically.
 * A failure leaves staging intact.
 */
internal interface CompletionHandoff {
    suspend fun begin(requestId: String, url: String): DataResult<CompletionOwner>
    suspend fun authorize(owner: CompletionOwner): Boolean
    suspend fun stage(owner: CompletionOwner, entry: CompletedReel): DataResult<Unit> = DataResult.Success(Unit)
    suspend fun completed(owner: CompletionOwner): DataResult<ProcessingJob?> = DataResult.Success(null)
    suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob): DataResult<ProcessingJob>
}

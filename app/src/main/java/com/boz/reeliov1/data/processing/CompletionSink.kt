package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.ReelProcessing

/**
 * How a device-completed Reel becomes durable.
 *
 * The device owns the completion: nothing is posted anywhere.
 *
 * Implementations must never invent a success: a reel is committed with the same owner fence, the same
 * candidate revalidation and the same transaction.
 */
internal interface CompletionSink {
    /** @param owner the fenced owner of this attempt. */
    suspend fun acknowledge(owner: CompletionOwner, entry: CompletedReel): DataResult<ProcessingJob>
}

/**
 * The cloud continuation that runs *after* a local completion is durable.
 *
 * A port for the same reason [com.boz.reeliov1.data.sync.SyncRuntime] is one: the account, the transfer
 * client and the media channels are assembled per storage mode, and the processing layer must not learn
 * which runtime exists. The ordering itself lives in one place —
 * `AndroidCloudStartup.CloudSync.pass()` — and is never re-implemented here.
 */
internal fun interface CompletionContinuation {
    /**
     * Publishes what this device just committed and returns whether a pass actually ran.
     *
     * Best effort by contract: a false return means the durable retry loop still owns the work, so a
     * caller must not treat it as a failure of the completion. Never throws.
     */
    suspend fun publish(owner: CompletionOwner): Boolean
}

/**
 * ROOM completion: commit locally, and let the caller's continuation publish afterwards.
 *
 * The acknowledgement is produced locally. The reel id is the attempt id, the only id the local store
 * can mint, and the candidate that is written is the one this device validated, re-checked inside the
 * commit transaction.
 */
internal class RoomCompletionSink(private val handoff: CompletionHandoff) : CompletionSink {
    override suspend fun acknowledge(owner: CompletionOwner, entry: CompletedReel): DataResult<ProcessingJob> {
        if (entry.requestId != owner.requestId || entry.url != owner.url) {
            return DataResult.Failure(DataFailure.VALIDATION, retryable = false)
        }
        return handoff.commit(owner, entry, localAcknowledgement(owner, entry))
    }

    private fun localAcknowledgement(owner: CompletionOwner, entry: CompletedReel) = ProcessingJob(
        jobId = owner.requestId,
        // Room identifies the reel by the attempt id; there is no second identifier to mint.
        reelId = owner.requestId,
        processing = ReelProcessing(
            status = ProcessingStatus.COMPLETED,
            groqModel = entry.result.model,
            startedAt = entry.startedAt.toString(),
            completedAt = entry.completedAt.toString(),
            ar = entry.result.ar,
            en = entry.result.en,
        ),
        alreadyExisted = false,
    )
}

package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.library.DataResult

/**
 * Answers one question *before* any paid provider call: has this device already completed this video?
 *
 * It is a port rather than a concrete lookup because only a local store with durable content can answer
 * it: Room answers from the alias table the completion commit writes.
 *
 * Implementations must be owner-fenced and side-effect free — this is a read, and a miss must leave no
 * trace. [DataResult.Success] with a null value means "no identical video"; a failure means the question
 * could not be answered (no session, unreadable store) and the caller decides whether to continue.
 */
internal fun interface DuplicateIndex {
    suspend fun completedFor(identity: VideoIdentity): DataResult<ProcessingJob?>
}

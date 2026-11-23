package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.local.AliasInput
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.RoomCompletionStore
import com.boz.reeliov1.data.local.RoomReelMapper
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import com.boz.reeliov1.data.sync.SyncRuntime
import kotlinx.coroutines.CancellationException

/**
 * Shared Room completion adapters.
 *
 * The only variant-specific input is [runtimeProvider]: debug supplies the admitted production or
 * emulator session, release supplies the admitted production session only. Nothing else about the
 * handoff, duplicate index or continuation differs, so there is exactly one implementation.
 */
internal class RoomCompletionHandoff(
    private val runtimeProvider: () -> SyncRuntime?
) : CompletionHandoff {

    private suspend fun <T> access(
        owner: CompletionOwner? = null,
        block: suspend (RoomCompletionStore) -> T
    ): DataResult<T> {
        val runtime = runtimeProvider() ?: return DataResult.Failure(DataFailure.UNAUTHORIZED)
        val session = runtime.session.value ?: return DataResult.Failure(DataFailure.UNAUTHORIZED)
        if (owner != null && session.uid != owner.uid) return DataResult.Failure(DataFailure.UNAUTHORIZED)
        return try {
            DataResult.Success(runtime.access(session) {
                block(RoomCompletionStore(session.db, session.uid, session.generation))
            })
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IllegalArgumentException) {
            DataResult.Failure(DataFailure.VALIDATION)
        } catch (error: IllegalStateException) {
            DataResult.Failure(
                if (error.message in setOf(
                        "STALE_SESSION", "AUTH_REQUIRED", "COMPLETION_OWNER_MISMATCH", "COMPLETION_OWNER_MISSING"
                    )
                ) DataFailure.UNAUTHORIZED else DataFailure.CONFLICT
            )
        } catch (_: Exception) {
            DataResult.Failure(DataFailure.PERSISTENCE, retryable = true)
        }
    }

    override suspend fun begin(requestId: String, url: String) = access { it.begin(requestId, url) }

    override suspend fun authorize(owner: CompletionOwner): Boolean =
        access(owner) { it.authorize(owner) } is DataResult.Success

    override suspend fun stage(owner: CompletionOwner, entry: CompletedReel) = access(owner) {
        require(entry.requestId == owner.requestId && entry.url == owner.url)
        it.stage(owner, entry.localCandidate())
    }

    override suspend fun completed(owner: CompletionOwner): DataResult<ProcessingJob?> = access(owner) {
        it.completed(owner)?.let { reel -> ProcessingJob(owner.requestId, reel.id, reel.processing) }
    }

    override suspend fun commit(
        owner: CompletionOwner,
        entry: CompletedReel,
        acknowledgement: ProcessingJob
    ): DataResult<ProcessingJob> = access(owner) {
        require(acknowledgement.jobId == owner.requestId &&
            acknowledgement.processing.status == com.boz.reeliov1.data.library.ProcessingStatus.COMPLETED)
        require(entry.requestId == owner.requestId && entry.url == owner.url)
        // Revalidate the immutable candidate in the SAME fenced transaction as the content write.
        it.stage(owner, entry.localCandidate())
        val reel = it.commit(owner, requireNotNull(acknowledgement.reelId), entry.result)
        ProcessingJob(owner.requestId, reel.id, reel.processing, alreadyExisted = acknowledgement.alreadyExisted)
    }
}

/**
 * Pre-paid duplicate detection over the same alias table a completion commit writes.
 *
 * Three properties matter more than speed here:
 *  - it is a plain read inside the owner fence, so it can never claim a reel for another account;
 *  - it only matches hashes of identities [VideoIdentity] could state with confidence, so two different
 *    videos that merely look alike cannot collide;
 *  - aliases are deleted with their reel, so a deleted reel stops matching and re-processing it stays
 *    legitimate.
 */
internal class RoomDuplicateIndex(
    private val runtimeProvider: () -> SyncRuntime?
) : DuplicateIndex {
    override suspend fun completedFor(identity: VideoIdentity): DataResult<ProcessingJob?> {
        val inputs = identity.aliases.map { AliasInput(it.first, it.second) }
        if (inputs.isEmpty()) return DataResult.Success(null)
        val runtime = runtimeProvider() ?: return DataResult.Failure(DataFailure.UNAUTHORIZED)
        val session = runtime.session.value ?: return DataResult.Failure(DataFailure.UNAUTHORIZED)
        return try {
            DataResult.Success(runtime.access(session) {
                val match = LocalWriteStore(session.db).findDuplicates(session.uid, inputs).firstOrNull()
                    ?: return@access null
                val reel = session.db.libraryDao().reel(session.uid, match.existingReelId)
                    ?.takeIf { it.deletedAtMs == null }
                    ?: return@access null
                ProcessingJob(
                    jobId = reel.id,
                    reelId = reel.id,
                    processing = RoomReelMapper.toReel(reel, emptyList()).processing,
                    alreadyExisted = true,
                )
            })
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // An unreadable index is not evidence of a duplicate, and is not evidence of its absence: the
            // caller may still proceed, and the commit keeps its own uniqueness check as the last word.
            DataResult.Failure(DataFailure.PERSISTENCE, retryable = true)
        }
    }
}

/**
 * The cloud continuation after a local commit.
 *
 * It runs nothing itself. When the real cloud runtime is installed it asks that runtime for ONE bounded
 * pass — the same `CloudSync.pass()` the periodic loop runs, in the same order: media bytes, then
 * knowledge, then the outbox drain. Otherwise it queues a pass on the selected runtime. Either way the
 * durable media channel and knowledge outbox remain the source of truth, so a deferred pass is never a
 * lost completion.
 */
internal class CloudCompletionContinuation(
    private val runtimeProvider: () -> SyncRuntime?
) : CompletionContinuation {
    override suspend fun publish(owner: CompletionOwner): Boolean {
        if (AndroidCloudStartup.publish(owner.uid)) return true
        val runtime = runtimeProvider() ?: return false
        val session = runtime.session.value ?: return false
        if (session.uid != owner.uid) return false
        runtime.schedule(session)
        return false
    }
}
package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.LibraryModeRouting

/**
 * Debug ROOM routing for the recovery surface.
 *
 * It reuses [LibraryModeRouting.selectedRuntime] — the exact runtime, owner lock and database the
 * library is using — instead of resolving a second database or implicitly starting/signing in an
 * emulator. Every call authorizes the currently admitted session through `runtime.access`; the
 * recovery service performs its own durable transactions and long IO outside those callbacks.
 */
internal object RecoveryModeRouting {
    fun capability(): RecoveryCapability = DebugRecoveryCapability
}

private object DebugRecoveryCapability : RecoveryCapability {
    override val available: Boolean get() = LibraryModeRouting.selectedRuntime()?.session?.value != null

    private suspend fun <T> withSession(block: suspend (RuntimeRecovery) -> T): T {
        val runtime = LibraryModeRouting.selectedRuntime() ?: throw RecoveryRefused("RECOVERY_UNAVAILABLE")
        val session = runtime.session.value ?: throw RecoveryRefused("AUTH_REQUIRED")
        return block(RuntimeRecovery(runtime, session))
    }

    override suspend fun list(after: RecoveryCursor?, limit: Int): RecoveryPage =
        withSession { it.service.list(after, limit) }

    override suspend fun review(reelId: String): RecoveryReview = withSession { it.service.review(reelId) }

    override suspend fun reviewForCopy(reelId: String): RecoveryReview =
        withSession { it.service.reviewForCopy(reelId) }

    override suspend fun saveAsNew(
        reviewId: String,
        expectedDigest: String,
        actionId: String,
        aliasPolicy: RecoveryAliasPolicy
    ): RecoveryResult = withSession { context ->
        // The shipped flow must reserve and prepare before committing; without this the service
        // correctly refuses with UNKNOWN_ACTION/PREPARATION_REQUIRED and the feature is unreachable.
        if (context.service.actionForReview(reviewId) == null) {
            when (val reserved = context.service.reserve(reviewId, actionId, aliasPolicy)) {
                is ReservationResult.Blocked -> return@withSession RecoveryResult.Blocked(reserved.code)
                is ReservationResult.NeedsReview -> return@withSession RecoveryResult.NeedsReview(reserved.code)
                is ReservationResult.Reserved -> Unit
            }
            when (val prepared = context.preparation.prepare(reviewId, actionId)) {
                is RecoveryContentPreparation.PreparationResult.Blocked ->
                    return@withSession RecoveryResult.Blocked(prepared.code)
                is RecoveryContentPreparation.PreparationResult.Prepared -> Unit
            }
        }
        context.service.saveAsNew(reviewId, expectedDigest, actionId, aliasPolicy)
    }

    override suspend fun action(actionId: String): RecoveryAction? = withSession { it.service.action(actionId) }

    override suspend fun actionForReview(reviewId: String): RecoveryAction? =
        withSession { it.service.actionForReview(reviewId) }

    override suspend fun compact(reviewId: String): CompactionOutcome = withSession { it.retention.compactReview(reviewId) }

    override suspend fun issueCount(): Int = if (!available) 0 else withSession { it.service.list(null, 1).total }

    private class RuntimeRecovery(runtime: SyncRuntime, session: AccountSession) {
        private val access = object : RecoveryOwnerAccess {
            override suspend fun <T> access(block: suspend () -> T): T = runtime.access(session, block)
        }
        val service = KnowledgeConflictRecovery(session.db, session.store, access)
        val retention = RecoveryRetentionPolicy(session.db, session.uid, access)
        // No Worker/channel adapter is available through the selected runtime yet; media-bearing
        // sources block honestly (CONTENT_NOT_ON_DEVICE) instead of being declared recovered.
        val preparation = RecoveryContentPreparation(
            session.db, session.store, channels = null, transfer = null, access = access
        )
    }
}

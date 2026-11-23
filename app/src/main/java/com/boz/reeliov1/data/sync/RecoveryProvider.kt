package com.boz.reeliov1.data.sync

/**
 * The recovery surface the UI may use.
 *
 * The implementation is selected by source set ([RecoveryModeRouting]): a debug ROOM build binds the
 * same admitted runtime the library uses, while release returns [unavailable] and never initializes
 * Firebase or opens a database. The interface deliberately exposes DTOs, not tables or runtimes, so
 * the main screen cannot reach either.
 */
interface RecoveryCapability {
    /** True only while an admitted owner is available in this build. */
    val available: Boolean

    suspend fun list(after: RecoveryCursor?, limit: Int = 50): RecoveryPage
    suspend fun review(reelId: String): RecoveryReview

    /** The product-flow review: reuses the review owned by a durable action for this source. */
    suspend fun reviewForCopy(reelId: String): RecoveryReview
    suspend fun saveAsNew(
        reviewId: String,
        expectedDigest: String,
        actionId: String,
        aliasPolicy: RecoveryAliasPolicy
    ): RecoveryResult
    suspend fun action(actionId: String): RecoveryAction?
    suspend fun actionForReview(reviewId: String): RecoveryAction?
    suspend fun compact(reviewId: String): CompactionOutcome
    suspend fun issueCount(): Int

    companion object {
        /** The release implementation: no SDK initialization, no database, no content. */
        val unavailable: RecoveryCapability = object : RecoveryCapability {
            override val available: Boolean get() = false
            override suspend fun list(after: RecoveryCursor?, limit: Int): RecoveryPage =
                throw RecoveryRefused("RECOVERY_UNAVAILABLE")
            override suspend fun review(reelId: String): RecoveryReview =
                throw RecoveryRefused("RECOVERY_UNAVAILABLE")
            override suspend fun reviewForCopy(reelId: String): RecoveryReview =
                throw RecoveryRefused("RECOVERY_UNAVAILABLE")
            override suspend fun saveAsNew(
                reviewId: String, expectedDigest: String, actionId: String, aliasPolicy: RecoveryAliasPolicy
            ): RecoveryResult = RecoveryResult.Blocked("RECOVERY_UNAVAILABLE")
            override suspend fun action(actionId: String): RecoveryAction? = null
            override suspend fun actionForReview(reviewId: String): RecoveryAction? = null
            override suspend fun compact(reviewId: String): CompactionOutcome =
                CompactionOutcome.Skipped(reviewId, "RECOVERY_UNAVAILABLE")
            override suspend fun issueCount(): Int = 0
        }
    }
}

/** The only entry point the UI uses. Source sets bind the implementation. */
object RecoveryProvider {
    fun capability(): RecoveryCapability = RecoveryModeRouting.capability()
}

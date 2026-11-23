package com.boz.reeliov1.data.management

import android.net.Uri

/** Display-only evidence for the private C2 confirmation. It is not export authority. */
data class PrivateExportConfirmation(
    val accountUid: String,
    val archiveType: String,
    /** Live reels written without their video (not on the device and not fetchable from the cloud copy). */
    val mediaNotIncluded: Int = 0
)

/**
 * High-level, user-facing uncertainty and publication state representation for Room export.
 * Explains side effects, failure modes, and verification guarantees to users in English & Arabic.
 */
enum class PrivateExportUiStage {
    IDLE,
    PREPARING,
    VERIFYING,
    CONFIRMATION_PENDING,
    DESTINATION_CHOOSING,
    DESTINATION_RECEIVED,
    PUBLISHING,
    CANCELLED,
    AUTHORIZATION_REVOKED,
    PROVIDER_FAILED,
    OUTPUT_UNCERTAIN,
    VERIFIED_COMPLETION
}

/**
 * ROOM export boundary. Implementations retain live original-session authority; only
 * [publish] may open the destination URI, and only through the guarded publisher.
 */
interface PrivateExportController {
    suspend fun prepare(): PrivateExportConfirmation
    /** Durably commits PICKER_OUTSTANDING and returns its unique launch correlation token. */
    suspend fun confirm(): String
    suspend fun cancelConfirmation()
    /** Validates the original job/attempt and records only the picker outcome. */
    suspend fun receivePickerResult(uri: Uri?)
    /** Copies the verified private archive to the received destination, verifies it by readback and reports the outcome. */
    suspend fun publish(uri: Uri): PrivateExportUiStage
    fun close()
}

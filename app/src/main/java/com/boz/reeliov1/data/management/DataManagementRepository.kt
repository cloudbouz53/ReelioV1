package com.boz.reeliov1.data.management

import java.io.File

const val MAX_BACKUP_BYTES = 256L * 1024 * 1024

enum class DataIssue { CONNECTION, AUTH, INVALID_BACKUP, UNSUPPORTED_VERSION, TOO_LARGE, MEDIA, BUSY, UNAVAILABLE, FILE, UNKNOWN }
class DataManagementException(val issue: DataIssue) : Exception()

data class DataSummary(
    val status: String, val imported: Int = 0, val skipped: Int = 0, val failed: Int = 0,
    val deletedReels: Int = 0, val pendingMedia: Int = 0, val retainedMedia: Int = 0,
    /** Import breakdown. [skipped] equals [alreadyPresent]; [failed] equals [missingVideo] + [damaged]. */
    val alreadyPresent: Int = 0, val missingVideo: Int = 0, val damaged: Int = 0
)

interface DataManagementRepository {
    /** Revalidate a screen's original owner/session around asynchronous file-picker work. */
    suspend fun validateAccess() = Unit
    /**
     * Gate before invoking the external destination writer (the URI may already exist).
     * This is NOT an atomic-write guarantee: generic SAF providers can expose bytes before
     * a copy finishes or fails.
     * Owner-scoped repositories must reject until a publication contract is verified.
     */
    suspend fun validatePublication() = validateAccess()
    suspend fun export(destination: File)
    suspend fun export(destination: File, onProgress: (Long, Long) -> Unit) = export(destination)
    suspend fun importBackup(source: File): DataSummary
    suspend fun reset(): DataSummary
}

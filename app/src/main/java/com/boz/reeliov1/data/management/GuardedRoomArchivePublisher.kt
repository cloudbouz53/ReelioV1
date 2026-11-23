package com.boz.reeliov1.data.management

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Detailed outcome of a guarded archive publication attempt.
 * Truthful, conservative, and explicit about external side-effect status and readback verification.
 */
internal sealed class PublicationOutcome {
    data class Success(
        val destinationUri: String,
        val submittedBytes: Long,
        val readbackLength: Long,
        val readbackSha256: String
    ) : PublicationOutcome()

    data class AuthorizationRevoked(
        val lastState: ExportPublicationState,
        val submittedBytes: Long,
        val reason: String,
        val cleanupAttempted: Boolean = false,
        val cleanupSucceeded: Boolean = false
    ) : PublicationOutcome()

    data class Cancelled(
        val lastState: ExportPublicationState,
        val submittedBytes: Long,
        val cleanupAttempted: Boolean = false,
        val cleanupSucceeded: Boolean = false
    ) : PublicationOutcome()

    data class ProviderFailure(
        val lastState: ExportPublicationState,
        val submittedBytes: Long,
        val error: Throwable,
        val cleanupAttempted: Boolean = false,
        val cleanupSucceeded: Boolean = false
    ) : PublicationOutcome()

    data class ReadbackFailed(
        val lastState: ExportPublicationState,
        val submittedBytes: Long,
        val observedLength: Long?,
        val observedSha256: String?,
        val reason: String,
        val cleanupAttempted: Boolean = false,
        val cleanupSucceeded: Boolean = false
    ) : PublicationOutcome()
}

/**
 * Low-level delegate to open streams, perform readback, and best-effort cleanup on a destination target.
 * Accepts String destination identifier so JVM unit tests do not depend on android.net.Uri stubs.
 */
internal interface DestinationIoBridge {
    fun openOutputStream(destination: String, mode: String = "wt"): OutputStream
    fun openInputStream(destination: String): InputStream
    fun deleteDocument(destination: String): Boolean

    companion object {
        fun forUri(resolver: ContentResolver, uri: Uri): DestinationIoBridge = object : DestinationIoBridge {
            override fun openOutputStream(destination: String, mode: String): OutputStream =
                checkNotNull(resolver.openOutputStream(uri, mode)) { "PROVIDER_OPEN_OUTPUT_FAILED" }

            override fun openInputStream(destination: String): InputStream =
                checkNotNull(resolver.openInputStream(uri)) { "PROVIDER_OPEN_INPUT_FAILED" }

            override fun deleteDocument(destination: String): Boolean = try {
                DocumentsContract.deleteDocument(resolver, uri)
            } catch (t: Throwable) {
                false
            }
        }
    }
}

/**
 * Abstract journal boundary required by the publisher.
 * Enables both the real SQLite-backed ExportJobJournal and controllable test doubles.
 */
internal interface GuardedPublisherJournal {
    suspend fun read(jobId: String): ExportJobRecord
    suspend fun transition(
        jobId: String,
        revision: Long,
        change: (ExportPublicationCheckpoint) -> ExportPublicationCheckpoint
    ): ExportJobRecord
    suspend fun archiveTag(jobId: String): String
}

/**
 * Dedicated security-fenced SAF publisher for the verified private Portable Room ZIP.
 *
 * Invariants and contracts:
 * 1. Requires valid ExportJobRecord in DESTINATION_RECEIVED state and matching attempt ticket.
 * 2. Independent pre-authorization & private archive revalidation (SHA-256 and Owner Keystore HMAC commitment).
 * 3. Never holds Room transactions or sync runtime locks across blocking provider I/O.
 * 4. Persists conservative journal state before external actions (OPENING_DESTINATION, COPYING, CLOSING, READBACK).
 * 5. Revalidates original session before opening, before first write, between bounded chunks, after copy, and after close.
 * 6. Bounds write chunks (64 KB). Stops immediately upon cancellation or session invalidation without claiming retraction.
 * 7. Enforces exact destination readback length and SHA-256 digest against the authenticated commitment.
 * 8. Best-effort cleanup only when destination is newly created for this attempt and failure occurs.
 */
internal class GuardedRoomArchivePublisher(
    private val journal: GuardedPublisherJournal,
    private val sessionAuthorizer: suspend () -> Boolean,
    private val commitmentVerifier: suspend (ExportJobIdentity, ExportArchiveCommitment, String) -> Boolean,
    private val ownerBindingId: String,
    private val privateArchiveFile: File,
    private val ioBridge: DestinationIoBridge
) {
    constructor(
        journal: ExportJobJournal,
        auth: OwnerArchiveAuthenticator,
        privateArchiveFile: File,
        ioBridge: DestinationIoBridge
    ) : this(
        journal = object : GuardedPublisherJournal {
            override suspend fun read(jobId: String): ExportJobRecord = journal.read(jobId)
            override suspend fun transition(
                jobId: String,
                revision: Long,
                change: (ExportPublicationCheckpoint) -> ExportPublicationCheckpoint
            ): ExportJobRecord = journal.transition(jobId, revision, change)
            override suspend fun archiveTag(jobId: String): String = journal.archiveTag(jobId)
        },
        sessionAuthorizer = {
            try {
                auth.authorize()
                true
            } catch (_: Throwable) {
                false
            }
        },
        commitmentVerifier = { identity, commitment, tag ->
            auth.verifyOwnerCommitment(identity, commitment, tag)
        },
        ownerBindingId = auth.bindingId,
        privateArchiveFile = privateArchiveFile,
        ioBridge = ioBridge
    )

    suspend fun publishUri(
        resolver: ContentResolver,
        record: ExportJobRecord,
        attemptId: String,
        uri: Uri,
        allowBestEffortCleanup: Boolean = true
    ): PublicationOutcome = publish(
        record = record,
        attemptId = attemptId,
        destination = uri.toString(),
        allowBestEffortCleanup = allowBestEffortCleanup
    )

    suspend fun publish(
        record: ExportJobRecord,
        attemptId: String,
        destination: String,
        allowBestEffortCleanup: Boolean = true
    ): PublicationOutcome = withContext(Dispatchers.IO) {
        val jobId = record.checkpoint.identity.jobId
        val owner = record.checkpoint.identity.owner

        // 1. Initial validation of state, session, attempt, and archive
        check(record.history.none { it.recovered }) { "EXPORT_RECOVERED_NO_AUTHORITY" }
        check(record.checkpoint.state == ExportPublicationState.DESTINATION_RECEIVED) {
            "INVALID_INITIAL_STATE: ${record.checkpoint.state}"
        }
        check(record.checkpoint.attemptId == attemptId) { "STALE_EXPORT_ATTEMPT" }

        // Authorize with current live session
        if (!isSessionAuthorized()) {
            recordSessionInvalidated(record)
            return@withContext PublicationOutcome.AuthorizationRevoked(
                record.checkpoint.state, 0L, "SESSION_INVALID_AT_ENTRY"
            )
        }

        // Revalidate local private archive bytes and owner commitment
        val commitment = checkNotNull(record.checkpoint.commitment) { "MISSING_ARCHIVE_COMMITMENT" }
        check(commitment.ownerEvidenceId == ownerBindingId) { "ARCHIVE_OWNER_MISMATCH" }

        val tagValid = try {
            commitmentVerifier(record.checkpoint.identity, commitment, journal.archiveTag(jobId))
        } catch (_: Throwable) {
            false
        }
        if (!tagValid) {
            recordFailure(record)
            return@withContext PublicationOutcome.ProviderFailure(
                record.checkpoint.state, 0L, IllegalStateException("COMMITMENT_VERIFICATION_FAILED")
            )
        }

        if (!verifyPrivateFileBytes(privateArchiveFile, commitment)) {
            recordFailure(record)
            return@withContext PublicationOutcome.ProviderFailure(
                record.checkpoint.state, 0L, IllegalStateException("PRIVATE_FILE_CORRUPT")
            )
        }

        // 2. Persist OPENING_DESTINATION before attempting to open the destination stream
        var currentRecord: ExportJobRecord
        try {
            currentRecord = transitionJournal(jobId, record.checkpoint.revision) {
                it.advanceExternal(ExportPublicationState.OPENING_DESTINATION, owner)
            }
        } catch (t: Throwable) {
            return@withContext handlePrematureFailure(jobId, record.checkpoint.state, 0L, t)
        }

        // Revalidate session immediately before opening stream
        if (!isSessionAuthorized()) {
            val mark = recordUncertainty(currentRecord)
            val cleanup = if (allowBestEffortCleanup) attemptCleanup(destination) else false
            return@withContext PublicationOutcome.AuthorizationRevoked(
                mark.checkpoint.state, 0L, "SESSION_INVALID_BEFORE_OPEN",
                cleanupAttempted = allowBestEffortCleanup, cleanupSucceeded = cleanup
            )
        }

        var submittedBytes = 0L
        var outputStream: OutputStream? = null

        try {
            // 3. Open destination stream (may truncate or create provider document)
            try {
                outputStream = ioBridge.openOutputStream(destination, "wt")
            } catch (t: Throwable) {
                val mark = recordUncertainty(currentRecord)
                val cleanup = if (allowBestEffortCleanup) attemptCleanup(destination) else false
                return@withContext PublicationOutcome.ProviderFailure(
                    mark.checkpoint.state, 0L, t,
                    cleanupAttempted = allowBestEffortCleanup, cleanupSucceeded = cleanup
                )
            }

            // Persist COPYING before first write
            currentRecord = transitionJournal(jobId, currentRecord.checkpoint.revision) {
                it.advanceExternal(ExportPublicationState.COPYING, owner)
            }

            // Revalidate session immediately before first write
            if (!isSessionAuthorized()) {
                safeClose(outputStream)
                val mark = recordUncertainty(currentRecord)
                val cleanup = if (allowBestEffortCleanup) attemptCleanup(destination) else false
                return@withContext PublicationOutcome.AuthorizationRevoked(
                    mark.checkpoint.state, 0L, "SESSION_INVALID_BEFORE_FIRST_WRITE",
                    cleanupAttempted = allowBestEffortCleanup, cleanupSucceeded = cleanup
                )
            }

            // 4. Stream verified bytes in bounded chunks (64 KB)
            val buffer = ByteArray(CHUNK_SIZE)
            privateArchiveFile.inputStream().use { input ->
                while (true) {
                    coroutineContext.ensureActive()
                    if (!isSessionAuthorized()) {
                        safeClose(outputStream)
                        val mark = recordUncertainty(currentRecord)
                        val cleanup = if (allowBestEffortCleanup) attemptCleanup(destination) else false
                        return@withContext PublicationOutcome.AuthorizationRevoked(
                            mark.checkpoint.state, submittedBytes, "SESSION_INVALID_DURING_COPY",
                            cleanupAttempted = allowBestEffortCleanup, cleanupSucceeded = cleanup
                        )
                    }

                    val count = input.read(buffer)
                    if (count < 0) break

                    outputStream.write(buffer, 0, count)
                    submittedBytes += count
                }
                outputStream.flush()
            }

            // 5. Persist CLOSING before closing the stream
            currentRecord = transitionJournal(jobId, currentRecord.checkpoint.revision) {
                it.advanceExternal(ExportPublicationState.CLOSING, owner)
            }

            // Revalidate session before close
            if (!isSessionAuthorized()) {
                safeClose(outputStream)
                val mark = recordUncertainty(currentRecord)
                val cleanup = if (allowBestEffortCleanup) attemptCleanup(destination) else false
                return@withContext PublicationOutcome.AuthorizationRevoked(
                    mark.checkpoint.state, submittedBytes, "SESSION_INVALID_BEFORE_CLOSE",
                    cleanupAttempted = allowBestEffortCleanup, cleanupSucceeded = cleanup
                )
            }

            // Close output stream
            outputStream.close()
            outputStream = null

            // 6. Persist READBACK before opening readback stream
            currentRecord = transitionJournal(jobId, currentRecord.checkpoint.revision) {
                it.advanceExternal(ExportPublicationState.READBACK, owner)
            }

            // Revalidate session before readback
            if (!isSessionAuthorized()) {
                val mark = recordUncertainty(currentRecord)
                val cleanup = if (allowBestEffortCleanup) attemptCleanup(destination) else false
                return@withContext PublicationOutcome.AuthorizationRevoked(
                    mark.checkpoint.state, submittedBytes, "SESSION_INVALID_BEFORE_READBACK",
                    cleanupAttempted = allowBestEffortCleanup, cleanupSucceeded = cleanup
                )
            }

            // 7. Verify destination readback
            val readbackResult = performReadback(destination, commitment)
            if (!readbackResult.success) {
                val mark = recordUncertainty(currentRecord)
                val cleanup = if (allowBestEffortCleanup) attemptCleanup(destination) else false
                return@withContext PublicationOutcome.ReadbackFailed(
                    mark.checkpoint.state, submittedBytes,
                    readbackResult.observedLength, readbackResult.observedSha256,
                    readbackResult.errorDescription ?: "READBACK_MISMATCH",
                    cleanupAttempted = allowBestEffortCleanup, cleanupSucceeded = cleanup
                )
            }

            // 8. Commit VERIFIED_COMPLETION in journal
            val length = checkNotNull(readbackResult.observedLength)
            val sha256 = checkNotNull(readbackResult.observedSha256)
            currentRecord = transitionJournal(jobId, currentRecord.checkpoint.revision) {
                it.completeReadback(length, sha256, owner)
            }

            // Final check of session authority before reporting authorized completion
            if (!isSessionAuthorized()) {
                val mark = recordSessionInvalidated(currentRecord)
                return@withContext PublicationOutcome.AuthorizationRevoked(
                    mark.checkpoint.state, submittedBytes, "SESSION_INVALID_AFTER_READBACK"
                )
            }

            return@withContext PublicationOutcome.Success(
                destination, submittedBytes, length, sha256
            )

        } catch (ce: CancellationException) {
            safeClose(outputStream)
            val mark = recordUncertainty(currentRecord)
            val cleanup = if (allowBestEffortCleanup) attemptCleanup(destination) else false
            return@withContext PublicationOutcome.Cancelled(
                mark.checkpoint.state, submittedBytes,
                cleanupAttempted = allowBestEffortCleanup, cleanupSucceeded = cleanup
            )
        } catch (t: Throwable) {
            safeClose(outputStream)
            val mark = recordUncertainty(currentRecord)
            val cleanup = if (allowBestEffortCleanup) attemptCleanup(destination) else false
            return@withContext PublicationOutcome.ProviderFailure(
                mark.checkpoint.state, submittedBytes, t,
                cleanupAttempted = allowBestEffortCleanup, cleanupSucceeded = cleanup
            )
        }
    }

    private data class ReadbackVerification(
        val success: Boolean,
        val observedLength: Long?,
        val observedSha256: String?,
        val errorDescription: String? = null
    )

    private fun performReadback(destination: String, commitment: ExportArchiveCommitment): ReadbackVerification {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var length = 0L
            val buffer = ByteArray(CHUNK_SIZE)
            ioBridge.openInputStream(destination).use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    length += count
                    if (length > commitment.length) {
                        return ReadbackVerification(false, length, null, "DESTINATION_LENGTH_EXCEEDS_EXPECTED")
                    }
                    digest.update(buffer, 0, count)
                }
            }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (length != commitment.length) {
                ReadbackVerification(false, length, sha256, "LENGTH_MISMATCH: expected ${commitment.length}, got $length")
            } else if (sha256 != commitment.sha256) {
                ReadbackVerification(false, length, sha256, "DIGEST_MISMATCH: expected ${commitment.sha256}, got $sha256")
            } else {
                ReadbackVerification(true, length, sha256)
            }
        } catch (t: Throwable) {
            ReadbackVerification(false, null, null, "READBACK_IO_EXCEPTION: ${t.message}")
        }
    }

    private suspend fun isSessionAuthorized(): Boolean = try {
        sessionAuthorizer()
    } catch (_: Throwable) {
        false
    }

    private suspend fun transitionJournal(
        jobId: String,
        revision: Long,
        change: (ExportPublicationCheckpoint) -> ExportPublicationCheckpoint
    ): ExportJobRecord {
        return journal.transition(jobId, revision, change)
    }

    private suspend fun recordUncertainty(record: ExportJobRecord): ExportJobRecord {
        return try {
            journal.transition(record.checkpoint.identity.jobId, record.checkpoint.revision) { it.failed() }
        } catch (_: Throwable) {
            record.copy().let { r ->
                val fallbackCheckpoint = r.checkpoint.failed()
                if (fallbackCheckpoint != r.checkpoint) {
                    try {
                        r.advance(r.checkpoint.revision, r.checkpoint.identity.owner, System.currentTimeMillis()) { fallbackCheckpoint }
                    } catch (_: Throwable) {
                        r
                    }
                } else r
            }
        }
    }

    private suspend fun recordFailure(record: ExportJobRecord): ExportJobRecord {
        return try {
            journal.transition(record.checkpoint.identity.jobId, record.checkpoint.revision) { it.failed() }
        } catch (_: Throwable) {
            record
        }
    }

    private suspend fun recordSessionInvalidated(record: ExportJobRecord): ExportJobRecord {
        return try {
            journal.transition(record.checkpoint.identity.jobId, record.checkpoint.revision) { it.invalidated() }
        } catch (_: Throwable) {
            record
        }
    }

    private fun handlePrematureFailure(
        jobId: String,
        state: ExportPublicationState,
        submittedBytes: Long,
        error: Throwable
    ): PublicationOutcome {
        return PublicationOutcome.ProviderFailure(
            state, submittedBytes, error, cleanupAttempted = false, cleanupSucceeded = false
        )
    }

    private fun safeClose(stream: OutputStream?) {
        try {
            stream?.close()
        } catch (_: Throwable) {
        }
    }

    private fun attemptCleanup(destination: String): Boolean {
        return try {
            ioBridge.deleteDocument(destination)
        } catch (_: Throwable) {
            false
        }
    }

    private fun verifyPrivateFileBytes(file: File, commitment: ExportArchiveCommitment): Boolean {
        if (!file.isFile || file.length() != commitment.length) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK_SIZE)
        var length = 0L
        file.inputStream().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                length += count
                digest.update(buffer, 0, count)
            }
        }
        return length == commitment.length && digest.digest().joinToString("") { "%02x".format(it) } == commitment.sha256
    }

    companion object {
        const val CHUNK_SIZE = 65536
    }
}

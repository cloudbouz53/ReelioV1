package com.boz.reeliov1.data.management

import android.content.Context
import android.net.Uri
import com.boz.reeliov1.data.auth.FirebaseAccount
import com.boz.reeliov1.data.auth.FirebaseIdentity
import com.boz.reeliov1.data.sync.AccountSession
import com.boz.reeliov1.data.sync.CloudMediaFetcher
import com.boz.reeliov1.data.sync.R2CloudMediaFetcher
import com.boz.reeliov1.data.sync.WorkerClient
import com.boz.reeliov1.data.sync.SyncRuntime
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns the only live C2 authority chain. Correlation values and URIs are evidence only.
 * There is intentionally no destination stream, writer, retry, resume or C3 publisher API.
 */
internal class LiveRoomExportCoordinator private constructor(
    private val context: Context,
    private val runtime: SyncRuntime,
    private val session: AccountSession
) : PrivateExportController {
    private val mutex = Mutex()
    private var journal: ExportJobJournal? = null
    private var auth: OwnerArchiveAuthenticator? = null
    private suspend fun journal(): ExportJobJournal = journal ?: run {
        val captured = OwnerArchiveAuthenticator.capture(context, runtime, session)
        auth = captured
        ExportJobJournal.open(context, captured).also { journal = it }
    }
    /** Null when no Worker is configured or nobody is signed in: export then omits uploaded-only videos and says so. */
    private fun cloudMediaFetcher(): CloudMediaFetcher? {
        val owner = auth ?: return null
        val application = context.applicationContext as android.app.Application
        val transfer = FirebaseIdentity.auth(application)?.let(FirebaseAccount::from)?.let(WorkerClient::transfer)
            ?: return null
        return R2CloudMediaFetcher(session.uid, transfer, owner::liveMediaJson)
    }
    private var prepared: ExportJobRecord? = null
    private var correlation: ExportPickerCorrelation? = null

    override suspend fun prepare(): PrivateExportConfirmation = mutex.withLock {
        check(prepared == null && correlation == null) { "EXPORT_ALREADY_PREPARED" }
        val journal = journal()
        val created = journal.create()
        val id = created.checkpoint.identity.jobId
        var notIncluded = 0
        journal.captureSnapshot(
            context, id, created.checkpoint.revision,
            media = cloudMediaFetcher(), exportLog = ExportLog.android(), onMediaNotIncluded = { notIncluded = it }
        )
        val building = journal.read(id)
        val verified = journal.prepareArchive(context, id, building.checkpoint.revision)
        check(verified.checkpoint.state == ExportPublicationState.VERIFIED_PRIVATE)
        prepared = verified
        RoomExportCoordination.preparedJobObserver?.invoke(verified.checkpoint.identity.jobId)
        PrivateExportConfirmation(verified.checkpoint.identity.owner.uid, verified.checkpoint.identity.kind, notIncluded)
    }

    override suspend fun confirm(): String = mutex.withLock {
        val current = checkNotNull(prepared)
        check(correlation == null && current.checkpoint.state == ExportPublicationState.VERIFIED_PRIVATE)
        val id = current.checkpoint.identity.jobId
        // Fresh owner fence, immutable identity, archive bytes/tag and fenced CAS all precede launch.
        val journal = checkNotNull(journal)
        val live = journal.revalidateArchive(context, id, current.checkpoint.revision)
        val outstanding = journal.transition(id, live.checkpoint.revision) { it.confirm(live.checkpoint.identity.owner) }
        val captured = ExportPickerCorrelation.capture(outstanding, outstanding.checkpoint.identity.owner)
        correlation = captured
        prepared = outstanding
        captured.ticket.attemptId
    }

    override suspend fun cancelConfirmation() = mutex.withLock {
        val current = prepared ?: return@withLock
        check(correlation == null && current.checkpoint.state == ExportPublicationState.VERIFIED_PRIVATE)
        checkNotNull(journal).transition(current.checkpoint.identity.jobId, current.checkpoint.revision) { it.failed() }
        prepared = null
        correlation = null
    }

    override suspend fun receivePickerResult(uri: Uri?) = mutex.withLock {
        RoomExportCoordination.pickerResultObserver?.invoke(uri)
        val captured = checkNotNull(correlation) { "STALE_EXPORT_ATTEMPT" }
        val current = checkNotNull(prepared)
        val id = captured.identity.jobId
        check(current.checkpoint.identity == captured.identity && current.checkpoint.revision == captured.revision)
        // A picker URI/grant never substitutes for this original-session revalidation.
        val journal = checkNotNull(journal)
        val live = journal.revalidateArchive(context, id, current.checkpoint.revision)
        prepared = journal.transition(id, live.checkpoint.revision) {
            if (uri == null) captured.cancel(live, live.checkpoint.identity.owner)
            else captured.receive(live, live.checkpoint.identity.owner)
        }
        correlation = null
    }

    override suspend fun publish(uri: Uri): PrivateExportUiStage = mutex.withLock {
        val record = checkNotNull(prepared) { "STALE_EXPORT_ATTEMPT" }
        val attemptId = checkNotNull(record.checkpoint.attemptId) { "STALE_EXPORT_ATTEMPT" }
        val root = java.io.File(context.noBackupFilesDir, "stage7c-archives").canonicalFile
        val archive = java.io.File(java.io.File(root, record.checkpoint.identity.privateArchiveId), "archive.zip")
        val publisher = GuardedRoomArchivePublisher(
            journal = checkNotNull(journal), auth = checkNotNull(auth),
            privateArchiveFile = archive,
            ioBridge = DestinationIoBridge.forUri(context.contentResolver, uri))
        val stage = publisher.publishUri(context.contentResolver, record, attemptId, uri).toUiStage()
        prepared = null
        stage
    }

    override fun close() {
        journal?.close()
        journal = null
        auth = null
        prepared = null
        correlation = null
    }

    companion object {
        fun create(context: Context, runtime: SyncRuntime, session: AccountSession) =
            LiveRoomExportCoordinator(context.applicationContext, runtime, session)
    }
}

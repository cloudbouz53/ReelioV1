package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.MediaLedgerEntry
import com.boz.reeliov1.data.local.MediaLedgerValidation

/** All operations execute under the existing identity mutex and persisted generation fence. */
internal class MediaLedgerRepository(private val runtime: EmulatorSyncRuntime) {
    suspend fun insertPending(session: AccountSession, entry: MediaLedgerEntry) = runtime.access(session) {
        MediaLedgerValidation.requirePending(session.uid, entry)
        session.db.mediaLedgerDao().insert(entry)
    }

    /** Point-in-time diagnostic only; never grants publication or file access. */
    suspend fun verifyPending(session: AccountSession, mediaId: String) = runtime.access(session) {
        val entry = checkNotNull(session.db.mediaLedgerDao().find(session.uid, mediaId)) { "MEDIA_NOT_FOUND" }
        MediaLedgerValidation.requirePending(session.uid, entry)
        runtime.verifyMediaFile(entry)
    }

    suspend fun install(session: AccountSession, mediaId: String, updatedAt: Long) =
        runtime.publishVerifiedMedia(session, mediaId, updatedAt)

    suspend fun find(session: AccountSession, mediaId: String) = runtime.access(session) {
        session.db.mediaLedgerDao().find(session.uid, mediaId)
    }
    suspend fun findKind(session: AccountSession, reelId: String, kind: String) = runtime.access(session) {
        session.db.mediaLedgerDao().findKind(session.uid, reelId, kind)
    }
    suspend fun incomplete(session: AccountSession) = runtime.access(session) {
        session.db.mediaLedgerDao().incomplete(session.uid)
    }
    suspend fun delete(session: AccountSession, mediaId: String) = runtime.access(session) {
        check(session.db.mediaLedgerDao().delete(session.uid, mediaId) == 1) { "MEDIA_NOT_FOUND" }
    }
}

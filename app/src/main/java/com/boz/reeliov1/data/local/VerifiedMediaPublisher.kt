package com.boz.reeliov1.data.local

import android.content.Context

/**
 * A locally admitted session. Implementations must serialize publication with local
 * invalidation and database close. This is not an external identity authority.
 */
internal interface MediaPublicationSession {
    val ownerUid: String
    val generation: String
    val database: ReelioDatabase
    fun requireCurrent()
}

/** The caller holds the session authority's admission lock for the entire call. */
internal class VerifiedMediaPublisher(private val context: Context) {
    // No suspension or caller-provided SQL callback is allowed inside the transaction.
    fun publish(session: MediaPublicationSession, mediaId: String, updatedAt: Long) =
        synchronized(ExperimentalMediaLifecycle.lock) {
            session.requireCurrent()
            val sql = session.database.openHelper.writableDatabase
            sql.beginTransaction()
            try {
                val row = sql.query("SELECT mediaId,ownerUid,reelId,mediaKind,relativeStorageKey,sha256,byteLength,installationState,createdAt,updatedAt FROM media_ledger WHERE ownerUid=? AND mediaId=?", arrayOf(session.ownerUid, mediaId)).use {
                    check(it.moveToFirst()) { "MEDIA_NOT_FOUND" }
                    MediaLedgerEntry(it.getString(0), it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5), it.getLong(6), it.getString(7), it.getLong(8), it.getLong(9))
                }
                MediaLedgerValidation.requirePending(session.ownerUid, row)
                MediaStorageKey.parse(session.ownerUid, row.relativeStorageKey)
                require(updatedAt >= row.createdAt)
                ExclusiveMediaInstaller(context).verify(session.ownerUid, row.relativeStorageKey, row.byteLength, row.sha256)
                session.requireCurrent()
                val permit = sql.compileStatement("""INSERT INTO media_publication_permit
                    SELECT 1, ownerUid, mediaId, reelId, mediaKind, relativeStorageKey, sha256,
                           byteLength, createdAt, updatedAt, ?, ? FROM media_ledger
                    WHERE ownerUid=? AND mediaId=? AND installationState='PENDING'
                    AND EXISTS (SELECT 1 FROM firebase_session WHERE uid=? AND generation=? AND active=1)""")
                permit.bindLong(1, updatedAt); permit.bindString(2, session.generation)
                permit.bindString(3, session.ownerUid); permit.bindString(4, mediaId)
                permit.bindString(5, session.ownerUid); permit.bindString(6, session.generation)
                check(permit.executeUpdateDelete() == 1) { "STALE_SESSION_OR_MEDIA" }
                val update = sql.compileStatement("UPDATE media_ledger SET installationState='INSTALLED', updatedAt=? WHERE ownerUid=? AND mediaId=? AND installationState='PENDING'")
                update.bindLong(1, updatedAt); update.bindString(2, session.ownerUid); update.bindString(3, mediaId)
                check(update.executeUpdateDelete() == 1) { "MEDIA_PUBLICATION_FAILED" }
                sql.query("SELECT count(*) FROM media_publication_permit").use { check(it.moveToFirst() && it.getInt(0) == 0) { "MEDIA_PERMIT_NOT_CONSUMED" } }
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
        }
}

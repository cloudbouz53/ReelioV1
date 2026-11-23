package com.boz.reeliov1.data.local

import android.content.Context
import androidx.room.Room

/** Test-only SQL mechanism probe. This is not a verified media publisher. */
internal class SyntheticPublicationGateway(context: Context, databaseName: String) : AutoCloseable {
    private val db = Room.databaseBuilder(context, ReelioDatabase::class.java, databaseName)
        .allowMainThreadQueries().build()

    /** Owns the entire transaction; no caller code runs between authorization and consumption. */
    fun publish(owner: String, mediaId: String, generation: String, updatedAt: Long) {
        val sql = db.openHelper.writableDatabase
        sql.beginTransaction()
        try {
            val permit = sql.compileStatement("""INSERT INTO media_publication_permit
                SELECT 1, ownerUid, mediaId, reelId, mediaKind, relativeStorageKey, sha256,
                       byteLength, createdAt, updatedAt, ?, ? FROM media_ledger
                WHERE ownerUid=? AND mediaId=? AND installationState='PENDING'""")
            permit.bindLong(1, updatedAt)
            permit.bindString(2, generation)
            permit.bindString(3, owner)
            permit.bindString(4, mediaId)
            check(permit.executeUpdateDelete() == 1) { "expected one pending row" }
            val update = sql.compileStatement("""UPDATE media_ledger SET installationState='INSTALLED', updatedAt=?
                WHERE ownerUid=? AND mediaId=? AND installationState='PENDING'""")
            update.bindLong(1, updatedAt)
            update.bindString(2, owner)
            update.bindString(3, mediaId)
            check(update.executeUpdateDelete() == 1) { "expected one publication" }
            sql.query("SELECT count(*) FROM media_publication_permit").use {
                check(it.moveToFirst() && it.getInt(0) == 0) { "permit not consumed" }
            }
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
    }

    /** Test-only post-transaction probe, never called from the permit interval. */
    fun probeUnverifiedUpdate(owner: String, mediaId: String) {
        val sql = db.openHelper.writableDatabase
        check(!sql.inTransaction())
        val update = sql.compileStatement("UPDATE media_ledger SET installationState='INSTALLED', updatedAt=2 WHERE ownerUid=? AND mediaId=?")
        update.bindString(1, owner)
        update.bindString(2, mediaId)
        update.executeUpdateDelete()
    }

    override fun close() = db.close()
}

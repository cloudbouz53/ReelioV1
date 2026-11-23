package com.boz.reeliov1.data.management

import androidx.sqlite.db.SupportSQLiteDatabase

/** Debug-only evidence in the same SQLite transaction as the imported rows.
 * Absence is not evidence of rollback: older imports never wrote receipts, and
 * database availability, identity and concurrent jobs must be resolved first.
 * This table is deliberately independent of the separate import journal.
 */
internal object ImportCommitReceipt {
    fun insert(db: SupportSQLiteDatabase, jobId: String, ownerUid: String, generation: String, stagingDirId: String, archiveSha256: String) {
        check(db.inTransaction()) { "IMPORT_RECEIPT_REQUIRES_TRANSACTION" }
        db.execSQL("""CREATE TABLE IF NOT EXISTS stage7_debug_import_receipt (
            jobId TEXT NOT NULL PRIMARY KEY,
            ownerUid TEXT NOT NULL,
            generation TEXT NOT NULL,
            stagingDirId TEXT NOT NULL,
            archiveSha256 TEXT NOT NULL
        )""".trimIndent())
        db.execSQL(
            "INSERT INTO stage7_debug_import_receipt (jobId, ownerUid, generation, stagingDirId, archiveSha256) VALUES (?, ?, ?, ?, ?)",
            arrayOf(jobId, ownerUid, generation, stagingDirId, archiveSha256)
        )
    }
}

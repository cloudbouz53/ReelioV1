package com.boz.reeliov1.data.management

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.ReelioDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ImportCommitReceiptTest {
    private lateinit var room: ReelioDatabase

    @Before fun setup() {
        room = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ReelioDatabase::class.java)
            .allowMainThreadQueries().build()
        room.openHelper.writableDatabase.execSQL("CREATE TABLE import_receipt_test_rows (id TEXT NOT NULL PRIMARY KEY)")
    }

    @After fun close() { room.close() }

    @Test fun receiptAndRowsCommitTogether() {
        val db = room.openHelper.writableDatabase
        room.runInTransaction {
            db.execSQL("INSERT INTO import_receipt_test_rows VALUES ('row')")
            ImportCommitReceipt.insert(db, "job", "owner", "generation", "staging", "digest")
        }
        db.query("SELECT ownerUid, generation, stagingDirId, archiveSha256 FROM stage7_debug_import_receipt WHERE jobId = 'job'").use {
            assertEquals(true, it.moveToFirst())
            assertEquals("owner", it.getString(0))
            assertEquals("generation", it.getString(1))
            assertEquals("staging", it.getString(2))
            assertEquals("digest", it.getString(3))
        }
        db.query("SELECT COUNT(*) FROM import_receipt_test_rows").use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
    }

    @Test fun rollbackRemovesBothRowsAndReceipt() {
        val db = room.openHelper.writableDatabase
        try {
            room.runInTransaction {
                db.execSQL("INSERT INTO import_receipt_test_rows VALUES ('row')")
                ImportCommitReceipt.insert(db, "job", "owner", "generation", "staging", "digest")
                error("abort")
            }
            fail("transaction should fail")
        } catch (expected: IllegalStateException) {
            assertEquals("abort", expected.message)
        }
        db.query("SELECT COUNT(*) FROM import_receipt_test_rows").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        // CREATE TABLE itself is rolled back when this was the first receipt.
        db.query("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'stage7_debug_import_receipt'").use {
            it.moveToFirst(); assertEquals(0, it.getInt(0))
        }
    }

    @Test fun committedReceiptSurvivesCloseAndReopen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "receipt-test-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, ReelioDatabase::class.java, name)
            .allowMainThreadQueries().build()
        try {
            val first = open()
            try {
                first.runInTransaction {
                    ImportCommitReceipt.insert(first.openHelper.writableDatabase, "job", "owner", "generation", "staging", "digest")
                }
            } finally { first.close() }
            val reopened = open()
            try {
                reopened.openHelper.readableDatabase.query(
                    "SELECT ownerUid FROM stage7_debug_import_receipt WHERE jobId = 'job'"
                ).use { assertEquals(true, it.moveToFirst()); assertEquals("owner", it.getString(0)) }
            } finally { reopened.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun rejectsWritesOutsideTransaction() {
        try {
            ImportCommitReceipt.insert(room.openHelper.writableDatabase, "job", "owner", "generation", "staging", "digest")
            fail("transaction required")
        } catch (expected: IllegalStateException) {
            assertEquals("IMPORT_RECEIPT_REQUIRES_TRANSACTION", expected.message)
        }
    }
}

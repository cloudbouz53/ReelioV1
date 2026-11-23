package com.boz.reeliov1.data.local

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Exercises the main-source publisher and policy with a locally persisted test session. */
class ProductionVerifiedPublisherInstrumentationTest {
    @Test fun realFileAndRollback() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "publisher-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, ReelioDatabase::class.java, name)
            .addCallback(VerifiedMediaPublicationPolicy).build()
        val owner = "fixture-owner"
        val generation = "fixture-generation"
        var db = open()
        try {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("INSERT INTO firebase_session(uid,generation,active) VALUES(?,?,1)", arrayOf(owner, generation))
            val bytes = "production publisher fixture".toByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val key = ExclusiveMediaInstaller(context).install(owner, ByteArrayInputStream(bytes), bytes.size.toLong(), digest)
            val row = MediaLedgerEntry("id", owner, "reel", "video", key, digest, bytes.size.toLong(), "PENDING", 1, 1)
            db.mediaLedgerDao().insert(row)
            val session = object : MediaPublicationSession {
                override val ownerUid = owner
                override val generation = generation
                override val database = db
                override fun requireCurrent() = Unit
            }
            val publisher = VerifiedMediaPublisher(context)
            assertTrue(runCatching { db.mediaLedgerDao().install(owner, "id", 2) }.isFailure)
            sql.execSQL("CREATE TRIGGER reject_test BEFORE UPDATE ON media_ledger WHEN NEW.installationState='INSTALLED' BEGIN SELECT RAISE(ABORT,'TEST_ROLLBACK'); END")
            assertTrue(runCatching { publisher.publish(session, "id", 2) }.isFailure)
            sql.query("SELECT count(*) FROM media_publication_permit").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            assertEquals("PENDING", db.mediaLedgerDao().find(owner, "id")!!.installationState)
            sql.execSQL("DROP TRIGGER reject_test")
            publisher.publish(session, "id", 2)
            assertTrue(runCatching { publisher.publish(session, "id", 2) }.isFailure)
            sql.query("SELECT count(*) FROM media_publication_permit").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            db.close()
            db = open()
            assertEquals("INSTALLED", db.mediaLedgerDao().find(owner, "id")!!.installationState)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}

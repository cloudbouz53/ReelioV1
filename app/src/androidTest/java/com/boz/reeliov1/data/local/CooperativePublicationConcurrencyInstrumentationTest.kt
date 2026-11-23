package com.boz.reeliov1.data.local

import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Exercises only the synthetic cooperative policy, not the runtime containment callback. */
@RunWith(AndroidJUnit4::class)
class CooperativePublicationConcurrencyInstrumentationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun await(latch: CountDownLatch) = check(latch.await(20, TimeUnit.SECONDS)) { "coordination timeout" }
    private fun count(sql: SupportSQLiteDatabase, query: String): Int = sql.query(query).use { check(it.moveToFirst()); it.getInt(0) }
    private fun rejected(block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
        assertTrue("expected trigger rejection, got $failure", failure is SQLiteException && failure.message.orEmpty().contains("UNVERIFIED_MEDIA_PUBLICATION"))
    }
    private fun fixture(block: (ReelioDatabase, ReelioDatabase, SupportSQLiteDatabase, SupportSQLiteDatabase) -> Unit) {
        val name = "concurrency-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, ReelioDatabase::class.java, name).allowMainThreadQueries().build()
        val first = open()
        val second = open()
        try {
            val a = first.openHelper.writableDatabase
            a.execSQL("CREATE TABLE media_publication_permit (slot INTEGER PRIMARY KEY CHECK(slot=1), ownerUid TEXT NOT NULL, mediaId TEXT NOT NULL, reelId TEXT NOT NULL, mediaKind TEXT NOT NULL, relativeStorageKey TEXT NOT NULL, sha256 TEXT NOT NULL, byteLength INTEGER NOT NULL, createdAt INTEGER NOT NULL, oldUpdatedAt INTEGER NOT NULL, newUpdatedAt INTEGER NOT NULL, generation TEXT NOT NULL)")
            a.execSQL("CREATE TRIGGER media_ledger_no_installed_insert BEFORE INSERT ON media_ledger WHEN NEW.installationState='INSTALLED' BEGIN SELECT RAISE(ABORT,'UNVERIFIED_MEDIA_PUBLICATION'); END")
            a.execSQL("""CREATE TRIGGER media_ledger_no_installed_update BEFORE UPDATE ON media_ledger WHEN NEW.installationState='INSTALLED' AND NOT (
                OLD.installationState='PENDING' AND NEW.mediaId IS OLD.mediaId AND NEW.ownerUid IS OLD.ownerUid AND NEW.reelId IS OLD.reelId AND NEW.mediaKind IS OLD.mediaKind AND NEW.relativeStorageKey IS OLD.relativeStorageKey AND NEW.sha256 IS OLD.sha256 AND NEW.byteLength IS OLD.byteLength AND NEW.createdAt IS OLD.createdAt AND NEW.updatedAt >= OLD.createdAt AND EXISTS (
                SELECT 1 FROM media_publication_permit p JOIN firebase_session s ON s.uid=p.ownerUid AND s.generation=p.generation AND s.active=1 WHERE p.slot=1 AND p.ownerUid IS OLD.ownerUid AND p.mediaId IS OLD.mediaId AND p.reelId IS OLD.reelId AND p.mediaKind IS OLD.mediaKind AND p.relativeStorageKey IS OLD.relativeStorageKey AND p.sha256 IS OLD.sha256 AND p.byteLength IS OLD.byteLength AND p.createdAt IS OLD.createdAt AND p.oldUpdatedAt IS OLD.updatedAt AND p.newUpdatedAt IS NEW.updatedAt)) BEGIN SELECT RAISE(ABORT,'UNVERIFIED_MEDIA_PUBLICATION'); END""")
            a.execSQL("CREATE TRIGGER consume_media_permit AFTER UPDATE ON media_ledger WHEN OLD.installationState='PENDING' AND NEW.installationState='INSTALLED' BEGIN DELETE FROM media_publication_permit WHERE slot=1; END")
            a.execSQL("INSERT INTO firebase_session VALUES ('owner','gen',1)")
            a.execSQL("INSERT INTO media_ledger VALUES ('m','owner','r','video','key','hash',1,'PENDING',1,1)")
            a.execSQL("INSERT INTO media_ledger VALUES ('n','owner','r2','video','key2','hash',1,'PENDING',1,1)")
            val b = second.openHelper.writableDatabase
            block(first, second, a, b)
        } finally { second.close(); first.close(); context.deleteDatabase(name) }
    }
    private fun permit(sql: SupportSQLiteDatabase) = sql.execSQL("INSERT INTO media_publication_permit VALUES (1,'owner','m','r','video','key','hash',1,1,1,2,'gen')")
    private fun publish(sql: SupportSQLiteDatabase): Int = sql.compileStatement("UPDATE media_ledger SET installationState='INSTALLED', updatedAt=2 WHERE mediaId='m' AND installationState='PENDING'").executeUpdateDelete()
    private fun ordinary(sql: SupportSQLiteDatabase) = sql.execSQL("UPDATE media_ledger SET installationState='INSTALLED', updatedAt=2 WHERE mediaId='m'")
    private fun state(sql: SupportSQLiteDatabase, installed: Int) {
        assertEquals(installed, count(sql, "SELECT count(*) FROM media_ledger WHERE installationState='INSTALLED'"))
        assertEquals(0, count(sql, "SELECT count(*) FROM media_publication_permit"))
        assertEquals(1, count(sql, "SELECT count(*) FROM media_ledger WHERE mediaId='n' AND installationState='PENDING'"))
    }
    private fun daoRejected(db: ReelioDatabase) = runBlocking {
        val failure = runCatching { db.mediaLedgerDao().install("owner", "m", 2) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure.message == "VERIFIED_MEDIA_PUBLICATION_UNAVAILABLE")
    }

    private fun contested(rollback: Boolean) = fixture { _, second, a, b ->
        val pool = Executors.newFixedThreadPool(2)
        val permitReady = CountDownLatch(1)
        val writerStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val publisher = pool.submit {
                a.beginTransaction()
                try {
                    permit(a)
                    permitReady.countDown()
                    await(release)
                    assertEquals(1, publish(a))
                    if (rollback) throw IllegalStateException("controlled rollback")
                    a.setTransactionSuccessful()
                } finally { a.endTransaction() }
            }
            await(permitReady)
            // A separate Room instance must not observe the uncommitted table row.
            assertEquals(0, count(b, "SELECT count(*) FROM media_publication_permit"))
            val writer = pool.submit {
                writerStarted.countDown()
                rejected { ordinary(b) }
            }
            await(writerStarted)
            release.countDown()
            if (rollback) {
                val failure = runCatching { publisher.get(20, TimeUnit.SECONDS) }.exceptionOrNull()
                assertEquals("controlled rollback", failure?.cause?.message)
            } else publisher.get(20, TimeUnit.SECONDS)
            writer.get(20, TimeUnit.SECONDS)
            // Reuse after the first transaction is closed is independently rejected.
            rejected { ordinary(b) }
            daoRejected(second)
            state(a, if (rollback) 0 else 1)
            assertEquals(if (rollback) 1 else 0, count(a, "SELECT count(*) FROM media_ledger WHERE mediaId='m' AND installationState='PENDING'"))
        } finally { release.countDown(); pool.shutdownNow(); pool.awaitTermination(20, TimeUnit.SECONDS) }
    }
    private fun lockedWriterProbe(rollback: Boolean) = fixture { _, second, a, b ->
        // This probe uses a second SQLiteDatabase with a zero SQLite busy timeout. A
        // completed SQLITE_BUSY response proves the write reached SQLite while A
        // still held its transaction; a scheduler latch alone cannot establish that.
        b.query("PRAGMA busy_timeout=0").use { check(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
        val version = a.query("SELECT sqlite_version()").use { check(it.moveToFirst()); it.getString(0) }
        val journal = a.query("PRAGMA journal_mode").use { check(it.moveToFirst()); it.getString(0) }
        val status = android.os.Bundle().apply {
            putString("sqlite_probe", "version=$version journal=$journal rollback=$rollback")
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status)
        a.beginTransaction()
        try {
            permit(a)
            assertEquals(1, count(a, "SELECT count(*) FROM media_publication_permit"))
            assertEquals(0, count(b, "SELECT count(*) FROM media_publication_permit"))
            val failure = runCatching { ordinary(b) }.exceptionOrNull()
            assertTrue("expected SQLite lock while permit is uncommitted, got $failure",
                failure is android.database.sqlite.SQLiteDatabaseLockedException)
            val competingTransaction = runCatching { b.beginTransaction(); b.endTransaction() }.exceptionOrNull()
            assertTrue("expected competing write transaction to be locked, got $competingTransaction",
                competingTransaction is android.database.sqlite.SQLiteDatabaseLockedException)
            assertEquals(1, count(a, "SELECT count(*) FROM media_publication_permit"))
            assertEquals(1, publish(a))
            assertEquals(0, count(a, "SELECT count(*) FROM media_publication_permit"))
            if (!rollback) a.setTransactionSuccessful()
        } finally { a.endTransaction() }
        state(a, if (rollback) 0 else 1)
        b.beginTransaction()
        try {
            assertEquals(if (rollback) 1 else 0, count(b, "SELECT count(*) FROM media_ledger WHERE mediaId='m' AND installationState='PENDING'"))
            assertEquals(0, count(b, "SELECT count(*) FROM media_publication_permit"))
            b.setTransactionSuccessful()
        } finally { b.endTransaction() }
        rejected { ordinary(b) }
        daoRejected(second)
    }
    @Test fun nativeUpsertBoundary() = fixture { _, _, a, _ ->
        val version = a.query("SELECT sqlite_version()").use { check(it.moveToFirst()); it.getString(0) }
        val pending = "INSERT INTO media_ledger VALUES ('m','owner','r','video','key','hash',1,'PENDING',1,1) ON CONFLICT(ownerUid,mediaId) DO UPDATE SET updatedAt=excluded.updatedAt"
        val probe = runCatching { a.execSQL(pending) }.exceptionOrNull()
        if (probe != null) {
            assertTrue("unexpected UPSERT error: $probe", probe is SQLiteException && probe.message.orEmpty().contains("syntax error"))
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("native_upsert", "unsupported version=$version error=$probe") })
            return@fixture
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("native_upsert", "supported version=$version") })
        rejected { a.execSQL("INSERT INTO media_ledger VALUES ('x','owner','r3','video','k3','hash',1,'INSTALLED',1,1) ON CONFLICT(ownerUid,mediaId) DO UPDATE SET installationState=excluded.installationState") }
        rejected { a.execSQL("INSERT INTO media_ledger VALUES ('m','owner','r','video','key','hash',1,'PENDING',1,1) ON CONFLICT(ownerUid,mediaId) DO UPDATE SET installationState='INSTALLED', updatedAt=2") }
        SyntheticPublicationGateway(context, checkNotNull(a.path).substringAfterLast('/')).use { it.publish("owner", "m", "gen", 2) }
        rejected { a.execSQL("INSERT INTO media_ledger VALUES ('m','owner','r','video','key','hash',1,'INSTALLED',1,3) ON CONFLICT(ownerUid,mediaId) DO UPDATE SET updatedAt=excluded.updatedAt") }
        rejected { a.execSQL("INSERT INTO media_ledger VALUES ('m','owner','r','video','key','hash',1,'PENDING',1,3) ON CONFLICT(ownerUid,mediaId) DO UPDATE SET updatedAt=excluded.updatedAt") }
        state(a, 1)
    }

    @Test fun restrictedGatewayOwnsCommitAndRollback() = fixture { _, second, a, b ->
        // The gateway opens its own Room instance and accepts no callback or SQL handle.
        SyntheticPublicationGateway(context, checkNotNull(a.path).substringAfterLast('/')).use { gateway ->
            assertNotNull(runCatching { gateway.publish("owner", "m", "wrong-generation", 2) }.exceptionOrNull())
            state(a, 0)
            rejected { gateway.probeUnverifiedUpdate("owner", "m") }
            rejected { ordinary(b) }
            gateway.publish("owner", "m", "gen", 2)
            state(a, 1)
            rejected { gateway.probeUnverifiedUpdate("owner", "n") }
            assertNotNull(runCatching { gateway.publish("owner", "m", "gen", 2) }.exceptionOrNull())
            rejected { ordinary(b) }
            daoRejected(second)
        }
    }

    @Test fun gatewayDuplicateRaceAndNewInstanceReopen() = fixture { _, _, a, _ ->
        val name = checkNotNull(a.path).substringAfterLast('/')
        val pool = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        try {
            fun attempt() = pool.submit<Result<Unit>> {
                SyntheticPublicationGateway(context, name).use { gateway ->
                    ready.countDown()
                    await(start)
                    runCatching { gateway.publish("owner", "m", "gen", 2) }
                }
            }
            val first = attempt()
            val second = attempt()
            await(ready)
            start.countDown()
            val outcomes = listOf(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS))
            assertEquals(1, outcomes.count { it.isSuccess })
            assertEquals(1, outcomes.count { it.isFailure })
            assertEquals("expected one pending row", outcomes.single { it.isFailure }.exceptionOrNull()?.message)
            state(a, 1)
            val reopened = Room.databaseBuilder(context, ReelioDatabase::class.java, name)
                .allowMainThreadQueries().build()
            try {
                val sql = reopened.openHelper.writableDatabase
                state(sql, 1)
                rejected { ordinary(sql) }
            } finally { reopened.close() }
        } finally {
            start.countDown()
            pool.shutdownNow()
            pool.awaitTermination(20, TimeUnit.SECONDS)
        }
    }

    @Test fun gatewayRollbackSurvivesNewInstanceReopen() = fixture { _, _, a, _ ->
        val name = checkNotNull(a.path).substringAfterLast('/')
        SyntheticPublicationGateway(context, name).use { gateway ->
            val error = runCatching { gateway.publish("owner", "m", "wrong-generation", 2) }.exceptionOrNull()
            assertTrue(error is SQLiteException && error.message.orEmpty().contains("UNVERIFIED_MEDIA_PUBLICATION"))
        }
        val reopened = Room.databaseBuilder(context, ReelioDatabase::class.java, name)
            .allowMainThreadQueries().build()
        try {
            val sql = reopened.openHelper.writableDatabase
            state(sql, 0)
            assertEquals(1, count(sql, "SELECT count(*) FROM media_ledger WHERE mediaId='m' AND installationState='PENDING'"))
            rejected { ordinary(sql) }
        } finally { reopened.close() }
        SyntheticPublicationGateway(context, name).use { it.publish("owner", "m", "gen", 2) }
        state(a, 1)
    }

    private fun fullyClosedReopen(commit: Boolean) = fixture { first, second, a, _ ->
        val name = checkNotNull(a.path).substringAfterLast('/')
        SyntheticPublicationGateway(context, name).use { gateway ->
            if (commit) gateway.publish("owner", "m", "gen", 2)
            else assertNotNull(runCatching { gateway.publish("owner", "m", "wrong-generation", 2) }.exceptionOrNull())
        }
        // Close every Room instance before creating a fresh database instance.
        second.close()
        first.close()
        val reopened = Room.databaseBuilder(context, ReelioDatabase::class.java, name)
            .allowMainThreadQueries().build()
        try {
            val sql = reopened.openHelper.writableDatabase
            state(sql, if (commit) 1 else 0)
            assertEquals(if (commit) 0 else 1, count(sql, "SELECT count(*) FROM media_ledger WHERE mediaId='m' AND installationState='PENDING'"))
            rejected { ordinary(sql) }
        } finally { reopened.close() }
    }

    @Test fun gatewayCommitSurvivesFullyClosedReopen() = fullyClosedReopen(true)
    @Test fun gatewayRollbackSurvivesFullyClosedReopen() = fullyClosedReopen(false)
    @Test fun sqliteRejectsContendingWriterBeforeCommit() = lockedWriterProbe(false)
    @Test fun sqliteRejectsContendingWriterBeforeRollback() = lockedWriterProbe(true)

    @Test fun ordinaryWriterCannotReuseCommittedPermit() = contested(false)
    @Test fun ordinaryWriterCannotReuseRolledBackPermit() = contested(true)

    @Test fun competingAuthorizedAttemptsPublishAtMostOnce() = fixture { _, second, a, b ->
        val pool = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        try {
            fun attempt(sql: SupportSQLiteDatabase) = pool.submit<Int> {
                ready.countDown(); await(start)
                sql.beginTransaction()
                try {
                    val pending = count(sql, "SELECT count(*) FROM media_ledger WHERE mediaId='m' AND installationState='PENDING'")
                    val changed = if (pending == 1) { permit(sql); publish(sql) } else 0
                    sql.setTransactionSuccessful()
                    changed
                } finally { sql.endTransaction() }
            }
            val one = attempt(a); val two = attempt(b)
            await(ready); start.countDown()
            assertEquals(1, one.get(20, TimeUnit.SECONDS) + two.get(20, TimeUnit.SECONDS))
            state(a, 1)
            rejected { ordinary(b) }
            daoRejected(second)
        } finally { start.countDown(); pool.shutdownNow(); pool.awaitTermination(20, TimeUnit.SECONDS) }
    }
}

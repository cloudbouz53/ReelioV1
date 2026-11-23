package com.boz.reeliov1.data.sync

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import androidx.room.Room
import com.boz.reeliov1.data.local.ExclusiveMediaInstaller
import com.boz.reeliov1.data.local.ReelioDatabase
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import com.boz.reeliov1.data.local.MediaLedgerEntry
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Requires the local Auth emulator and the isolated validation package. */
class MediaLedgerSessionAcceptanceInstrumentationTest {
    @Test fun realPrivateFilePublishesAndSurvivesReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        try {
            val session = runtime.start()
            val bytes = "real private publication fixture".toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val installer = ExclusiveMediaInstaller(context)
            val key = installer.install(session.uid, ByteArrayInputStream(bytes), bytes.size.toLong(), hash)
            installer.verify(session.uid, key, bytes.size.toLong(), hash)
            val id = UUID.randomUUID().toString()
            val entry = MediaLedgerEntry(id, session.uid, "reel-$id", "video", key, hash, bytes.size.toLong(), "PENDING", 1, 1)
            val repository = MediaLedgerRepository(runtime)
            repository.insertPending(session, entry)
            assertTrue(runCatching { session.db.mediaLedgerDao().install(session.uid, id, 2) }.isFailure)
            repository.install(session, id, 2)
            assertEquals("INSTALLED", repository.find(session, id)!!.installationState)
            assertTrue(runCatching { repository.install(session, id, 2) }.isFailure)
            session.db.openHelper.writableDatabase.query("SELECT count(*) FROM media_publication_permit").use {
                assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
            }
            val path = session.db.openHelper.databaseName!!
            runtime.signOut() // closes the publishing Room instance
            val reopened = Room.databaseBuilder(context, ReelioDatabase::class.java, path)
                .addMigrations(ReelioDatabase.MIGRATION_1_2, ReelioDatabase.MIGRATION_2_3, ReelioDatabase.MIGRATION_3_4, ReelioDatabase.MIGRATION_4_5)
                .addCallback(ReelioDatabase.MEDIA_PUBLICATION_CONTAINMENT).build()
            try {
                assertEquals("INSTALLED", reopened.mediaLedgerDao().find(entry.ownerUid, id)!!.installationState)
                assertTrue(runCatching { reopened.mediaLedgerDao().install(entry.ownerUid, id, 3) }.isFailure)
                assertTrue(runCatching { reopened.openHelper.writableDatabase.execSQL("UPDATE media_ledger SET updatedAt=3 WHERE ownerUid=? AND mediaId=?", arrayOf(entry.ownerUid, id)) }.isFailure)
            } finally { reopened.close() }
        } finally { runtime.signOut(); runtime.shutdown() }
    }
    @Test fun realPublisherRejectsInvalidFilesAndSessions() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        try {
            val session = runtime.start()
            val repository = MediaLedgerRepository(runtime)
            val bytes = "negative private fixture".toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val installer = ExclusiveMediaInstaller(context)
            fun fileKey() = installer.install(session.uid, ByteArrayInputStream(bytes), bytes.size.toLong(), hash)
            suspend fun checkRejected(key: String, length: Long, digest: String) {
                val id = UUID.randomUUID().toString()
                val row = MediaLedgerEntry(id, session.uid, "reel-$id", "video", key, digest, length, "PENDING", 1, 1)
                repository.insertPending(session, row)
                assertTrue(runCatching { repository.install(session, id, 2) }.isFailure)
                assertEquals("PENDING", repository.find(session, id)!!.installationState)
            }
            val missing = com.boz.reeliov1.data.local.MediaStorageKey.fromAllocation(session.uid, UUID.randomUUID().toString()).value
            checkRejected(missing, bytes.size.toLong(), hash)
            checkRejected(fileKey(), bytes.size.toLong() + 1, hash)
            checkRejected(fileKey(), bytes.size.toLong(), "0".repeat(64))
            checkRejected("legacy_key", bytes.size.toLong(), hash)
            val key = fileKey()
            val id = UUID.randomUUID().toString()
            repository.insertPending(session, MediaLedgerEntry(id, session.uid, "reel-$id", "video", key, hash, bytes.size.toLong(), "PENDING", 1, 1))
            val wrong = AccountSession("wrong-owner", session.generation, session.store, session.db)
            assertTrue(runCatching { repository.install(wrong, id, 2) }.isFailure)
            val stale = AccountSession(session.uid, "stale", session.store, session.db)
            assertTrue(runCatching { repository.install(stale, id, 2) }.isFailure)
            val sql = session.db.openHelper.writableDatabase
            sql.execSQL("UPDATE firebase_session SET generation=? WHERE uid=?", arrayOf("stale-replacement", session.uid))
            try { assertTrue(runCatching { repository.install(session, id, 2) }.isFailure) }
            finally { sql.execSQL("UPDATE firebase_session SET generation=? WHERE uid=?", arrayOf(session.generation, session.uid)) }
            assertTrue(runCatching { session.db.mediaLedgerDao().install(session.uid, id, 2) }.isFailure)
            assertTrue(runCatching { sql.execSQL("UPDATE media_ledger SET installationState='INSTALLED' WHERE ownerUid=? AND mediaId=?", arrayOf(session.uid, id)) }.isFailure)
            assertEquals("PENDING", repository.find(session, id)!!.installationState)
            sql.query("SELECT count(*) FROM media_publication_permit").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
        } finally { runtime.signOut(); runtime.shutdown() }
    }

    @Test fun missingFileMustNeverBePublished() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        try {
            val session = runtime.start()
            val id = UUID.randomUUID().toString()
            val key = com.boz.reeliov1.data.local.MediaStorageKey.fromAllocation(session.uid, UUID.randomUUID().toString()).value
            val entry = MediaLedgerEntry(id, session.uid, "reel-$id", "video", key, "a".repeat(64), 42, "PENDING", 1, 1)
            val repository = MediaLedgerRepository(runtime)
            repository.insertPending(session, entry)
            assertTrue("missing private file must be rejected", runCatching { repository.install(session, id, 2) }.isFailure)
            assertEquals("PENDING", repository.find(session, id)!!.installationState)
        } finally { runtime.signOut(); runtime.shutdown() }
    }

    @Test fun realSessionReplacementFencesRepositoryAndQueuedMutation() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        val repository = MediaLedgerRepository(runtime)
        runtime.signOut()
        try {
            val a = runtime.start()
            val id = UUID.randomUUID().toString()
            val entry = MediaLedgerEntry(id, a.uid, "reel-$id", "video", "key_$id", "a".repeat(64), 42, "PENDING", 1, 1)
            repository.insertPending(a, entry)
            assertEquals(entry, repository.find(a, id))

            // Hold the actual runtime mutex while sign-out and then the repository write queue.
            // Once released, sign-out fences and closes Room before the queued write can enter.
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder = async(Dispatchers.IO) { runtime.access(a) { entered.complete(Unit); release.await() } }
            withTimeout(10000) { entered.await() }
            val signOut = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { runtime.signOut() }
            val staleWrite = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { repository.insertPending(a, entry.copy(mediaId = "late-$id", relativeStorageKey = "late_$id")) }
            }
            release.complete(Unit)
            withTimeout(10000) { holder.await(); signOut.await() }
            assertTrue(withTimeout(10000) { staleWrite.await() }.isFailure)
            assertTrue(runCatching { repository.find(a, id) }.isFailure)
            assertTrue(runCatching { repository.install(a, id, 2) }.isFailure)
            assertTrue(runCatching { repository.delete(a, id) }.isFailure)

            val b = runtime.start()
            assertNotEquals(a.uid, b.uid)
            assertNull(repository.find(b, id))
            assertTrue(runCatching { repository.delete(b, id) }.isFailure)
            runtime.signOut()
            fun encode(value: String) = Base64.encodeToString(value.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val now = System.currentTimeMillis() / 1000
            val issuer = "stage7c@demo-reelio-stage5.iam.gserviceaccount.com"
            val payload = JSONObject().put("iss", issuer).put("sub", issuer)
                .put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit")
                .put("iat", now).put("exp", now + 3600).put("uid", a.uid)
            val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(payload.toString()) + "."
            FirebaseAuth.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator")).signInWithCustomToken(token).awaitResult()
            val renewed = runtime.start() // Reopens the original owner's database.
            assertNotEquals(a.generation, renewed.generation)
            assertEquals(entry, repository.find(renewed, id))
            assertNull(repository.find(renewed, "late-$id"))
            assertTrue(runCatching { repository.find(a, id) }.isFailure)
            assertTrue(runCatching { repository.install(renewed, id, 2) }.isFailure)
            assertEquals("PENDING", repository.find(renewed, id)!!.installationState)
        } finally { runtime.signOut(); runtime.shutdown() }
    }
}

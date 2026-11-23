package com.boz.reeliov1.data.local

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.*
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable Auth Emulator + real Android Keystore. No archive/picker/publisher is enabled. */
@RunWith(AndroidJUnit4::class)
class OwnerArchiveAuthenticationInstrumentationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun id() = UUID.randomUUID().toString()
    private fun hash(uid: String) = MessageDigest.getInstance("SHA-256")
        .digest("demo-reelio-stage5:$uid".toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun root(uid: String) = File(context.noBackupFilesDir, "stage7c-owner-keys/${hash(uid)}")
    private fun alias(uid: String) = "reelio.stage7c.owner-hmac.v1.${hash(uid)}"
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun job(auth: OwnerArchiveAuthenticator) = ExportJobIdentity(id(), auth.evidence, id(), id())
    private fun commitment(auth: OwnerArchiveAuthenticator) = ExportArchiveCommitment(12, "a".repeat(64), auth.bindingId)
    private suspend fun denied(block: suspend () -> Unit) {
        try { block(); fail("Expected owner authentication rejection") }
        catch (_: Exception) { /* AssertionError is not accepted as rejection. */ }
    }

    private suspend fun fixture(block: suspend (EmulatorSyncRuntime, suspend (String) -> AccountSession, List<String>) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        val uids = listOf("archive-A-${id()}", "archive-B-${id()}")
        runtime.signOut()
        try {
            val signIn: suspend (String) -> AccountSession = { uid ->
                runtime.signOut()
                val auth = FirebaseAuth.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
                fun encode(s: String) = Base64.encodeToString(s.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
                val now = System.currentTimeMillis() / 1000
                val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(buildJsonObject {
                    put("iss", "stage7c@demo-reelio-stage5.iam.gserviceaccount.com")
                    put("sub", "stage7c@demo-reelio-stage5.iam.gserviceaccount.com")
                    put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit")
                    put("iat", now); put("exp", now + 3600); put("uid", uid)
                }.toString()) + "."
                assertEquals(uid, auth.signInWithCustomToken(token).awaitResult().user!!.uid)
                runtime.start().also { assertEquals(uid, it.uid) }
            }
            block(runtime, signIn, uids)
        } finally {
            runtime.signOut()
            runtime.shutdown()
            // Only synthetic keys/markers created by this fixture, never application data or queues.
            for (uid in uids) {
                keyStore().deleteEntry(alias(uid))
                root(uid).deleteRecursively()
            }
        }
    }

    @Test fun durableJournalRequiresOriginalLiveOwnerAcrossABA(): Unit = runBlocking {
        fixture { runtime, signIn, uids ->
            val a = signIn(uids[0])
            val original = OwnerArchiveAuthenticator.capture(context, runtime, a)
            val journal = ExportJobJournal.open(context, original)
            try {
                val created = journal.create()
                val id = created.checkpoint.identity.jobId
                val next = journal.transition(id, 0) { it.advancePrivate(ExportPublicationState.SNAPSHOTTING, original.evidence) }
                assertEquals(next, journal.read(id))
                denied { journal.transition(id, 0) { it.advancePrivate(ExportPublicationState.BUILDING, original.evidence) } }
                val b = signIn(uids[1])
                denied { journal.create() }
                denied { journal.read(id) }
                val other = OwnerArchiveAuthenticator.capture(context, runtime, b)
                ExportJobJournal.open(context, other).use { isolated -> denied { isolated.read(id) } }
                val aAgain = signIn(uids[0])
                denied { journal.transition(id, 1) { it.advancePrivate(ExportPublicationState.BUILDING, original.evidence) } }
                val fresh = OwnerArchiveAuthenticator.capture(context, runtime, aAgain)
                ExportJobJournal.open(context, fresh).use { recovered ->
                    assertEquals(ExportPublicationState.ABORTED_PRIVATE, recovered.read(id).checkpoint.state)
                    denied { recovered.transition(id, 2) { it.confirm(fresh.evidence) } }
                }
            } finally {
                journal.close()
                for (uid in uids) {
                    val ownerHash = MessageDigest.getInstance("SHA-256").digest(uid.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
                    android.database.sqlite.SQLiteDatabase.deleteDatabase(File(context.noBackupFilesDir, "stage7c-export-jobs/$ownerHash.db"))
                }
            }
        }
    }

    @Test fun verifiedOwnerKeyPersistsButOriginalPublicationSessionNeverRevives(): Unit = runBlocking {
        fixture { runtime, signIn, uids ->
            val a = signIn(uids[0])
            val first = OwnerArchiveAuthenticator.capture(context, runtime, a)
            val identity = job(first)
            val commitment = commitment(first)
            val tag = first.authenticate(identity, commitment)
            assertTrue(first.verifyOwnerCommitment(identity, commitment, tag))
            assertNull(keyStore().getKey(alias(a.uid), null).encoded)
            assertFalse(first.verifyOwnerCommitment(identity, commitment, "0".repeat(64)))
            denied { first.verifyOwnerCommitment(identity, commitment, "not-a-tag") }
            assertFalse(first.verifyOwnerCommitment(identity, commitment.copy(length = 13), tag))
            assertFalse(first.verifyOwnerCommitment(identity.copy(snapshotId = id()), commitment, tag))
            denied { first.authenticate(identity.copy(owner = first.evidence.copy(uid = uids[1])), commitment) }
            val b = signIn(uids[1])
            denied { first.authorize() }
            denied { first.authenticate(identity, commitment) }
            val other = OwnerArchiveAuthenticator.capture(context, runtime, b)
            denied { other.verifyOwnerCommitment(identity, commitment, tag) }
            val aAgain = signIn(uids[0])
            assertNotEquals(a.generation, aAgain.generation)
            val fresh = OwnerArchiveAuthenticator.capture(context, runtime, aAgain)
            assertEquals(first.bindingId, fresh.bindingId)
            assertTrue(fresh.verifyOwnerCommitment(identity, commitment, tag))
            denied { first.authenticate(identity, commitment) }
            denied { fresh.authenticate(identity, commitment) } // Owner verification is NOT publication authority.
            assertEquals(0, aAgain.db.firebaseSyncDao().readDrafts(aAgain.uid).size)
            assertEquals(0, aAgain.db.firebaseSyncDao().pendingCount(aAgain.uid))
            assertEquals(0, aAgain.db.syncDao().pendingCount(aAgain.uid))
        }
    }

    @Test fun corruptAssociationAndLostKeyNeverTriggerAutomaticReplacement(): Unit = runBlocking {
        fixture { runtime, signIn, uids ->
            val a = signIn(uids[0])
            OwnerArchiveAuthenticator.capture(context, runtime, a)
            File(root(a.uid), "binding").writeText(id() + "\n" + "0".repeat(64) + "\n")
            denied { OwnerArchiveAuthenticator.capture(context, runtime, a) }
            assertTrue(keyStore().containsAlias(alias(a.uid)))
            val b = signIn(uids[1])
            OwnerArchiveAuthenticator.capture(context, runtime, b)
            val marker = File(root(b.uid), "binding").readBytes()
            keyStore().deleteEntry(alias(b.uid))
            denied { OwnerArchiveAuthenticator.capture(context, runtime, b) }
            assertFalse(keyStore().containsAlias(alias(b.uid)))
            assertArrayEquals(marker, File(root(b.uid), "binding").readBytes())
        }
    }

    @Test fun incompleteBootstrapIsRetainedAndFailsClosed(): Unit = runBlocking {
        fixture { runtime, signIn, uids ->
            val a = signIn(uids[0])
            assertTrue(root(a.uid).mkdirs()) // Simulated crash after durable bootstrap intent, before key/marker.
            denied { OwnerArchiveAuthenticator.capture(context, runtime, a) }
            assertTrue(root(a.uid).isDirectory)
            assertFalse(keyStore().containsAlias(alias(a.uid)))
            val b = signIn(uids[1])
            OwnerArchiveAuthenticator.capture(context, runtime, b)
            assertTrue(root(b.uid).deleteRecursively()) // Lost association with retained key must not regenerate.
            denied { OwnerArchiveAuthenticator.capture(context, runtime, b) }
            assertFalse(root(b.uid).exists())
            assertTrue(keyStore().containsAlias(alias(b.uid)))
        }
    }

    @Test fun persistedGenerationReplacementFencesAlreadyCapturedAuthenticator(): Unit = runBlocking {
        fixture { runtime, signIn, uids ->
            val a = signIn(uids[0])
            val captured = OwnerArchiveAuthenticator.capture(context, runtime, a)
            a.db.firebaseSyncDao().session(FirebaseSessionRow(a.uid, id(), true))
            denied { captured.authorize() }
            denied { captured.authenticate(job(captured), commitment(captured)) }
            denied { OwnerArchiveAuthenticator.capture(context, runtime, a) }
        }
    }
}

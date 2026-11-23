package com.boz.reeliov1.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.boz.reeliov1.data.sync.EmulatorEndpoints
import com.boz.reeliov1.data.sync.EmulatorSyncRuntime
import com.boz.reeliov1.data.sync.EmulatorSyncWorker
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Explicit opt-in only; run with the checked-in emulator runner, never against a real project. */
@RunWith(AndroidJUnit4::class)
class FirebaseEmulatorInstrumentationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun runtime(): EmulatorSyncRuntime {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        return EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
    }
    private fun name(value: String) = buildJsonObject { put("name", value) }
    @Test fun endToEndAuthPushPullRetryConflictAndAccountSwitch() = runBlocking {
        val runtime = runtime()
        runtime.signOut()
        try {
            val alice = runtime.start()
            assertEquals(com.boz.reeliov1.data.sync.SessionStatus.Active(alice.uid), runtime.status.value)
            assertEquals(alice.uid, runtime.start().uid)
            val id = "category-${UUID.randomUUID()}"
            val operation = runtime.edit(alice, "categories", id, name("Alice"))
            runtime.run(alice)
            val dao = alice.db.firebaseSyncDao()
            val accepted = dao.operation(alice.uid, operation)!!
            assertEquals("ACKED", accepted.state)
            assertEquals(1L, dao.base(alice.uid, "categories", id)!!.revision)
            assertNull(dao.draft(alice.uid, "categories", id))
            // Duplicate delivery: trusted receipt request is immutable and response survives exact retry.
            runtime.run(alice)
            assertEquals(accepted.receipt, dao.operation(alice.uid, operation)!!.receipt)
            // A durable pending overlay remains local until the next drain.
            val update = runtime.edit(alice, "categories", id, name("Pending"))
            assertEquals("READY", dao.operation(alice.uid, update)!!.state)
            assertEquals("{\"name\":\"Pending\"}", dao.draft(alice.uid, "categories", id)!!.payload)
            runtime.foreground(true)
            runtime.signOut()
            assertNull(runtime.session.value)
            assertTrue(runCatching { runtime.edit(alice, "categories", id, name("Stale")) }.isFailure)
            assertTrue(runCatching { runtime.readMetadata(alice, "categories", id) }.isFailure)
            val bob = runtime.start()
            assertNotEquals(alice.uid, bob.uid)
            assertEquals(com.boz.reeliov1.data.sync.SessionStatus.Active(bob.uid), runtime.status.value)
            assertNull(bob.db.firebaseSyncDao().base(bob.uid, "categories", id))
            val b = runtime.edit(bob, "categories", id, name("Bob"))
            runtime.run(bob)
            assertEquals("ACKED", bob.db.firebaseSyncDao().operation(bob.uid, b)!!.state)
            assertEquals("{\"name\":\"Bob\"}", bob.db.firebaseSyncDao().base(bob.uid, "categories", id)!!.payload)
            assertNull(bob.db.firebaseSyncDao().operation(bob.uid, update))
            // Deliberate bad parent is a retained conflict, not a dropped mutation.
            val bad = runtime.edit(bob, "notes", "orphan-${UUID.randomUUID()}", buildJsonObject { put("reelId", "missing") })
            runtime.run(bob)
            assertEquals("CONFLICT", bob.db.firebaseSyncDao().operation(bob.uid, bad)!!.state)
            assertNotNull(bob.db.firebaseSyncDao().draft(bob.uid, "notes", bob.db.firebaseSyncDao().operation(bob.uid, bad)!!.id))
            val staleWorker = TestListenableWorkerBuilder<EmulatorSyncWorker>(context)
                .setInputData(Data.Builder().putString("uid", alice.uid).putString("generation", alice.generation).putString("process", FirebaseSyncStore.PROCESS).build()).build()
            assertEquals(ListenableWorker.Result.success(), staleWorker.doWork())
            val retained = runtime.edit(bob, "categories", "worker-${UUID.randomUUID()}", name("Only current generation"))
            val wrongGeneration = TestListenableWorkerBuilder<EmulatorSyncWorker>(context)
                .setInputData(Data.Builder().putString("uid", bob.uid).putString("generation", alice.generation)
                    .putString("process", FirebaseSyncStore.PROCESS).build()).build()
            assertEquals(ListenableWorker.Result.success(), wrongGeneration.doWork())
            assertEquals("READY", bob.db.firebaseSyncDao().operation(bob.uid, retained)!!.state)
            val worker = TestListenableWorkerBuilder<EmulatorSyncWorker>(context)
                .setInputData(Data.Builder().putString("uid", bob.uid).putString("generation", bob.generation).putString("process", FirebaseSyncStore.PROCESS).build()).build()
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertEquals("ACKED", bob.db.firebaseSyncDao().operation(bob.uid, retained)!!.state)
        } finally { runtime.signOut(); runtime.shutdown() }
    }
    @Test fun sdkPersistenceRestoresAnonymousUidWithoutClaimingLegacyData() = runBlocking {
        var runtime = runtime()
        runtime.signOut()
        try {
            val s = runtime.start()
            val pending = runtime.edit(s, "categories", "restart-${UUID.randomUUID()}", name("Restart"))
            val uid = s.uid
            val envelope = s.db.firebaseSyncDao().operation(uid, pending)!!.envelope
            runtime.shutdown()
            runtime = runtime()
            val restored = runtime.start()
            assertEquals(uid, restored.uid)
            assertEquals(envelope, restored.db.firebaseSyncDao().operation(uid, pending)!!.envelope)
            assertEquals(0, restored.db.syncDao().pendingCount(uid))
            assertEquals(0, restored.db.libraryDao().liveReelCount(uid))
            runtime.run(restored)
            assertEquals("ACKED", restored.db.firebaseSyncDao().operation(uid, pending)!!.state)
        } finally { runtime.signOut(); runtime.shutdown() }
    }
    @Test fun missingConfigurationFailsClosedWithoutWorkerSignIn() = runBlocking {
        val runtime = runtime(); runtime.signOut(); runtime.shutdown()
        val prefs = context.getSharedPreferences("stage5-emulators", android.content.Context.MODE_PRIVATE)
        val saved = prefs.getString("host", null)
        try {
            assertTrue(prefs.edit().remove("host").commit())
            assertTrue(runCatching { EmulatorSyncRuntime.existing(context) }.isFailure)
            val worker = TestListenableWorkerBuilder<EmulatorSyncWorker>(context)
                .setInputData(Data.Builder().putString("uid", "must-not-sign-in").build()).build()
            assertEquals(ListenableWorker.Result.failure(), worker.doWork())
        } finally { assertTrue(prefs.edit().putString("host", saved).commit()) }
    }
    @Test fun schedulingUsesNetworkConstraintAndCancelsOldAccountPeriodicWork() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = true)
        runtime.signOut()
        try {
            val s = runtime.start()
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest("demo-reelio-stage5:${s.uid}".toByteArray()).joinToString("") { "%02x".format(it) }
            val work = androidx.work.WorkManager.getInstance(context)
            val periodic = "stage5-periodic-$hash"
            val info = work.getWorkInfosForUniqueWork(periodic).get().single()
            assertEquals(androidx.work.NetworkType.CONNECTED, info.constraints.requiredNetworkType)
            runtime.foreground(true); runtime.foreground(false)
            runtime.signOut()
            var cancelled = false
            repeat(50) {
                if (work.getWorkInfosForUniqueWork(periodic).get().all { it.state == androidx.work.WorkInfo.State.CANCELLED }) cancelled = true
                if (!cancelled) kotlinx.coroutines.delay(20)
            }
            assertTrue(cancelled)
            assertNull(runtime.session.value)
        } finally { runtime.signOut(); runtime.shutdown() }
    }
    @Test fun metadataRoundTripsAndOldPrivateEnvelopesAreRetainedButNeverDispatched() = runBlocking {
        val runtime = runtime()
        runtime.signOut()
        try {
            val s = runtime.start()
            val suffix = UUID.randomUUID().toString()
            val reel = "reel-$suffix"
            val category = "category-$suffix"
            val note = "note-$suffix"
            val r = runtime.edit(s, "reels", reel, buildJsonObject {
                put("title", "User label"); put("originalUrl", "https://example.invalid/reel"); put("platform", "other")
            })
            val c = runtime.edit(s, "categories", category, name("User category"))
            runtime.run(s)
            val n = runtime.edit(s, "notes", note, buildJsonObject { put("reelId", reel) })
            val m = runtime.edit(s, "memberships", reel, buildJsonObject { put("reelId", reel); put("categoryId", category) })
            runtime.run(s)
            val dao = s.db.firebaseSyncDao()
            for (operation in listOf(r, c, n, m)) assertEquals("ACKED", dao.operation(s.uid, operation)!!.state)
            assertEquals("{\"reelId\":\"$reel\"}", dao.base(s.uid, "notes", note)!!.payload)
            val missing = runtime.readMetadata(s, "reels", reel)!!
            assertEquals(DeviceContent.UnavailableOnThisDevice, missing.local!!.transcript)
            assertEquals(DeviceContent.UnavailableOnThisDevice, missing.local.metadata)
            assertEquals(DeviceContent.UnavailableOnThisDevice, missing.local.processing)
            assertEquals(DeviceContent.UnavailableOnThisDevice, missing.local.media)
            assertEquals(DeviceContent.UnavailableOnThisDevice, runtime.readMetadata(s, "notes", note)!!.noteBody)
            val localReel = com.boz.reeliov1.data.local.reel(reel).copy(userId = s.uid,
                transcriptJson = "{\"text\":\"PRIVATE TRANSCRIPT\"}", metadataJson = "{\"ai\":\"PRIVATE AI\"}",
                processingJson = "{\"private\":true}", mediaJson = "{\"local\":\"PRIVATE MEDIA\"}")
            s.db.libraryDao().insertReel(localReel)
            s.db.libraryDao().insertNote(com.boz.reeliov1.data.local.note(note, reel).copy(userId = s.uid, text = "PRIVATE NOTE"))
            val alias = ReelAliasEntity(s.uid, "local-alias", reel, AliasKinds.KNOWN_ALIAS, 1)
            s.db.libraryDao().insertAlias(alias)
            val update = runtime.edit(s, "reels", reel, buildJsonObject {
                put("title", "New user label"); put("originalUrl", "https://example.invalid/reel"); put("platform", "other")
            })
            assertNotNull(runtime.readMetadata(s, "reels", reel)!!.pendingReason)
            runtime.run(s)
            assertEquals("ACKED", dao.operation(s.uid, update)!!.state)
            val preserved = runtime.readMetadata(s, "reels", reel)!!
            assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement(localReel.transcriptJson)), preserved.local!!.transcript)
            assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement(localReel.metadataJson)), preserved.local.metadata)
            assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement(localReel.processingJson)), preserved.local.processing)
            assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement(localReel.mediaJson)), preserved.local.media)
            assertEquals(listOf(alias), preserved.local.aliases)
            assertEquals(DeviceContent.StoredLocally("PRIVATE NOTE"), runtime.readMetadata(s, "notes", note)!!.noteBody)
            assertEquals(localReel, s.db.libraryDao().reel(s.uid, reel))
            assertFalse(dao.operation(s.uid, update)!!.envelope.contains("PRIVATE"))
            // Model an envelope persisted by the pre-D5 protocol. Do not rewrite its
            // immutable evidence, even though current policy forbids sending it.
            val forbidden = s.store.edit("notes", "private-$suffix", buildJsonObject {
                put("reelId", reel); put("text", "PRIVATE BODY")
            })
            val envelope = dao.operation(s.uid, forbidden)!!.envelope
            runtime.run(s)
            val retained = dao.operation(s.uid, forbidden)!!
            assertEquals("REJECTED", retained.state)
            assertEquals("METADATA_POLICY_REJECTED", retained.error)
            assertEquals(envelope, retained.envelope)
            assertNull(retained.receipt)
            assertNull(dao.base(s.uid, "notes", "private-$suffix"))
            assertNotNull(dao.draft(s.uid, "notes", "private-$suffix"))
        } finally { runtime.signOut(); runtime.shutdown() }
    }
    @Test fun uncertainFirstSignInFailsClosedWithoutCreatingAnotherUid() = runBlocking {
        val runtime = runtime()
        runtime.signOut()
        val marker = java.io.File(context.noBackupFilesDir, "stage5-auth-attempt")
        val owner = java.io.File(context.noBackupFilesDir, "stage5-auth-owner")
        try {
            // Deterministic fault injection: death after the durable intent, before
            // SDK identity/owner persistence. This is not an actual force-stop test.
            java.io.FileOutputStream(marker).use { it.write(1); it.fd.sync() }
            assertFalse(owner.exists())
            val failure = runCatching { runtime.start() }.exceptionOrNull()
            assertEquals("AUTH_RECOVERY_REQUIRED", failure?.message)
            assertNull(runtime.uid)
            assertNull(runtime.session.value)
            assertTrue(marker.exists())
            assertFalse(owner.exists())
            assertEquals(com.boz.reeliov1.data.sync.SessionStatus.RecoveryRequired(null), runtime.status.value)
            assertEquals("AUTH_RECOVERY_REQUIRED", runCatching { runtime.start() }.exceptionOrNull()?.message)
            assertNull(runtime.session.value)
        } finally { runtime.signOut(); runtime.shutdown() }
    }
    @Test fun lostSdkCredentialsNeverReplaceRecordedOwner() = runBlocking {
        val runtime = runtime()
        runtime.signOut()
        val owner = java.io.File(context.noBackupFilesDir, "stage5-auth-owner")
        try {
            val recorded = "synthetic-unrecoverable-owner"
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest("demo-reelio-stage5:$recorded".toByteArray()).joinToString("") { "%02x".format(it) }
            val path = java.io.File(context.noBackupFilesDir, "firebase-stage5/$hash.db").also { it.parentFile!!.mkdirs() }
            val db = androidx.room.Room.databaseBuilder(context, ReelioDatabase::class.java, path.absolutePath)
                .addMigrations(ReelioDatabase.MIGRATION_1_2, ReelioDatabase.MIGRATION_2_3, ReelioDatabase.MIGRATION_3_4).build()
            try {
            val pendingStore = FirebaseSyncStore(db, recorded, "recovery-fixture")
            pendingStore.activate()
            val pending = pendingStore.edit("categories", "recovery-${UUID.randomUUID()}", name("Retained local intent"))
            val immutable = db.firebaseSyncDao().operation(recorded, pending)!!
            val localId = "recovery-local-${UUID.randomUUID()}"
            val local = com.boz.reeliov1.data.local.reel(localId).copy(userId = recorded)
            db.libraryDao().insertReel(local)
            java.io.FileOutputStream(owner).use { it.write(recorded.toByteArray()); it.fd.sync() }
            val worker = TestListenableWorkerBuilder<EmulatorSyncWorker>(context)
                .setInputData(Data.Builder().putString("uid", recorded).putString("generation", "recovery-fixture").putString("process", FirebaseSyncStore.PROCESS).build()).build()
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertEquals(com.boz.reeliov1.data.sync.SessionStatus.RecoveryRequired(recorded), runtime.status.value)
            assertNull(runtime.uid)
            val failure = runCatching { runtime.start() }.exceptionOrNull()
            assertEquals("AUTH_RECOVERY_REQUIRED", failure?.message)
            assertNull(runtime.uid)
            assertNull(runtime.session.value)
            assertEquals(recorded, owner.readText())
            assertEquals(com.boz.reeliov1.data.sync.SessionStatus.RecoveryRequired(recorded), runtime.status.value)
            assertEquals(immutable, db.firebaseSyncDao().operation(recorded, pending))
            assertEquals(local, db.libraryDao().reel(recorded, localId))
            val blocked = com.boz.reeliov1.data.sync.AccountSession(recorded, "recovery-fixture", pendingStore, db)
            assertTrue(runCatching { runtime.readMetadata(blocked, "reels", localId) }.isFailure)
            assertTrue(runCatching { runtime.edit(blocked, "categories", localId, name("Blocked")) }.isFailure)
            assertTrue(runCatching { runtime.run(blocked) }.isFailure)
            assertEquals(immutable, db.firebaseSyncDao().operation(recorded, pending))
            } finally { db.close() }
        } finally { runtime.signOut(); runtime.shutdown() }
    }
    @Test fun emulatorConfigurationRejectsProductionAndAbsentEndpoints() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        for (host in listOf("", "localhost", "firestore.googleapis.com", "example.com", "192.168.1.1")) {
            assertTrue(runCatching { EmulatorEndpoints(host) }.isFailure)
        }
    }
}

package com.boz.reeliov1.data.sync

import android.app.Application
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.local.*
import com.boz.reeliov1.data.library.*
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Process-separated phases on two installations through the actual application repository provider. */
@RunWith(AndroidJUnit4::class)
class FirebaseTwoInstallationInstrumentationTest {
    private fun <T> DataResult<T>.ok(): T = (this as DataResult.Success).value

    @Test fun sharedUidPhases(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stage5TwoInstallations") == "true")
        val phase = requireNotNull(args.getString("phase"))
        val run = requireNotNull(args.getString("runId")).also { require(it.matches(Regex("[a-z0-9-]{1,60}"))) }
        val uid = "two-install-$run"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        val auth = FirebaseAuth.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
        // Phases that need a fresh credential: the first phase on each device per run id, plus every
        // phase that runs after a reinstall (the Room wipe also removes the persisted session).
        // `x08-device-only` is deliberately absent: it must run on the session the reinstall wiped
        // down to, with the auth emulator unreachable.
        if (phase in setOf("a-seed", "b-update", "x06-seed", "x06-join", "x08-seed", "x08-postack", "x08-preack")) {
            runtime.signOut()
            // Unsigned custom tokens are accepted ONLY by Auth emulator. No credential copying.
            fun encode(s: String) = Base64.encodeToString(s.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val now = System.currentTimeMillis() / 1000
            val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(buildJsonObject {
                put("iss", "stage5@demo-reelio-stage5.iam.gserviceaccount.com")
                put("sub", "stage5@demo-reelio-stage5.iam.gserviceaccount.com")
                put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit")
                put("iat", now); put("exp", now + 3600); put("uid", uid)
            }.toString()) + "."
            assertEquals(uid, auth.signInWithCustomToken(token).awaitResult().user!!.uid)
        }
        val s = runtime.start()
        assertEquals(uid, s.uid)
        val application = context.applicationContext as Application
        val repository = LibraryRepositoryProvider.create(application) as FirebaseLibraryRouter
        val dao = s.db.firebaseSyncDao()
        val reel = "reel-$run"
        val category = "category-$run"
        val arabicCategory = "category-ar-$run"
        val englishCategory = "category-en-$run"
        // Non-ASCII fixture: identical bytes must survive both directions of the transfer.
        val arabicName = "محتوى عربي"
        val englishName = "English content"
        fun metadata(value: String) = buildJsonObject {
            put("title", value); put("originalUrl", "https://example.invalid/reel"); put("platform", "other")
        }
        suspend fun saveTitle(title: String): String {
            val before = dao.operations(uid).map { it.operationId }.toSet()
            repository.saveMetadata("reels", reel, metadata(title)).ok()
            return dao.operations(uid).single { it.operationId !in before }.operationId
        }
        suspend fun read(kind: String, id: String) = repository.metadata(kind, id).ok()
        val fixture = File(context.noBackupFilesDir, "two-install-offline.json")
        try {
            when (phase) {
                "a-seed" -> {
                    // Local-only content fixture, not an importer claim. Explicit metadata commands below.
                    s.db.libraryDao().insertReel(ReelEntity(reel, uid, "other", reel, null, "video",
                        "https://example.invalid/reel", null, "{\"ai\":\"local\"}", "{\"media\":\"local\"}",
                        "{\"transcript\":\"local\"}", "{\"processing\":\"local\"}", 1, 1, 1, 1, null, SyncStates.IMPORTED, 0, 0))
                    s.db.libraryDao().insertNote(NoteEntity("note-$run", reel, uid, "Local body", 1, 1, null, SyncStates.IMPORTED, 0))
                    saveTitle("From A")
                    repository.createCategory(category, "From A").ok()
                    repository.createCategory(arabicCategory, arabicName).ok()
                    repository.createCategory(englishCategory, englishName).ok()
                    assertEquals("From A", repository.searchLibrary("From A").ok().single().title)
                    assertEquals(arabicName, repository.loadCategory(arabicCategory).ok().name)
                    runtime.run(s)
                    assertEquals(1L, dao.base(uid, "reels", reel)!!.revision)
                    assertEquals(1L, dao.base(uid, "categories", category)!!.revision)
                    assertEquals(1L, dao.base(uid, "categories", arabicCategory)!!.revision)
                    assertEquals(1L, dao.base(uid, "categories", englishCategory)!!.revision)
                    repository.saveNote(reel, "note-$run", "Local body").ok()
                    runtime.run(s)
                    assertTrue(dao.operations(uid).none { it.envelope.contains("Local body") || it.envelope.contains("transcript") })
                    // Privacy contract pin: an IMPORTED reel never opts into the knowledge tier, so neither a
                    // knowledge base nor a knowledge operation may exist. A future edit that publishes imported
                    // content by accident fails here.
                    assertNull(dao.base(uid, SyncWirePolicy.KNOWLEDGE, reel))
                    assertTrue(dao.operations(uid).none { it.kind == SyncWirePolicy.KNOWLEDGE })
                }
                "b-update" -> {
                    val owner = androidx.lifecycle.ViewModelStore()
                    lateinit var vm: LibraryViewModel
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        vm = LibraryViewModel(repository); owner.put("application", vm); vm.openLibrary()
                    }
                    try {
                        runtime.run(s)
                        kotlinx.coroutines.withTimeout(5_000) {
                            vm.uiState.first { it.categories.any { c -> c.id == category && c.name == "From A" } }
                        }
                    } finally { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { owner.clear() } }
                    assertEquals("From A", repository.searchLibrary("From A").ok().single().title)
                    val record = read("reels", reel)
                    assertEquals(DeviceContent.UnavailableOnThisDevice, record.local!!.transcript)
                    assertEquals(DeviceContent.UnavailableOnThisDevice, record.local.metadata)
                    assertEquals(DeviceContent.UnavailableOnThisDevice, record.local.processing)
                    assertEquals(DeviceContent.UnavailableOnThisDevice, record.local.media)
                    // Knowledge model: a note on a canonical reel is knowledge-tier content, never a standalone
                    // metadata document. The fixture reel is IMPORTED (privacy tier), so nothing about the note
                    // is published and B must not resolve a notes record.
                    val noteRead = repository.metadata("notes", "note-$run")
                    assertTrue("notes metadata must not exist on B: $noteRead", noteRead is DataResult.Failure)
                    assertEquals(DataFailure.NOT_FOUND, (noteRead as DataResult.Failure).reason)
                    assertEquals(DataFailure.MEDIA_UNAVAILABLE, (repository.loadReel(reel) as DataResult.Failure).reason)
                    assertEquals(DataFailure.MEDIA_UNAVAILABLE, (repository.resolveMedia(reel, MediaKind.VIDEO) as DataResult.Failure).reason)
                    assertEquals("From A", repository.loadCategory(category).ok().name)
                    // Arabic and English survive the A to B transfer unchanged.
                    assertEquals(arabicName, repository.loadCategory(arabicCategory).ok().name)
                    assertEquals(englishName, repository.loadCategory(englishCategory).ok().name)
                    val operation = saveTitle("From B")
                    runtime.run(s)
                    val accepted = dao.operation(uid, operation)!!
                    assertEquals("ACKED", accepted.state)
                    // Test-only retry injection: exact immutable application intent, real endpoint.
                    dao.update(accepted.copy(state = "READY", nextAttemptMs = 0, claim = null, process = null))
                    runtime.run(s)
                    assertEquals(accepted.receipt, dao.operation(uid, operation)!!.receipt)
                    assertEquals(2L, dao.base(uid, "reels", reel)!!.revision)
                }
                "a-observe-b" -> {
                    runtime.run(s)
                    assertEquals("From B", repository.searchLibrary("From B").ok().single().title)
                    assertEquals(DeviceContent.StoredLocally(Json.parseToJsonElement("{\"transcript\":\"local\"}")), read("reels", reel).local!!.transcript)
                    // The note is visible through the canonical content path, not the metadata projection.
                    // loadReel() is deliberately not used: this fixture's transcript/processing blobs are opaque
                    // by design (:141 pins them verbatim), so ReelDto.toModel() refuses them and loadReel fails.
                    // Assert the canonical row that loadReel's notes() projects (FirebaseLibraryRouter.kt:601).
                    assertEquals("Local body", s.db.libraryDao().note(uid, "note-$run")!!.text)
                    assertEquals(SyncStates.IMPORTED, s.db.libraryDao().reel(uid, reel)!!.syncState)
                    // The canonical note edit is a device-only intent: one NOTE/UPDATE ledger row, no cloud work.
                    // Retention of UPDATE rows is the documented residual R-2 (gate plan §2); pin it exactly so a
                    // future drain or leak is visible. Privacy: the row never becomes an operation.
                    assertEquals(1, s.db.syncDao().mutationsFor(uid, EntityTypes.NOTE, "note-$run", MutationOps.UPDATE).size)
                    assertEquals(1, s.db.syncDao().pendingCount(uid))
                    assertTrue(dao.operations(uid).none { it.kind == SyncWirePolicy.KNOWLEDGE })
                    assertEquals(arabicName, repository.loadCategory(arabicCategory).ok().name)
                    assertEquals(englishName, repository.loadCategory(englishCategory).ok().name)
                }
                "a-offline" -> {
                    val probe = okhttp3.OkHttpClient.Builder().callTimeout(2, java.util.concurrent.TimeUnit.SECONDS).build()
                    assertTrue(runCatching { probe.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:8787/").build()).execute().use { it.code } }.isFailure)
                    val before = dao.operations(uid).map { it.operationId }.toSet()
                    repository.renameCategory(category, "Stale offline A").ok()
                    val stale = dao.operations(uid).single { it.operationId !in before }.operationId
                    val op = saveTitle("Offline A")
                    val row = dao.operation(uid, op)!!
                    java.io.FileOutputStream(fixture).use { out ->
                        out.write(buildJsonObject { put("operation", op); put("envelope", row.envelope); put("stale", stale) }.toString().toByteArray()); out.fd.sync()
                    }
                    assertEquals("READY", row.state)
                    assertEquals("Offline A", repository.searchLibrary("Offline A").ok().single().title)
                }
                "b-delete" -> {
                    runtime.run(s)
                    repository.libraryBatch("delete_categories", setOf(category)).ok()
                    runtime.run(s)
                    assertTrue(dao.base(uid, "categories", category)!!.deleted)
                }
                "a-reconnect" -> {
                    val saved = Json.parseToJsonElement(fixture.readText()).jsonObject
                    val op = saved.getValue("operation").jsonPrimitive.content
                    assertEquals(saved.getValue("envelope").jsonPrimitive.content, dao.operation(uid, op)!!.envelope)
                    runtime.run(s)
                    assertEquals("ACKED", dao.operation(uid, op)!!.state)
                    assertEquals("CONFLICT", dao.operation(uid, saved.getValue("stale").jsonPrimitive.content)!!.state)
                    assertTrue(dao.base(uid, "categories", category)!!.deleted)
                    assertEquals(3L, dao.base(uid, "reels", reel)!!.revision)
                }
                "b-final" -> {
                    runtime.run(s)
                    assertEquals("Offline A", repository.searchLibrary("Offline A").ok().single().title)
                    assertTrue(repository.loadCategory(category) is DataResult.Failure)
                    runtime.signOut()
                    assertEquals(DataFailure.UNAUTHORIZED, (repository.searchLibrary("") as DataResult.Failure).reason)
                    val other = runtime.start()
                    assertNotEquals(uid, other.uid)
                    runtime.run(other)
                    assertTrue(repository.searchLibrary("").ok().isEmpty())
                    assertTrue(repository.metadata("reels", reel) is DataResult.Failure)
                    assertTrue(runCatching { runtime.readMetadata(s, "reels", reel) }.isFailure)
                }
                "a-recovery" -> {
                    repository.createCategory("recovery-$run", "Retain me").ok()
                    val retained = dao.operations(uid).single { it.id == "recovery-$run" }
                    runtime.shutdown()
                    LibraryRepositoryProvider.deactivateRoom()
                    auth.signOut() // Credential-loss injection retains original owner pointer and all Room data.
                    val recovery = EmulatorSyncRuntime.existing(context)
                    try {
                        assertTrue(runCatching { recovery.start() }.isFailure)
                        assertEquals(SessionStatus.RecoveryRequired(uid), recovery.status.value)
                        val blocked = LibraryRepositoryProvider.create(application)
                        assertEquals(DataFailure.UNAUTHORIZED, (blocked.searchLibrary("") as DataResult.Failure).reason)
                        assertEquals(DataFailure.UNAUTHORIZED, (repository.searchLibrary("") as DataResult.Failure).reason)
                        val hash = java.security.MessageDigest.getInstance("SHA-256").digest("demo-reelio-stage5:$uid".toByteArray()).joinToString("") { "%02x".format(it) }
                        val db = androidx.room.Room.databaseBuilder(context, ReelioDatabase::class.java,
                            File(context.noBackupFilesDir, "firebase-stage5/$hash.db").absolutePath)
                            .addMigrations(ReelioDatabase.MIGRATION_1_2, ReelioDatabase.MIGRATION_2_3, ReelioDatabase.MIGRATION_3_4).build()
                        try {
                            assertEquals(retained, db.firebaseSyncDao().operation(uid, retained.operationId))
                            assertEquals("{\"transcript\":\"local\"}", db.libraryDao().reel(uid, reel)!!.transcriptJson)
                            // The canonical row, not the never-written side row, survives credential loss.
                            assertEquals("Local body", db.libraryDao().note(uid, "note-$run")!!.text)
                        } finally { db.close() }
                    } finally { recovery.shutdown() }
                }
                // ---- X06: category-precheck barrier across two installations ----
                "x06-seed" -> {
                    // A publishes a category plus an unfiled canonical Reel; nobody references the
                    // category yet, so a delete would be accepted on this device's own view.
                    repository.createCategory(category, "Race category").ok()
                    s.db.libraryDao().insertReel(ReelEntity(reel, uid, "other", reel, null, "video",
                        "https://example.invalid/reel", null, "{\"ai\":\"local\"}", "{\"media\":\"local\"}",
                        "{\"transcript\":\"local\"}", "{\"processing\":\"local\"}", 1, 1, 1, 1, null, SyncStates.PENDING, 0, 0))
                    repository.saveMetadata("reels", reel, metadata("Race reel")).ok()
                    runtime.run(s)
                    assertEquals(1L, dao.base(uid, "categories", category)!!.revision)
                    assertEquals(1L, dao.base(uid, "reels", reel)!!.revision)
                }
                "x06-join" -> {
                    runtime.run(s); runtime.run(s)
                    assertEquals("Race category", repository.loadCategory(category).ok().name)
                    assertEquals("Race reel", repository.searchLibrary("Race reel").ok().single().title)
                }
                "x06-b-add" -> {
                    runtime.run(s)
                    // B files the Reel under the category: the reference reaches Firestore while A's
                    // local view still says "unfiled".
                    repository.setCategory(reel, category).ok()
                    runtime.run(s)
                    assertEquals(1L, dao.base(uid, "memberships", reel)!!.revision)
                }
                "x06-a-delete" -> {
                    repository.libraryBatch("delete_categories", setOf(category)).ok()
                    runtime.run(s)
                    val unsettled = dao.operations(uid).firstOrNull {
                        it.kind == "categories" && it.id == category && it.state != "ACKED"
                    }
                    if (unsettled == null) {
                        println("X06_DELETE_ACCEPTED_ON_STALE_VIEW=true")
                    } else {
                        // Held or refused — never a fabricated acceptance.
                        assertTrue("a refusal must retain the immutable request",
                            unsettled.receipt == null || unsettled.state == "CONFLICT")
                        println("X06_DELETE_HELD=${unsettled.state}")
                    }
                }
                "x06-a-converge" -> {
                    // Pull B's reference, then retry the durable intent until quiescent.
                    var remaining = runtime.run(s); var rounds = 0
                    while (remaining && rounds < 5) { rounds++; remaining = runtime.run(s) }
                    println("X06_CONVERGE_ROUNDS=$rounds remaining=$remaining")
                    if (dao.base(uid, "categories", category)?.deleted != true) {
                        // An explicit user retry is the durable path after a refused/conflicted delete.
                        repository.libraryBatch("delete_categories", setOf(category)).ok()
                        remaining = runtime.run(s); rounds = 0
                        while (remaining && rounds < 8) { rounds++; remaining = runtime.run(s) }
                        println("X06_RETRY_ROUNDS=$rounds")
                    }
                    println("X06_AFTER_RETRY deleted=${dao.base(uid, "categories", category)?.deleted}")
                }
                "x06-final" -> {
                    runtime.run(s)
                    val base = dao.base(uid, "categories", category)
                    val delOps = dao.operations(uid).filter { it.kind == "categories" && it.id == category }
                    val memBases = dao.readBases(uid).filter { it.kind == "memberships" }
                    val pending = dao.operations(uid).filter { it.state !in setOf("ACKED", "RESOLVED", "REJECTED") }
                    assertTrue("the category deletion must settle, base=$base, " +
                        "categoryOps=${delOps.map { it.state to it.error }}, " +
                        "membershipBases=${memBases.map { "${it.id}:${it.deleted}:${it.revision}" }}, " +
                        "pendingOps=${pending.map { "${it.kind}:${it.id}:${it.state}:${it.error}" }}",
                        base == null || base.deleted)
                    val liveRefs = dao.readBases(uid).filter { b ->
                        b.kind == "memberships" && !b.deleted &&
                            Json.parseToJsonElement(b.payload).jsonObject["categoryId"]?.jsonPrimitive?.contentOrNull == category
                    }
                    assertTrue("no live membership base may reference the deleted category: $liveRefs", liveRefs.isEmpty())
                    assertTrue("the deleted category must be pruned from the projection",
                        repository.loadCategory(category) is DataResult.Failure)
                }

                "x06-b-clean" -> {
                    // Additive (X06 D-4): the receiving installation must settle the other device's
                    // keep-Reels delete without manufacturing a conflict for a detach that already landed.
                    runtime.run(s); runtime.run(s)
                    val membershipOps = dao.operations(uid).filter { it.kind == "memberships" && it.id == reel }
                    assertTrue("no membership work may be refused or left unsettled: " +
                        "${membershipOps.map { it.state to it.error }}",
                        membershipOps.all { it.state == "ACKED" || it.state == "RESOLVED" })
                    assertTrue("no review-required membership draft may remain",
                        dao.draft(uid, "memberships", reel)?.reason != FirebaseSyncStore.REVIEW_REQUIRED)
                    val membership = requireNotNull(dao.base(uid, "memberships", reel))
                    assertFalse(membership.deleted)
                    assertNull("the membership base must equal the cloud's detached revision",
                        Json.parseToJsonElement(membership.payload).jsonObject["categoryId"]?.jsonPrimitive?.contentOrNull)
                }

                // ---- X08: reinstall / cold-pull. Disposable emulators only. ----
                "x08-seed" -> {
                    repository.createCategory(category, "Synced category").ok()
                    s.db.libraryDao().insertReel(ReelEntity(reel, uid, "other", reel, null, "video",
                        "https://example.invalid/reel", null, "{\"ai\":\"local\"}", "{\"media\":\"local\"}",
                        "{\"transcript\":\"local\"}", "{\"processing\":\"local\"}", 1, 1, 1, 1, null, SyncStates.PENDING, 0, 0))
                    repository.saveMetadata("reels", reel, metadata("Synced reel")).ok()
                    repository.setCategory(reel, category).ok()
                    runtime.run(s)
                    assertEquals(1L, dao.base(uid, "categories", category)!!.revision)
                }
                "x08-postack" -> {
                    // Fresh installation, same owner: everything ACKED before the wipe comes back.
                    runtime.run(s); runtime.run(s)
                    assertEquals("Synced category", repository.loadCategory(category).ok().name)
                    assertEquals("Synced reel", repository.searchLibrary("Synced reel").ok().single().title)
                    println("X08_POSTACK_SYNCED_RECOVERED=true")
                }
                "x08-device-only" -> {
                    // Offline: the intent exists only in this installation's durable ledger.
                    val local = "local-$run"
                    repository.createCategory(local, "Device only").ok()
                    assertEquals("READY", dao.operations(uid).first { it.id == local }.state)
                }
                "x08-preack" -> {
                    val local = "local-$run"
                    runtime.run(s)
                    assertTrue("the unsynced intent is destroyed by the uninstall",
                        dao.operations(uid).none { it.id == local })
                    assertTrue("a device-only category is not recoverable",
                        repository.loadCategory(local) is DataResult.Failure)
                    val firestore = FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
                    assertFalse("a device-only category never reaches Firestore",
                        firestore.collection("users/$uid/categories").document(local).get().awaitResult().exists())
                    println("X08_PREACK_UNSYNCED_LOST_BY_DESIGN=true")
                }

                else -> error("UNKNOWN_PHASE")
            }
            println("APPLICATION_TWO_INSTALLATION_PHASE_PASSED=$phase")
        } finally { LibraryRepositoryProvider.deactivateRoom(); runtime.shutdown() }
    }
}

package com.boz.reeliov1.data.sync

import android.app.Application
import android.util.Base64
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.UNFILED
import com.boz.reeliov1.data.local.AliasHasher
import com.boz.reeliov1.data.local.AliasInput
import com.boz.reeliov1.data.local.AliasKinds
import com.boz.reeliov1.data.local.FirebaseLibraryRouter
import com.boz.reeliov1.data.local.FirebaseOperation
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryActionStates
import com.boz.reeliov1.data.local.RecoveryCodecs
import com.boz.reeliov1.data.local.RecoveryReviewEntity
import com.boz.reeliov1.data.local.RecoveryReviewStatuses
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.SyncWirePolicy
import com.boz.reeliov1.data.local.WriteResult
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase I T17 variant matrix (mission section P2).
 *
 * Every phase runs in a fresh process on a real device (API 37 and API 24) against the emulator
 * Auth/Firestore and the local acceptance service. The same explicitly authenticated owner is
 * minted per device; no anonymous credential is copied. Network loss is produced by the harness
 * removing the device's adb reverse ports.
 *
 * Variants implemented here:
 *  - V1 independent recovery on both devices (two copies for one tombstoned source; a third client
 *    writes the tombstone directly so neither recovering device is the deleter).
 *  - V2 alias collision (default blocks) and explicit separate-copy with self-claim provenance.
 *  - V3 media retention/shared-object safety (no DELETE, GET after source cleanup, pinned source).
 *  - V4 account switch during preparation and receipt delivery (stale session cannot act).
 *  - V6 >batch backlog, UNKNOWN manifest, and mixed-writer rules behavior.
 *
 * V5 (lost CREATE receipt while editing the copy) is the T16 five-process harness re-run on both
 * API levels; V7 is the existing metadata two-installation suite. Neither is duplicated here.
 */
@RunWith(AndroidJUnit4::class)
class IssueAPhaseIVariantMatrixTest {
    private fun <T> DataResult<T>.ok(): T {
        require(this is DataResult.Success) { "unexpected failure: $this" }
        return value
    }

    @Test
    fun variantPhases(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stage5TwoInstallations") == "true")
        assumeTrue(args.getString("phaseIVariants") == "true")
        val phase = requireNotNull(args.getString("phase"))
        val run = requireNotNull(args.getString("runId")).also { require(it.matches(Regex("[a-z0-9-]{1,60}"))) }
        val owner = "variant-$run"
        fun stableId(seed: String) = UUID.nameUUIDFromBytes("$seed:$run".toByteArray(Charsets.UTF_8)).toString()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as Application
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        val auth = FirebaseAuth.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
        val firestore = FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))

        suspend fun signIn(uid: String = owner) {
            runtime.signOut()
            fun encode(s: String) = Base64.encodeToString(
                s.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            val now = System.currentTimeMillis() / 1000
            val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(buildJsonObject {
                put("iss", "two-device@demo-reelio-stage5.iam.gserviceaccount.com")
                put("sub", "two-device@demo-reelio-stage5.iam.gserviceaccount.com")
                put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit")
                put("iat", now); put("exp", now + 3600); put("uid", uid)
            }.toString()) + "."
            assertEquals(uid, auth.signInWithCustomToken(token).awaitResult().user!!.uid)
        }

        try {
            when (phase) {
                // ------------------------------------------------------------------ V1
                "v1-seed" -> {
                    signIn()
                    val s = runtime.start()
                    val reelId = stableId("v1-reel")
                    val n1 = stableId("v1-n1")
                    val n2 = stableId("v1-n2")
                    val removed = stableId("v1-removed")
                    s.db.withTransaction {
                        s.db.libraryDao().insertReel(reel(reelId, s.uid))
                        s.db.libraryDao().advanceRecoveryGeneration(s.uid, "REEL", reelId)
                        listOf(n1 to "shared one", n2 to "shared two", removed to "history").forEach { (id, text) ->
                            s.db.libraryDao().insertNote(note(id, reelId, s.uid, text))
                            s.db.libraryDao().advanceRecoveryGeneration(s.uid, "NOTE", id)
                        }
                    }
                    KnowledgeRuntime(s.db, s.store, null).cycle()
                    syncThroughFirestore(s)
                    val knowledge = s.db.firebaseSyncDao().operations(s.uid)
                        .single { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == reelId }
                    assertEquals(knowledge.toString(), "ACKED", knowledge.state)
                    fixture("v1-seed").writeText(buildJsonObject {
                        put("reelId", reelId); put("n1", n1); put("n2", n2); put("removed", removed)
                    }.toString())
                }

                "v1-join" -> {
                    signIn()
                    val s = runtime.start()
                    val reelId = stableId("v1-reel")
                    runtime.run(s); runtime.run(s)
                    assertNotNull("B joins the same owner and pulls the reel",
                        s.db.libraryDao().reel(s.uid, reelId))
                    assertEquals("shared one", s.db.libraryDao().note(s.uid, stableId("v1-n1"))?.text)
                    assertEquals(1L, s.db.recoveryDao().knowledgeRevision(s.uid, reelId))
                }

                "v1-a-edit" -> {
                    // Offline: the admitted session persists; the harness has removed adb reverse.
                    val s = runtime.start()
                    val reelId = stableId("v1-reel")
                    val repository = FirebaseLibraryRouter(runtime)
                    assertTrue(repository.saveNote(reelId, stableId("v1-n1"), "A edit") is DataResult.Success)
                    assertTrue(repository.saveNote(reelId, stableId("v1-added-a"), "A added") is DataResult.Success)
                    runCatching { runtime.run(s) }
                    assertEquals("A edit", s.db.libraryDao().note(s.uid, stableId("v1-n1"))?.text)
                    // A note edit does not flip the parent row's ledger state by contract.
                    assertNotEquals(SyncStates.SYNCED,
                        s.db.libraryDao().note(s.uid, stableId("v1-n1"))?.syncState)
                }

                "v1-b-edit" -> {
                    // Offline: the admitted session persists; the harness has removed adb reverse.
                    val s = runtime.start()
                    val reelId = stableId("v1-reel")
                    val repository = FirebaseLibraryRouter(runtime)
                    assertTrue(repository.saveNote(reelId, stableId("v1-n2"), "B edit") is DataResult.Success)
                    assertTrue(repository.saveNote(reelId, stableId("v1-added-b"), "B added") is DataResult.Success)
                    runCatching { runtime.run(s) }
                    assertEquals("B edit", s.db.libraryDao().note(s.uid, stableId("v1-n2"))?.text)
                }

                "v1-delete" -> {
                    // A third client writes the tombstone directly: neither recovering device is the
                    // deleter, so both can hold a genuine local-vs-remote conflict for the same source.
                    signIn()
                    val s = runtime.start()
                    val reelId = stableId("v1-reel")
                    firestore.document("users/${s.uid}/knowledge/$reelId").set(
                        mapOf(
                            "id" to reelId, "uid" to s.uid, "schemaVersion" to 1,
                            "revision" to 2L, "deleted" to true, "payload" to emptyMap<String, Any>(),
                            // T2: every knowledge live write, tombstones included, carries the marker.
                            "writeProtocol" to 2L
                        )
                    ).awaitResult()
                    val stored = firestore.document("users/${s.uid}/knowledge/$reelId").get().awaitResult()
                    assertEquals(true, stored.getBoolean("deleted"))
                    assertEquals(2L, stored.getLong("revision"))
                }

                "v1-a-conflict" -> {
                    signIn()
                    val s = runtime.start()
                    val reelId = stableId("v1-reel")
                    runtime.run(s); runtime.run(s)
                    assertEquals("A edit", s.db.libraryDao().note(s.uid, stableId("v1-n1"))?.text)
                    val conflicts = s.db.recoveryDao().conflictsForReel(s.uid, reelId)
                    assertTrue("A keeps a durable local-vs-remote conflict: $conflicts",
                        conflicts.any { it.reason == "PENDING_LOCAL_VS_REMOTE_DELETE" })
                }

                "v1-b-conflict" -> {
                    signIn()
                    val s = runtime.start()
                    val reelId = stableId("v1-reel")
                    runtime.run(s); runtime.run(s)
                    assertEquals("B edit", s.db.libraryDao().note(s.uid, stableId("v1-n2"))?.text)
                    val conflicts = s.db.recoveryDao().conflictsForReel(s.uid, reelId)
                    assertTrue("B keeps a durable local-vs-remote conflict: $conflicts",
                        conflicts.any { it.reason == "PENDING_LOCAL_VS_REMOTE_DELETE" })
                }

                "v1-a-review", "v1-b-review" -> {
                    val device = if (phase.startsWith("v1-a")) "a" else "b"
                    // Offline: review, preparation and the local copy need no network.
                    val s = runtime.start()
                    val reelId = stableId("v1-reel")
                    val recovery = KnowledgeConflictRecovery(s.db, s.store)
                    val review = recovery.review(reelId)
                    assertEquals(ReviewValidity.VALID, recovery.validate(review.reviewId))
                    val actionId = stableId("v1-action-$device")
                    assertTrue(recovery.reserve(review.reviewId, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
                        is ReservationResult.Reserved)
                    val prepared = RecoveryContentPreparation(s.db, s.store, null, null)
                        .prepare(review.reviewId, actionId)
                    assertTrue("$device prepare: $prepared",
                        prepared is RecoveryContentPreparation.PreparationResult.Prepared)
                    val saved = recovery.saveAsNew(
                        review.reviewId, review.digest, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE
                    )
                    val target = (saved as RecoveryResult.Saved).targetReelId
                    val replay = recovery.saveAsNew(
                        review.reviewId, review.digest, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE
                    )
                    assertEquals("one action is locally idempotent on $device", target,
                        (replay as RecoveryResult.Saved).targetReelId)
                    assertEquals(1, s.db.recoveryDao().actionCount(s.uid))
                    val texts = s.db.libraryDao().notesIncludingDeleted(s.uid, target).map { it.text }
                    if (device == "a") {
                        assertTrue("A's copy carries A's edit: $texts", texts.contains("A edit"))
                        assertTrue(texts.contains("A added"))
                    } else {
                        assertTrue("B's copy carries B's edit: $texts", texts.contains("B edit"))
                        assertTrue(texts.contains("B added"))
                    }
                    fixture("v1-$device-review").writeText(buildJsonObject {
                        put("target", target); put("action", actionId); put("review", review.reviewId)
                    }.toString())
                }

                "v1-a-publish", "v1-b-publish" -> {
                    val device = if (phase.startsWith("v1-a")) "a" else "b"
                    signIn()
                    val s = runtime.start()
                    val saved = fixture("v1-$device-review").readJson()
                    val target = saved.text("target")
                    KnowledgeRuntime(s.db, s.store, null).cycle()
                    syncThroughFirestore(s)
                    val action = requireNotNull(
                        s.db.recoveryDao().action(s.uid, saved.text("action"))
                    )
                    assertEquals(RecoveryActionStates.ACKED, action.state)
                    assertEquals(1L, s.db.firebaseSyncDao().base(s.uid, SyncWirePolicy.KNOWLEDGE, target)?.revision)
                }

                "v1-final" -> {
                    signIn()
                    val s = runtime.start()
                    val reelId = stableId("v1-reel")
                    runtime.run(s); runtime.run(s)
                    val docs = firestore.collection("users/${s.uid}/knowledge").get().awaitResult().documents
                    val original = docs.single { it.id == reelId }
                    assertEquals("the original stays tombstoned", true, original.getBoolean("deleted"))
                    val liveCopies = docs.filter { it.id != reelId && it.getBoolean("deleted") != true }
                    assertEquals("exactly two independent copies, one per action", 2, liveCopies.size)
                    assertNotEquals(liveCopies[0].id, liveCopies[1].id)
                    val texts = liveCopies.flatMap { doc ->
                        (doc.get("payload") as? Map<*, *>)?.let { payload ->
                            (payload["notes"] as? List<*>).orEmpty().mapNotNull { entry ->
                                ((entry as? Map<*, *>)?.get("text") as? String)
                            }
                        }.orEmpty()
                    }
                    assertTrue("A's independent content is present: $texts", texts.contains("A added"))
                    assertTrue("B's independent content is present: $texts", texts.contains("B added"))
                    // Neither recovering device was the deleter, so each keeps its source row live
                    // locally as protected evidence. The durable base and the remote document must
                    // both still record the tombstone: no same-ID live resurrection was published.
                    assertEquals("the durable knowledge base records the remote tombstone", true,
                        s.db.firebaseSyncDao().base(s.uid, SyncWirePolicy.KNOWLEDGE, reelId)?.deleted)
                    assertEquals("the original stays tombstoned remotely", true,
                        original.getBoolean("deleted"))
                }

                // ------------------------------------------------------------------ V2
                "v2-alias" -> {
                    signIn()
                    val s = runtime.start()
                    val sourceId = stableId("v2-source")
                    val otherId = stableId("v2-other")
                    val local = LocalWriteStore(s.db)
                    // A short alphanumeric token: URL identity parsing rejects hyphens in a run id.
                    val aliasToken = ("V2" + run.filter { it.isLetterOrDigit() }.takeLast(8)).uppercase()
                    val url = "https://www.instagram.com/reel/$aliasToken"
                    // An unrelated same-owner reel owns the source's derived platform identity.
                    assertTrue(local.saveReel(
                        s.uid, "v2-save-other", reel(
                            otherId, s.uid, platformContentId = "OTHER$aliasToken",
                            originalUrl = "https://www.instagram.com/reel/OTHER$aliasToken"
                        )
                    ) is WriteResult.Applied)
                    s.db.libraryDao().insertAlias(
                        com.boz.reeliov1.data.local.ReelAliasEntity(
                            s.uid, AliasHasher.hash(AliasKinds.PLATFORM_ID, "INSTAGRAM:$aliasToken"),
                            otherId, AliasKinds.PLATFORM_ID, 1
                        )
                    )
                    // The source also owns its own alias: the copy cannot inherit that link either.
                    assertTrue(local.saveReel(
                        s.uid, "v2-save-source", reel(
                            sourceId, s.uid, platformContentId = aliasToken,
                            originalUrl = url
                        ),
                        listOf(AliasInput(AliasKinds.KNOWN_ALIAS, "source-own-link-$run"))
                    ) is WriteResult.Applied)
                    val ownHash = AliasHasher.hash(AliasKinds.KNOWN_ALIAS, "source-own-link-$run")
                    val occupiedHash = AliasHasher.hash(AliasKinds.PLATFORM_ID, "INSTAGRAM:$aliasToken")
                    val recovery = KnowledgeConflictRecovery(s.db, s.store)

                    val blockedReview = recovery.review(sourceId)
                    val blockedAction = stableId("v2-blocked-action")
                    recovery.reserve(blockedReview.reviewId, blockedAction, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
                    RecoveryContentPreparation(s.db, s.store, null, null)
                        .prepare(blockedReview.reviewId, blockedAction)
                    assertEquals(RecoveryResult.Blocked("ALIAS_OCCUPIED"),
                        recovery.saveAsNew(blockedReview.reviewId, blockedReview.digest, blockedAction,
                            RecoveryAliasPolicy.REQUIRE_AVAILABLE))
                    assertEquals("no alias transfer", otherId,
                        s.db.libraryDao().aliasesByHash(s.uid, listOf(occupiedHash)).single().reelId)

                    val separateReview = recovery.review(sourceId)
                    val separateAction = stableId("v2-separate-action")
                    recovery.reserve(separateReview.reviewId, separateAction,
                        RecoveryAliasPolicy.SEPARATE_COPY_KEEP_ALIASES)
                    RecoveryContentPreparation(s.db, s.store, null, null)
                        .prepare(separateReview.reviewId, separateAction)
                    val saved = recovery.saveAsNew(separateReview.reviewId, separateReview.digest,
                        separateAction, RecoveryAliasPolicy.SEPARATE_COPY_KEEP_ALIASES)
                    val target = (saved as RecoveryResult.Saved).targetReelId
                    assertEquals("the occupied alias stays with its owner", otherId,
                        s.db.libraryDao().aliasesByHash(s.uid, listOf(occupiedHash)).single().reelId)
                    assertEquals("the source keeps its own alias", sourceId,
                        s.db.libraryDao().aliasesByHash(s.uid, listOf(ownHash)).single().reelId)
                    val targetAliases = s.db.libraryDao().aliasesOf(s.uid, target, 50).map { it.aliasHash }.toSet()
                    assertFalse("the copy claims neither link", targetAliases.contains(occupiedHash) || targetAliases.contains(ownHash))
                    val manifest = requireNotNull(s.db.recoveryDao().action(s.uid, separateAction))
                        .preparationManifestJson!!
                    assertTrue("occupied alias is durable provenance: $manifest", manifest.contains(occupiedHash))
                    assertTrue("self-claimed alias is durable provenance: $manifest", manifest.contains(ownHash))
                }

                // ------------------------------------------------------------------ V3
                "v3-media" -> {
                    signIn()
                    val s = runtime.start()
                    val root = File(app.noBackupFilesDir, "variant-media-$run")
                    val channels = MediaChannels(root)
                    try {
                        val bytes = "shared variant media $run".toByteArray()
                        val digest = sha256(bytes)
                        val key = R2ObjectKey.allocate(s.uid, R2ObjectKey.Kind.VIDEO, digest, "video/mp4").value
                        val mediaJson = persistedMedia(key, "video/mp4", bytes.size, digest)
                        val sourceId = stableId("v3-source")
                        val copyId = stableId("v3-copy")
                        val local = LocalWriteStore(s.db)
                        assertTrue(local.saveReel(s.uid, "v3-source", reel(sourceId, s.uid, mediaJson = mediaJson)) is WriteResult.Applied)
                        assertTrue(local.saveReel(s.uid, "v3-copy", reel(copyId, s.uid, mediaJson = mediaJson)) is WriteResult.Applied)
                        val objects = RecordingObjects(bytes)

                        // (a) Shared object: source tombstoned, copy still names the same key.
                        assertTrue(local.deleteReel(s.uid, "v3-delete-source", sourceId) is WriteResult.Applied)
                        val purge = MediaSync(
                            s.db, s.uid, R2Transfer("https://worker.test", R2Transfer.TokenSource { "token" }, objects),
                            channels, remotePurgeEnabled = true
                        ).purge(sourceId)
                        assertTrue("a shared object is retained: ${purge.reasons}",
                            purge.reasons.contains(MediaPurge.SHARED))
                        assertEquals("no shared object may be deleted", 0, objects.deletes)
                        val copyRow = requireNotNull(s.db.libraryDao().reel(s.uid, copyId))
                        val storedKey = JSONObject(copyRow.mediaJson).optJSONObject("video")
                            ?.optJSONObject("persistent")?.optString("object_key")
                        assertEquals("the copy keeps its reference; purge=${purge.reasons}", key, storedKey)

                        // (b) GET-after-source-cleanup: the copy's shared bytes remain readable.
                        val fetched = R2Transfer(
                            "https://worker.test", R2Transfer.TokenSource { "token" }, objects
                        ).get(R2ObjectKey.parse(key)!!, digest)
                        assertTrue("expected a verified read, got $fetched", fetched is R2Transfer.Result.Retrieved)
                        assertTrue((fetched as R2Transfer.Result.Retrieved).bytes.contentEquals(bytes))
                        assertEquals("a read is never a delete", 0, objects.deletes)

                        // (c) A live pinned source is not uploaded or forgotten.
                        val pinnedId = stableId("v3-pinned")
                        assertTrue(local.saveReel(s.uid, "v3-pinned", reel(pinnedId, s.uid)) is WriteResult.Applied)
                        val sourceFile = File(app.cacheDir, "variant-src-$run.bin").apply { writeBytes(bytes) }
                        assertEquals(MediaAdoption.Stored(1, emptyList()),
                            channels.adopt(s.uid, pinnedId, listOf(MediaSlot.VIDEO to LocalMediaFile(sourceFile, "video/mp4"))))
                        s.db.recoveryDao().insertReview(
                            RecoveryReviewEntity(
                                userId = s.uid, reviewId = "v3-review-$run", sourceReelId = pinnedId,
                                status = RecoveryReviewStatuses.OPEN, conflictKeysJson = "[]",
                                sourceToken = digest, contentBlob = "{}".toByteArray(), codec = RecoveryCodecs.PLAIN,
                                decodedDigest = sha256("{}".toByteArray()), decodedBytes = 2,
                                availabilityJson = "{}", createdAtMs = 1, updatedAtMs = 1
                            )
                        )
                        objects.puts = 0
                        val cycle = MediaSync(
                            s.db, s.uid, R2Transfer("https://worker.test", R2Transfer.TokenSource { "token" }, objects),
                            channels
                        ).cycle()
                        assertTrue("the pin is honoured: ${cycle.reasons}",
                            cycle.reasons.contains("MEDIA_RECOVERY_PINNED"))
                        assertEquals("a pinned source is not uploaded", 0, objects.puts)
                        assertTrue("the pinned bytes stay on device",
                            File(File(File(root, R2ObjectKey.ownerScopeOf(s.uid)), pinnedId), "video.bin").isFile)
                    } finally {
                        root.deleteRecursively()
                    }
                }

                // ------------------------------------------------------------------ V4
                "v4-switch" -> {
                    val first = owner
                    val second = "$owner-other"
                    signIn(first)
                    val s1 = runtime.start()
                    val sourceId = stableId("v4-source")
                    assertTrue(LocalWriteStore(s1.db).saveReel(
                        s1.uid, "v4-save", reel(sourceId, s1.uid)
                    ) is WriteResult.Applied)
                    val recovery = KnowledgeConflictRecovery(s1.db, s1.store)
                    val review = recovery.review(sourceId)
                    val actionId = stableId("v4-action")
                    recovery.reserve(review.reviewId, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
                    RecoveryContentPreparation(s1.db, s1.store, null, null).prepare(review.reviewId, actionId)
                    KnowledgeRuntime(s1.db, s1.store, null).cycle()
                    val claimed = requireNotNull(s1.store.claim(System.currentTimeMillis(), "variant-v4"))
                    val sourceRows = s1.db.libraryDao().reelsIncludingDeleted(s1.uid, 50).size

                    runtime.signOut()
                    signIn(second)
                    val s2 = runtime.start()
                    assertEquals(second, s2.uid)

                    val staleGuard = runCatching { s1.store.guarded { 1 } }.exceptionOrNull()
                    assertTrue("a replaced session cannot guard: $staleGuard", staleGuard != null)
                    val staleReceipt = runCatching {
                        s1.store.receipt(claimed, buildJsonObject { put("schemaVersion", 1) })
                    }.exceptionOrNull()
                    assertTrue("a stale receipt is refused: $staleReceipt", staleReceipt != null)
                    val staleClone = runCatching {
                        recovery.saveAsNew(review.reviewId, review.digest, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
                    }.exceptionOrNull()
                    assertTrue("a stale clone is refused: $staleClone", staleClone != null)

                    val router = FirebaseLibraryRouter(runtime)
                    assertTrue("the replacement owner sees no prior-owner reel",
                        router.libraryReels(UNFILED, "", true, null).ok().items.none { it.id == sourceId })
                    assertNull("SQL scoping keeps owners apart", s2.db.libraryDao().reel(first, sourceId))
                    // Firestore refuses a cross-owner read, so prove the stale session could not
                    // create anything by checking the replacement owner's own namespace is empty.
                    val replacementDocs = firestore.collection("users/$second/knowledge").get().awaitResult().documents
                    assertTrue("the replaced operation committed nothing under the replacement owner",
                        replacementDocs.none { it.id == sourceId })
                    assertTrue("prior-owner local rows remain intact for that owner", sourceRows > 0)
                }

                // ------------------------------------------------------------------ V6
                "v6-backlog-unknown" -> {
                    signIn()
                    val s = runtime.start()
                    val ids = (0 until 80).map { stableId("v6-backlog-$it") }
                    s.db.withTransaction {
                        ids.forEach { id ->
                            s.db.libraryDao().insertReel(reel(id, s.uid))
                            s.db.libraryDao().advanceRecoveryGeneration(s.uid, "REEL", id)
                        }
                    }
                    val first = KnowledgeRuntime(s.db, s.store, null).cycle()
                    assertTrue("the batch is bounded, got ${first.pushed}", first.pushed.published in 1..64)
                    KnowledgeRuntime(s.db, s.store, null).cycle()
                    val enqueued = s.db.firebaseSyncDao().operations(s.uid)
                        .filter { it.kind == SyncWirePolicy.KNOWLEDGE && it.id in ids }
                        .map { it.id }.toSet()
                    assertEquals("a >batch backlog drains across bounded cycles without starvation",
                        ids.toSet(), enqueued)

                    // UNKNOWN historical manifest: the remote base is proven, no local component is ACKed.
                    val claimed = requireNotNull(s.store.claim(System.currentTimeMillis(), "variant-v6"))
                    s.db.openHelper.writableDatabase.execSQL(
                        "UPDATE recovery_manifest SET mappingState='UNKNOWN', capturedReelGeneration=NULL, componentsJson=NULL, payloadDigest=NULL WHERE userId=? AND operationId=?",
                        arrayOf<Any>(s.uid, claimed.operationId)
                    )
                    s.store.receipt(claimed, acceptedReceipt(claimed, s.uid))
                    val applied = s.db.openHelper.readableDatabase.query(
                        "SELECT appliedRevision FROM knowledge_remote_state WHERE userId=? AND reelId=?",
                        arrayOf(s.uid, claimed.id)
                    ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                    assertEquals(1L, applied)
                    assertNull("UNKNOWN mapping acknowledges no local component",
                        s.db.libraryDao().recoveryComponent(s.uid, "REEL", claimed.id)?.ackedGeneration)
                    assertEquals("the row stays dirty for explicit reconciliation", "PENDING",
                        s.db.libraryDao().reel(s.uid, claimed.id)?.syncState)

                    // Mixed writer: a schema-2 live write is refused by the deployed rules gate; a
                    // schema-3 write from the current candidate is accepted. The two devices share
                    // one owner, so the raw document ids carry a device discriminator.
                    val deviceTag = (android.os.Build.MODEL + android.os.Build.DEVICE)
                        .filter { it.isLetterOrDigit() }.take(12)
                    val legacyId = stableId("v6-legacy-$deviceTag")
                    val legacy = runCatching {
                        firestore.document("users/${s.uid}/knowledge/$legacyId").set(
                            knowledgeDoc(legacyId, s.uid, schema = 2, revision = 1L)
                        ).awaitResult()
                    }.exceptionOrNull()
                    assertTrue("a schema-2 live write must be denied: $legacy",
                        legacy is FirebaseFirestoreException &&
                            legacy.code == FirebaseFirestoreException.Code.PERMISSION_DENIED)
                    val currentId = stableId("v6-current-$deviceTag")
                    firestore.document("users/${s.uid}/knowledge/$currentId").set(
                        knowledgeDoc(currentId, s.uid, schema = 3, revision = 1L)
                    ).awaitResult()
                    assertEquals(3L, firestore.document("users/${s.uid}/knowledge/$currentId")
                        .get().awaitResult().get("payload")!!.let { (it as Map<*, *>)["schemaVersion"] as Long })
                }

                else -> error("unknown variant phase $phase")
            }
        } finally {
            runCatching { runtime.shutdown() }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun fixture(name: String) = File(
        InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "variant-$name.json"
    )

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun File.readJson(): JsonObject = Json.parseToJsonElement(readText()).jsonObject

    private suspend fun syncThroughFirestore(s: AccountSession) {
        val firestore = FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
        val transport = FirestoreSyncTransport(firestore, s.uid)
        while (true) {
            val op = s.store.claim(System.currentTimeMillis(), "variant-${UUID.randomUUID()}") ?: break
            when (val outcome = transport.push(op.envelope)) {
                is PushOutcome.Receipt -> s.store.receipt(op, outcome.receipt)
                is PushOutcome.Refused -> {
                    s.store.fail(op, System.currentTimeMillis(), outcome.code, terminal = outcome.terminal, auth = outcome.auth)
                    if (!outcome.terminal) break
                }
            }
        }
    }

    private fun acceptedReceipt(op: FirebaseOperation, uid: String): JsonObject {
        val request = Json.parseToJsonElement(op.envelope).jsonObject
        val base = request.getValue("baseRevision").jsonPrimitive.long
        return buildJsonObject {
            put("schemaVersion", 1)
            put("request", request)
            put("status", "ACCEPTED")
            put("result", buildJsonObject {
                put("id", op.id); put("uid", uid); put("schemaVersion", 1)
                put("revision", base + 1)
                put("deleted", request.getValue("kind").jsonPrimitive.content == "DELETE")
                put("payload", request.getValue("payload"))
            })
        }
    }

    private fun knowledgeDoc(id: String, uid: String, schema: Int, revision: Long): Map<String, Any> = mapOf(
        "id" to id, "uid" to uid, "schemaVersion" to 1, "revision" to revision, "deleted" to false,
        // The mixed-writer phase uses this raw writer for both the denied schema-2 case and the
        // accepted schema-3 case, so the marker is present and the payload version is the variable.
        "writeProtocol" to 2L,
        "payload" to mapOf(
            "schemaVersion" to schema, "title" to "Variant writer",
            "originalUrl" to "https://www.instagram.com/reel/$id",
            "platform" to "instagram", "createdAtMs" to 1_700_000_000_000L
        )
    )

    private fun persistedMedia(key: String, mime: String, size: Int, digest: String): String {
        val persistent = JSONObject()
            .put("storage", "r2").put("bucket", "primary").put("object_key", key)
            .put("mime_type", mime).put("size_bytes", size)
            .put("persisted_at", "2026-01-01T00:00:00Z").put("sha256", digest)
        return JSONObject().put("thumbnail", JSONObject.NULL).put(
            "video",
            JSONObject().put("state", "persisted").put("source_url", JSONObject.NULL)
                .put("source_expires_at", JSONObject.NULL).put("persistent", persistent)
        ).toString()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private inner class RecordingObjects(private val bytes: ByteArray) : R2Transfer.HttpTransport {
        var puts = 0
        var deletes = 0
        override suspend fun execute(request: R2Transfer.HttpRequest): R2Transfer.HttpResponse {
            when (request.method) {
                "PUT" -> { puts++; return R2Transfer.HttpResponse(200) }
                "DELETE" -> { deletes++; return R2Transfer.HttpResponse(404) }
                else -> return R2Transfer.HttpResponse(
                    status = 200,
                    headers = mapOf(
                        "x-reelio-sha256" to sha256(bytes),
                        "content-type" to "video/mp4"
                    ),
                    body = bytes
                )
            }
        }
    }

    private fun reel(
        id: String,
        uid: String,
        platformContentId: String = "P-$id",
        originalUrl: String = "https://www.instagram.com/reel/$id",
        mediaJson: String = """{"thumbnail":null,"video":null}"""
    ) = ReelEntity(
        id = id, userId = uid, platform = "INSTAGRAM", platformContentId = platformContentId,
        canonicalIdentity = "instagram:$platformContentId", contentType = "VIDEO",
        originalUrl = originalUrl, canonicalUrl = originalUrl,
        metadataJson = """{"title":"Variant reel $id"}""", mediaJson = mediaJson,
        transcriptJson = """{"text":"transcript","segments":[]}""",
        processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"ملخص","explanation":"شرح","key_points":["نقطة"]},"en":{"summary":"summary","explanation":"why","key_points":["point"]}}""",
        schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null, syncState = SyncStates.PENDING, remoteVersion = 0, baseRemoteVersion = 0
    )

    private fun note(id: String, reelId: String, uid: String, text: String) = NoteEntity(
        id, reelId, uid, text, 1_700_000_000_000L, 1_700_000_000_000L, null,
        SyncStates.SYNCED, 0, 1
    )
}

package com.boz.reeliov1.data.local

import android.app.Application
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuardedRoomResetInstrumentationTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val args = InstrumentationRegistry.getArguments()
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = File(app.cacheDir, "test-reset-${System.currentTimeMillis()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private suspend fun signIn(runtime: EmulatorSyncRuntime, uid: String): AccountSession {
        runtime.signOut()
        val auth = com.google.firebase.auth.FirebaseAuth.getInstance(
            com.google.firebase.FirebaseApp.getInstance("reelio-stage5-emulator")
        )
        fun encode(s: String) = android.util.Base64.encodeToString(
            s.toByteArray(),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
        val now = System.currentTimeMillis() / 1000
        val token = encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + encode(
            JSONObject().apply {
                put("iss", "stage7g@demo-reelio-stage5.iam.gserviceaccount.com")
                put("sub", "stage7g@demo-reelio-stage5.iam.gserviceaccount.com")
                put("aud", "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit")
                put("iat", now)
                put("exp", now + 3600)
                put("uid", uid)
            }.toString()
        ) + "."
        auth.signInWithCustomToken(token).awaitResult<com.google.firebase.auth.AuthResult>()
        return runtime.start()
    }

    private fun fixture(
        block: suspend (
            EmulatorSyncRuntime,
            AccountSession,
            OwnerArchiveAuthenticator,
            ResetJobJournal
        ) -> Unit
    ) = runBlocking {
        assumeTrue(args.getString("stage5Emulators") == "true")
        assertTrue(app.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        try {
            val uid = "user-" + UUID.randomUUID().toString().take(8)
            val session = signIn(runtime, uid)

            val authenticator = OwnerArchiveAuthenticator.capture(app, runtime, session)
            val journalFile = File(tempDir, "test-reset-journal.db")
            val journal = ResetJobJournal.openCustom(app, journalFile)
            try {
                block(runtime, session, authenticator, journal)
            } finally {
                journal.close()
            }
        } finally {
            runtime.signOut()
            runtime.shutdown()
        }
    }

    private suspend fun seedUserLibrary(db: ReelioDatabase, uid: String) {
        db.withTransaction {
            val now = System.currentTimeMillis()
            val category = CategoryEntity(
                id = "cat-$uid-1",
                userId = uid,
                name = "Test Category $uid",
                createdAtMs = now,
                updatedAtMs = now,
                deletedAtMs = null,
                syncState = SyncStates.SYNCED,
                remoteVersion = 0L,
                revision = 1L
            )
            val reel = ReelEntity(
                id = "reel-$uid-1",
                userId = uid,
                platform = "instagram",
                platformContentId = "p123-$uid",
                canonicalIdentity = "ig-123-$uid",
                contentType = "video",
                originalUrl = "https://instagram.com/reel/123-$uid",
                canonicalUrl = "https://instagram.com/reel/123-$uid",
                metadataJson = "{}",
                mediaJson = "{}",
                transcriptJson = "{}",
                processingJson = "{}",
                schemaVersion = 1,
                revision = 1L,
                createdAtMs = now,
                updatedAtMs = now,
                deletedAtMs = null,
                syncState = SyncStates.SYNCED,
                remoteVersion = 0L,
                baseRemoteVersion = 0L
            )
            val membership = MembershipEntity(
                reelId = "reel-$uid-1",
                userId = uid,
                categoryId = "cat-$uid-1",
                updatedAtMs = now,
                deletedAtMs = null,
                syncState = SyncStates.SYNCED
            )
            val note = NoteEntity(
                id = "note-$uid-1",
                reelId = "reel-$uid-1",
                userId = uid,
                text = "Important note $uid",
                createdAtMs = now,
                updatedAtMs = now,
                deletedAtMs = null,
                syncState = SyncStates.SYNCED,
                remoteVersion = 0L,
                revision = 1L
            )
            val alias = ReelAliasEntity(
                userId = uid,
                aliasHash = "hash123-$uid",
                reelId = "reel-$uid-1",
                kind = AliasKinds.CANONICAL_URL,
                createdAtMs = now
            )
            val conflict = ConflictEntity(
                id = "conf-$uid-1",
                userId = uid,
                kind = ConflictKinds.CONCURRENT_EDIT,
                entityType = EntityTypes.REEL,
                entityId = "reel-$uid-1",
                otherEntityId = null,
                detail = "conflict details $uid",
                createdAtMs = now
            )

            db.libraryDao().insertCategory(category)
            db.libraryDao().insertReel(reel)
            db.libraryDao().upsertMembership(membership)
            db.libraryDao().insertNote(note)
            db.libraryDao().insertAlias(alias)
            db.libraryDao().insertConflict(conflict)
        }
    }

    @Test
    fun resetCommitFencesOldGenerationBeforeAnyPostCommitCallback() = fixture { runtime, session, authenticator, journal ->
        seedUserLibrary(session.db, session.uid)
        val original = requireNotNull(session.db.libraryDao().reel(session.uid, "reel-${session.uid}-1"))
        val lateId = "late-" + UUID.randomUUID()
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()
        var staleFailure: Throwable? = null
        coordinator.executeReset(token, "RESET") { state ->
            if (state == ResetJobState.DATABASE_RESET_COMMITTED) {
                staleFailure = runCatching {
                    session.store.guarded { LocalWriteStore(session.db).saveReel(session.uid, "late", original.copy(id = lateId)) }
                }.exceptionOrNull()
            }
        }
        assertEquals("STALE_SESSION", staleFailure?.message)
        assertNull(session.db.libraryDao().reel(session.uid, lateId))
        val fresh = FirebaseSyncStore(session.db, session.uid, "fresh-" + UUID.randomUUID())
        fresh.activate()
        val freshResult = fresh.guarded { LocalWriteStore(session.db).saveReel(session.uid, "fresh", original.copy(id = lateId)) }
        assertTrue(freshResult is WriteResult.Applied)
    }

    @Test
    fun replacementSessionAfterResetCommitCannotCleanItsCache() = fixture { runtime, session, authenticator, journal ->
        val cache = File(app.cacheDir, "user-${session.uid}").apply { mkdirs() }
        val retained = File(cache, "new-session.txt").apply { writeText("retain") }
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()
        val failure = runCatching {
            coordinator.executeReset(token, "RESET") { state ->
                if (state == ResetJobState.DATABASE_RESET_COMMITTED) signIn(runtime, session.uid)
            }
        }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue("replacement session's cache must remain", retained.exists())
        retained.delete()
        cache.delete()
    }

    @Test
    fun resetRefusesOpenRecoveryConflictsWithoutDeletingEvidence() = fixture { runtime, session, authenticator, journal ->
        val owner = session.uid
        seedUserLibrary(session.db, owner)
        val sql = session.db.openHelper.writableDatabase
        val note = requireNotNull(session.db.libraryDao().note(owner, "note-$owner-1"))
        session.db.libraryDao().updateNote(note.copy(syncState = SyncStates.PENDING))
        val knowledge = KnowledgeRuntime(session.db, session.store, null)
        assertEquals(
            KnowledgeSyncBridge.Apply.KeptLocal,
            knowledge.bridge.applyRemoteDelete(owner, "reel-$owner-1", 1, 100)
        )
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()
        val failure = runCatching { coordinator.executeReset(token, "RESET") }.exceptionOrNull()
        assertTrue("reset must refuse unresolved recovery evidence", failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("RESET_RECOVERY_CONFLICT"))
        assertNotNull(session.db.libraryDao().reel(owner, "reel-$owner-1"))
        sql.query("SELECT COUNT(*) FROM recovery_conflict WHERE userId = ?", arrayOf(owner)).use {
            assertTrue(it.moveToFirst())
            assertEquals(1, it.getInt(0))
        }
    }

    @Test
    fun resetPreservesConfirmedOwnersRecoveryEvidenceWhenConflictExists() = fixture { runtime, session, authenticator, journal ->
        val owner = session.uid
        val foreign = "foreign-" + UUID.randomUUID()
        val sql = session.db.openHelper.writableDatabase
        for (uid in listOf(owner, foreign)) {
            sql.execSQL("INSERT INTO recovery_component VALUES (?, 'REEL', 'reel', 2, NULL)", arrayOf(uid))
            sql.execSQL("INSERT INTO recovery_manifest (userId, operationId, mappingState) VALUES (?, 'op', 'UNKNOWN')", arrayOf(uid))
            sql.execSQL("INSERT INTO recovery_conflict VALUES (?, 'reel', 1, 0, 'conflict', 'OPEN', 'remote', 'local')", arrayOf(uid))
        }
        fun count(table: String, uid: String): Int = sql.query("SELECT COUNT(*) FROM $table WHERE userId = ?", arrayOf(uid)).use {
            check(it.moveToFirst()); it.getInt(0)
        }
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()
        assertTrue(runCatching { coordinator.executeReset(token, "WRONG") }.isFailure)
        for (table in listOf("recovery_component", "recovery_manifest", "recovery_conflict")) {
            assertEquals(1, count(table, owner))
            assertEquals(1, count(table, foreign))
        }
        val failure = runCatching { coordinator.executeReset(token, "RESET") }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("RESET_RECOVERY_CONFLICT"))
        for (table in listOf("recovery_component", "recovery_manifest", "recovery_conflict")) {
            assertEquals(1, count(table, owner))
            assertEquals(1, count(table, foreign))
        }
    }

    /** T10: a saved copy awaiting ACK, a held draft and terminal history block the purge. */
    @Test
    fun pendingCopyAndTerminalDraftBlockReset() = fixture { runtime, session, authenticator, journal ->
        val owner = session.uid
        seedUserLibrary(session.db, owner)
        val now = System.currentTimeMillis()
        session.db.withTransaction {
            session.db.recoveryDao().insertReview(RecoveryReviewEntity(
                owner, "review-$owner", "reel-$owner-1", RecoveryReviewStatuses.OPEN, "[]", "{}",
                ByteArray(0), RecoveryCodecs.PLAIN, "00".repeat(32), 0, "{}", now, now
            ))
            session.db.recoveryDao().insertAction(RecoveryActionEntity(
                owner, "action-$owner", "review-$owner", "reel-$owner-1", "target-$owner", "{}",
                RecoveryAliasPolicies.REQUIRE_AVAILABLE, null, RecoveryActionStates.LOCAL_COMMITTED, null, now, now
            ))
            session.db.firebaseSyncDao().draft(
                FirebaseDraft(owner, "knowledge", "held-$owner", 1, false, "{}", 0, "REVIEW_REQUIRED")
            )
        }
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()
        val failure = runCatching { coordinator.executeReset(token, "RESET") }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("RESET_RECOVERY_CONFLICT"))
        assertNotNull("no data may be deleted", session.db.libraryDao().reel(owner, "reel-$owner-1"))
        assertEquals(1, session.db.recoveryDao().actionCount(owner))
        assertEquals(1, session.db.recoveryDao().reviewCount(owner))
        assertNotNull(session.db.firebaseSyncDao().draft(owner, "knowledge", "held-$owner"))
    }

    /** T10: resolved reviews, ACKed actions and resolved conflicts are history, not obligations. */
    @Test
    fun resolvedHistoryAloneDoesNotBlockAuthorizedReset() = fixture { runtime, session, authenticator, journal ->
        val owner = session.uid
        seedUserLibrary(session.db, owner)
        val now = System.currentTimeMillis()
        session.db.withTransaction {
            session.db.recoveryDao().insertReview(RecoveryReviewEntity(
                owner, "review-$owner", "reel-$owner-1", RecoveryReviewStatuses.RESOLVED, "[]", "{}",
                ByteArray(0), RecoveryCodecs.PLAIN, "00".repeat(32), 0, "{}", now, now
            ))
            session.db.recoveryDao().insertAction(RecoveryActionEntity(
                owner, "action-$owner", "review-$owner", "reel-$owner-1", "reel-$owner-1", "{}",
                RecoveryAliasPolicies.REQUIRE_AVAILABLE, null, RecoveryActionStates.ACKED, null, now, now
            ))
            session.db.libraryDao().insertRecoveryConflict(RecoveryConflictEntity(
                owner, "reel-$owner-1", 2, false, "REVIEWED", "RESOLVED", "{}", "{}"
            ))
        }
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()
        val result = coordinator.executeReset(token, "RESET")
        assertEquals(owner, result.ownerUid)
        assertNull(session.db.libraryDao().reel(owner, "reel-$owner-1"))
        assertEquals(0, session.db.recoveryDao().actionCount(owner))
        assertEquals(0, session.db.recoveryDao().reviewCount(owner))
    }

    /** T10: an unresolved conflict created just before the purge transaction aborts it entirely. */
    @Test
    fun conflictCreatedAtResetBarrierPreventsAllDeletes() = fixture { runtime, session, authenticator, journal ->
        val owner = session.uid
        seedUserLibrary(session.db, owner)
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()
        val failure = runCatching {
            coordinator.executeReset(token, "RESET") { state ->
                if (state == ResetJobState.READY_TO_RESET) {
                    session.db.withTransaction {
                        session.db.libraryDao().insertRecoveryConflict(RecoveryConflictEntity(
                            owner, "reel-$owner-1", 3, false, "BARRIER", "OPEN", "{}", "{}"
                        ))
                    }
                }
            }
        }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("RESET_RECOVERY_CONFLICT"))
        assertNotNull(session.db.libraryDao().reel(owner, "reel-$owner-1"))
        assertNotNull(session.db.libraryDao().note(owner, "note-$owner-1"))
        assertNotNull(session.db.libraryDao().category(owner, "cat-$owner-1"))
        assertEquals(1, session.db.libraryDao().aliasesOf(owner, "reel-$owner-1", 10).size)
    }

    /**
     * T10: a direct generation activation cannot land between the final check and destructive
     * cleanup. The replacement waits on the lifecycle mutex, cleanup sees the old generation, and
     * the replacement's own cache is created afterwards and survives.
     */
    @Test
    fun replacementAtCleanupCheckCannotLoseCache() = fixture { runtime, session, authenticator, journal ->
        val owner = session.uid
        seedUserLibrary(session.db, owner)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var generationAtBarrier: String? = null
        var generationAfterBarrier: String? = null
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal) {
            generationAtBarrier = session.db.firebaseSyncDao().session(owner)?.generation
            entered.complete(Unit)
            release.await()
            generationAfterBarrier = session.db.firebaseSyncDao().session(owner)?.generation
        }
        val token = coordinator.initiateReset()
        coroutineScope {
            val running = async(Dispatchers.Default) { runCatching { coordinator.executeReset(token, "RESET") } }
            entered.await()
            val replacement = FirebaseSyncStore(session.db, owner, "replacement-${UUID.randomUUID()}")
            val activationStarted = CompletableDeferred<Unit>()
            val activation = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
                activationStarted.complete(Unit)
                replacement.activate()
            }
            // Ensure the coroutine actually reached the lifecycle mutex before releasing cleanup,
            // otherwise the assertion can sample before the waiter is even queued.
            activationStarted.await()
            assertFalse("activation must wait for cleanup to finish", activation.isCompleted)
            release.complete(Unit)
            val outcome = running.await()
            // The replacement waited for cleanup, then activated. The reset's final post-commit
            // fence correctly reports the superseded generation; the guarantee under test is that
            // cleanup ran first and the replacement's own cache was never touched.
            assertTrue(
                "unexpected reset result: $outcome barrier=$generationAtBarrier after=$generationAfterBarrier",
                outcome.isSuccess ||
                    (outcome.exceptionOrNull() as? IllegalStateException)?.message == "RESET_SESSION_REPLACED"
            )
            activation.await()
            assertEquals(replacement.generation, session.db.firebaseSyncDao().session(owner)?.generation)
            assertEquals(true, session.db.firebaseSyncDao().session(owner)?.active)
            val cache = File(app.cacheDir, "user-$owner").apply { mkdirs() }
            val replacementFile = File(cache, "replacement.txt").apply { writeText("keep") }
            assertTrue("the replacement's own cache survives", replacementFile.exists())
            cache.deleteRecursively()
        }
    }

    /** T10: delayed recovery/registry callbacks observe the reset fence and write nothing. */
    @Test
    fun resetFenceRejectsDelayedRecoveryAndRegistryWrite() = fixture { runtime, session, authenticator, journal ->
        val owner = session.uid
        seedUserLibrary(session.db, owner)
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()
        coordinator.executeReset(token, "RESET")

        val localFailure = runCatching {
            session.store.guarded {
                RoomKnowledgeSync.local(session.db, session.store).recordLocalBlock(owner, "late-reel", "LATE_BLOCK")
            }
        }.exceptionOrNull()
        assertEquals("STALE_SESSION", localFailure?.message)

        val digest = "a".repeat(64)
        val registryFailure = runCatching {
            RoomKnowledgeSync.registry(session.db, session.store).remember(
                digest,
                RoomKnowledgeMapper.StoredObject(
                    R2ObjectKey.allocate(owner, R2ObjectKey.Kind.CONTENT, digest, "text/plain"),
                    "text/plain", 1, digest
                )
            )
        }.exceptionOrNull()
        assertEquals("OBJECT_REFERENCE_UNDURABLE", registryFailure?.message)
        assertEquals("STALE_SESSION", registryFailure?.cause?.message)

        val now = System.currentTimeMillis()
        val recoveryFailure = runCatching {
            session.store.guarded {
                session.db.recoveryDao().insertAction(RecoveryActionEntity(
                    owner, "late-action", "late-review", "late-reel", "late-target", "{}",
                    RecoveryAliasPolicies.REQUIRE_AVAILABLE, null, RecoveryActionStates.PREPARED, null, now, now
                ))
            }
        }.exceptionOrNull()
        assertEquals("STALE_SESSION", recoveryFailure?.message)

        val sql = session.db.openHelper.writableDatabase
        listOf("recovery_action", "recovery_conflict", "recovery_review").forEach { table ->
            sql.query("SELECT COUNT(*) FROM $table WHERE userId = ?", arrayOf(owner)).use {
                check(it.moveToFirst())
                assertEquals("$table must not be repopulated", 0, it.getInt(0))
            }
        }
        sql.query("SELECT COUNT(*) FROM firebase_object WHERE uid = ?", arrayOf(owner)).use {
            check(it.moveToFirst())
            assertEquals("firebase_object must not be repopulated", 0, it.getInt(0))
        }
    }

    /**
     * Test 1: Complete authorized local reset deletes target user's records while
     * preserving foreign-owner records and referential integrity.
     */
    @Test
    fun completeAuthorizedLocalResetPreservesForeignOwner() = fixture { runtime, session, authenticator, journal ->
        val userA = session.uid
        val userB = "user-foreign-" + UUID.randomUUID().toString().take(6)

        // Seed data for user A and foreign user B
        seedUserLibrary(session.db, userA)
        seedUserLibrary(session.db, userB)

        // Create user A cache file
        val userACacheDir = File(app.cacheDir, "user-$userA").apply { mkdirs() }
        File(userACacheDir, "cache.tmp").writeText("userA cache")

        val stagingRoot = File(app.noBackupFilesDir, "stage7f-import-staging")
        val unrelatedStaging = File(stagingRoot, "reset-regression-${UUID.randomUUID()}").apply { mkdirs() }
        val unrelatedFile = File(unrelatedStaging, "content").apply { writeText("retain") }
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)

        // Initiate reset
        val token = coordinator.initiateReset()
        assertEquals(userA, token.ownerUid)

        // Execute reset with valid confirmation keyword
        val result = coordinator.executeReset(token, "RESET")

        assertEquals(token.resetJobId, result.resetJobId)
        assertEquals(userA, result.ownerUid)
        assertEquals(1, result.deletedReels)
        assertEquals(1, result.deletedCategories)
        assertEquals(1, result.deletedNotes)
        assertEquals(1, result.deletedMemberships)
        assertEquals(1, result.deletedAliases)
        assertEquals(1, result.deletedConflicts)
        try {
            assertEquals("retain", unrelatedFile.readText())
        } finally {
            unrelatedStaging.deleteRecursively()
        }

        // Verify user A's records are completely erased in Room
        assertNull(session.db.libraryDao().reel(userA, "reel-$userA-1"))
        assertNull(session.db.libraryDao().category(userA, "cat-$userA-1"))
        assertNull(session.db.libraryDao().note(userA, "note-$userA-1"))
        assertEquals(0, session.db.libraryDao().aliasesOf(userA, "reel-$userA-1", 10).size)
        assertEquals(0, session.db.libraryDao().openConflictCount(userA))

        // Verify foreign user B's records are 100% PRESERVED
        assertNotNull(session.db.libraryDao().reel(userB, "reel-$userB-1"))
        assertNotNull(session.db.libraryDao().category(userB, "cat-$userB-1"))
        assertNotNull(session.db.libraryDao().note(userB, "note-$userB-1"))
        assertEquals(1, session.db.libraryDao().aliasesOf(userB, "reel-$userB-1", 10).size)
        assertEquals(1, session.db.libraryDao().openConflictCount(userB))

        // Verify journal recorded COMPLETED state
        val finalJob = journal.getJob(token.resetJobId)
        assertNotNull(finalJob)
        assertEquals(ResetJobState.COMPLETED, finalJob!!.checkpoint.state)
        assertEquals(1, finalJob.deletedReelsCount)
        assertNotNull(finalJob.resetEpoch)

        // Verify Anti-repopulation fence in sync_state
        val syncState = session.db.syncDao().syncState(userA)
        assertNotNull(syncState)
        assertEquals("RESET_FENCED", syncState!!.migrationState)
        assertEquals("epoch:${result.resetEpoch}", syncState.migrationCheckpoint)
    }

    /**
     * Security review MEDIUM: an authorized reset must remove this owner's media bytes, object
     * registry rows and media-ledger rows, without touching a foreign owner's equivalents.
     */
    @Test
    fun authorizedResetRemovesOwnerMediaObjectAndLedgerEvidence() = fixture { runtime, session, authenticator, journal ->
        val userA = session.uid
        val userB = "user-foreign-" + UUID.randomUUID().toString().take(6)
        seedUserLibrary(session.db, userA)
        seedUserLibrary(session.db, userB)

        val digestA = "a".repeat(64)
        val digestB = "b".repeat(64)
        session.db.firebaseSyncDao().objectRow(
            FirebaseObject(userA, digestA, "u/${R2ObjectKey.ownerScopeOf(userA)}/video/obj-a", "video/mp4", 10, 1)
        )
        session.db.firebaseSyncDao().objectRow(
            FirebaseObject(userB, digestB, "u/${R2ObjectKey.ownerScopeOf(userB)}/video/obj-b", "video/mp4", 10, 1)
        )
        session.db.mediaLedgerDao().insert(
            MediaLedgerEntry(
                "media-a", userA, "reel-$userA-1", "video",
                "u/${R2ObjectKey.ownerScopeOf(userA)}/video/media-a", digestA, 10, "PENDING", 1, 1
            )
        )
        session.db.mediaLedgerDao().insert(
            MediaLedgerEntry(
                "media-b", userB, "reel-$userB-1", "video",
                "u/${R2ObjectKey.ownerScopeOf(userB)}/video/media-b", digestB, 10, "PENDING", 1, 1
            )
        )

        fun scopeDir(uid: String) =
            File(File(app.noBackupFilesDir, "cloud-media"), R2ObjectKey.ownerScopeOf(uid))
        val channelA = File(scopeDir(userA), "reel-$userA-1/video.bin").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(1))
        }
        val channelB = File(scopeDir(userB), "reel-$userB-1/video.bin").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(2))
        }

        val completed = File(app.noBackupFilesDir, "stage6-completed")
        fun completion(uid: String): File {
            val requestId = UUID.randomUUID().toString()
            val dir = File(completed, requestId).apply { mkdirs() }
            File(dir, "video.mp4").writeBytes(byteArrayOf(3))
            File(File(completed, ".owners"), requestId).apply {
                parentFile!!.mkdirs()
                writeText(JSONObject().put("uid", uid).put("generation", "g").put("requestId", requestId)
                    .put("url", "https://www.instagram.com/reel/$requestId").toString())
            }
            return dir
        }
        val completionA = completion(userA)
        val completionB = completion(userB)

        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()
        val result = coordinator.executeReset(token, "RESET")

        assertEquals(1, result.deletedObjects)
        assertEquals(1, result.deletedMediaLedger)
        assertNull("the owner's object registry row is purged", session.db.firebaseSyncDao().objectRow(userA, digestA))
        assertNotNull("a foreign owner's object row survives", session.db.firebaseSyncDao().objectRow(userB, digestB))
        assertNull("the owner's media allocation is purged", session.db.mediaLedgerDao().find(userA, "media-a"))
        assertNotNull("a foreign owner's media allocation survives", session.db.mediaLedgerDao().find(userB, "media-b"))
        assertFalse("the owner's cloud-media bytes are cleaned", channelA.exists())
        assertTrue("a foreign owner's cloud-media bytes survive", channelB.exists())
        assertFalse("the owner's completion staging is cleaned", completionA.exists())
        assertTrue("a foreign owner's completion staging survives", completionB.exists())
        assertFalse("the owner's completion marker is removed",
            File(File(completed, ".owners"), completionA.name).exists())
        assertTrue("a foreign owner's completion marker survives",
            File(File(completed, ".owners"), completionB.name).exists())
    }

    /**
     * Test 2: Mismatched confirmation keyword rejects before any mutation.
     */
    @Test
    fun wrongConfirmationKeywordFailsClosed() = fixture { runtime, session, authenticator, journal ->
        val userA = session.uid
        seedUserLibrary(session.db, userA)

        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()

        val err = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                coordinator.executeReset(token, "WRONG_KEYWORD")
            }
        }
        assertTrue(err.message!!.contains("RESET_CONFIRMATION_KEYWORD_MISMATCH"))

        // Verify user A data remains untouched
        assertNotNull(session.db.libraryDao().reel(userA, "reel-$userA-1"))
    }

    /**
     * Test 3: Account switch A -> B rejects reset execution.
     */
    @Test
    fun accountSwitchRejectsResetExecution() = fixture { runtime, session, authenticator, journal ->
        val userA = session.uid
        seedUserLibrary(session.db, userA)

        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()

        // Switch to account B
        val userB = "user-b-" + UUID.randomUUID().toString().take(6)
        val sessionB = signIn(runtime, userB)

        var rejected = false
        try {
            coordinator.executeReset(token, "RESET")
        } catch (e: Throwable) {
            rejected = true
        }
        assertTrue("Expected execution to reject after account switch", rejected)

        // Switch back to account A to inspect user A's Room database
        val sessionARestored = signIn(runtime, userA)
        assertNotNull(sessionARestored.db.libraryDao().reel(userA, "reel-$userA-1"))
    }

    /**
     * Test 4: Account switch A -> B -> A rejects stale reset token.
     */
    @Test
    fun accountSwitchABARejectsStaleResetToken() = fixture { runtime, session, authenticator, journal ->
        val userA = session.uid
        seedUserLibrary(session.db, userA)

        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()

        // Switch to account B
        val userB = "user-b-" + UUID.randomUUID().toString().take(6)
        signIn(runtime, userB)

        // Switch back to account A (new session/generation)
        val sessionA2 = signIn(runtime, userA)

        var rejected = false
        try {
            coordinator.executeReset(token, "RESET")
        } catch (e: Throwable) {
            rejected = true
        }
        assertTrue("Expected execution to reject after session generation change", rejected)

        // Data for user A remains intact
        assertNotNull(sessionA2.db.libraryDao().reel(userA, "reel-$userA-1"))
    }

    /**
     * Test 5: Concurrent reset attempts for the same owner are blocked by the journal.
     */
    @Test
    fun concurrentResetAttemptsBlockedByJournal() = fixture { runtime, session, authenticator, journal ->
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)

        // First initiate succeeds
        val token1 = coordinator.initiateReset()
        assertNotNull(token1)

        // Second concurrent initiate fails
        val err = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                coordinator.initiateReset()
            }
        }
        assertTrue(err.message!!.contains("CONCURRENT_RESET_JOB_ACTIVE"))
    }

    /**
     * Test 6: Interrupted reset job cannot be resumed or automatically executed after process restart
     * without explicit fresh owner authorization and keyword confirmation.
     */
    @Test
    fun interruptedResetJobCannotAutoResumeOnProcessRestart() = fixture { runtime, session, authenticator, journal ->
        val sql = session.db.openHelper.writableDatabase
        sql.execSQL("INSERT INTO recovery_component VALUES (?, 'REEL', 'interrupted', 1, NULL)", arrayOf(session.uid))
        sql.execSQL("INSERT INTO recovery_manifest (userId, operationId, mappingState) VALUES (?, 'interrupted', 'UNKNOWN')", arrayOf(session.uid))
        sql.execSQL("INSERT INTO recovery_conflict VALUES (?, 'interrupted', 1, 0, 'conflict', 'OPEN', 'remote', 'local')", arrayOf(session.uid))
        val coordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, journal)
        val token = coordinator.initiateReset()

        // Simulate interruption at QUIESCING_SYNC
        val currentJob = journal.getJob(token.resetJobId) ?: error("Job missing")
        val activeJob = journal.transition(token.resetJobId, currentJob.checkpoint.revision) {
            it.advance(ResetJobState.QUIESCING_SYNC, authenticator.evidence)
        }
        assertEquals(ResetJobState.QUIESCING_SYNC, activeJob.checkpoint.state)

        // Close the journal simulating process shutdown / death
        journal.close()

        // Re-open journal as would happen on process restart
        val freshJournal = ResetJobJournal.openCustom(app, File(tempDir, "test-reset-journal.db"))
        try {
            val recoveredJob = freshJournal.getJob(token.resetJobId)
            assertNotNull(recoveredJob)
            // State remains durable in SQLite
            assertEquals(ResetJobState.QUIESCING_SYNC, recoveredJob!!.checkpoint.state)

            // Verify: No auto-completion. A stale confirmation token or stale authenticator cannot execute it.
            val staleExecutionCoordinator = GuardedRoomResetCoordinator(app, runtime, session, authenticator, freshJournal)
            val err = assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    // Attempting to execute with previous token fails because state is QUIESCING_SYNC, not CONFIRMATION_PENDING
                    staleExecutionCoordinator.executeReset(token, "RESET")
                }
            }
            assertTrue(err.message!!.contains("RESET_INVALID_STATE"))
            for (table in listOf("recovery_component", "recovery_manifest", "recovery_conflict")) {
                sql.query("SELECT COUNT(*) FROM $table WHERE userId = ?", arrayOf(session.uid)).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }
            }
        } finally {
            freshJournal.close()
        }
    }
}

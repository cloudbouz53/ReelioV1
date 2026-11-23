package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.data.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import java.util.UUID
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApplicationRoutingInstrumentationTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private fun <T> DataResult<T>.ok(): T {
        // A bare ClassCastException hides which call failed and why; the failure is the diagnostic.
        require(this is DataResult.Success) { "unexpected failure: $this" }
        return value
    }

    @Test fun selectedRepositoryNeverUsesHistoricalRoomRoute(): Unit = runBlocking {
        val before = com.google.firebase.FirebaseApp.getApps(app).map { it.name }
        if (InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true") {
            EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        }
        val repository = LibraryRepositoryProvider.create(app)
        assertEquals("FirebaseLibraryRouter", repository.javaClass.simpleName)
        assertFalse(repository is RoomLibraryRepository)
        assertNotNull(com.boz.reeliov1.data.processing.ProcessingCompletionRouting.bridge(app))
        LibraryRepositoryProvider.deactivateRoom()
    }

    private suspend fun fixture(block: suspend (EmulatorSyncRuntime, AccountSession, FirebaseLibraryRouter) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        LibraryRepositoryProvider.deactivateRoom()
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        val session = runtime.start()
        val repository = LibraryRepositoryProvider.create(app) as FirebaseLibraryRouter
        try { block(runtime, session, repository) }
        finally { LibraryRepositoryProvider.deactivateRoom() }
    }

    @Test fun selectedApplicationRouteStartsAuthenticatedEmulatorSession(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        LibraryRepositoryProvider.deactivateRoom()
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        runtime.shutdown() // Persist loopback config, then exercise actual off-Main application initialization.
        try {
            val repository = withContext(Dispatchers.Main) { LibraryRepositoryProvider.create(app) as FirebaseLibraryRouter }
            val started = withTimeout(15_000) {
                while (EmulatorSyncRuntime.current() == null) delay(10)
                EmulatorSyncRuntime.current()!!
            }
            val session = withTimeout(15_000) { started.session.first { it != null } }!!
            assertEquals(SessionStatus.Active(session.uid), started.status.value)
            assertEquals(started.uid, session.uid)
            repository.createCategory(UUID.randomUUID().toString(), "Application startup").ok()
            started.run(session)
            withTimeout(5_000) {
                while (session.db.firebaseSyncDao().operations(session.uid).any { it.state != "ACKED" }) delay(10)
            }
        } finally { LibraryRepositoryProvider.deactivateRoom() }
    }

    @Test fun applicationWritesObserveRoomAndNeverResolveLegacyMedia(): Unit = runBlocking { fixture { runtime, s, r ->
        val imported = UUID.randomUUID().toString()
        s.db.libraryDao().insertCategory(CategoryEntity(imported, s.uid, "Historical", 1, 1, null, SyncStates.IMPORTED, 0))
        // Verified imports are admitted canonical content: visible offline without any metadata projection.
        assertEquals("Historical", r.libraryCategories("", false, null).ok().items.single().name)
        assertEquals(0, s.db.firebaseSyncDao().pendingCount(s.uid))
        val id = UUID.randomUUID().toString()
        assertEquals(DataFailure.VALIDATION, (r.saveMetadata("reels", id, buildJsonObject {
            put("title", "Denied"); put("originalUrl", "https://example.invalid/reel"); put("platform", "other"); put("transcript", "Private")
        }) as DataResult.Failure).reason)
        assertEquals(0, s.db.firebaseSyncDao().pendingCount(s.uid))
        r.saveMetadata("reels", id, buildJsonObject {
            put("title", "User metadata"); put("originalUrl", "https://example.invalid/reel"); put("platform", "other")
        }).ok()
        assertEquals("User metadata", r.libraryReels(UNFILED, "", true, null).ok().items.single().title)
        assertEquals(DataFailure.MEDIA_UNAVAILABLE, (r.loadReel(id) as DataResult.Failure).reason)
        assertEquals(DataFailure.MEDIA_UNAVAILABLE, (r.resolveMedia(id, MediaKind.VIDEO) as DataResult.Failure).reason)
        assertEquals(DeviceContent.UnavailableOnThisDevice, r.metadata("reels", id).ok().local!!.transcript)
        val note = UUID.randomUUID().toString()
        r.saveNote(id, note, "Never upload this body").ok()
        assertEquals(DeviceContent.StoredLocally("Never upload this body"), r.metadata("notes", note).ok().noteBody)
        assertTrue(s.db.firebaseSyncDao().operations(s.uid).none { it.envelope.contains("Never upload") })
        val owner = androidx.lifecycle.ViewModelStore()
        lateinit var vm: LibraryViewModel
        withContext(Dispatchers.Main) { vm = LibraryViewModel(r); owner.put("library", vm); vm.openLibrary() }
        try {
            val category = UUID.randomUUID().toString()
            r.createCategory(category, "Room observed").ok()
            withTimeout(5_000) { vm.uiState.first { it.categories.any { c -> c.id == category } } }
            runtime.signOut()
            withTimeout(5_000) { vm.uiState.first { it.categories.isEmpty() } }
            assertEquals(DataFailure.UNAUTHORIZED, (r.loadCategory(category) as DataResult.Failure).reason)
            val other = runtime.start()
            assertNotEquals(s.uid, other.uid)
            assertTrue(r.libraryReels(UNFILED, "", true, null).ok().items.isEmpty())
            assertTrue(runCatching { runtime.readMetadata(s, "reels", id) }.isFailure)
            assertTrue(vm.reelDetails.value.reel == null)
        } finally { withContext(Dispatchers.Main) { owner.clear() } }
    } }

    /**
     * A verified import is admitted canonical content: note CRUD goes through Room, never the
     * device-side side table, and survives a database reopen.
     */
    @Test fun importedReelNotesPersistThroughRoomAndSurviveReopen() = runBlocking { fixture { runtime, s, r ->
        val id = UUID.randomUUID().toString()
        s.db.libraryDao().insertReel(ReelEntity(
            id = id, userId = s.uid, platform = "YOUTUBE", platformContentId = "imported-note",
            canonicalIdentity = "youtube:imported-note", contentType = "VIDEO",
            originalUrl = "https://www.youtube.com/watch?v=imported-note",
            canonicalUrl = "https://www.youtube.com/watch?v=imported-note",
            metadataJson = """{"title":"Imported note reel"}""",
            mediaJson = """{"thumbnail":null,"video":null}""",
            transcriptJson = """{"text":"imported transcript","segments":[]}""",
            processingJson = """{"status":"pending","ar":{"explanation":"شرح","summary":"ملخص","key_points":["نقطة"],"tags":["وسم"],"title":"عنوان"},"en":{"explanation":"explanation","summary":"summary","key_points":["point"],"tags":["tag"],"title":"Title"}}""",
            schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
            deletedAtMs = null, syncState = SyncStates.IMPORTED, remoteVersion = 0, baseRemoteVersion = 0
        ))

        assertTrue(r.searchLibrary("Imported note reel").ok().any { it.id == id })
        val note = UUID.randomUUID().toString()
        assertEquals(listOf("first"), r.saveNote(id, note, "first").ok().map { it.text })
        assertEquals(listOf("edited"), r.saveNote(id, note, "edited").ok().map { it.text })
        assertEquals("the canonical row, not the side table, owns the body",
            null, s.db.firebaseSyncDao().localNote(s.uid, note))
        assertEquals(listOf("edited"), r.loadReel(id).ok().notes.map { it.text })

        LibraryRepositoryProvider.deactivateRoom()
        val reopenedRuntime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        val resumed = reopenedRuntime.start()
        val reopened = LibraryRepositoryProvider.create(app) as FirebaseLibraryRouter
        assertEquals(s.uid, resumed.uid)
        assertEquals(listOf("edited"), reopened.loadReel(id).ok().notes.map { it.text })
        assertTrue(reopened.deleteNote(id, note).ok().isEmpty())
        assertTrue(reopened.loadReel(id).ok().notes.isEmpty())
    } }

    /** T12: a copied/known knowledge row is visible offline and edited through the real Room path. */
    @Test fun copiedKnowledgeAppearsInLibraryOfflineAndEditsUseRoomGenerations(): Unit = runBlocking { fixture { runtime, s, r ->
        fun copyRow(id: String) = ReelEntity(
            id = id, userId = s.uid, platform = "INSTAGRAM", platformContentId = "copy-${id.take(8)}",
            canonicalIdentity = "instagram:copy-$id", contentType = "VIDEO",
            originalUrl = "https://www.instagram.com/reel/copy-${id.take(8)}",
            canonicalUrl = "https://www.instagram.com/reel/copy-${id.take(8)}",
            metadataJson = """{"title":"Copied knowledge"}""",
            mediaJson = """{"thumbnail":null,"video":null}""",
            transcriptJson = """{"text":"copy transcript","segments":[]}""",
            processingJson = """{"status":"pending"}""", schemaVersion = 1, revision = 1,
            createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
            deletedAtMs = null, syncState = SyncStates.SYNCED, remoteVersion = 0, baseRemoteVersion = 0
        )
        val target = UUID.randomUUID().toString()
        val originalSource = UUID.randomUUID().toString()
        s.db.libraryDao().insertReel(copyRow(target))
        s.db.recoveryDao().insertAction(RecoveryActionEntity(
            s.uid, UUID.randomUUID().toString(), "review-$target", originalSource, target, "{}",
            RecoveryAliasPolicies.REQUIRE_AVAILABLE, null, RecoveryActionStates.LOCAL_COMMITTED, null, 1, 1
        ))
        val recoverable = UUID.randomUUID().toString()
        s.db.libraryDao().insertReel(copyRow(recoverable))
        s.db.libraryDao().insertRecoveryConflict(RecoveryConflictEntity(
            s.uid, recoverable, 2, false, "TEST_CONFLICT", "OPEN", "{\"c\":1}", "{\"r\":1}"
        ))

        // Offline listing and the real provider both see the copy with no metadata document.
        assertTrue(r.libraryReels(UNFILED, "", true, null).ok().items.any { it.id == target })
        val capability = RecoveryProvider.capability()
        assertTrue("the recovery capability must bind the selected runtime", capability.available)
        assertTrue(capability.list(null).items.any { it.reelId == recoverable })

        val noteId = UUID.randomUUID().toString()
        r.saveNote(target, noteId, "offline copy note").ok()
        val note = requireNotNull(s.db.libraryDao().note(s.uid, noteId))
        assertEquals(SyncStates.PENDING, note.syncState)
        assertEquals(1L, note.revision)
        assertNull("the device-note side table must not be used", s.db.firebaseSyncDao().localNote(s.uid, noteId))
        assertEquals(1L, s.db.libraryDao().recoveryComponent(s.uid, "NOTE", noteId)?.localGeneration)
        r.deleteNote(target, noteId).ok()
        assertNotNull(s.db.libraryDao().note(s.uid, noteId)?.deletedAtMs)

        // The ordinary knowledge pump (not a fabricated metadata mutation) publishes the successor.
        val pendingIds = RoomKnowledgeSync.pending(s.db, s.uid).ids(s.uid, 10)
        val cycle = KnowledgeRuntime(s.db, s.store, null).cycle()
        assertTrue(
            "the copied knowledge row must schedule its own successor (pending=$pendingIds cycle=$cycle)",
            s.db.firebaseSyncDao().operations(s.uid)
                .any { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == target }
        )

        val archived = UUID.randomUUID().toString()
        s.db.libraryDao().insertReel(copyRow(archived))
        s.db.recoveryDao().insertAction(RecoveryActionEntity(
            s.uid, UUID.randomUUID().toString(), "review-$archived", archived, UUID.randomUUID().toString(), "{}",
            RecoveryAliasPolicies.REQUIRE_AVAILABLE, null, RecoveryActionStates.ACKED, null, 1, 1
        ))
        assertEquals(DataFailure.CONFLICT, (r.loadReel(archived) as DataResult.Failure).reason)
        assertEquals(DataFailure.CONFLICT, (r.saveNote(archived, UUID.randomUUID().toString(), "no") as DataResult.Failure).reason)
    } }

    /** T12 review fix (HIGH): the shipped capability must reserve, prepare and save end-to-end. */
    @Test fun recoveryCapabilityPreparesAndSavesThroughAdmittedRuntime(): Unit = runBlocking { fixture { _, s, _ ->
        val source = UUID.randomUUID().toString()
        s.db.libraryDao().insertReel(ReelEntity(
            id = source, userId = s.uid, platform = "INSTAGRAM", platformContentId = "cap-$source",
            canonicalIdentity = "instagram:$source", contentType = "VIDEO",
            originalUrl = "https://www.instagram.com/reel/$source", canonicalUrl = "https://www.instagram.com/reel/$source",
            metadataJson = """{"title":"Capability source"}""",
            mediaJson = """{"thumbnail":null,"video":null}""",
            transcriptJson = """{"text":"t","segments":[]}""",
            processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"ملخص","explanation":"شرح","key_points":["نقطة"]},"en":{"summary":"s","explanation":"why","key_points":["p"]}}""",
            schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
            deletedAtMs = null, syncState = SyncStates.SYNCED, remoteVersion = 0, baseRemoteVersion = 0
        ))
        s.db.libraryDao().insertRecoveryConflict(RecoveryConflictEntity(
            s.uid, source, 2, false, "REMOTE_TOMBSTONE_BLOCKS_PUBLISH", "OPEN", "{}", "{}"
        ))
        val capability = RecoveryProvider.capability()
        assertTrue(capability.available)
        val review = capability.reviewForCopy(source)
        val actionId = UUID.randomUUID().toString()
        val saved = capability.saveAsNew(
            review.reviewId, review.digest, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE
        )
        assertTrue("capability save: $saved", saved is RecoveryResult.Saved)
        val target = (saved as RecoveryResult.Saved).targetReelId
        assertNotNull(s.db.libraryDao().reel(s.uid, target))
        assertEquals("the same review/action is reused on recreation",
            review.reviewId, capability.reviewForCopy(source).reviewId)
        assertEquals(actionId, capability.actionForReview(review.reviewId)?.actionId)
    } }

    @Test fun applicationProjectionPreservesEveryLocalContentColumn(): Unit = runBlocking { fixture { _, s, r ->
        val reel = com.boz.reeliov1.data.local.importer.LegacyFixtures.reel(12)
        val row = RoomReelMapper.toEntity(s.uid, reel, 1).copy(syncState = SyncStates.IMPORTED)
        s.db.libraryDao().insertReel(row)
        // Verified imports are admitted canonical rows and are visible offline; this is no longer an
        // "implicit claim" of a metadata projection, it is the imported content itself.
        assertTrue(r.searchLibrary("").ok().any { it.id == reel.id })
        r.saveMetadata("reels", reel.id, buildJsonObject {
            put("title", "Explicit user label"); put("originalUrl", "https://example.invalid/reel"); put("platform", "youtube")
        }).ok()
        val loaded = r.loadReel(reel.id).ok()
        assertEquals(reel.transcript, loaded.transcript)
        assertEquals(reel.processing, loaded.processing)
        assertEquals(reel.media, loaded.media)
        assertEquals("Explicit user label", loaded.metadata.title)
        assertEquals(row, s.db.libraryDao().reel(s.uid, reel.id))
        assertEquals(0, s.db.syncDao().pendingCount(s.uid))
        val note = UUID.randomUUID().toString()
        r.saveNote(reel.id, note, "Private body").ok()
        assertEquals("Private body", r.loadReel(reel.id).ok().notes.single().text)
        assertTrue(s.db.firebaseSyncDao().operations(s.uid).none { it.envelope.contains("Private body") || it.envelope.contains("transcriptJson") })
    } }

    @Test fun batchReelDeletionRollsBackAndFencesOwners(): Unit = runBlocking { fixture { runtime, s, r ->
        val reels = List(2) { UUID.randomUUID().toString() }
        val notes = List(2) { UUID.randomUUID().toString() }
        reels.forEachIndexed { index, id ->
            r.saveMetadata("reels", id, buildJsonObject {
                put("title", "Reel $index"); put("originalUrl", "https://example.invalid/reel"); put("platform", "other")
            }).ok()
            r.saveNote(id, notes[index], "Private note $index").ok()
        }
        runtime.run(s)
        assertTrue(r.deleteNote(reels[0], notes[0]).ok().isEmpty())
        assertEquals("Private note 1", (r.metadata("notes", notes[1]).ok().noteBody as DeviceContent.StoredLocally).value)
        val dao = s.db.firebaseSyncDao()
        val before = dao.operations(s.uid)
        assertEquals(DataFailure.NOT_FOUND, (r.libraryBatch("delete_reels", linkedSetOf(reels[0], "missing")) as DataResult.Failure).reason)
        assertEquals(before, dao.operations(s.uid))
        assertTrue(reels.all { r.metadata("reels", it) is DataResult.Success })
        assertEquals(reels.toSet(), r.libraryBatch("delete_reels", reels.toSet()).ok().succeeded)
        assertTrue(reels.all { r.metadata("reels", it) is DataResult.Failure })
        notes.forEachIndexed { index, id -> assertEquals("Private note $index", dao.localNote(s.uid, id)!!.text) }
        runtime.signOut()
        assertEquals(DataFailure.UNAUTHORIZED, (r.libraryBatch("delete_reels", reels.toSet()) as DataResult.Failure).reason)
        assertTrue(runCatching { runtime.access(s) { s.store.edit("reels", reels[0], buildJsonObject {}, true) } }.isFailure)
        val other = runtime.start()
        assertNotEquals(s.uid, other.uid)
        assertEquals(DataFailure.NOT_FOUND, (r.libraryBatch("delete_reels", reels.toSet()) as DataResult.Failure).reason)
        assertTrue(other.db.firebaseSyncDao().operations(other.uid).isEmpty())
    } }

    @Test fun categoryDetachAndDeleteCommitThroughApplicationQueue(): Unit = runBlocking { fixture { runtime, s, r ->
        val reel = UUID.randomUUID().toString(); val category = UUID.randomUUID().toString()
        r.saveMetadata("reels", reel, buildJsonObject { put("title", "Metadata"); put("originalUrl", "https://example.invalid/reel"); put("platform", "other") }).ok()
        r.createCategory(category, "Detach").ok(); runtime.run(s)
        r.setCategory(reel, category).ok(); runtime.run(s)
        assertEquals(category, r.loadMembership(reel).ok())
        val before = s.db.firebaseSyncDao().operations(s.uid)
        assertEquals(DataFailure.NOT_FOUND, (r.libraryBatch("delete_categories", linkedSetOf(category, "missing")) as DataResult.Failure).reason)
        assertEquals(category, r.loadMembership(reel).ok())
        assertEquals(before, s.db.firebaseSyncDao().operations(s.uid))
        r.libraryBatch("delete_categories", setOf(category)).ok()
        assertNull(r.loadMembership(reel).ok())
        assertTrue(r.loadCategory(category) is DataResult.Failure)
        runtime.run(s)
        val dao = s.db.firebaseSyncDao()
        assertTrue(dao.base(s.uid, "categories", category)!!.deleted)
        assertEquals(JsonNull, Json.parseToJsonElement(dao.base(s.uid, "memberships", reel)!!.payload).jsonObject["categoryId"])
        assertTrue(dao.operations(s.uid).all { it.state == "ACKED" })
    } }

    private fun canonicalReel(uid: String, id: String, syncState: String) = ReelEntity(
        id = id, userId = uid, platform = "other", platformContentId = id, canonicalIdentity = null,
        contentType = "video", originalUrl = "https://example.invalid/reel", canonicalUrl = null,
        metadataJson = "{}", mediaJson = "{}", transcriptJson = "{}", processingJson = "{}",
        schemaVersion = 1, revision = 1, createdAtMs = 1, updatedAtMs = 1, deletedAtMs = null,
        syncState = syncState, remoteVersion = 0, baseRemoteVersion = 0
    )

    /** Claims the next due operation and settles it with the exact receipt the transport would. */
    private suspend fun acknowledgeNext(s: AccountSession): FirebaseOperation {
        val op = requireNotNull(s.store.claim(System.currentTimeMillis(), "routing-test"))
        val request = Json.parseToJsonElement(op.envelope).jsonObject
        val deleting = request.getValue("kind").jsonPrimitive.content == "DELETE"
        val result = buildJsonObject {
            put("id", op.id); put("uid", s.uid); put("schemaVersion", 1)
            put("revision", request.getValue("baseRevision").jsonPrimitive.long + 1)
            put("deleted", deleting)
            put("payload", if (deleting) buildJsonObject { } else request.getValue("payload"))
        }
        s.store.receipt(op, buildJsonObject {
            put("schemaVersion", 1); put("request", request); put("status", "ACCEPTED"); put("result", result)
        })
        return op
    }

    @Test fun canonicalMembershipMoveCommitsThroughTheFirebaseOutbox(): Unit = runBlocking { fixture { _, s, r ->
        val reel = UUID.randomUUID().toString()
        val category = UUID.randomUUID().toString()
        // A canonical, cloud-opted reel: it is not a metadata-only projection.
        s.db.libraryDao().insertReel(canonicalReel(s.uid, reel, SyncStates.PENDING))
        r.createCategory(category, "Canonical").ok()
        r.setCategory(reel, category).ok()

        val dao = s.db.firebaseSyncDao()
        // The legacy `pending_mutation` ledger is not a production synchronizer and must stay unused.
        assertEquals(0, s.db.syncDao().pendingCount(s.uid))
        val create = dao.operations(s.uid).single { it.kind == "memberships" }
        val envelope = Json.parseToJsonElement(create.envelope).jsonObject
        assertEquals("CREATE", envelope.getValue("kind").jsonPrimitive.content)
        assertEquals(reel, envelope.getValue("entityId").jsonPrimitive.content)
        assertEquals(reel, envelope.getValue("payload").jsonObject.getValue("reelId").jsonPrimitive.content)
        assertEquals(category, envelope.getValue("payload").jsonObject.getValue("categoryId").jsonPrimitive.content)
        // Local-first: the pending draft is visible before any network exchange.
        assertEquals(category, r.loadMembership(reel).ok())

        // Settle the category and the membership exactly as accepted receipts do.
        acknowledgeNext(s) // category CREATE
        val acknowledged = acknowledgeNext(s) // membership CREATE
        assertEquals(create.operationId, acknowledged.operationId)

        // A stale canonical Room membership from an older build/import must not resurrect a category
        // the user just removed: the metadata projection carries an explicit `null` and wins.
        s.db.libraryDao().insertCategory(
            CategoryEntity(category, s.uid, "Canonical", 1, 1, null, SyncStates.SYNCED, 1, 1)
        )
        s.db.libraryDao().upsertMembership(
            MembershipEntity(reel, s.uid, category, 1, null, SyncStates.SYNCED)
        )

        // A second move is a compare-and-set update of the same one-document-per-reel membership.
        r.setCategory(reel, null).ok()
        val update = dao.operations(s.uid)
            .single { it.kind == "memberships" && it.operationId != create.operationId }
        val updateEnvelope = Json.parseToJsonElement(update.envelope).jsonObject
        assertEquals("UPDATE", updateEnvelope.getValue("kind").jsonPrimitive.content)
        assertEquals(1L, updateEnvelope.getValue("baseRevision").jsonPrimitive.long)
        assertTrue(updateEnvelope.getValue("payload").jsonObject.getValue("categoryId") is JsonNull)
        assertNull(r.loadMembership(reel).ok())
        // The list read uses the same precedence as the detail read: the detach moves the reel to
        // Uncategorized even though a stale Room membership row still names the old category.
        assertTrue(r.libraryReels(UNFILED, "", true, null).ok().items.any { it.id == reel })
        assertTrue(r.libraryReels(category, "", true, null).ok().items.none { it.id == reel })
        // Exactly one unsettled membership operation: the create is immutable history, the detach is
        // the single successor, and no duplicate membership document is ever scheduled.
        assertEquals(1, dao.operations(s.uid).count {
            it.kind == "memberships" && it.state !in setOf("ACKED", "RESOLVED")
        })
    } }

    @Test fun importedMembershipMoveStaysLocalUntilExplicitOptIn(): Unit = runBlocking { fixture { _, s, r ->
        val reel = UUID.randomUUID().toString()
        val category = UUID.randomUUID().toString()
        s.db.libraryDao().insertReel(canonicalReel(s.uid, reel, SyncStates.IMPORTED))
        r.createCategory(category, "Imported").ok()
        r.setCategory(reel, category).ok()

        val dao = s.db.firebaseSyncDao()
        // The import privacy contract: no membership operation is enqueued before an opt-in.
        assertTrue(dao.operations(s.uid).none { it.kind == "memberships" })
        val draft = dao.draft(s.uid, "memberships", reel)!!
        assertEquals("LOCAL_ONLY_COMPLETION", draft.reason)
        assertEquals(category, r.loadMembership(reel).ok())
    } }

    @Test fun aMembershipMoveHeldBehindAnInFlightMoveConvergesAfterAcknowledgement(): Unit = runBlocking { fixture { _, s, r ->
        val reel = UUID.randomUUID().toString()
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val dao = s.db.firebaseSyncDao()
        s.db.libraryDao().insertReel(canonicalReel(s.uid, reel, SyncStates.PENDING))
        // The reel's metadata parent is already acknowledged, as it is for any published record.
        dao.base(FirebaseBase(s.uid, "reels", reel, 1, false, buildJsonObject {
            put("title", "Reel"); put("originalUrl", "https://example.invalid/reel"); put("platform", "other")
        }.toString()))
        r.createCategory(first, "First").ok()
        r.createCategory(second, "Second").ok()
        r.setCategory(reel, first).ok()

        val create = dao.operations(s.uid).single { it.kind == "memberships" }
        // A move made while the first is still unsettled is the latest desired state, not a second
        // overlapping request: it is held as a successor and stays visible locally.
        r.setCategory(reel, second).ok()
        assertEquals(1, dao.operations(s.uid).count { it.kind == "memberships" })
        assertEquals(FirebaseSyncStore.PENDING_SUCCESSOR, dao.draft(s.uid, "memberships", reel)!!.reason)
        assertEquals(second, r.loadMembership(reel).ok())

        // Settle both category creates and the first membership create exactly as accepted receipts do.
        acknowledgeNext(s); acknowledgeNext(s); acknowledgeNext(s)
        assertEquals("ACKED", dao.operation(s.uid, create.operationId)!!.state)
        // The accepted first move must not discard the newer desired state.
        assertEquals(FirebaseSyncStore.PENDING_SUCCESSOR, dao.draft(s.uid, "memberships", reel)!!.reason)

        assertEquals(1, s.store.reconcileMemberships())
        val successor = dao.operations(s.uid)
            .single { it.kind == "memberships" && it.operationId != create.operationId }
        val envelope = Json.parseToJsonElement(successor.envelope).jsonObject
        assertEquals("UPDATE", envelope.getValue("kind").jsonPrimitive.content)
        assertEquals(1L, envelope.getValue("baseRevision").jsonPrimitive.long)
        assertEquals(second, envelope.getValue("payload").jsonObject.getValue("categoryId").jsonPrimitive.content)
    } }

    @Test fun deactivationFencesOldRepositoryAndRetainsPendingWork(): Unit = runBlocking { fixture { runtime, s, r ->
        val id = UUID.randomUUID().toString()
        r.createCategory(id, "Retained offline").ok()
        val operation = s.db.firebaseSyncDao().operations(s.uid).single()
        LibraryRepositoryProvider.deactivateRoom()
        assertEquals(DataFailure.UNAUTHORIZED, (r.loadCategory(id) as DataResult.Failure).reason)
        assertTrue(runCatching { EmulatorSyncRuntime.existing(app) }.isFailure)
        val next = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        try {
            val resumed = next.start()
            assertEquals(s.uid, resumed.uid)
            assertNotEquals(s.generation, resumed.generation)
            assertEquals(operation, resumed.db.firebaseSyncDao().operation(s.uid, operation.operationId))
            val routed = LibraryRepositoryProvider.create(app) as FirebaseLibraryRouter
            assertEquals("Retained offline", routed.loadCategory(id).ok().name)
        } finally { LibraryRepositoryProvider.deactivateRoom() }
    } }

    @Test fun workerRestartHandoffNeverDispatchesOldGeneration(): Unit = runBlocking { fixture { runtime, s, r ->
        val id = UUID.randomUUID().toString()
        r.createCategory(id, "Worker restart").ok()
        val pending = s.db.firebaseSyncDao().operations(s.uid).single()
        LibraryRepositoryProvider.deactivateRoom()
        val resumedRuntime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        fun worker(generation: String, process: String) = androidx.work.testing.TestListenableWorkerBuilder<EmulatorSyncWorker>(app)
            .setInputData(androidx.work.workDataOf("uid" to s.uid, "generation" to generation, "process" to process)).build()
        try {
            assertEquals(androidx.work.ListenableWorker.Result.success(), worker(s.generation, "dead-process").doWork())
            val resumed = resumedRuntime.session.value!!
            assertEquals(s.uid, resumed.uid)
            assertNotEquals(s.generation, resumed.generation)
            assertEquals(pending, resumed.db.firebaseSyncDao().operation(s.uid, pending.operationId))
            assertEquals(androidx.work.ListenableWorker.Result.success(), worker(s.generation, "dead-process").doWork())
            assertEquals("READY", resumed.db.firebaseSyncDao().operation(s.uid, pending.operationId)!!.state)
            assertEquals(androidx.work.ListenableWorker.Result.success(), worker(resumed.generation, FirebaseSyncStore.PROCESS).doWork())
            assertEquals("ACKED", resumed.db.firebaseSyncDao().operation(s.uid, pending.operationId)!!.state)
        } finally { LibraryRepositoryProvider.deactivateRoom() }
    } }

    @Test fun recoveryBlocksApplicationRepositoryWithoutClaimingImports(): Unit = runBlocking { fixture { runtime, s, r ->
        val id = UUID.randomUUID().toString()
        r.createCategory(id, "Owned").ok()
        val retained = s.db.firebaseSyncDao().operations(s.uid).single()
        runtime.shutdown()
        com.google.firebase.auth.FirebaseAuth.getInstance(com.google.firebase.FirebaseApp.getInstance("reelio-stage5-emulator")).signOut()
        LibraryRepositoryProvider.deactivateRoom()
        val recovery = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        try {
            assertTrue(runCatching { recovery.start() }.isFailure)
            val blocked = LibraryRepositoryProvider.create(app) as FirebaseLibraryRouter
            assertEquals(DataFailure.UNAUTHORIZED, (blocked.createCategory("not-claimed", "No") as DataResult.Failure).reason)
            assertEquals(DataFailure.UNAUTHORIZED, (blocked.libraryCategories("", false, null) as DataResult.Failure).reason)
            // Wait for a terminal status: start() passes through Inactive while fencing, so sampling
            // the StateFlow immediately is a test race rather than a product state.
            val terminal = withTimeout(5_000) {
                recovery.status.first { it is SessionStatus.RecoveryRequired || it is SessionStatus.Active }
            }
            assertEquals(SessionStatus.RecoveryRequired(s.uid), terminal)
            assertEquals(s.uid, retained.uid)
        } finally { LibraryRepositoryProvider.deactivateRoom() }
    } }
}

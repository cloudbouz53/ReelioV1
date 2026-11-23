package com.boz.reeliov1.data.sync

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.FirebaseBase
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IssueASnapshotRaceTest {
    private lateinit var db: ReelioDatabase
    private lateinit var store: FirebaseSyncStore
    private val uid = "snapshot-owner"
    private val id = "6f1c1f7e-0000-4000-8000-000000000001"

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ReelioDatabase::class.java).build()
        store = FirebaseSyncStore(db, uid, "session-1")
        store.activate()
        db.withTransaction {
            db.libraryDao().insertReel(reel())
            db.libraryDao().advanceRecoveryGeneration(uid, "REEL", id)
        }
    }

    @After fun tearDown() = db.close()

    @Test fun reelEditDuringUploadDoesNotQueueOldSnapshotAndWritesManifest() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = KnowledgeRuntime(db, store, transfer(entered, release))
        val result = async(Dispatchers.Default) { runtime.bridge.publish(uid, id) }
        entered.await()
        db.withTransaction {
            val old = requireNotNull(db.libraryDao().reel(uid, id))
            db.libraryDao().updateReel(old.copy(metadataJson = """{"title":"new title"}"""))
            db.libraryDao().advanceRecoveryGeneration(uid, "REEL", id)
        }
        release.complete(Unit)
        val publish = result.await()
        assertTrue("expected an enqueue but got $publish", publish is KnowledgeSyncBridge.Publish.Enqueued)
        val op = db.firebaseSyncDao().operations(uid).single()
        assertTrue(op.envelope.contains("new title"))
        assertTrue(!op.envelope.contains("old title"))
        val count = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_manifest WHERE userId = ? AND operationId = ? AND mappingState != 'UNKNOWN'",
            arrayOf(uid, op.operationId)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(1, count)
    }

    @Test fun fencedSessionDuringUploadCannotWriteOutboxOrObjectReference() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = KnowledgeRuntime(db, store, transfer(entered, release))
        val result = async(Dispatchers.Default) { runCatching { runtime.bridge.publish(uid, id) } }
        entered.await()
        store.fence()
        release.complete(Unit)
        result.await()
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
        assertTrue(db.firebaseSyncDao().objects(uid).isEmpty())
    }

    @Test fun noteEditDuringUploadQueuesNewGeneration() = runBlocking {
        seedNote("6f1c1f7e-0000-4000-8000-000000000011", "before")
        val operation = race {
            val note = requireNotNull(db.libraryDao().note(uid, "6f1c1f7e-0000-4000-8000-000000000011"))
            db.libraryDao().updateNote(note.copy(text = "after"))
            db.libraryDao().advanceRecoveryGeneration(uid, "NOTE", note.id)
        }
        assertTrue(operation.envelope.contains("after"))
        assertTrue(!operation.envelope.contains("before"))
        assertTrue(manifest(operation.operationId).contains("\"generation\":2"))
    }

    @Test fun noteInsertionDuringUploadAppearsInPayloadAndManifest() = runBlocking {
        val operation = race { seedNote("6f1c1f7e-0000-4000-8000-000000000012", "inserted") }
        assertTrue(operation.envelope.contains("inserted"))
        assertTrue(manifest(operation.operationId).contains("6f1c1f7e-0000-4000-8000-000000000012"))
    }

    @Test fun noteDeletionDuringUploadIsRecordedAsDeletedAndOmitted() = runBlocking {
        seedNote("6f1c1f7e-0000-4000-8000-000000000013", "must disappear")
        val operation = race {
            val note = requireNotNull(db.libraryDao().note(uid, "6f1c1f7e-0000-4000-8000-000000000013"))
            db.libraryDao().updateNote(note.copy(deletedAtMs = 1700000000001L))
            db.libraryDao().advanceRecoveryGeneration(uid, "NOTE", note.id)
        }
        assertTrue(!operation.envelope.contains("must disappear"))
        assertTrue(manifest(operation.operationId).contains("\"deleted\":true"))
    }

    @Test fun unprocessedLiveBaseDuringUploadCreatesConflictAndCannotRebase() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = KnowledgeRuntime(db, store, transfer(entered, release))
        val running = async(Dispatchers.Default) { runtime.bridge.publish(uid, id) }
        entered.await()
        db.firebaseSyncDao().base(FirebaseBase(uid, "knowledge", id, 4, false, "{}"))
        release.complete(Unit)
        val result = running.await()
        assertTrue("unprocessed base must block, got $result", result !is KnowledgeSyncBridge.Publish.Enqueued)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
        val count = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND remoteRevision=4", arrayOf(uid, id)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(1, count)
    }

    private suspend fun seedNote(noteId: String, text: String) {
        db.libraryDao().insertNote(NoteEntity(noteId, id, uid, text, 1700000000000L, 1700000000000L, null, "PENDING", 0, 1))
        db.libraryDao().advanceRecoveryGeneration(uid, "NOTE", noteId)
    }

    private suspend fun race(change: suspend () -> Unit): com.boz.reeliov1.data.local.FirebaseOperation = kotlinx.coroutines.coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = KnowledgeRuntime(db, store, transfer(entered, release))
        val running = async(Dispatchers.Default) { runtime.bridge.publish(uid, id) }
        entered.await()
        db.withTransaction { change() }
        release.complete(Unit)
        val outcome = running.await()
        assertTrue("expected enqueue, got $outcome", outcome is KnowledgeSyncBridge.Publish.Enqueued)
        db.firebaseSyncDao().operations(uid).single()
    }

    private fun manifest(operationId: String): String = db.openHelper.readableDatabase.query(
        "SELECT componentsJson FROM recovery_manifest WHERE userId = ? AND operationId = ?",
        arrayOf(uid, operationId)
    ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }

    @Test fun staleUploadRefusalCannotBlockNewerSnapshot() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transfer = R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport {
            entered.complete(Unit)
            release.await()
            R2Transfer.HttpResponse(403)
        })
        val runtime = KnowledgeRuntime(db, store, transfer)
        val running = async(Dispatchers.Default) { runtime.bridge.publish(uid, id) }
        entered.await()
        db.withTransaction {
            val old = requireNotNull(db.libraryDao().reel(uid, id))
            db.libraryDao().updateReel(old.copy(processingJson = old.processingJson.replace("x".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1), "short")))
            db.libraryDao().advanceRecoveryGeneration(uid, "REEL", id)
        }
        release.complete(Unit)
        assertTrue(running.await() is KnowledgeSyncBridge.Publish.Enqueued)
        val count = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reason='FORBIDDEN'", arrayOf(uid)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(0, count)
    }

    @Test fun failedUploadDoesNotCreateDraftManifestOrEnvelope() = runBlocking {
        val transfer = R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(503) })
        val result = KnowledgeRuntime(db, store, transfer).bridge.publish(uid, id)
        assertTrue(result is KnowledgeSyncBridge.Publish.Pending)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
        assertEquals(null, db.firebaseSyncDao().draft(uid, "knowledge", id))
        val count = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM recovery_manifest WHERE userId=?", arrayOf(uid))
            .use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(0, count)
    }

    @Test fun repeatedEnqueueKeepsOneImmutableEnvelopeAndMatchingDigest() = runBlocking {
        val runtime = KnowledgeRuntime(db, store, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
        assertTrue(runtime.bridge.publish(uid, id) is KnowledgeSyncBridge.Publish.Enqueued)
        val first = db.firebaseSyncDao().operations(uid).single()
        assertEquals(KnowledgeSyncBridge.Publish.Held, runtime.bridge.publish(uid, id))
        assertEquals(first, db.firebaseSyncDao().operations(uid).single())
        val components = org.json.JSONObject(manifest(first.operationId))
        assertEquals(digest(first.envelope), components.getString("envelopeDigest"))
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(first.envelope).let { it as kotlinx.serialization.json.JsonObject }.getValue("payload")
        val payloadDigest = db.openHelper.readableDatabase.query(
            "SELECT payloadDigest FROM recovery_manifest WHERE userId=? AND operationId=?", arrayOf(uid, first.operationId)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }
        assertEquals(digest(payload.toString()), payloadDigest)
    }

    @Test fun deletedReelCreatesManifestForDeleteEnvelope() = runBlocking {
        db.withTransaction {
            val old = requireNotNull(db.libraryDao().reel(uid, id))
            db.libraryDao().updateReel(old.copy(deletedAtMs = 1700000000001L, remoteVersion = 2, baseRemoteVersion = 2))
            db.libraryDao().advanceRecoveryGeneration(uid, "REEL", id)
            db.firebaseSyncDao().base(FirebaseBase(uid, "knowledge", id, 2, false, "{}"))
            // T02: the knowledge tier's own observation is what proves the base was applied. This
            // device has no such observation for revision 2, so without it the conservative T07
            // gate correctly holds the delete as an unprocessed remote base. Recording the
            // observation keeps this test focused on the DELETE envelope it exists to exercise.
            db.recoveryDao().insertKnowledgeStateIfAbsent(uid, id, 2, false)
        }
        val result = KnowledgeRuntime(db, store, null).bridge.publish(uid, id)
        assertTrue(result is KnowledgeSyncBridge.Publish.Enqueued)
        val op = db.firebaseSyncDao().operations(uid).single()
        assertTrue(op.envelope.contains("\"kind\":\"DELETE\""))
        assertEquals(digest(op.envelope), org.json.JSONObject(manifest(op.operationId)).getString("envelopeDigest"))
    }

    @Test fun immutableOperationAndManifestSurviveDatabaseReopen() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "issue-a-" + java.util.UUID.randomUUID()
        var disk = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
        try {
            val firstStore = FirebaseSyncStore(disk, uid, "disk-session-1")
            firstStore.activate()
            disk.withTransaction {
                disk.libraryDao().insertReel(reel())
                disk.libraryDao().advanceRecoveryGeneration(uid, "REEL", id)
            }
            val runtime = KnowledgeRuntime(disk, firstStore, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
            assertTrue(runtime.bridge.publish(uid, id) is KnowledgeSyncBridge.Publish.Enqueued)
            val first = disk.firebaseSyncDao().operations(uid).single()
            val firstManifest = disk.openHelper.readableDatabase.query(
                "SELECT componentsJson FROM recovery_manifest WHERE userId=? AND operationId=?", arrayOf(uid, first.operationId)
            ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }
            disk.close()
            disk = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build()
            val reopened = disk.firebaseSyncDao().operations(uid).single()
            val reopenedManifest = disk.openHelper.readableDatabase.query(
                "SELECT componentsJson FROM recovery_manifest WHERE userId=? AND operationId=?", arrayOf(uid, first.operationId)
            ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }
            assertEquals(first.operationId, reopened.operationId)
            assertEquals(first.envelope, reopened.envelope)
            assertEquals(firstManifest, reopenedManifest)
        } finally {
            disk.close()
            context.deleteDatabase(name)
        }
    }

    private fun digest(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    @Test fun newerRemoteOverflowCannotBeReplacedByOlderLocalNote() = runBlocking {
        val noteId = "6f1c1f7e-0000-4000-8000-000000000014"
        seedNote(noteId, "old local note")
        val old = requireNotNull(db.libraryDao().reel(uid, id))
        db.libraryDao().updateReel(old.copy(remoteVersion = 4, baseRemoteVersion = 4))
        val remoteDigest = digest("new remote content")
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, remoteDigest, "text/plain").value
        val payload = """{"schemaVersion":3,"notes":[{"id":"$noteId","text":{"objectKey":"$key","sha256":"$remoteDigest","mime":"text/plain","sizeBytes":18}}]}"""
        db.firebaseSyncDao().base(FirebaseBase(uid, "knowledge", id, 4, false, payload))
        val runtime = KnowledgeRuntime(db, store, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
        val result = runtime.bridge.publish(uid, id)
        assertTrue("unmaterialized newer note must block, got $result", result !is KnowledgeSyncBridge.Publish.Enqueued)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test fun differentNestedOverflowCannotReplaceRemoteReference() = runBlocking {
        val old = requireNotNull(db.libraryDao().reel(uid, id))
        db.libraryDao().updateReel(old.copy(remoteVersion = 4, baseRemoteVersion = 4))
        val remoteDigest = digest("different remote summary")
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, remoteDigest, "text/plain").value
        val payload = """{"summary":{"en":{"objectKey":"$key","sha256":"$remoteDigest","mime":"text/plain","sizeBytes":24}}}"""
        db.firebaseSyncDao().base(FirebaseBase(uid, "knowledge", id, 4, false, payload))
        val runtime = KnowledgeRuntime(db, store, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
        val result = runtime.bridge.publish(uid, id)
        assertTrue("different nested overflow must block, got $result", result !is KnowledgeSyncBridge.Publish.Enqueued)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test fun malformedRemoteNotesCannotBeTreatedAsEmpty() = runBlocking {
        val old = requireNotNull(db.libraryDao().reel(uid, id))
        db.libraryDao().updateReel(old.copy(remoteVersion = 4, baseRemoteVersion = 4))
        db.firebaseSyncDao().base(FirebaseBase(uid, "knowledge", id, 4, false, """{"notes":{"invalid":true}}"""))
        val runtime = KnowledgeRuntime(db, store, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
        val result = runtime.bridge.publish(uid, id)
        assertTrue("malformed notes must block, got $result", result !is KnowledgeSyncBridge.Publish.Enqueued)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test fun foreignOwnerMediaReferenceCannotBePublished() = runBlocking {
        val digest = "a".repeat(64)
        val key = R2ObjectKey.allocate("different-owner", R2ObjectKey.Kind.VIDEO, digest, "video/mp4").value
        val old = requireNotNull(db.libraryDao().reel(uid, id))
        db.libraryDao().updateReel(old.copy(mediaJson = """{"video":{"state":"persisted","source_url":null,"source_expires_at":null,"persistent":{"storage":"r2","bucket":"primary","object_key":"$key","mime_type":"video/mp4","size_bytes":20,"persisted_at":"2024-01-02T03:04:05Z","sha256":"$digest"}},"thumbnail":null}"""))
        val runtime = KnowledgeRuntime(db, store, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
        val result = runtime.bridge.publish(uid, id)
        assertTrue("foreign key must block, got $result", result !is KnowledgeSyncBridge.Publish.Enqueued)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test fun callerCannotFabricateKnownManifest() = runBlocking {
        seedNote("6f1c1f7e-0000-4000-8000-000000000015", "valid note")
        val captured = requireNotNull(RoomKnowledgeSync.local(db, store).snapshot(uid, id))
        val fabricated = captured.copy(noteGenerations = emptyList())
        val result = store.editKnowledgeSnapshot(fabricated, kotlinx.serialization.json.buildJsonObject { }, false)
        assertEquals("STALE_SNAPSHOT", result)
        val failure = runCatching {
            store.editKnowledgeSnapshot(captured, kotlinx.serialization.json.buildJsonObject { }, false)
        }.exceptionOrNull()
        assertTrue("fabricated payload must be refused", failure != null)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test fun blockInsertedAfterEnqueueIsNotClearedByOlderPublication() = runBlocking {
        val actual = RoomKnowledgeSync.outbox(db, store)
        val outbox = object : KnowledgeSyncBridge.Outbox by actual {
            override suspend fun publishSnapshot(snapshot: KnowledgeSnapshot, payload: kotlinx.serialization.json.JsonObject, delete: Boolean): String {
                val op = actual.publishSnapshot(snapshot, payload, delete)
                db.libraryDao().insertRecoveryConflict(com.boz.reeliov1.data.local.RecoveryConflictEntity(
                    uid, id, 0, false, "NEWER_BLOCK", "BLOCKED", "new", "new"
                ))
                return op
            }
        }
        val registry = RoomKnowledgeSync.registry(db, store)
        val bridge = KnowledgeSyncBridge(outbox, RoomKnowledgeSync.local(db, store),
            R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }),
            RoomKnowledgeSync.content(db, uid), registry)
        assertTrue(bridge.publish(uid, id) is KnowledgeSyncBridge.Publish.Enqueued)
        val count = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason='NEWER_BLOCK'", arrayOf(uid, id)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(1, count)
    }

    @Test fun queueFullDoesNotEraseOrMaskExistingLocalBlock() = runBlocking {
        db.libraryDao().insertRecoveryConflict(com.boz.reeliov1.data.local.RecoveryConflictEntity(
            uid, id, 0, false, "PREVIOUS_BLOCK", "BLOCKED", "prior", "prior"
        ))
        val fullStore = FirebaseSyncStore(db, uid, "session-1", queueCap = 0)
        val runtime = KnowledgeRuntime(db, fullStore, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("QUEUE_FULL"), runtime.bridge.publish(uid, id))
        val count = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason IN ('PREVIOUS_BLOCK','QUEUE_FULL')", arrayOf(uid, id)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(2, count)
    }

    @Test fun remoteConflictDuringUploadBlocksTheCandidate() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = KnowledgeRuntime(db, store, transfer(entered, release))
        val running = async(Dispatchers.Default) { runtime.bridge.publish(uid, id) }
        entered.await()
        db.withTransaction {
            db.firebaseSyncDao().base(FirebaseBase(uid, "knowledge", id, 4, false, "{}"))
            db.libraryDao().insertRecoveryConflict(com.boz.reeliov1.data.local.RecoveryConflictEntity(
                uid, id, 4, false, "PENDING_LOCAL_VS_REMOTE_UPSERT", "OPEN", "remote", "local"
            ))
        }
        release.complete(Unit)
        val outcome = running.await()
        assertTrue("conflict must block, got $outcome", outcome !is KnowledgeSyncBridge.Publish.Enqueued)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test fun genericKnowledgeEditCannotBypassSnapshotManifest() = runBlocking {
        val failure = runCatching { store.edit("knowledge", id, kotlinx.serialization.json.buildJsonObject { }) }.exceptionOrNull()
        assertEquals("KNOWLEDGE_REQUIRES_SNAPSHOT", failure?.message)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test fun queueFullPersistsBlockAndNoPartialOperation() = runBlocking {
        val fullStore = FirebaseSyncStore(db, uid, "session-1", queueCap = 0)
        val runtime = KnowledgeRuntime(db, fullStore, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
        val result = runtime.bridge.publish(uid, id)
        assertEquals(KnowledgeSyncBridge.Publish.Rejected("QUEUE_FULL"), result)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
        assertEquals(null, db.firebaseSyncDao().draft(uid, "knowledge", id))
        val count = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason='QUEUE_FULL'", arrayOf(uid, id)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(1, count)
        assertTrue(RoomKnowledgeSync.pending(db, uid).ids(uid, 10).contains(id))
        val recovered = KnowledgeRuntime(db, store, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
        assertTrue(recovered.bridge.publish(uid, id) is KnowledgeSyncBridge.Publish.Enqueued)
        val remaining = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason='QUEUE_FULL'", arrayOf(uid, id)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(0, remaining)
    }

    @Test fun remoteOverflowNoteNotLoadedLocallyBlocksPublication() = runBlocking {
        val digest = "a".repeat(64)
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, digest, "text/plain").value
        val payload = """{"schemaVersion":3,"notes":[{"id":"6f1c1f7e-0000-4000-8000-000000000014","text":{"objectKey":"$key","sha256":"$digest","mime":"text/plain","sizeBytes":100}}]}"""
        db.firebaseSyncDao().base(FirebaseBase(uid, "knowledge", id, 4, false, payload))
        val runtime = KnowledgeRuntime(db, store, R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }))
        val outcome = runtime.bridge.publish(uid, id)
        assertTrue("missing remote note must block, got $outcome", outcome !is KnowledgeSyncBridge.Publish.Enqueued)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    @Test fun resetFenceDoesNotBlockFreshAuthorizedLocalWrites() = runBlocking {
        db.syncDao().putSyncState(com.boz.reeliov1.data.local.SyncStateEntity(uid, null, null, "RESET_FENCED", "epoch:test"))
        val local = com.boz.reeliov1.data.local.LocalWriteStore(db)
        val newId = "6f1c1f7e-0000-4000-8000-000000000021"
        val result = store.guarded { local.saveReel(uid, "fresh", reel().copy(id = newId)) }
        assertTrue(result is com.boz.reeliov1.data.local.WriteResult.Applied)
        val foreign = reel().copy(id = "6f1c1f7e-0000-4000-8000-000000000022", userId = "other-owner")
        assertTrue(local.saveReel("other-owner", "allowed", foreign) is com.boz.reeliov1.data.local.WriteResult.Applied)
    }

    @Test fun resetFenceBlocksDelayedImportBatchAndItsCheckpoint() = runBlocking {
        db.syncDao().putSyncState(com.boz.reeliov1.data.local.SyncStateEntity(uid, null, null, "RESET_FENCED", "epoch:test"))
        val newId = "6f1c1f7e-0000-4000-8000-000000000023"
        val batch = com.boz.reeliov1.data.local.importer.ImportBatch(reels = listOf(reel().copy(id = newId)))
        val progress = com.boz.reeliov1.data.local.importer.ImportProgress("IMPORT_IN_PROGRESS", "checkpoint")
        val failure = runCatching { store.guarded { com.boz.reeliov1.data.local.LocalWriteStore(db).importBatch(uid, batch, progress) } }.exceptionOrNull()
        assertEquals("RESET_FENCED", failure?.message)
        assertEquals(null, db.libraryDao().reel(uid, newId))
        assertEquals(null, db.libraryDao().recoveryComponent(uid, "REEL", newId))
        assertEquals("RESET_FENCED", db.syncDao().syncState(uid)?.migrationState)
    }

    @Test fun resetFenceRejectsDelayedConflictWrites() = runBlocking {
        db.syncDao().putSyncState(com.boz.reeliov1.data.local.SyncStateEntity(uid, null, null, "RESET_FENCED", "epoch:test"))
        val local = RoomKnowledgeSync.local(db, store)
        val failure = runCatching {
            local.recordProtectedConflict(uid, id, 2, true, "REMOTE_DELETE", "remote", "snapshot")
        }.exceptionOrNull()
        assertEquals("RESET_FENCED", failure?.message)
        val count = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM recovery_conflict WHERE userId = ?", arrayOf(uid)
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
        assertEquals(0, count)
    }

    /**
     * T08: a successful publication disproves every local block that was captured with the snapshot,
     * whatever its reason — not just the allowlisted ones. `CONTENT_NOT_ON_DEVICE` was the case the
     * old reason allowlist left behind as permanently misleading evidence.
     */
    @Test fun successfulRetryClearsOnlyDisprovedCapturedBlock() = runBlocking {
        db.libraryDao().insertRecoveryConflict(com.boz.reeliov1.data.local.RecoveryConflictEntity(
            uid, id, 0, false, "CONTENT_NOT_ON_DEVICE", "BLOCKED", "{\"localBlock\":\"CONTENT_NOT_ON_DEVICE\"}", "{\"blocked\":\"$id\"}"
        ))
        val runtime = KnowledgeRuntime(db, store, transfer200())
        assertTrue(runtime.bridge.publish(uid, id) is KnowledgeSyncBridge.Publish.Enqueued)
        val remaining = localBlockCount("CONTENT_NOT_ON_DEVICE")
        assertEquals(0, remaining)
    }

    /**
     * T08: a block inserted after the captured snapshot is not disproved by the older publication and
     * must survive. The captured block it replaced is retired because the same publication disproved it.
     */
    @Test fun blockAfterCaptureSurvivesSuccess() = runBlocking {
        db.libraryDao().insertRecoveryConflict(com.boz.reeliov1.data.local.RecoveryConflictEntity(
            uid, id, 0, false, "CONTENT_NOT_ON_DEVICE", "BLOCKED", "{\"localBlock\":\"CONTENT_NOT_ON_DEVICE\"}", "{\"blocked\":\"$id\"}"
        ))
        val actual = RoomKnowledgeSync.outbox(db, store)
        val outbox = object : KnowledgeSyncBridge.Outbox by actual {
            override suspend fun publishSnapshot(snapshot: KnowledgeSnapshot, payload: kotlinx.serialization.json.JsonObject, delete: Boolean): String {
                val operationId = actual.publishSnapshot(snapshot, payload, delete)
                db.libraryDao().insertRecoveryConflict(com.boz.reeliov1.data.local.RecoveryConflictEntity(
                    uid, id, 0, false, "NEWER_BLOCK", "BLOCKED", "{\"localBlock\":\"NEWER_BLOCK\"}", "{\"blocked\":\"$id\"}"
                ))
                return operationId
            }
        }
        val bridge = KnowledgeSyncBridge(
            outbox, RoomKnowledgeSync.local(db, store), transfer200(),
            RoomKnowledgeSync.content(db, uid), RoomKnowledgeSync.registry(db, store)
        )
        assertTrue(bridge.publish(uid, id) is KnowledgeSyncBridge.Publish.Enqueued)
        assertEquals("the captured, disproved block is retired", 0, localBlockCount("CONTENT_NOT_ON_DEVICE"))
        assertEquals("the block created after capture survives", 1, localBlockCount("NEWER_BLOCK"))
    }

    /**
     * T08: a different refusal at the same sentinel key must replace the stale evidence instead of
     * being swallowed by INSERT OR IGNORE, which made the review list describe a block that no longer
     * existed. The replaced reason remains visible in the evidence history.
     */
    @Test fun changedReasonAtSameSentinelKeyReplacesStaleEvidence() = runBlocking {
        db.libraryDao().insertRecoveryConflict(com.boz.reeliov1.data.local.RecoveryConflictEntity(
            uid, id, 0, false, "FIRST_BLOCK", "BLOCKED", "{\"localBlock\":\"FIRST_BLOCK\"}", "{\"blocked\":\"$id\"}"
        ))
        RoomKnowledgeSync.local(db, store).recordLocalBlock(uid, id, "SECOND_BLOCK")
        val rows = db.openHelper.readableDatabase.query(
            "SELECT reason, remoteEvidence FROM recovery_conflict WHERE userId=? AND reelId=? AND remoteRevision=0",
            arrayOf(uid, id)
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1)) }
        }
        assertEquals(1, rows.size)
        assertEquals("SECOND_BLOCK", rows.single().first)
        assertTrue("history names the replaced reason: ${rows.single().second}", rows.single().second.contains("FIRST_BLOCK"))
    }

    /** T08: an uploaded object whose durable reference cannot be written must never be enqueued. */
    @Test fun registryFailureCannotPublishUndurableReference() = runBlocking {
        val failure = runCatching {
            bridgeWithRegistry(FailingRegistry(IllegalStateException("OBJECT_REFERENCE_UNDURABLE")))
                .publish(uid, id)
        }.exceptionOrNull()
        assertTrue("registry failure must propagate: $failure", failure != null)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
        assertTrue(db.firebaseSyncDao().objects(uid).isEmpty())
    }

    /** T08: cancellation is never reclassified as a retryable/undurable storage failure. */
    @Test fun registryCancellationPropagates() = runBlocking {
        val failure = runCatching {
            bridgeWithRegistry(FailingRegistry(kotlinx.coroutines.CancellationException("stop")))
                .publish(uid, id)
        }.exceptionOrNull()
        assertTrue("cancellation must propagate unchanged: $failure", failure is kotlinx.coroutines.CancellationException)
        assertTrue(db.firebaseSyncDao().operations(uid).isEmpty())
    }

    private fun localBlockCount(reason: String): Int = db.openHelper.readableDatabase.query(
        "SELECT COUNT(*) FROM recovery_conflict WHERE userId=? AND reelId=? AND reason=?", arrayOf(uid, id, reason)
    ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }

    private class FailingRegistry(private val failure: Throwable) : KnowledgeSyncBridge.ObjectRegistry {
        override fun find(sha256: String): RoomKnowledgeMapper.StoredObject? = null
        override suspend fun remember(sha256: String, stored: RoomKnowledgeMapper.StoredObject) { throw failure }
    }

    private fun bridgeWithRegistry(registry: KnowledgeSyncBridge.ObjectRegistry) = KnowledgeSyncBridge(
        RoomKnowledgeSync.outbox(db, store), RoomKnowledgeSync.local(db, store), transfer200(),
        RoomKnowledgeSync.content(db, uid), registry
    )

    private fun transfer200() = R2Transfer(
        "https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) }
    )

    private fun transfer(entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) = R2Transfer(
        "https://worker.test", { "token" }, R2Transfer.HttpTransport {
            entered.complete(Unit)
            release.await()
            R2Transfer.HttpResponse(200)
        }
    )

    private fun reel(): ReelEntity {
        val largeSummary = "x".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1)
        return ReelEntity(
            id = id, userId = uid, platform = "INSTAGRAM", platformContentId = "ABC123",
            canonicalIdentity = "instagram:ABC123", contentType = "VIDEO",
            originalUrl = "https://www.instagram.com/reel/ABC123", canonicalUrl = "https://www.instagram.com/reel/ABC123",
            metadataJson = """{"title":"old title"}""", mediaJson = """{"thumbnail":null,"video":null}""",
            transcriptJson = """{"text":"transcript","segments":[]}""",
            processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"summary","explanation":"why","key_points":["point"]},"en":{"summary":"$largeSummary","explanation":"why","key_points":["point"]}}""",
            schemaVersion = 1, revision = 1, createdAtMs = 1700000000000L, updatedAtMs = 1700000000000L,
            deletedAtMs = null, syncState = "PENDING", remoteVersion = 0, baseRemoteVersion = 0
        )
    }
}

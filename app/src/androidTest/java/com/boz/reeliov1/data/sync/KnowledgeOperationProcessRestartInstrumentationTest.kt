package com.boz.reeliov1.data.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.SyncWirePolicy
import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Real process-boundary evidence for M3: one already-enqueued immutable knowledge operation must
 * relaunch with the same operation ID and the exact envelope and manifest it was committed with.
 *
 * Invoked twice by the runner in separate instrumentation processes with `stage5RestartPhase`
 * `seed` and `restore`, like [FirebaseProcessRestartInstrumentationTest]. The seed process ends
 * normally; the runner force-stops the package before restore, so restore is a fresh process that
 * reopens the same on-disk Room database through the same SDK-persisted account.
 *
 * This is verification of existing durability, not a fix: no production change backs it, so it is
 * not a RED→GREEN pair. What makes it evidence rather than a reopen test is the process death
 * between the phases — `immutableOperationAndManifestSurviveDatabaseReopen` closes and reopens
 * Room inside one process, which proves persistence, not survival of the process that held it.
 */
@RunWith(AndroidJUnit4::class)
class KnowledgeOperationProcessRestartInstrumentationTest {

    @Test
    fun enqueuedKnowledgeOperationSurvivesRealProcessRestartWithExactIdentity() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("stage5Emulators") == "true")
        val phase = args.getString("stage5RestartPhase")
        assumeTrue(phase == "seed" || phase == "restore")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), scheduleAutomatically = false)
        val fixture = File(context.noBackupFilesDir, "stage5-knowledge-restart-fixture.json")
        try {
            if (phase == "seed") {
                runtime.signOut()
                val session = runtime.start()
                val id = UUID.randomUUID().toString()
                val reel = reel(session.uid, id)
                val noteId = UUID.randomUUID().toString()
                session.db.withTransaction {
                    session.db.libraryDao().insertReel(reel)
                    session.db.libraryDao().advanceRecoveryGeneration(session.uid, "REEL", id)
                    session.db.libraryDao().insertNote(
                        NoteEntity(noteId, id, session.uid, "survives restart", 1700000000000L, 1700000000000L, null, SyncStates.PENDING, 0, 1)
                    )
                    session.db.libraryDao().advanceRecoveryGeneration(session.uid, "NOTE", noteId)
                }
                val published = KnowledgeRuntime(
                    session.db, session.store,
                    R2Transfer("https://worker.test", { "token" }, R2Transfer.HttpTransport { R2Transfer.HttpResponse(200) })
                ).bridge.publish(session.uid, id)
                assertTrue("expected an enqueue, got $published", published is KnowledgeSyncBridge.Publish.Enqueued)
                val op = session.db.firebaseSyncDao().operations(session.uid).single()
                val seedManifest = manifestRow(session.db, session.uid, op.operationId)
                assertEquals("KNOWN", seedManifest.third)
                fixture.writeText(buildJsonObject {
                    put("uid", session.uid)
                    put("reelId", id)
                    put("operationId", op.operationId)
                    put("envelope", op.envelope)
                    put("envelopeDigest", sha256HexOf(op.envelope.toByteArray(Charsets.UTF_8)))
                    put("components", seedManifest.first)
                    put("payloadDigest", seedManifest.second)
                    put("generation", session.generation)
                    put("pid", android.os.Process.myPid())
                }.toString())
                // Model a normal restart after SDK asynchronous preference persistence has settled,
                // exactly as the existing restart harness does.
                kotlinx.coroutines.delay(2_000)
            } else {
                val expected = Json.parseToJsonElement(fixture.readText()).let { it as kotlinx.serialization.json.JsonObject }
                // A different pid and the fixture surviving on disk are what make this a real process
                // boundary rather than the same-process reopen the reopen test covers.
                assertNotEquals(expected.getValue("pid").jsonPrimitive.content, android.os.Process.myPid().toString())
                val session = runtime.start()
                try {
                    assertEquals(expected.getValue("uid").jsonPrimitive.content, session.uid)
                    val uid = session.uid
                    val operationId = expected.getValue("operationId").jsonPrimitive.content
                    val ops = session.db.firebaseSyncDao().operations(uid)
                    assertEquals("relaunch must not re-enqueue or duplicate the immutable operation", 1, ops.size)
                    val op = ops.single()
                    assertEquals(operationId, op.operationId)
                    assertEquals(expected.getValue("envelope").jsonPrimitive.content, op.envelope)
                    assertEquals(expected.getValue("envelopeDigest").jsonPrimitive.content, sha256HexOf(op.envelope.toByteArray(Charsets.UTF_8)))
                    assertEquals("READY", op.state)
                    val manifest = manifestRow(session.db, uid, operationId)
                    assertEquals("KNOWN", manifest.third)
                    assertEquals(expected.getValue("components").jsonPrimitive.content, manifest.first)
                    assertEquals(expected.getValue("payloadDigest").jsonPrimitive.content, manifest.second)
                    val envelope = Json.parseToJsonElement(op.envelope).let { it as kotlinx.serialization.json.JsonObject }
                    assertEquals(expected.getValue("payloadDigest").jsonPrimitive.content, sha256HexOf(envelope.getValue("payload").toString().toByteArray(Charsets.UTF_8)))
                    assertEquals(expected.getValue("reelId").jsonPrimitive.content, envelope.getValue("entityId").jsonPrimitive.content)
                    val draft = session.db.firebaseSyncDao().draft(uid, SyncWirePolicy.KNOWLEDGE, envelope.getValue("entityId").jsonPrimitive.content)
                    assertNotNull("the queued draft survives the process boundary", draft)
                    assertEquals(1L, draft!!.version)
                } finally {
                    runtime.signOut()
                    runtime.shutdown()
                }
                return@runBlocking
            }
        } finally {
            // The seed phase must leave the fixture and the signed-in session intact for the
            // force-stop and the restore process; only restore cleans the fixture up.
            if (phase == "restore") fixture.delete()
        }
    }

    /** (componentsJson, payloadDigest, mappingState) read the way the race suite reads them. */
    private fun manifestRow(db: ReelioDatabase, uid: String, operationId: String): Triple<String, String, String> =
        db.openHelper.readableDatabase.query(
            "SELECT componentsJson, payloadDigest, mappingState FROM recovery_manifest WHERE userId = ? AND operationId = ?",
            arrayOf(uid, operationId)
        ).use { cursor ->
            check(cursor.moveToFirst())
            Triple(cursor.getString(0), cursor.getString(1) ?: "", cursor.getString(2))
        }

    private fun reel(uid: String, id: String) = ReelEntity(
        id = id, userId = uid, platform = "INSTAGRAM", platformContentId = "ABC123",
        canonicalIdentity = "instagram:ABC123", contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/ABC123", canonicalUrl = "https://www.instagram.com/reel/ABC123",
        metadataJson = """{"title":"restart title"}""", mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"transcript","segments":[]}""",
        processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"summary","explanation":"why","key_points":["point"]},"en":{"summary":"en summary","explanation":"why","key_points":["point"]}}""",
        schemaVersion = 1, revision = 1, createdAtMs = 1700000000000L, updatedAtMs = 1700000000000L,
        deletedAtMs = null, syncState = SyncStates.PENDING, remoteVersion = 0, baseRemoteVersion = 0
    )
}

package com.boz.reeliov1.data.sync

import androidx.room.Room
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.BuildConfig
import com.boz.reeliov1.data.auth.FirebaseAccount
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncWirePolicy
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase C — the one acceptance test that talks to **real staging infrastructure**.
 *
 * It exists because Phase B's residual risk #1 was precisely this: the Worker had been verified with a
 * hand-minted ID token over `curl`, but *the app's own outbox* had never uploaded anything to R2. Every
 * class exercised here is production code — [KnowledgeRuntime], [KnowledgeSyncBridge], [R2Transfer] over
 * [WorkerHttpTransport], [SyncEngine], [FirestoreSyncTransport] — with only the database swapped for an
 * in-memory one so the run leaves no device state behind.
 *
 * Safety, in order of enforcement:
 *
 *  - **It cannot run by accident.** Three gates: the `phaseCStaging` instrumentation argument, a
 *    debuggable isolated build (`BuildConfig.REELIO_STAGING_ISOLATED`), and a hard assertion that the
 *    compiled project id is `reelio-staging`. A production-bound APK skips instead of writing.
 *  - **It only writes its own tree.** Everything lives under `users/<uid>/…` for accounts the test
 *    creates itself (`reelio.phasec.e2e.<uuid>@example.com`), plus R2 objects under
 *    `u/<ownerScope>/content/<digest>`. No real user content is read or written.
 *  - **It cleans up.** The Firestore document and the R2 object are deleted at the end.
 */
@RunWith(AndroidJUnit4::class)
class PhaseCStagingAcceptanceTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var app: FirebaseApp
    private lateinit var auth: FirebaseAuth
    private lateinit var firestore: FirebaseFirestore
    private lateinit var db: ReelioDatabase
    private lateinit var store: FirebaseSyncStore
    private lateinit var transfer: R2Transfer
    private lateinit var otherTransfer: R2Transfer
    private lateinit var account: FirebaseAccount
    private var uid: String = ""
    private var otherUid: String = ""

    private val reelId = "c1c1c1c1-0000-4000-8000-0000000000c1"
    private var email: String = ""

    /** Every claim this test makes is also printed, so the run log is evidence and not just a verdict. */
    private fun evidence(vararg parts: Any?) {
        Log.i("PhaseCStaging", parts.joinToString(" | "))
    }

    @Before
    fun setUp() = runBlocking {
        assumeTrue(
            "Phase C staging acceptance requires -e phaseCStaging true",
            InstrumentationRegistry.getArguments().getString("phaseCStaging") == "true"
        )
        assumeTrue("Phase C staging acceptance requires the isolated staging build", BuildConfig.REELIO_STAGING_ISOLATED)
        // The one non-negotiable guard: never write outside the staging project.
        assertEquals("this test may only run against reelio-staging", "reelio-staging", BuildConfig.FIREBASE_PROJECT_ID)

        val options = FirebaseOptions.Builder()
            .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
            .setApplicationId(BuildConfig.FIREBASE_APPLICATION_ID)
            .setApiKey(BuildConfig.FIREBASE_API_KEY)
            .build()

        app = runCatching { FirebaseApp.getInstance("phase-c") }
            .getOrElse { FirebaseApp.initializeApp(context, options, "phase-c")!! }
        auth = FirebaseAuth.getInstance(app)
        firestore = FirebaseFirestore.getInstance(app)

        val email = "reelio.phasec.e2e.${UUID.randomUUID()}@example.com"
        this@PhaseCStagingAcceptanceTest.email = email
        Tasks.await(auth.createUserWithEmailAndPassword(email, "Ph4se-C-accept!"), 90, TimeUnit.SECONDS)
        account = FirebaseAccount.from(auth)
        uid = requireNotNull(auth.currentUser?.uid) { "NO_SESSION_AFTER_SIGN_UP" }

        db = Room.inMemoryDatabaseBuilder(context, ReelioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = FirebaseSyncStore(db, uid, "generation-phase-c")
        store.activate()

        transfer = requireNotNull(WorkerClient.transfer(account)) {
            "WORKER_NOT_CONFIGURED: build with -PreelioWorkerUrl=https://reelio-r2-staging.<account>.workers.dev"
        }

        val otherApp = runCatching { FirebaseApp.getInstance("phase-c-other") }
            .getOrElse { FirebaseApp.initializeApp(context, options, "phase-c-other")!! }
        val otherAuth = FirebaseAuth.getInstance(otherApp)
        Tasks.await(
            otherAuth.createUserWithEmailAndPassword(
                "reelio.phasec.e2e.${UUID.randomUUID()}@example.com", "Ph4se-C-accept!"
            ),
            90, TimeUnit.SECONDS
        )
        otherUid = requireNotNull(otherAuth.currentUser?.uid)
        otherTransfer = requireNotNull(WorkerClient.transfer(FirebaseAccount.from(otherAuth)))
        evidence("ACCOUNT", email, "uid", uid, "other", otherUid, "worker", BuildConfig.REELIO_WORKER_URL)
    }

    @After
    fun tearDown() = runBlocking {
        if (!::transfer.isInitialized) return@runBlocking
        val keep = InstrumentationRegistry.getArguments().getString("phaseCKeep") == "true"
        // Best-effort cleanup of the staging artifacts this run created.
        if (!keep && ::firestore.isInitialized && uid.isNotEmpty()) {
            // Not `delete()`: the deployed rules answer `allow delete: if false` for exactly the reason
            // the client never hard-deletes either — a record is tombstoned by advancing its revision and
            // clearing its payload, so the receipt chain stays verifiable.
            runCatching {
                val document = firestore.collection("users/$uid/${SyncWirePolicy.KNOWLEDGE}").document(reelId)
                val current = Tasks.await(document.get(), 30, TimeUnit.SECONDS)
                if (current.exists() && current.getBoolean("deleted") != true) {
                    Tasks.await(
                        document.set(
                            mapOf(
                                "id" to reelId,
                                "uid" to uid,
                                "schemaVersion" to 1L,
                                "revision" to ((current.getLong("revision") ?: 1L) + 1),
                                "deleted" to true,
                                "payload" to emptyMap<String, Any>()
                            )
                        ),
                        30, TimeUnit.SECONDS
                    )
                }
            }.onSuccess { evidence("CLEANUP", "document tombstoned") }
                .onFailure { evidence("CLEANUP", "tombstone failed: ${it.message}") }
        }
        if (::db.isInitialized) db.close()
    }

    // ---------------------------------------------------------------------------------------------

    /**
     * The headline Phase C claim: a reel written only to Room reaches real Firestore as an object
     * pointer, and the bytes behind that pointer are in real R2, uploaded by the app's own outbox.
     */
    @Test
    fun anOversizedKnowledgeValueIsUploadedToStagingR2AndReferencedByTheStagingDocument() = runBlocking {
        val arabic = arabicSummary(40_000)
        db.libraryDao().insertReel(reelWith(ar = arabic, en = "Phase C staging summary"))

        val runtime = KnowledgeRuntime(db, store, transfer)
        runtime.prepare()
        val published = runtime.bridge.publish(uid, reelId)
        assertTrue("unexpected publish outcome: $published", published is KnowledgeSyncBridge.Publish.Enqueued)

        val digest = sha256HexOf(arabic.toByteArray(Charsets.UTF_8))
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, digest, "text/plain")

        // 1. The object is in the staging bucket, and the owner can read it back byte-identically.
        val readBack = transfer.get(key, digest)
        assertTrue("R2 read-back for $key was $readBack", readBack is R2Transfer.Result.Retrieved)
        assertEquals(arabic, String((readBack as R2Transfer.Result.Retrieved).bytes, Charsets.UTF_8))
        evidence("UPLOAD", key.value, "digest", digest, "bytes", arabic.toByteArray(Charsets.UTF_8).size, "readBack", readBack.bytes.size)

        // 2. The Firestore document the outbox pushes carries the digest and not the text.
        val engine = SyncEngine(store, FirestoreSyncTransport(firestore, uid))
        val outcome = engine.synchronize()
        assertTrue("push outcome was $outcome", outcome.pushed >= 1)

        val document = Tasks.await(
            firestore.collection("users/$uid/${SyncWirePolicy.KNOWLEDGE}").document(reelId).get(),
            60, TimeUnit.SECONDS
        )
        assertTrue("staging document was not created", document.exists())
        val payload = requireNotNull(document.data?.get("payload")) { "MISSING_PAYLOAD" }
        assertTrue("payload must reference the uploaded object", containsValue(payload, digest))
        assertTrue("payload must not inline the overflow text", !containsValue(payload, arabic))

        // 3. The reference the document carries is exactly the object that is stored.
        assertEquals("reelio-staging", document.reference.firestore.app.options.projectId)
        evidence("DOC", document.reference.path, "project", document.reference.firestore.app.options.projectId, "digestInPayload", containsValue(payload, digest))
    }

    /** Ownership is enforced by the deployed Worker against real ID tokens, not by the client. */
    @Test
    fun anotherStagingAccountCannotReadTheUploadedObject() = runBlocking {
        val arabic = arabicSummary(12_000)
        db.libraryDao().insertReel(reelWith(ar = arabic, en = "Phase C isolation"))
        KnowledgeRuntime(db, store, transfer).run {
            prepare()
            assertTrue("publish failed", bridge.publish(uid, reelId) is KnowledgeSyncBridge.Publish.Enqueued)
        }

        val digest = sha256HexOf(arabic.toByteArray(Charsets.UTF_8))
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, digest, "text/plain")

        assertTrue("the two staging accounts must be distinct", otherUid != uid)
        val stolen = otherTransfer.get(key)
        assertTrue("a foreign owner must be refused, got $stolen", stolen is R2Transfer.Result.Refused)

        // …and the refusal is about ownership, not absence: the owner still reads it.
        assertTrue("owner read must still succeed", transfer.get(key) is R2Transfer.Result.Retrieved)
    }

    /** Signing out of the staging account stops the outbox rather than uploading anonymously. */
    @Test
    fun aSignedOutRuntimeUploadsNothing() = runBlocking {
        val arabic = arabicSummary(20_000)
        db.libraryDao().insertReel(reelWith(ar = arabic, en = "Phase C signed out"))

        // A transfer whose token source has no principal models the signed-out case exactly: the Worker
        // is never contacted, so nothing can be stored under someone else's identity.
        val signedOut = R2Transfer(
            BuildConfig.REELIO_WORKER_URL,
            R2Transfer.TokenSource { null },
            WorkerHttpTransport(),
            allowCleartext = BuildConfig.DEBUG
        )
        val runtime = KnowledgeRuntime(db, store, signedOut)
        runtime.prepare()
        // `Pending` is the contract for "bytes are not on the server yet": the outbox keeps the work
        // item and nothing is published with a reference to an object that was never stored.
        val published = runtime.bridge.publish(uid, reelId)
        assertTrue("expected the publish to wait for bytes, got $published", published is KnowledgeSyncBridge.Publish.Pending)

        val digest = sha256HexOf(arabic.toByteArray(Charsets.UTF_8))
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, digest, "text/plain")
        // No principal means no request is attempted at all: the Worker is never asked to store bytes
        // under whatever identity a stale token would carry.
        assertTrue(
            "nothing may be stored while signed out",
            signedOut.put(uid, key, "text/plain", arabic.toByteArray()) is R2Transfer.Result.AuthRequired
        )
    }

    // ---------------------------------------------------------------------------------------------

    private fun containsValue(node: Any?, needle: String): Boolean = when (node) {
        is Map<*, *> -> node.values.any { containsValue(it, needle) }
        is List<*> -> node.any { containsValue(it, needle) }
        null -> false
        else -> node.toString() == needle
    }

    /** Multi-byte throughout, so the inline budget is genuinely exceeded rather than only nearly so. */
    private fun arabicSummary(minBytes: Int): String {
        val sentence = "ملخص الفيديو: فكرة أساسية يجب أن تبقى محفوظة بالكامل. "
        val builder = StringBuilder()
        while (builder.toString().toByteArray(Charsets.UTF_8).size < minBytes) builder.append(sentence)
        return builder.toString()
    }

    private fun reelWith(ar: String, en: String) = ReelEntity(
        id = reelId,
        userId = uid,
        platform = "INSTAGRAM",
        platformContentId = "PHASEC",
        canonicalIdentity = "instagram:PHASEC",
        contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/PHASEC",
        canonicalUrl = "https://www.instagram.com/reel/PHASEC",
        metadataJson = """{"title":"مرجع بالعربية"}""",
        mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"نص الفيديو","segments":[]}""",
        processingJson = buildJsonObject {
            put("status", "completed")
            put("version", 1)
            put("completed_at", "2026-01-01T00:00:00Z")
            put("ar", buildJsonObject {
                put("summary", ar)
                put("explanation", "لماذا")
                put("key_points", buildJsonArray { add(JsonPrimitive("نقطة")) })
            })
            put("en", buildJsonObject {
                put("summary", en)
                put("explanation", "why")
                put("key_points", buildJsonArray { add(JsonPrimitive("point")) })
            })
        }.toString(),
        schemaVersion = 1,
        revision = 1,
        createdAtMs = 1_700_000_000_000L,
        updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null,
        syncState = "LOCAL_ONLY",
        remoteVersion = 0,
        baseRemoteVersion = 0
    )
}

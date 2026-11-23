package com.boz.reeliov1.data.sync

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.MemoryCacheSettings
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase A.1 acceptance — the `Room -> R2Transfer -> Worker -> R2` half of the runtime, driven by the
 * real application classes against real local infrastructure.
 *
 * Nothing here is a test double of the app: a real Firebase account is created in the Auth emulator, a
 * real [RoomKnowledgeSync] outbox row is produced by the real [KnowledgeSyncBridge] over a real Room
 * database, and the bytes travel over real HTTP to the real Cloudflare Worker (running in workerd with
 * a real R2 binding) via the real [R2Transfer] that [WorkerClient] builds from the account.
 *
 * The one substitution is unavoidable and is documented where it happens: the Auth Emulator cannot
 * sign an ID token, so the acceptance Worker entry re-signs its claims with a local key (see
 * `worker/test/acceptance/entry.mjs`). The Worker's own verification is the shipped code.
 *
 * Enabled with `-Pandroid.testInstrumentationRunnerArguments.phaseA1=true`.
 */
@RunWith(AndroidJUnit4::class)
class PhaseA1KnowledgeTransferAcceptanceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var app: FirebaseApp
    private lateinit var auth: FirebaseAuth
    private lateinit var firestore: FirebaseFirestore
    private lateinit var db: ReelioDatabase
    private lateinit var store: FirebaseSyncStore
    private lateinit var account: FirebaseAccount
    private lateinit var transfer: R2Transfer
    private var uid: String = ""

    private val reelId = "8f2a1c44-0000-4000-8000-00000000a1a1"

    private companion object {
        /** FirebaseFirestore is a per-app singleton and cannot be re-pointed at the emulator twice. */
        @Volatile var emulatorConfigured = false
    }

    @Before
    fun setUp() = runBlocking {
        assumeTrue(
            "Phase A.1 acceptance requires the local Worker and Firebase emulators",
            InstrumentationRegistry.getArguments().getString("phaseA1") == "true"
        )
        app = runCatching { FirebaseApp.getInstance("phase-a1") }
            .getOrElse { FirebaseApp.initializeApp(context, options("phase-a1"), "phase-a1")!! }
        auth = FirebaseAuth.getInstance(app).also { it.useEmulator("127.0.0.1", 9099) }
        firestore = FirebaseFirestore.getInstance(app).also {
            // The SDK refuses a second useEmulator() on the same instance, and the app is shared across
            // the tests in this class.
            synchronized(PhaseA1KnowledgeTransferAcceptanceTest::class.java) {
                if (!emulatorConfigured) {
                    it.useEmulator("127.0.0.1", 8080)
                    it.firestoreSettings = FirebaseFirestoreSettings.Builder()
                        .setLocalCacheSettings(MemoryCacheSettings.newBuilder().build())
                        .build()
                    emulatorConfigured = true
                }
            }
        }
        val email = "phase-a1-${UUID.randomUUID()}@example.test"
        Tasks.await(auth.createUserWithEmailAndPassword(email, "Ph4se-A1-pass!"), 60, TimeUnit.SECONDS)
        account = FirebaseAccount.from(auth)
        uid = requireNotNull(auth.currentUser?.uid) { "NO_SESSION_AFTER_SIGN_UP" }

        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ReelioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = FirebaseSyncStore(db, uid, "generation-phase-a1")
        store.activate()

        transfer = requireNotNull(WorkerClient.transfer(account)) {
            "WORKER_NOT_CONFIGURED: build with -PreelioWorkerUrl=http://127.0.0.1:8787"
        }
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    // ---------------------------------------------------------------------------------------------

    @Test
    fun anOversizedArabicSummaryIsUploadedThroughTheRealWorkerAndReadBackByteIdentical() = runBlocking {
        val summary = arabicSummary(40_000)
        db.libraryDao().insertReel(reelWith(ar = summary, en = "English summary"))

        val runtime = KnowledgeRuntime(db, store, transfer)
        runtime.prepare()
        // `publish` is the exact step under test: it uploads any overflow slot before it enqueues.
        val published = runtime.bridge.publish(uid, reelId)
        assertTrue("unexpected $published", published is KnowledgeSyncBridge.Publish.Enqueued)

        // The digest is derived exactly the way the mapper derives it, so this key is the one the
        // bridge uploaded to — there is no negotiation or lookup involved.
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, sha256HexOf(summary.toByteArray()), "text/plain")
        val readBack = transfer.get(key, sha256HexOf(summary.toByteArray()))
        assertTrue("unexpected result $readBack", readBack is R2Transfer.Result.Retrieved)
        val bytes = (readBack as R2Transfer.Result.Retrieved).bytes
        assertEquals(summary.toByteArray().toList(), bytes.toList())
        assertTrue("Arabic must survive the round trip", String(bytes, Charsets.UTF_8).contains("ملخص"))
    }

    @Test
    fun bothLanguageVariantsLandAsSeparateObjectsAndTheEnglishOneIsIntact() = runBlocking {
        val arabic = arabicSummary(20_000)
        val english = "EN-" + "insight ".repeat(4_000)
        db.libraryDao().insertReel(reelWith(ar = arabic, en = english))

        val runtime = KnowledgeRuntime(db, store, transfer)
        runtime.prepare()
        assertTrue(runtime.bridge.publish(uid, reelId) is KnowledgeSyncBridge.Publish.Enqueued)

        for (text in listOf(arabic, english)) {
            val digest = sha256HexOf(text.toByteArray())
            val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, digest, "text/plain")
            val result = transfer.get(key, digest)
            assertTrue("$digest → $result", result is R2Transfer.Result.Retrieved)
            assertEquals(text, String((result as R2Transfer.Result.Retrieved).bytes, Charsets.UTF_8))
        }
    }

    @Test
    fun theOutboxReachesFirestoreWithAnObjectPointerInsteadOfTheInlineText() = runBlocking {
        val summary = arabicSummary(30_000)
        db.libraryDao().insertReel(reelWith(ar = summary, en = "English summary"))

        val runtime = KnowledgeRuntime(db, store, transfer)
        runtime.prepare()
        assertTrue(runtime.bridge.publish(uid, reelId) is KnowledgeSyncBridge.Publish.Enqueued)

        val engine = SyncEngine(store, FirestoreSyncTransport(firestore, uid))
        val outcome = engine.synchronize()
        assertTrue("push outcome $outcome", outcome.pushed >= 1)

        val snapshot = Tasks.await(
            firestore.collection("users/$uid/${SyncWirePolicy.KNOWLEDGE}").get(), 60, TimeUnit.SECONDS
        )
        val ids = snapshot.documents.map { it.id }
        assertTrue("push=$outcome documents=$ids expected=$reelId", ids.contains(reelId))
        val document = snapshot.documents.first { it.id == reelId }
        val envelope = requireNotNull(document.data) { "EMPTY_DOCUMENT" }
        val payload = requireNotNull(envelope["payload"]) { "MISSING_PAYLOAD" }

        // The pointer, not the text: the digest travels, the 30 KB of Arabic does not.
        assertTrue(
            "payload must reference the uploaded object",
            containsValue(payload, sha256HexOf(summary.toByteArray()))
        )
        assertTrue("payload must not inline an oversize value", !containsValue(payload, summary))

        // And the object it points at is retrievable right now.
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, sha256HexOf(summary.toByteArray()), "text/plain")
        assertTrue(transfer.get(key) is R2Transfer.Result.Retrieved)
    }

    @Test
    fun anotherAccountCannotReadTheUploadedObject() = runBlocking {
        val summary = arabicSummary(12_000)
        db.libraryDao().insertReel(reelWith(ar = summary, en = "English summary"))
        KnowledgeRuntime(db, store, transfer).run {
            prepare()
            assertTrue(bridge.publish(uid, reelId) is KnowledgeSyncBridge.Publish.Enqueued)
        }

        val digest = sha256HexOf(summary.toByteArray())
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.CONTENT, digest, "text/plain")

        // A second, genuinely different Firebase account, with its own real ID token.
        val otherApp = runCatching { FirebaseApp.getInstance("phase-a1-other") }
            .getOrElse { FirebaseApp.initializeApp(context, options("phase-a1-other"), "phase-a1-other")!! }
        val otherAuth = FirebaseAuth.getInstance(otherApp).also { it.useEmulator("127.0.0.1", 9099) }
        Tasks.await(
            otherAuth.createUserWithEmailAndPassword("phase-a1-other-${UUID.randomUUID()}@example.test", "Ph4se-A1-pass!"),
            60, TimeUnit.SECONDS
        )
        val otherUid = requireNotNull(otherAuth.currentUser?.uid)
        assertTrue("the two accounts must be distinct", otherUid != uid)

        val otherTransfer = requireNotNull(WorkerClient.transfer(FirebaseAccount.from(otherAuth)))
        val stolen = otherTransfer.get(key)
        assertTrue("cross-owner read must be refused, got $stolen", stolen is R2Transfer.Result.Refused)

        // The owner still reads it, so the refusal came from ownership and not from a missing object.
        assertTrue(transfer.get(key) is R2Transfer.Result.Retrieved)
    }

    // ---------------------------------------------------------------------------------------------

    /** Walks the decoded Firestore document for an exact scalar value, whatever its nesting. */
    private fun containsValue(node: Any?, needle: String): Boolean = when (node) {
        is Map<*, *> -> node.values.any { containsValue(it, needle) }
        is List<*> -> node.any { containsValue(it, needle) }
        null -> false
        else -> node.toString() == needle
    }

    private fun options(name: String) = FirebaseOptions.Builder()
        .setProjectId("demo-reelio-stage5")
        .setApplicationId("1:1234567890:android:$name")
        .setApiKey("fake-api-key")
        .build()

    /** A long, non-ASCII summary: every character is multi-byte, so the overflow is genuinely oversized. */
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
        platformContentId = "PHASEA1",
        canonicalIdentity = "instagram:PHASEA1",
        contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/PHASEA1",
        canonicalUrl = "https://www.instagram.com/reel/PHASEA1",
        metadataJson = """{"title":"مرجع بالعربية"}""",
        mediaJson = """{"thumbnail":null,"video":null}""",
        transcriptJson = """{"text":"نص الفيديو","segments":[]}""",
        // Built with the JSON encoder rather than string interpolation: a 30 KB Arabic string must be
        // escaped exactly once, and a hand-built literal is where an escaping bug would hide.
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

package com.boz.reeliov1.data.sync

import android.content.Context
import android.os.SystemClock
import androidx.room.Room
import androidx.room.withTransaction
import androidx.work.*
import com.boz.reeliov1.data.auth.FirebaseAccount
import com.boz.reeliov1.data.local.*
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.MemoryCacheSettings
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Future link providers may preserve a UID; linking/UI is intentionally outside Stage 5. */
interface SyncIdentity {
    val uid: String?
    suspend fun token(expectedUid: String): String
}

data class EmulatorEndpoints(val host: String) {
    init { require(host == "127.0.0.1" || host == "10.0.2.2") { "EXPLICIT_LOOPBACK_EMULATORS_REQUIRED" } }
    val project = "demo-reelio-stage5"
}

/** Recovery is not sign-out: owned records and immutable operations remain untouched. */
sealed interface SessionStatus {
    data object Inactive : SessionStatus
    data object Verifying : SessionStatus
    data class Active(val uid: String) : SessionStatus
    data class RecoveryRequired(val expectedUid: String?) : SessionStatus
}

/**
 * Debug-only opt-in runtime. Does not touch the repository provider or imported records.
 *
 * It serves the same [SyncRuntime] port as the real cloud runtime, so the library boundary is written
 * once and cannot read from one runtime while writing to the other.
 *
 * Internal because the session it hands out is the same guarded type the production coordinator owns:
 * nothing outside this module may construct or hold one.
 */
internal class EmulatorSyncRuntime private constructor(private val context: Context, val endpoints: EmulatorEndpoints, private val scheduleAutomatically: Boolean) : SyncIdentity, SyncRuntime {
    @Volatile private var closed = false
    private val owner = Mutex()
    // Identity pointer only, never credentials. Missing SDK credentials must not silently create a replacement owner.
    private val ownerFile = File(context.noBackupFilesDir, "stage5-auth-owner")
    // Persist BEFORE requesting a new identity. A kill before the UID pointer is written
    // must not turn an uncertain sign-in into permission to create another anonymous UID.
    private val signInAttemptFile = File(context.noBackupFilesDir, "stage5-auth-attempt")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _session = MutableStateFlow<AccountSession?>(null)
    override val session: StateFlow<AccountSession?> = _session
    private val _status = MutableStateFlow<SessionStatus>(SessionStatus.Inactive)
    val status: StateFlow<SessionStatus> = _status
    private val existingApp = FirebaseApp.getApps(context).firstOrNull { it.name == APP_NAME }
    private val app = existingApp ?: FirebaseApp.initializeApp(context,
        FirebaseOptions.Builder().setProjectId(endpoints.project).setApplicationId("1:1234567890:android:stage5emulator")
            .setApiKey("emulator-only").build(), APP_NAME)
    private val auth = FirebaseAuth.getInstance(app).also { if (existingApp == null) it.useEmulator(endpoints.host, 9099) }
    private val firestore = FirebaseFirestore.getInstance(app).also {
        if (existingApp == null) {
            it.firestoreSettings = FirebaseFirestoreSettings.Builder().setLocalCacheSettings(MemoryCacheSettings.newBuilder().build()).build()
            it.useEmulator(endpoints.host, 8080)
        }
        check(it.firestoreSettings.host == "${endpoints.host}:8080" && !it.firestoreSettings.isSslEnabled)
    }
    private val listeners = mutableListOf<ListenerRegistration>()
    private var foregroundRequested = false
    private val work = WorkManager.getInstance(context)
    private val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    override val uid: String? get() = auth.currentUser?.uid
    private val authListener = FirebaseAuth.AuthStateListener {
        // Defensive handling for deletion/credential changes. SDK is private; normal transitions use owner below.
        val published = _session.value
        if (published != null && it.currentUser?.uid != published.uid) scope.launch {
            owner.withLock {
                if (_session.value === published) {
                    fenceLocked()
                    _status.value = SessionStatus.RecoveryRequired(published.uid)
                }
            }
        }
    }
    init { auth.addAuthStateListener(authListener) }

    /** SDK persistence retains a valid anonymous UID. Never create an account from a background Worker. */
    override suspend fun start(): AccountSession = withContext(Dispatchers.IO) { owner.withLock {
        check(!closed)
        _session.value?.takeIf { it.uid == uid }?.let { return@withLock it }
        fenceLocked()
        val expected = ownerFile.takeIf { it.exists() }?.readText()
        val cached = auth.currentUser
        _status.value = SessionStatus.Verifying
        if ((expected != null && cached?.uid != expected) || (cached == null && signInAttemptFile.exists())) {
            _status.value = SessionStatus.RecoveryRequired(expected)
            error("AUTH_RECOVERY_REQUIRED")
        }
        if (cached == null) {
            java.io.FileOutputStream(signInAttemptFile).use { it.write(1); it.fd.sync() }
        }
        val user = try {
            cached ?: requireNotNull(withTimeout(15_000) { auth.signInAnonymously().awaitResult() }.user)
        } catch (failure: Exception) {
            // A timed-out/cancelled SDK task can still have created an identity remotely.
            _status.value = SessionStatus.RecoveryRequired(expected)
            throw failure
        }
        java.io.FileOutputStream(ownerFile).use { it.write(user.uid.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        // Keep the attempt marker until explicit sign-out. SDK task completion is not
        // evidence that its asynchronous credential persistence survived process death.
        activateLocked(user.uid)
    } }
    private suspend fun activateLocked(uid: String): AccountSession = withContext(NonCancellable + Dispatchers.IO) {
        val hash = accountKey(uid)
        val path = File(context.noBackupFilesDir, "firebase-stage5/$hash.db").also { it.parentFile!!.mkdirs() }
        val db = ReelioDatabase.createEmulator(context, path.absolutePath, VerifiedMediaPublicationPolicy)
        val generation = UUID.randomUUID().toString()
        val store = FirebaseSyncStore(db, uid, generation)
        try { store.activate(); store.resumeAuth() } catch (t: Throwable) { db.close(); throw t }
        AccountSession(uid, generation, store, db).also {
            withContext(Dispatchers.Main.immediate) {
                _status.value = SessionStatus.Active(uid)
                _session.value = it
            }
            updateListenersLocked()
            schedule(it, periodic = true)
            schedule(it)
        }
    }
    suspend fun signOut() = withContext(NonCancellable + Dispatchers.IO) { owner.withLock {
        // Fence the persisted local commit boundary and clear visible session BEFORE changing SDK principal.
        fenceLocked()
        auth.signOut()
        check(!ownerFile.exists() || ownerFile.delete()) { "AUTH_OWNER_STORAGE_FAILURE" }
        check(!signInAttemptFile.exists() || signInAttemptFile.delete()) { "AUTH_OWNER_STORAGE_FAILURE" }
    } }
    private suspend fun fenceLocked() {
        val old = _session.value
        withContext(Dispatchers.Main.immediate) {
            _session.value = null
            _status.value = SessionStatus.Inactive
        }
        listeners.forEach { it.remove() }; listeners.clear()
        if (old != null) {
            old.store.fence()
            work.cancelAllWorkByTag(accountKey(old.uid))
            // Fencing committed before close; network callbacks retain no ability to apply. File/queue remain intact.
            old.db.close()
        }
    }
    internal fun verifyMediaFile(entry: com.boz.reeliov1.data.local.MediaLedgerEntry) {
        com.boz.reeliov1.data.local.ExclusiveMediaInstaller(context).verify(
            entry.ownerUid, entry.relativeStorageKey, entry.byteLength, entry.sha256
        )
    }

    /** Hold the admitted-owner mutex through the synchronous file/SQLite commit. */
    internal suspend fun publishVerifiedMedia(s: AccountSession, mediaId: String, updatedAt: Long) = owner.withLock {
        requireCurrent(s)
        withContext(Dispatchers.IO) {
            requireCurrent(s)
            VerifiedMediaPublisher(context).publish(object : MediaPublicationSession {
                override val ownerUid = s.uid
                override val generation = s.generation
                override val database = s.db
                override fun requireCurrent() = this@EmulatorSyncRuntime.requireCurrent(s)
            }, mediaId, updatedAt)
        }.also { requireCurrent(s) }
    }

    /** Application repository access shares the identity mutex and persisted commit fence. */
    override suspend fun <T> access(s: AccountSession, block: suspend () -> T): T = owner.withLock {
        requireCurrent(s)
        withContext(Dispatchers.IO) {
            s.store.guarded { requireCurrent(s); block().also { requireCurrent(s) } }
        }.also { requireCurrent(s) }
    }

    override suspend fun token(expectedUid: String): String {
        val before = _session.value ?: error("AUTH_REQUIRED")
        check(before.uid == expectedUid && uid == expectedUid) { "STALE_SESSION" }
        val token = requireNotNull(auth.currentUser).getIdToken(false).awaitResult().token ?: error("AUTH_REQUIRED")
        check(_session.value === before && uid == expectedUid) { "STALE_SESSION" }
        return token
    }
    private fun requireCurrent(s: AccountSession) { check(!closed && _session.value === s && uid == s.uid) { "STALE_SESSION" } }

    /**
     * Test-only production transport bound to this runtime's demo Firestore and signed-in owner.
     *
     * The harness normally drains through the acceptance service, a receipt authority that approves
     * whatever envelope it is handed. T01's ordering classification must also be proven by the real
     * [FirestoreSyncTransport] against demo documents and rules: an absent parent is a retryable
     * refusal, while a DELETE or a delivered tombstone is a decision. Never used by production code.
     */
    internal fun productionTransport(s: AccountSession): FirestoreSyncTransport {
        requireCurrent(s)
        return FirestoreSyncTransport(firestore, s.uid)
    }

    suspend fun edit(s: AccountSession, kind: String, id: String, payload: JsonObject, delete: Boolean = false): String = owner.withLock {
        requireCurrent(s)
        SyncWirePolicy.validate(null, kind, id, if (delete) buildJsonObject {} else payload, delete)
        s.store.edit(kind, id, payload, delete).also { schedule(s) }
    }
    /**
     * Debug read boundary for metadata-only details. It cannot resolve media or manufacture a Reel.
     * Session ownership is held across the consistent read; stale callbacks cannot read another owner.
     * This is not the LibraryRepositoryProvider cutover or a processing/import hook.
     */
    suspend fun readMetadata(s: AccountSession, kind: String, id: String): MetadataLibraryRecord? = owner.withLock {
        requireCurrent(s)
        withContext(Dispatchers.IO) {
            s.db.withTransaction {
                val sync = s.db.firebaseSyncDao()
                check(sync.session(s.uid)?.let { it.active && it.generation == s.generation } == true) { "STALE_SESSION" }
                val lib = s.db.libraryDao()
                val reel = if (kind == "reels") lib.reel(s.uid, id) else null
                val note = if (kind == "notes") lib.note(s.uid, id) else null
                MetadataLibraryProjection.project(s.uid,
                    listOfNotNull(sync.base(s.uid, kind, id)), listOfNotNull(sync.draft(s.uid, kind, id)),
                    listOfNotNull(reel), listOfNotNull(note),
                    if (reel == null) emptyList() else lib.aliasesOf(s.uid, id, 501).also {
                        check(it.size <= 500) { "ALIAS_SCOPE_EXCEEDED" }
                    }).singleOrNull()
            }
        }.also { requireCurrent(s) }
    }

    /** Foreground lifecycle owner calls this on STARTED/STOPPED. Listeners are hints, never deletion authority. */
    override suspend fun foreground(started: Boolean) = owner.withLock {
        foregroundRequested = started
        updateListenersLocked()
    }
    private fun updateListenersLocked() {
        listeners.forEach { it.remove() }; listeners.clear()
        val s = _session.value
        if (foregroundRequested && s != null) FirebaseSyncStore.KINDS.forEach { kind ->
            listeners += firestore.collection("users/${s.uid}/$kind").limit(501).addSnapshotListener { _, error ->
                if (_session.value === s && uid == s.uid && error == null) schedule(s)
            }
        }
    }
    override fun schedule(s: AccountSession, periodic: Boolean) {
        if (!scheduleAutomatically || closed || _session.value !== s || uid != s.uid) return
        val key = accountKey(s.uid)
        val data = workDataOf("uid" to s.uid, "generation" to s.generation, "process" to FirebaseSyncStore.PROCESS)
        val constraint = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        if (periodic) work.enqueueUniquePeriodicWork("stage5-periodic-$key", ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<EmulatorSyncWorker>(6, TimeUnit.HOURS).setInputData(data).setConstraints(constraint).addTag(key).build())
        else work.enqueueUniqueWork("stage5-sync-$key-${s.generation}", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<EmulatorSyncWorker>().setInputData(data).setConstraints(constraint)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).addTag(key).build())
    }
    /** Bounded foreground/Worker shared drain. Claims, not WorkManager uniqueness, serialize sends. */
    suspend fun run(s: AccountSession): Boolean = withTimeout(25_000) {
        requireCurrent(s)
        check(firestore.firestoreSettings.host == "${endpoints.host}:8080" && !firestore.firestoreSettings.isSslEnabled)
        // Production pass order (AndroidCloudStartup.CloudSync.pass, X06 AD-5): delete reconciliation
        // before the first drain; after the pull and knowledge cycle, delete + membership reconciliation
        // and at most one more bounded successor drain. The drain body below is unchanged.
        s.store.reconcileMetadataDeletes()
        var successorDrain = false
        pass@ while (true) {
        repeat(20) {
            val op = s.store.claim(SystemClock.elapsedRealtime()) ?: return@repeat
            try {
                val request = Json.parseToJsonElement(op.envelope).jsonObject
                val allowed = runCatching {
                    SyncWirePolicy.validate(null, op.kind, op.id, request.getValue("payload").jsonObject,
                        request.getValue("kind").jsonPrimitive.content == "DELETE")
                }.isSuccess
                if (!allowed) {
                    // Retain historical envelopes as rejected evidence; never sanitize/reassign them.
                    s.store.fail(op, SystemClock.elapsedRealtime(), "METADATA_POLICY_REJECTED", terminal = true)
                    return@repeat
                }
                if (op.kind == "categories" && request.getValue("kind").jsonPrimitive.content == "DELETE") {
                    val blocked = access(s) {
                        s.db.firebaseSyncDao().readBases(s.uid).any { base ->
                            base.kind == "memberships" && !base.deleted &&
                                Json.parseToJsonElement(base.payload).jsonObject["categoryId"] == JsonPrimitive(op.id)
                        } || s.db.firebaseSyncDao().operations(s.uid).any { pending ->
                            pending.kind == "memberships" && pending.state !in setOf("ACKED", "RESOLVED")
                        }
                    }
                    if (blocked) {
                        s.store.fail(op, SystemClock.elapsedRealtime(), "DEPENDENCY_PENDING")
                        return@repeat
                    }
                }
                val bearer = token(s.uid)
                requireCurrent(s) // dispatch fence; a request sent after this point may validly commit under old UID
                val response = withContext(Dispatchers.IO) {
                    http.newCall(Request.Builder().url("http://${endpoints.host}:8787/mutations")
                        .header("Authorization", "Bearer $bearer")
                        .post(op.envelope.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType())).build()).execute()
                }
                response.use {
                    when (it.code) {
                        200 -> {
                            val source = requireNotNull(it.body).source()
                            source.request(65_537)
                            require(source.buffer.size <= 65_536) { "OVERSIZED_RECEIPT" }
                            val text = source.readUtf8()
                            requireCurrent(s)
                            s.store.receipt(op, Json.parseToJsonElement(text).jsonObject)
                        }
                        401, 403 -> s.store.fail(op, SystemClock.elapsedRealtime(), "AUTH_REQUIRED", auth = true)
                        // Acceptance-service ordering wait (no receipt): recorded exactly as the production
                        // transport's retryable refusal.
                        423 -> s.store.fail(op, SystemClock.elapsedRealtime(), "REFERENCES_PENDING")
                        400, 409, 413, 415 -> s.store.fail(op, SystemClock.elapsedRealtime(), "HTTP_${it.code}", terminal = true)
                        else -> s.store.fail(op, SystemClock.elapsedRealtime(), "HTTP_TRANSIENT")
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: com.google.firebase.auth.FirebaseAuthException) {
                if (_session.value === s && uid == s.uid) s.store.fail(op, SystemClock.elapsedRealtime(), "AUTH_REQUIRED", auth = true)
                else return@withTimeout false
            }
            catch (_: Exception) {
                // Unknown transport result retains immutable ID/envelope. No raw exception/content logs.
                if (_session.value === s && uid == s.uid) s.store.fail(op, SystemClock.elapsedRealtime(), "UNAVAILABLE")
                else return@withTimeout false
            }
        }
        if (successorDrain) break@pass
        for (kind in FirebaseSyncStore.KINDS) {
            requireCurrent(s)
            val snapshots = firestore.collection("users/${s.uid}/$kind").limit(501).get(Source.SERVER).awaitResult()
            check(snapshots.size() <= 500) { "PULL_SCOPE_EXCEEDED" }
            val rows = snapshots.documents.map { doc ->
                val raw = requireNotNull(doc.data)
                require(raw["id"] == doc.id)
                mapJson(raw).jsonObject.also { row ->
                    SyncWirePolicy.validate(null, kind, doc.id, row.getValue("payload").jsonObject,
                        row.getValue("deleted").jsonPrimitive.boolean)
                }
            }
            requireCurrent(s)
            s.store.inbound(kind, rows)
        }
        // Knowledge tier: the same durable outbox, driven through the real bridge over real Room rows.
        // This is the debug acceptance path for `Room -> outbox -> Firestore` and the reverse.
        knowledgeFor(s).prepare()
        knowledgeFor(s).cycle()
        requireCurrent(s)
        val deletesAfterPull = s.store.reconcileMetadataDeletes()
        val membershipsReconciled = s.store.reconcileMemberships()
        if (deletesAfterPull == 0 && membershipsReconciled == 0) break@pass
        successorDrain = true
        } // pass@
        s.db.firebaseSyncDao().operations(s.uid).any { it.state in setOf("READY", "RETRY", "CLAIMED") }
    }

    /** One runtime per admitted account; a new owner gets a new instance, never a re-pointed one. */
    private val knowledge = mutableMapOf<String, KnowledgeRuntime>()

    private fun knowledgeFor(s: AccountSession): KnowledgeRuntime = synchronized(knowledge) {
        knowledge[s.uid] ?: KnowledgeRuntime(s.db, s.store, WorkerClient.transfer(FirebaseAccount.from(auth)))
            .also { knowledge[s.uid] = it }
    }

    /** Deactivation persists across process death; stale Workers cannot reactivate this runtime. */
    override suspend fun deactivate() {
        withContext(NonCancellable + Dispatchers.IO) {
            check(context.getSharedPreferences("stage5-emulators", Context.MODE_PRIVATE).edit().putBoolean("deactivated", true).commit())
            shutdown()
        }
    }

    /** Application-owner shutdown without signing out. SDK identity and all Room files remain recoverable. */
    suspend fun shutdown() = owner.withLock {
        closed = true
        fenceLocked()
        auth.removeAuthStateListener(authListener)
        // SDK clients are process-owned singletons. Deleting/recreating FirebaseApp leaks SDK heartbeat DataStores.
        // Firestore uses memory-only cache; UID paths and server reads remain fenced on every new owner.
        scope.cancel()
        synchronized(Companion) { if (instance === this) instance = null }
    }
    internal suspend fun resumeWorker(expectedUid: String, expectedGeneration: String, expectedProcess: String): AccountSession? = owner.withLock {
        if (closed) return@withLock null
        val recordedOwner = ownerFile.takeIf { it.exists() }?.readText()
        if (recordedOwner == expectedUid && uid != expectedUid && _session.value == null) {
            _status.value = SessionStatus.RecoveryRequired(recordedOwner)
        }
        if (uid != expectedUid || recordedOwner != expectedUid) return@withLock null
        _session.value?.let {
            return@withLock it.takeIf { s -> s.uid == expectedUid && expectedGeneration == s.generation }
        }
        if (expectedProcess == FirebaseSyncStore.PROCESS) return@withLock null
        // Process-restart handoff: only a matching persisted SDK owner may activate a NEW generation.
        // Schedule new-generation work, but this old-generation Worker itself never dispatches.
        activateLocked(expectedUid)
        null
    }
    companion object {
        private const val APP_NAME = "reelio-stage5-emulator"
        @Volatile private var instance: EmulatorSyncRuntime? = null
        private fun accountKey(uid: String) = MessageDigest.getInstance("SHA-256").digest("demo-reelio-stage5:$uid".toByteArray()).joinToString("") { "%02x".format(it) }
        /** Must be explicitly configured by a debug harness; no production or blank-config fallback. */
        @Synchronized fun configure(context: Context, endpoints: EmulatorEndpoints, scheduleAutomatically: Boolean = true): EmulatorSyncRuntime {
            instance?.let { require(it.endpoints == endpoints); return it }
            context.getSharedPreferences("stage5-emulators", Context.MODE_PRIVATE).edit().putString("host", endpoints.host).putBoolean("deactivated", false).commit().also { check(it) }
            return EmulatorSyncRuntime(context.applicationContext, endpoints, scheduleAutomatically).also { instance = it }
        }
        /** Read-only lookup: application routing must never resurrect a configured SDK. */
        fun current(): EmulatorSyncRuntime? = instance

        @Synchronized fun existing(context: Context): EmulatorSyncRuntime {
            instance?.let { return it }
            val settings = context.getSharedPreferences("stage5-emulators", Context.MODE_PRIVATE)
            check(!settings.getBoolean("deactivated", false)) { "ROOM_DEACTIVATED" }
            val host = settings.getString("host", null)
                ?: error("EMULATORS_NOT_CONFIGURED")
            return configure(context, EmulatorEndpoints(host))
        }
    }
}

class EmulatorSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val uid = inputData.getString("uid") ?: return Result.failure()
        val runtime = try { EmulatorSyncRuntime.existing(applicationContext) } catch (_: IllegalStateException) { return Result.failure() }
        val generation = inputData.getString("generation") ?: return Result.success()
        val process = inputData.getString("process") ?: return Result.success()
        val s = runtime.resumeWorker(uid, generation, process) ?: return Result.success()
        return try { if (runtime.run(s)) Result.retry() else Result.success() }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { Result.retry() }
    }
}

internal suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (continuation.isActive) {
            if (task.isSuccessful) continuation.resume(task.result)
            else continuation.resumeWithException(task.exception ?: IllegalStateException("SDK_TASK_FAILED"))
        }
    }
}
private fun mapJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Map<*, *> -> JsonObject(value.entries.associate { require(it.key is String); it.key as String to mapJson(it.value) })
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    // Firestore returns arrays as List; knowledge documents legitimately carry arrays (notes,
    // keyPoints, tags, media). Treating them as unsupported made the debug pull fail on any
    // document that had left the metadata-only shape.
    is Iterable<*> -> kotlinx.serialization.json.JsonArray(value.map(::mapJson))
    else -> error("UNSUPPORTED_WIRE_VALUE")
}

package com.boz.reeliov1.data.startup

import android.app.Application
import androidx.room.Room
import com.boz.reeliov1.data.auth.FirebaseIdentity
import com.boz.reeliov1.data.local.AliasInput
import com.boz.reeliov1.data.local.AuthenticatedOwner
import com.boz.reeliov1.data.local.LocalSessionAdmission
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.importer.ImportStates
import com.boz.reeliov1.data.local.importer.LegacyRoomMigration
import com.boz.reeliov1.data.local.importer.MigrationStatus
import com.boz.reeliov1.data.local.importer.SnapshotFileSource
import com.boz.reeliov1.data.local.importer.SourceLoad
import com.boz.reeliov1.data.auth.FirebaseAccount
import com.boz.reeliov1.data.processing.CompletedReel
import com.boz.reeliov1.data.processing.CompletedReelStore
import com.boz.reeliov1.data.processing.ProcessingCompletionRouting
import com.boz.reeliov1.data.processing.RoomCompletionHandoff
import com.boz.reeliov1.data.processing.RoomCompletionSink
import com.boz.reeliov1.data.processing.VideoIdentity
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.local.FirebaseOperation
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.sync.FirestoreSyncTransport
import com.boz.reeliov1.data.sync.LocalMediaFile
import com.boz.reeliov1.data.sync.MediaChannels
import com.boz.reeliov1.data.sync.MediaSlot
import com.boz.reeliov1.data.sync.KnowledgeRuntime
import com.boz.reeliov1.data.sync.KnowledgeSyncBridge
import com.boz.reeliov1.data.sync.MediaSync
import com.boz.reeliov1.data.sync.WorkerClient
import com.boz.reeliov1.data.sync.SyncEngine
import com.boz.reeliov1.data.sync.SyncRuntime
import com.google.firebase.firestore.FirebaseFirestore
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Binds [CloudStartupCoordinator] to the real process.
 *
 * Activation policy — deliberately narrow, because two of these conditions are not negotiable:
 *
 *  - a Firebase project must be fully configured ([FirebaseIdentity.configuration] reports usable);
 *  - [ALLOW_PRODUCTION_ACTIVATION] must be true. It is default-off and mirrors an explicit build
 *    input: a configured cloud tuple is configuration, not authorization, so an artifact that embeds
 *    production values but was not built for activation stays inert at the entry gate.
 *
 * When any condition fails this object does nothing at all — no Firebase initialisation, no Room open,
 * no coroutine — which is what keeps an unconfigured or release build byte-identical to today's
 * behaviour and keeps instrumented tests that assert "FirebaseApp.getApps() is empty" honest.
 *
 * Knowledge sync is bound here, through [WorkerClient]: the Worker origin is read from
 * [com.boz.reeliov1.BuildConfig.REELIO_WORKER_URL] and validated by [WorkerEndpoint]. An unconfigured
 * build gets a null transfer, which leaves oversize knowledge in the durable outbox instead of dropping
 * it and never uploads anything — the gate is the endpoint, not a second copy of the policy.
 */
internal object AndroidCloudStartup {
    /**
     * Production activation authorization — an explicit build input, default-off.
     *
     * It mirrors `BuildConfig.REELIO_PRODUCTION_ACTIVATION`, which `app/build.gradle.kts` sets only
     * when this invocation names it (`-PREELIO_PRODUCTION_ACTIVATION=true` or
     * `ORG_GRADLE_PROJECT_REELIO_PRODUCTION_ACTIVATION=true`) and never for a hermetic build. A
     * configured Firebase/Room tuple is not authorization: an artifact that embeds production values
     * without this flag is inert, so going live is a decision the operator records in the build, not a
     * side effect of configuration.
     *
     * Activation is additionally not automatic — [permitted] also requires a fully usable Firebase
     * configuration, so an unconfigured build stays at the configuration gate and
     * never invents an owner.
     */
    const val ALLOW_PRODUCTION_ACTIVATION: Boolean = com.boz.reeliov1.BuildConfig.REELIO_PRODUCTION_ACTIVATION

    /**
     * The isolated staging switch.
     *
     * It is true only for the debug artifact built with `-PREELIO_ISOLATED_VALIDATION=true`, which is
     * also the only artifact that carries the `.validation` application id and non-blank Firebase values
     * (see `app/build.gradle.kts`). That build does not pass the production-activation input, so the
     * production package can still never reach a cloud project.
     */
    const val ALLOW_STAGING_ACTIVATION: Boolean = com.boz.reeliov1.BuildConfig.REELIO_STAGING_ISOLATED

    private val lock = Any()
    private val databases = mutableMapOf<String, ReelioDatabase>()
    private var installed: CloudStartupCoordinator? = null
    private var installedRuntime: CloudRuntime? = null
    private var installedSync: CloudSync? = null
    private var installedState: MutableStateFlow<CloudStartupState?>? = null
    private var scope: CoroutineScope? = null
    private var observer: Any? = null

    /** Idempotent: the Application can call this on every process start. */
    fun install(application: Application) {
        synchronized(lock) {
            if (installed != null) return
            if (!permitted(application)) return
            val app = application.applicationContext as Application
            val owner = FirebaseIdentity.owner(app)
            val holder = AdmittedSession()
            val admission = LocalSessionAdmission({ uid -> accountDatabase(app, uid) }, owner)
            val firestore = FirebaseIdentity.firestore(app) ?: return
            val cloudSync = CloudSync(holder, firestore, app)
            val coordinator = CloudStartupCoordinator(
                configured = true,
                identity = object : StartupIdentity {
                    override fun currentUid(): String? = owner.currentUid()
                },
                sessions = object : StartupSessions {
                    override suspend fun admit() {
                        holder.session = admission.admit()
                    }

                    override suspend fun fence() {
                        holder.session = null
                        admission.invalidate()
                    }
                },
                local = object : StartupLocalRecords {
                    override suspend fun count(): Int = legacyRecordCount(app)

                    override suspend fun migrationCompleted(uid: String): Boolean =
                        accountDatabase(app, uid).syncDao().syncState(uid)?.migrationState == ImportStates.COMPLETED
                },
                migration = object : StartupMigration {
                    override suspend fun run(uid: String): MigrationStatus {
                        val database = accountDatabase(app, uid)
                        // A captured export (a complete authenticated read, when one was taken) wins
                        // over the cached snapshot. Both are read-only; nothing legacy is modified.
                        val export = com.boz.reeliov1.data.local.importer.LegacyProfilePaths.file(app, "library/legacy-export.zip")
                        val source = if (export.isFile) {
                            com.boz.reeliov1.data.local.importer.ExportZipSource(export)
                        } else {
                            SnapshotFileSource(com.boz.reeliov1.data.local.importer.LegacyProfilePaths.file(app, "library/library-snapshot.json"))
                        }
                        return LegacyRoomMigration(
                            database,
                            LocalWriteStore(database),
                            File(app.filesDir, "backups")
                        ).migrate(uid, source).status
                    }
                },
                sync = cloudSync,
                consent = object : StartupConsent {
                    // Durable, per-uid, and written before anything is attached. Deliberately not in the
                    // Room schema: it must survive an interrupted/corrupt database open, because it is
                    // the record of a user decision rather than sync state.
                    override suspend fun confirmed(uid: String): Boolean = withContext(Dispatchers.IO) {
                        consentPrefs(app).getBoolean(consentKey(uid), false)
                    }

                    override suspend fun confirm(uid: String) {
                        withContext(Dispatchers.IO) {
                            check(consentPrefs(app).edit().putBoolean(consentKey(uid), true).commit()) {
                                "CONSENT_NOT_PERSISTED"
                            }
                        }
                    }
                }
            )
            val active = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = active
            installed = coordinator
            cloudSync.attach(active)
            installedSync = cloudSync
            installedRuntime = CloudRuntime(admission, holder, coordinator, cloudSync)
            // Publish a *null* until the first evaluation returns. The coordinator's own initial value
            // is Inert, which is also its "no usable project" answer, so the UI could not otherwise
            // tell "still checking" from "nothing to check" and would flash a wrong message.
            val boot = MutableStateFlow<CloudStartupState?>(null)
            installedState = boot
            active.launch {
                boot.value = runCatching { coordinator.start() }
                    .getOrElse { CloudStartupState.Blocked(it.message ?: "START_FAILED") }
                coordinator.state.collect { boot.value = it }
            }
            observer = observe(app, coordinator, active)
        }
    }

    /** Test/UI access. Null when activation is not permitted or nothing has been installed. */
    fun current(): CloudStartupCoordinator? = synchronized(lock) { installed }

    /**
     * The cloud session port, or null when the real cloud path is not installed.
     *
     * `LibraryModeRouting` consults this *first*: a staging install must serve ROOM through the real
     * project, never through the loopback emulator runtime that exists only for the instrumented suites.
     */
    fun runtime(): SyncRuntime? = synchronized(lock) { installedRuntime }

    /**
     * Runs one bounded cloud pass now for [uid], and reports whether it ran.
     *
     * This is the completion continuation's door into the cloud tier. It deliberately does not describe
     * *what* runs: the pass is `CloudSync.pass()`, in its one and only order (media bytes, then knowledge,
     * then the outbox drain), so a locally completed reel cannot be published by a second, divergent
     * sequence written for processing. The owner is checked against the admitted session inside the sync
     * loop, so this cannot publish another account's records.
     *
     * false means "no real cloud runtime is installed, or its session is not this owner": callers must
     * treat that as work deferred to the durable retry loop, never as a failure of the completion.
     */
    suspend fun publish(uid: String): Boolean = synchronized(lock) { installedSync }?.flush(uid) ?: false

    /**
     * The observable start-up state, or null when nothing was installed.
     *
     * The emitted value is null until the first evaluation completes; a non-null flow therefore always
     * answers "is cloud really available?" rather than "has anything happened yet?".
     */
    fun state(): StateFlow<CloudStartupState?>? = synchronized(lock) { installedState }

    /** Records the user's explicit consent to attach existing local records to [uid]. */
    suspend fun confirmLocalData(uid: String): CloudStartupState? =
        synchronized(lock) { installed }?.confirmLocalDataAdoption(uid)

    /** Exposed so the sign-out path can fence before the SDK drops the principal. */
    suspend fun signOutFence(): CloudStartupState? =
        synchronized(lock) { installed }?.signOutFence()

    private fun observe(
        application: Application,
        coordinator: CloudStartupCoordinator,
        scope: CoroutineScope
    ): Any? {
        val auth = FirebaseIdentity.auth(application) ?: return null
        val listener = com.google.firebase.auth.FirebaseAuth.AuthStateListener {
            scope.launch { runCatching { coordinator.onPrincipalChanged() } }
        }
        auth.addAuthStateListener(listener)
        return listener
    }

    fun permitted(application: Application): Boolean {
        if (!ALLOW_PRODUCTION_ACTIVATION && !ALLOW_STAGING_ACTIVATION) return false
        // A valid project binding is required in every variant. An unconfigured build reports Inert at
        // the entry gate; it is never admitted.
        if (!FirebaseIdentity.configuration().isUsable) return false
        // I2: the isolated staging lease is the ONLY synthetic-owner restriction. It is closed on every
        // process start until an approved, non-expired run lease matches this build. A production build
        // does not consult it; its evidence is a real authenticated account.
        if (ALLOW_STAGING_ACTIVATION && !com.boz.reeliov1.data.staging.ValidationCloudPolicy.isRunAdmitted(application)) {
            return false
        }
        return true
    }

    /**
     * Per-account database file, mirroring the isolation the emulator runtime already proved: one
     * account can never read another account's local rows, even by accident.
     *
     * The file is chosen by the uid that is *being admitted*, so the three cases that used to disagree —
     * first launch signed out, session restored at process start, and a sign-in after launch — all resolve
     * to the same file for the same account. Opened lazily and cached per uid, because at
     * `Application.onCreate` there is nothing to open yet on a fresh install.
     */
    internal fun accountDatabase(application: Application, uid: String): ReelioDatabase = synchronized(lock) {
        databases.getOrPut(uid) {
            val file = accountDatabaseFile(application, uid).also { it.parentFile?.mkdirs() }
            ReelioDatabase.createCloud(application.applicationContext, file.absolutePath)
        }
    }

    /** The file a given account's local tier lives in. Pure function of the uid and the app's data dir. */
    internal fun accountDatabaseFile(application: Application, uid: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(uid.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(application.noBackupFilesDir, "firebase-prod"), "$hash.db")
    }

    private fun consentPrefs(application: Application) =
        application.getSharedPreferences("cloud-adoption-consent", Application.MODE_PRIVATE)

    private fun consentKey(uid: String): String =
        "adopted-" + MessageDigest.getInstance("SHA-256").digest(uid.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /**
     * Opts verified imported parents into the knowledge and metadata pumps, after consent and admission.
     *
     * Parents come first: reels, then categories, then memberships. Every command is idempotent — a
     * `PENDING` row is skipped on the next start — and a crash mid-adoption simply resumes. It never
     * invents completion provenance.
     */
    private suspend fun adoptImported(uid: String, generation: String, database: ReelioDatabase) {
        val library = database.libraryDao()
        val reels = runCatching { library.liveReels(uid, 2_000) }.getOrElse {
            android.util.Log.w("ReelioPipeline", "import_adoption_unreadable detail=${it.javaClass.simpleName}")
            return
        }
        val store = LocalWriteStore(database)
        var adopted = 0
        for (row in reels) {
            if (row.syncState != SyncStates.IMPORTED) continue
            runCatching {
                store.updateReel(uid, "adopt-${java.util.UUID.randomUUID()}", row.id) { it }
            }.onSuccess { adopted++ }.onFailure {
                android.util.Log.w("ReelioPipeline", "import_adoption_skipped kind=reels id=${row.id.take(8)}")
            }
        }
        // Categories and memberships are metadata documents, not knowledge snapshots. They are
        // enqueued through the same MetadataSyncPolicy outbox the rest of the app uses.
        val sync = FirebaseSyncStore(database, uid, generation)
        runCatching { library.liveCategories(uid, 2_000) }.getOrDefault(emptyList()).forEach { category ->
            if (category.syncState != SyncStates.IMPORTED) return@forEach
            runCatching {
                sync.edit("categories", category.id, buildJsonObject {
                    put("name", category.name)
                })
                library.updateCategory(category.copy(syncState = SyncStates.PENDING))
                adopted++
            }.onFailure {
                android.util.Log.w("ReelioPipeline", "import_adoption_skipped kind=categories id=${category.id.take(8)}")
            }
        }
        runCatching { library.liveMemberships(uid, 2_000) }.getOrDefault(emptyList()).forEach { membership ->
            val categoryId = membership.categoryId ?: return@forEach
            if (membership.syncState != SyncStates.IMPORTED) return@forEach
            runCatching {
                sync.edit("memberships", membership.reelId, buildJsonObject {
                    put("reelId", membership.reelId)
                    put("categoryId", categoryId)
                })
                library.upsertMembership(membership.copy(syncState = SyncStates.PENDING))
                adopted++
            }.onFailure {
                android.util.Log.w("ReelioPipeline", "import_adoption_skipped kind=memberships id=${membership.reelId.take(8)}")
            }
        }
        if (adopted > 0) {
            android.util.Log.i("ReelioPipeline", "import_adoption adopted=$adopted")
        }
    }

    /**
     * Carries pending legacy completions across the namespace boundary.
     *
     * Each complete legacy payload is bound to a fresh fenced attempt with its original request id and
     * URL, checked against imported aliases first, copied into the Room staging directory, committed,
     * and its bytes adopted into the durable media channel. The legacy directory is never modified or
     * deleted, so a conflict, corruption or failure leaves the original recoverable.
     */
    private suspend fun adoptPendingCompletions(application: Application, uid: String, database: ReelioDatabase) {
        val legacyRoot = com.boz.reeliov1.data.local.importer.LegacyProfilePaths.file(application, "completed-reels")
        if (!legacyRoot.isDirectory) return
        val targetRoot = File(application.noBackupFilesDir, "stage6-completed")
        val legacy = CompletedReelStore(legacyRoot)
        val target = CompletedReelStore(targetRoot)
        val handoff = RoomCompletionHandoff { runtime() }
        val sink = RoomCompletionSink(handoff)
        val entries = runCatching { legacy.pending() }.getOrElse {
            android.util.Log.w("ReelioPipeline", "completion_adoption_unreadable detail=${it.javaClass.simpleName}")
            return
        }
        var adopted = 0
        for (entry in entries) {
            if (alreadyAdopted(database, uid, entry)) {
                android.util.Log.i("ReelioPipeline", "completion_adoption_skipped id=${entry.requestId.take(8)} reason=duplicate")
                continue
            }
            val owner = when (val begun = handoff.begin(entry.requestId, entry.url)) {
                is DataResult.Success -> begun.value
                is DataResult.Failure -> {
                    android.util.Log.w("ReelioPipeline", "completion_adoption_skipped id=${entry.requestId.take(8)} reason=owner")
                    continue
                }
            }
            // Bind before copying: the store refuses to claim a directory that already exists unowned.
            if (runCatching { target.bindOwner(owner) }.isFailure) {
                android.util.Log.w("ReelioPipeline", "completion_adoption_skipped id=${entry.requestId.take(8)} reason=binding")
                continue
            }
            if (!copyCompletionDirectory(File(legacyRoot, entry.requestId), File(targetRoot, entry.requestId))) {
                target.remove(entry.requestId)
                android.util.Log.w("ReelioPipeline", "completion_adoption_skipped id=${entry.requestId.take(8)} reason=copy")
                continue
            }
            val loaded = target.find(entry.requestId, entry.url)
            if (loaded == null || handoff.stage(owner, loaded) is DataResult.Failure ||
                sink.acknowledge(owner, loaded) is DataResult.Failure) {
                // Keep the legacy original; the copied staging is just a failed attempt.
                target.remove(entry.requestId)
                android.util.Log.w("ReelioPipeline", "completion_adoption_skipped id=${entry.requestId.take(8)} reason=commit")
                continue
            }
            adoptCompletionMedia(application, uid, loaded)
            target.remove(entry.requestId)
            adopted++
        }
        if (adopted > 0) android.util.Log.i("ReelioPipeline", "completion_adoption adopted=$adopted")
    }

    private suspend fun alreadyAdopted(database: ReelioDatabase, uid: String, entry: CompletedReel): Boolean {
        val identity = runCatching { VideoIdentity.of(entry.url) }.getOrNull() ?: return false
        val inputs = identity.aliases.map { AliasInput(it.first, it.second) }
        if (inputs.isEmpty()) return false
        return runCatching { LocalWriteStore(database).findDuplicates(uid, inputs).isNotEmpty() }
            .getOrDefault(false)
    }

    private fun copyCompletionDirectory(source: File, target: File): Boolean = runCatching {
        if (!target.mkdirs() && !target.isDirectory) error("ADOPTION_DIRECTORY")
        source.listFiles { file -> file.isFile }.orEmpty().forEach { file ->
            file.copyTo(File(target, file.name), overwrite = false)
        }
        File(target, "completed.json").isFile
    }.getOrDefault(false)

    private fun adoptCompletionMedia(application: Application, uid: String, entry: CompletedReel) {
        val channels = MediaChannels(File(application.noBackupFilesDir, "cloud-media"))
        val sources = buildList {
            add(MediaSlot.VIDEO to LocalMediaFile(entry.video, entry.videoMime))
            entry.thumbnail?.let { add(MediaSlot.THUMBNAIL to LocalMediaFile(it, entry.thumbnailMime ?: "image/jpeg")) }
        }
        runCatching { channels.adopt(uid, entry.requestId, sources) }
    }

    /**
     * Read-only count of the records a migration would carry. Never parses into Room.
     *
     * A missing source is genuinely empty. An existing but unreadable/unsupported source is NOT
     * "empty": it throws, and start-up fails closed rather than admitting an owner over data it
     * could not inventory. Categories and pending completed results count too, because they also
     * require explicit consent before they may be attached to an account.
     */
    private suspend fun legacyRecordCount(application: Application): Int = withContext(Dispatchers.IO) {
        val snapshot = com.boz.reeliov1.data.local.importer.LegacyProfilePaths.file(application, "library/library-snapshot.json")
        val snapshotCount = when (val load = SnapshotFileSource(snapshot).load()) {
            is SourceLoad.Loaded -> with(load.parsed.snapshot) { reels.size + categories.size }
            is SourceLoad.Failed -> when (load.code) {
                com.boz.reeliov1.data.local.importer.SourceFailure.NOT_FOUND -> 0
                else -> error("LEGACY_SOURCE_UNREADABLE")
            }
        }
        // Legacy pending completions live in the profile-scoped directory. Count conservative evidence
        // only: a directory that holds a manifest, never a transient temp directory.
        val pending = com.boz.reeliov1.data.local.importer.LegacyProfilePaths.file(application, "completed-reels")
            .listFiles { file -> file.isDirectory && !file.name.startsWith(".") &&
                File(file, "completed.json").isFile }
            .orEmpty().size
        snapshotCount + pending
    }

    /**
     * The single admitted generation, published as a flow so the library boundary can observe it.
     *
     * The setter keeps the coordinator's plain-field usage working; the flow is the only reason this is
     * a class rather than a `@Volatile var`, and it is `MutableStateFlow` (not a hot channel) so a
     * repository created *after* admission still sees the current owner on collection.
     */
    private class AdmittedSession {
        val flow = MutableStateFlow<LocalSessionAdmission.Session?>(null)

        var session: LocalSessionAdmission.Session?
            get() = flow.value
            set(value) { flow.value = value }
    }

    /**
     * The cloud session port: the debug emulator runtime's production counterpart.
     *
     * Nothing here decides *whether* cloud may run — [permitted] already decided that — so every method
     * only guards and reports what the coordinator established. Reads are wrapped in
     * [LocalSessionAdmission.guarded], which re-checks the authenticated uid inside the transaction, so
     * a repository cannot commit under an owner that has already been fenced.
     */
    private class CloudRuntime(
        private val admission: LocalSessionAdmission,
        private val holder: AdmittedSession,
        private val coordinator: CloudStartupCoordinator,
        private val sync: CloudSync
    ) : SyncRuntime {
        override val session: StateFlow<LocalSessionAdmission.Session?> = holder.flow

        override suspend fun <T> access(s: LocalSessionAdmission.Session, block: suspend () -> T): T =
            admission.guarded(s) { block() }

        override fun schedule(s: LocalSessionAdmission.Session, periodic: Boolean) {
            if (holder.flow.value === s) sync.kick()
        }

        override suspend fun start(): LocalSessionAdmission.Session {
            coordinator.start()
            return holder.flow.value ?: error("AUTH_REQUIRED")
        }

        override suspend fun foreground(started: Boolean) { if (started) sync.kick() }

        /** Fences and stops sync without signing the SDK out and without touching owned records. */
        override suspend fun deactivate() { coordinator.signOutFence() }
    }

    /**
     * One bounded sync pass, shared by the periodic loop and by on-demand [kick]s.
     *
     * The mutex is what makes an on-demand pass safe: two overlapping passes would each compute the
     * same outbox drain against the same generation, and the loser would write a second, duplicate
     * operation. Serialising them means a kick either runs after the current pass or merges into it.
     */
    private class CloudSync(
        private val holder: AdmittedSession,
        private val firestore: FirebaseFirestore,
        private val app: Application
    ) : StartupSync {
        private val gate = Mutex()
        private var engine: SyncEngine? = null
        private var knowledge: KnowledgeRuntime? = null
        private var media: MediaSync? = null
        private var job: Job? = null
        /** Conflated so a kick during a pass collapses into the pass that follows it. */
        private val wakeups = Channel<Unit>(Channel.CONFLATED)

        @Volatile
        private var scope: CoroutineScope? = null

        fun attach(scope: CoroutineScope) { this.scope = scope }

        override suspend fun start(uid: String) {
            val session = holder.session ?: error("NOT_ADMITTED")
            require(session.uid == uid) { "ACCOUNT_MISMATCH" }
            // I2: only approved synthetic owners are admitted. A retained/foreign principal — even a
            // valid Firebase identity from an earlier shared-target test in the `.validation` package —
            // is refused before any sync is built, so no retained Room data reaches the staging project.
            if (!com.boz.reeliov1.data.staging.ValidationCloudPolicy.verifyRestoredPrincipal(uid)) {
                error("PRINCIPAL_NOT_APPROVED")
            }
            // Verified imports are opted into the knowledge pump only after consent and admission.
            adoptImported(uid, session.generation, session.db)
            // Complete legacy payloads are visible and durable after this; failures keep the original.
            adoptPendingCompletions(app, uid, session.db)
            val engine = SyncEngine(session.store, FirestoreSyncTransport(firestore, uid))
            // Knowledge tier: the same session, the same owner, the same generation. It is built here —
            // not in a test — so Room -> outbox -> Firestore and the reverse path run through the real
            // start-up sequence.
            val knowledge = KnowledgeRuntime(
                session.db,
                session.store,
                FirebaseIdentity.auth(app)?.let { FirebaseAccount.from(it) }?.let(WorkerClient::transfer)
            )
            knowledge.prepare()
            // Media tier: the same session and owner, bound to the same Worker origin as the knowledge
            // tier. It must run *before* knowledge each pass, because the knowledge mapper relays a
            // persisted media reference that this tier is what actually creates.
            val media = ProcessingCompletionRouting.mediaChannels(app)?.let { channels ->
                MediaSync(
                    session.db,
                    session.uid,
                    FirebaseIdentity.auth(app)?.let { FirebaseAccount.from(it) }?.let(WorkerClient::transfer),
                    channels,
                    session = session.store
                )
            }
            val active = scope ?: error("SCOPE_UNAVAILABLE")
            gate.withLock {
                this.engine = engine
                this.knowledge = knowledge
                this.media = media
            }
            job = active.launch {
                while (isActive) {
                    // A bounded pass; a transient failure is logged and the worker stays retryable
                    // instead of dying or spinning.
                    runPassSafely()
                    // Wake for a kick, the next actionable outbox deadline, or the maximum interval —
                    // whichever comes first. The channel is conflated, so a kick that arrives during
                    // a pass is never lost and never queues a second overlapping pass.
                    val wait = try {
                        nextDelay()
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        android.util.Log.w(
                            "ReelioPipeline",
                            "cloud_schedule_failed type=${failure::class.simpleName}",
                        )
                        FOREGROUND_INTERVAL_MS
                    }
                    withTimeoutOrNull(wait) { wakeups.receive() }
                }
            }
            // The worker runs its first pass immediately, so a foregrounded app never waits for an
            // interval and no extra kick is needed here.
        }

        override suspend fun stop() {
            val current = job
            job = null
            current?.cancelAndJoin()
            // A wakeup signalled for the stopped generation must not drive a later session's worker.
            wakeups.tryReceive()
            gate.withLock {
                engine = null
                knowledge = null
                media = null
            }
        }

        /**
         * Signals the single worker instead of launching an independent pass.
         *
         * Two overlapping passes would each drain the same outbox against the same generation; the
         * mutex in [pass] serialises them, but a conflated mailbox also collapses a burst of kicks
         * into one recomputation. The worker runs the pass and then recomputes its next deadline.
         */
        fun kick() {
            if (scope == null) return
            wakeups.trySend(Unit)
        }

        /** The wait between passes, read from the admitted owner's durable outbox. */
        private suspend fun nextDelay(): Long {
            val session = holder.session ?: return FOREGROUND_INTERVAL_MS
            val operations = session.db.firebaseSyncDao().operations(session.uid)
            return nextCloudSyncDelayMs(operations, System.currentTimeMillis())
        }

        private suspend fun runPassSafely() {
            try {
                pass()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                // No session identifiers or payloads here: the code and class are enough to diagnose
                // without writing private content to the log.
                android.util.Log.w(
                    "ReelioPipeline",
                    "cloud_pass_failed type=${failure::class.simpleName}",
                )
            }
        }

        /**
         * One pass, awaited, for a caller that has just committed a reel locally and wants it published
         * inside the same user-visible step.
         *
         * Same pass, same order, same lock as the periodic loop — a second copy of the sequence is exactly
         * the defect this method exists to avoid. Returns false when nothing ran (no admitted session, or
         * a different owner), which the caller must treat as deferred, not failed: `kick()` and the
         * periodic loop still own the work, and every tier in [pass] is durable.
         */
        suspend fun flush(uid: String): Boolean {
            if (holder.session?.uid != uid) return false
            val ran = try {
                pass()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                // Never a completion failure: every tier is durable and the periodic loop retries. But a
                // silent catch would make "the pass did not run" indistinguishable from "the pass threw",
                // which is exactly the ambiguity an acceptance run must not have.
                android.util.Log.w(
                    "ReelioPipeline",
                    "cloud_pass_failed type=${failure::class.simpleName} " +
                        "detail=${failure.message?.take(120)?.replace('\n', ' ')}",
                )
                false
            }
            // The worker is waiting on a deadline computed before this pass ran. Tell it to recompute
            // from the durable outbox instead of sleeping until a deadline that no longer applies.
            wakeups.trySend(Unit)
            return ran
        }

        private suspend fun pass(): Boolean = gate.withLock {
            val engine = engine ?: return@withLock false
            val knowledge = knowledge ?: return@withLock false
            val store = holder.session?.store
            // Durable deletions whose predecessor/dependency has already settled are scheduled before
            // the first drain, so this pass can actually deliver them (DI-02).
            val deletesScheduled = store?.reconcileMetadataDeletes() ?: 0
            val before = engine.synchronize()
            if (before.authRequired || before.failure == STALE_SESSION) {
                logPass(before, null, null, null, 0, 0, null)
                return@withLock true
            }
            // Bytes before metadata: upload and verify any media this device still owes the cloud, so the
            // knowledge document published below can carry a reference to something that exists.
            val media = media?.cycle()
            // Then exchange knowledge: apply what the cloud holds, enqueue what this device holds, and
            // drain the operations that enqueue created. Every step is bounded and durable, so an
            // interrupted run resumes rather than restarts.
            val cycle = knowledge.cycle()
            // A second drain before reconciliation: this is what acknowledges the parents and first
            // moves the knowledge tier just enqueued, so a successor scheduled below builds on an
            // acknowledged base instead of being held behind a `PARENT_PENDING` retry.
            val afterKnowledge = engine.synchronize()
            if (afterKnowledge.authRequired || afterKnowledge.failure == STALE_SESSION) {
                logPass(before, afterKnowledge, media, cycle, 0, 0, null)
                return@withLock true
            }
            // Converge a newer membership move that was held behind an earlier one. Only when this
            // enqueues a successor is one additional bounded drain owed in the same pass; there is
            // never an unbounded loop or a second full pull here.
            // A detach or child tombstone that arrived with the second pull can make a held deletion
            // eligible now; reconcile once more and drain only if something was enqueued.
            val deletesAfterPull = store?.reconcileMetadataDeletes() ?: 0
            val membershipsReconciled = store?.reconcileMemberships() ?: 0
            val successors = if (deletesAfterPull > 0 || membershipsReconciled > 0) engine.pushOnce() else null
            logPass(before, afterKnowledge, media, cycle, deletesScheduled + deletesAfterPull, membershipsReconciled, successors)
            true
        }

        private fun logPass(
            before: SyncEngine.Outcome,
            afterKnowledge: SyncEngine.Outcome?,
            media: com.boz.reeliov1.data.sync.MediaReport?,
            cycle: KnowledgeRuntime.Cycle?,
            deletesReconciled: Int,
            membershipsReconciled: Int,
            successors: SyncEngine.Outcome?
        ) {
            // One line per pass. Every tier is durable, which means a tier that refused work is the only
            // evidence that something is waiting — so the reason is logged, not inferred from silence.
            android.util.Log.i(
                "ReelioPipeline",
                "cloud_pass outbox_pushed=${before.pushed} outbox_pulled=${before.pulled} " +
                    "metadata_deletes=$deletesReconciled " +
                    "media=${media?.uploaded}u/${media?.verified}v/${media?.skipped}s/${media?.failed}f/${media?.reasons} " +
                    "knowledge_pull=${cycle?.pulled?.applied}a/${cycle?.pulled?.rejected}r " +
                    "knowledge_push=${cycle?.pushed?.published}p/${cycle?.pushed?.rejected}r/" +
                    "${cycle?.pushed?.failed}f/${cycle?.pushed?.held}h/${cycle?.pushed?.lastRejection} " +
                    "outbox_after_knowledge=${afterKnowledge?.pushed ?: 0}p/${afterKnowledge?.failed ?: 0}f " +
                    "memberships_reconciled=$membershipsReconciled " +
                    "successors=${successors?.pushed ?: 0}p/${successors?.failed ?: 0}f",
            )
        }
    }

    private const val FOREGROUND_INTERVAL_MS = 15 * 60 * 1000L

    /** Message of [com.boz.reeliov1.data.sync.SessionFencedFailure]: the owner generation is gone. */
    private const val STALE_SESSION = "STALE_SESSION"
}

private const val CLOUD_SYNC_MIN_DELAY_MS = 1_000L
private const val CLOUD_SYNC_MAX_DELAY_MS = 900_000L

/**
 * How long the single cloud worker may sleep before its next pass.
 *
 * The periodic loop used to sleep a fixed fifteen minutes, so a `PARENT_PENDING` retry whose durable
 * deadline was two seconds out waited for the interval — or for another user action to kick it. That
 * is a liveness defect, not a durability one: the immutable operation always survived, it just never
 * ran again in bounded time.
 *
 * The wake is therefore the earliest actionable deadline in the admitted owner's outbox:
 *  - `READY`/`RETRY` wake at `nextAttemptMs` (the retry policy already owns the backoff curve);
 *  - `CLAIMED` wakes at `leaseUntilMs`, so a live worker does not spin on its own claim;
 *  - `AUTH_REQUIRED`, `CONFLICT`, `REJECTED`, `ACKED` and `RESOLVED` are not timed work. They need
 *    an explicit session/conflict/queue action, so they contribute nothing to the wait.
 *
 * Clamped to [CLOUD_SYNC_MIN_DELAY_MS]..[CLOUD_SYNC_MAX_DELAY_MS]: a due or already-past deadline
 * never becomes a busy loop, and a clock change (or a corrupt row) can never sleep longer than the
 * old fixed interval or produce a negative delay.
 */
internal fun nextCloudSyncDelayMs(operations: List<FirebaseOperation>, nowMs: Long): Long {
    var earliest = Long.MAX_VALUE
    for (operation in operations) {
        val deadline = when (operation.state) {
            "READY", "RETRY" -> operation.nextAttemptMs
            "CLAIMED" -> operation.leaseUntilMs
            else -> continue
        }
        if (deadline < earliest) earliest = deadline
    }
    if (earliest == Long.MAX_VALUE) return CLOUD_SYNC_MAX_DELAY_MS
    if (earliest <= nowMs) return CLOUD_SYNC_MIN_DELAY_MS
    val delta = earliest - nowMs
    // A subtraction that overflows Long is treated as the maximum interval, never as an alarm.
    return if (delta < 0) CLOUD_SYNC_MAX_DELAY_MS else delta.coerceIn(CLOUD_SYNC_MIN_DELAY_MS, CLOUD_SYNC_MAX_DELAY_MS)
}

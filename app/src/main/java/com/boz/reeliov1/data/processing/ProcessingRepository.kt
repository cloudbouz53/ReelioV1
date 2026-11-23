package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.CredentialStore
import com.boz.reeliov1.data.EncryptedCredentialStore
import com.boz.reeliov1.data.CredentialStorageException
import com.boz.reeliov1.data.CredentialOwnerChangedException
import com.boz.reeliov1.data.OwnedCredential
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.data.sync.LocalMediaFile
import com.boz.reeliov1.data.sync.MediaAdoption
import com.boz.reeliov1.data.sync.MediaChannels
import com.boz.reeliov1.data.sync.MediaSlot
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import org.json.JSONObject

interface ProcessingRepository {
    val lastError: ProcessingJobError?

    /**
     * A locally committed completion for [requestId], or null when this attempt never reached one.
     * Used on restart. The default answers "nothing local".
     */
    suspend fun restoreCompleted(requestId: String): DataResult<ProcessingJob?> =
        DataResult.Success(null)

    /** [openRouterApiKey] authenticates both OpenRouter calls on the device. */
    suspend fun submitProcessing(
        url: String,
        requestId: String,
        openRouterApiKey: String = "",
    ): DataResult<ProcessingJob>

    /** Same as [submitProcessing], reporting each real step: on-device acquisition and AI processing, then the sync. */
    suspend fun submitProcessing(
        url: String,
        requestId: String,
        openRouterApiKey: String,
        onPhase: (SubmitPhase) -> Unit,
    ): DataResult<ProcessingJob> = submitProcessing(url, requestId, openRouterApiKey)

    /** Retries the local commit of results completed on the device but not yet persisted (e.g. after a restart). */
    suspend fun syncPending() {}
}

class RemoteProcessingRepository internal constructor(
    private val acquisition: MediaAcquisition? = null,
    private val completed: CompletedReelStore? = null,
    private val transcriber: OpenRouterTranscriber = OpenRouterTranscriber(),
    private val generator: OpenRouterGenerator = OpenRouterGenerator(),
    private val credentialStore: CredentialStore? = null,
    private val log: (String) -> Unit = { runCatching { android.util.Log.i("ReelioPipeline", it) } },
    private val completionHandoff: CompletionHandoff,
    /**
     * Where the cloud media tier collects bytes that must outlive the staging directory.
     *
     * A constructor default rather than a hard dependency: a null channel means "the staging area may be
     * deleted as soon as the completion is committed".
     */
    private val mediaChannels: MediaChannels? = null,
    /** The device owns the completion: it is acknowledged into Room and nothing is posted anywhere. */
    private val completionSink: CompletionSink,
    /** Runs after a durable local completion, so the cloud tiers see bytes that already exist. */
    private val completionContinuation: CompletionContinuation? = null,
    /** Early duplicate detection over the locally completed content. */
    private val duplicateIndex: DuplicateIndex? = null,
) : ProcessingRepository {

    constructor(
        context: android.content.Context,
        credentialStore: CredentialStore = EncryptedCredentialStore(context),
    ) : this(
        acquisition = AndroidMediaAcquisition(context),
        credentialStore = credentialStore,
        completed = ProcessingCompletionRouting.store(context),
        completionHandoff = ProcessingCompletionRouting.bridge(context),
        mediaChannels = ProcessingCompletionRouting.mediaChannels(context),
        completionSink = ProcessingCompletionRouting.completionSink(context),
        completionContinuation = ProcessingCompletionRouting.completionContinuation(context),
        duplicateIndex = ProcessingCompletionRouting.duplicateIndex(context),
        // The shipped sink. Every line is counters, ids and cost figures: no URL, no transcript, no key.
        // A real device therefore records "which stage, how long, how much" for `adb logcat` and for the
        // acceptance runs, without a second telemetry path that could drift from the code it describes.
        log = { android.util.Log.i(LOG_TAG, it) },
    )

    private val syncMutex = Mutex()

    /** Guards [claimedIdentities]; held only for the length of the pre-flight duplicate decision. */
    private val claims = Mutex()

    /** Video identities this process is currently paying to process. */
    private val claimedIdentities = mutableSetOf<String>()

    override var lastError: ProcessingJobError? = null
        private set

    override suspend fun restoreCompleted(requestId: String): DataResult<ProcessingJob?> {
        val handoff = completionHandoff
        val store = completed ?: return DataResult.Success(null)
        val recorded = withContext(Dispatchers.IO) { store.readOwner(requestId) }
            ?: return DataResult.Success(null)
        if (!handoff.authorize(recorded)) return DataResult.Failure(DataFailure.UNAUTHORIZED)
        return when (val done = handoff.completed(recorded)) {
            is DataResult.Failure -> done
            is DataResult.Success -> DataResult.Success(done.value?.let { job ->
                ProcessingJob(recorded.requestId, job.reelId, job.processing, alreadyExisted = true)
            })
        }
    }

    override suspend fun submitProcessing(
        url: String,
        requestId: String,
        openRouterApiKey: String,
    ): DataResult<ProcessingJob> = submitProcessing(url, requestId, openRouterApiKey) {}

    override suspend fun submitProcessing(
        url: String,
        requestId: String,
        openRouterApiKey: String,
        onPhase: (SubmitPhase) -> Unit,
    ): DataResult<ProcessingJob> {
        // Everything below this point can spend money: acquisition, transcription, generation. A video
        // this device already completed is answered from the local index instead, and a second attempt
        // at the same video while the first is still running is refused rather than paid for twice.
        val claim = claimDuplicate(url)
        when (claim) {
            is DuplicateClaim.Existing -> {
                log("request=$requestId duplicate=early reel=${claim.job.reelId} paid_calls=0")
                return DataResult.Success(claim.job)
            }
            DuplicateClaim.Busy -> {
                log("request=$requestId duplicate=in_flight paid_calls=0")
                lastError = ProcessingJobError("duplicate_in_flight", "", retryable = true, stage = ON_DEVICE_STAGE)
                return DataResult.Failure(DataFailure.CONFLICT, retryable = true)
            }
            is DuplicateClaim.Proceed -> Unit
        }
        val release = (claim as DuplicateClaim.Proceed).inFlightKey
        try {
            return completed?.withAttempt(requestId) { submitOwned(url, requestId, openRouterApiKey, onPhase) }
                ?: DataResult.Failure(DataFailure.CONFIGURATION)
        } finally {
            // Released on every outcome, including cancellation: a claim is a process-local fact about
            // what is running now, never about what exists.
            release?.let { claimed -> claims.withLock { claimedIdentities.remove(claimed) } }
        }
    }

    /**
     * One pre-flight answer, in three states, so the caller returns from any of them.
     *
     * A link without a reliable identity (an unsupported source, a share token) proceeds unclaimed: it is
     * not evidence of anything, and guessing would risk refusing a video the device has never seen.
     */
    private sealed interface DuplicateClaim {
        data class Existing(val job: ProcessingJob) : DuplicateClaim
        data object Busy : DuplicateClaim
        /** [inFlightKey] is non-null only when this attempt claimed the identity and must release it. */
        data class Proceed(val inFlightKey: String?) : DuplicateClaim
    }

    private suspend fun claimDuplicate(url: String): DuplicateClaim {
        val index = duplicateIndex ?: return DuplicateClaim.Proceed(null)
        val identity = VideoIdentity.of(url) ?: return DuplicateClaim.Proceed(null)
        val key = identity.key
        return claims.withLock {
            if (!claimedIdentities.add(key)) return@withLock DuplicateClaim.Busy
            when (val found = index.completedFor(identity)) {
                is DataResult.Success -> found.value?.let {
                    claimedIdentities.remove(key)
                    DuplicateClaim.Existing(it)
                } ?: DuplicateClaim.Proceed(key)
                is DataResult.Failure -> if (found.reason == DataFailure.UNAUTHORIZED) {
                    // No admitted owner: the ledger's own begin() reports this with the right failure, and
                    // nothing is claimed, so a later attempt after sign-in is neither blocked nor billed.
                    claimedIdentities.remove(key)
                    DuplicateClaim.Proceed(null)
                } else {
                    DuplicateClaim.Proceed(key)
                }
            }
        }
    }

    private suspend fun submitOwned(url: String, requestId: String, openRouterApiKey: String, onPhase: (SubmitPhase) -> Unit): DataResult<ProcessingJob> {
        lastError = null
        val parsedUrl = url.toHttpUrlOrNull()
        if (parsedUrl == null || !parsedUrl.isHttps || parsedUrl.username.isNotEmpty() || parsedUrl.password.isNotEmpty()) {
            return DataResult.Failure(DataFailure.VALIDATION, retryable = false)
        }
        try {
            val parsedUuid = UUID.fromString(requestId)
            require(parsedUuid.toString().equals(requestId, ignoreCase = true))
        } catch (_: Exception) {
            return DataResult.Failure(DataFailure.VALIDATION, retryable = false)
        }

        val store = completed ?: return DataResult.Failure(DataFailure.CONFIGURATION, retryable = false)
        // Capture verified ownership before acquisition, upload, or resuming a staged result.
        val recordedOwner = withContext(Dispatchers.IO) { store.readOwner(requestId) }
        if (recordedOwner != null && (recordedOwner.url != url || !completionHandoff.authorize(recordedOwner)))
            return DataResult.Failure(DataFailure.UNAUTHORIZED)
        val beginOwner = when (val begun = completionHandoff.begin(requestId, url)) {
            is DataResult.Success -> begun.value
            is DataResult.Failure -> return begun
        }
        try { withContext(Dispatchers.IO) { store.bindOwner(beginOwner) } }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { return DataResult.Failure(DataFailure.PERSISTENCE, retryable = false) }
        when (val recovered = completionHandoff.completed(beginOwner)) {
            is DataResult.Failure -> return recovered
            is DataResult.Success -> recovered.value?.let { return DataResult.Success(it) }
        }
        // A result already completed on this device for this request only needs syncing: never rerun AI.
        withContext(Dispatchers.IO) { store.find(requestId, url) }?.let { return sync(it, onPhase) }
        if (withContext(Dispatchers.IO) { store.hasStagingEvidence(requestId) })
            return DataResult.Failure(DataFailure.PERSISTENCE, retryable = false)
        // With a store, the key and its owner come only from the store; the caller's key is never trusted.
        val credential: OwnedCredential? = try {
            withContext(Dispatchers.IO) { credentialStore?.current() }
        } catch (_: CredentialStorageException) {
            lastError = ProcessingJobError(ProcessingErrorCodes.CREDENTIAL_STORAGE, "", true, "validation")
            return DataResult.Failure(DataFailure.PERSISTENCE, retryable = true)
        }
        val apiKey = if (credentialStore != null) credential?.key.orEmpty() else openRouterApiKey
        if (apiKey.isBlank()) {
            lastError = ProcessingJobError(ProcessingErrorCodes.KEY_MISSING, "", false, "validation")
            return DataResult.Failure(DataFailure.CONFIGURATION, retryable = false)
        }
        val mediaAcquisition = acquisition ?: return DataResult.Failure(DataFailure.CONFIGURATION, retryable = false)
        // Checked synchronously before every provider call, so a late auth event cannot let one through.
        fun keyForCall(): String {
            if (credential != null && credentialStore?.owner?.currentUid() != credential.uid) throw CredentialOwnerChangedException()
            return apiKey
        }
        val entry = try {
            withContext(Dispatchers.IO) {
                coroutineScope {
                    // Cancels the run (and its open HTTP calls) as soon as the account is not the key's owner.
                    val ownerWatch = if (credential != null && credentialStore != null) launch {
                        credentialStore.owner.uidChanges.collect { uid ->
                            if (uid != credential.uid) throw CredentialOwnerChangedException()
                        }
                    } else null
                    try {
                    val startedAt = Instant.now()
                    var transcription: Deferred<LocalTranscript>? = null
                    var generation: Deferred<BilingualResult>? = null
                    val transcribedAtMs = java.util.concurrent.atomic.AtomicLong(0)
                    val generationStartedMs = java.util.concurrent.atomic.AtomicLong(0)
                    val generatedAtMs = java.util.concurrent.atomic.AtomicLong(0)
                    // Downloads and framework muxing block; keep them off the caller's (main) thread.
                    mediaAcquisition.acquire(url, { stage -> onPhase(stage.toPhase()) }) { audio: File, mime: String, description: String? ->
                        val pending = async {
                            transcriber.transcribe(audio, mime, keyForCall()).also { transcribedAtMs.set(System.currentTimeMillis()) }
                        }
                        transcription = pending
                        // Qwen needs only the complete transcript, not the video: it overlaps the video download/mux.
                        generation = async {
                            val text = pending.await().text
                            generationStartedMs.set(System.currentTimeMillis())
                            generator.generate(text, keyForCall(), description).also { generatedAtMs.set(System.currentTimeMillis()) }
                        }
                    }.use { media ->
                        val acquiredAt = System.currentTimeMillis()
                        onPhase(SubmitPhase.TRANSCRIBING)
                        val transcript = transcription?.await() ?: transcriber.transcribe(media.audio, media.audioMime, keyForCall())
                            .also { transcribedAtMs.set(System.currentTimeMillis()) }
                        onPhase(SubmitPhase.GENERATING)
                        val result = generation?.await() ?: run {
                            generationStartedMs.set(System.currentTimeMillis())
                            generator.generate(transcript.text, keyForCall(), runCatching { JSONObject(media.metadataJson).optString("description") }.getOrNull())
                        }
                        val generatedAt = System.currentTimeMillis()
                        val transcribedAt = transcribedAtMs.get()
                        val generationStarted = generationStartedMs.get()
                        val generationEnd = generatedAtMs.get().takeIf { it > 0 } ?: generatedAt
                        log("request=$requestId provider=${OpenRouter.PROVIDER} " +
                            "acquire_ms=${acquiredAt - startedAt.toEpochMilli()} " +
                            "transcription_model=${OpenRouterTranscriber.MODEL} transcription_ms=${java.time.Duration.between(transcript.startedAt, transcript.completedAt).toMillis()} " +
                            "transcription_done_at_ms=${transcribedAt - startedAt.toEpochMilli()} " +
                            "transcription_wait_ms=${maxOf(0, transcribedAt - acquiredAt)} " +
                            "generation_model=${OpenRouterGenerator.MODEL} generation_ms=${generationEnd - generationStarted} " +
                            "generation_handoff_ms=${generationStarted - transcribedAt} " +
                            "generation_wait_ms=${maxOf(0, generatedAt - acquiredAt)} " +
                            "audio=${media.audioMime} audio_bytes=${media.audio.length()} transcript_chars=${transcript.text.length} " +
                            "ar_points=${result.ar.keyPoints.size} en_points=${result.en.keyPoints.size}")
                        // Provider accounting, one line per paid call. Measured and estimated costs are
                        // labelled by cost_source and never summed: no total is claimed that the provider
                        // did not report.
                        transcript.usage?.let { log("request=$requestId openrouter_usage transcription ${it.line()}") }
                        result.usage?.let { log("request=$requestId openrouter_usage generation ${it.line()}") }
                        store.save(requestId, url, media, transcript, result, startedAt)
                    }
                    } finally { ownerWatch?.cancel() }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: CredentialOwnerChangedException) {
            lastError = ProcessingJobError(ProcessingErrorCodes.ACCOUNT_CHANGED, "", false, "validation")
            return DataResult.Failure(DataFailure.UNAUTHORIZED, retryable = false)
        } catch (failure: AcquisitionFailure) {
            lastError = ProcessingJobError(failure.code.lowercase(), "", failure.retryable, ON_DEVICE_STAGE)
            return DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE, failure.retryable)
        } catch (failure: ProviderFailure) {
            lastError = ProcessingJobError(failure.code, "", failure.retryable, failure.stage)
            log("request=$requestId provider=${OpenRouter.PROVIDER} failed stage=${failure.stage} code=${failure.code} " +
                "detail=${failure.detail} retryable=${failure.retryable}")
            return DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE, failure.retryable)
        } catch (_: IOException) {
            return DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE, retryable = true)
        } catch (_: Exception) {
            return DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE, retryable = false)
        }
        return sync(entry, onPhase)
    }

    override suspend fun syncPending() {
        val store = completed ?: return
        withContext(Dispatchers.IO) { store.pending() }.forEach { entry ->
            store.withAttempt(entry.requestId) { sync(entry) {} }
        }
    }

    /**
     * Commits a device-completed Reel into Room through the completion sink.
     * Staging is released after the local commit; failures preserve the result for retry. Replays do not
     * repeat completed extraction or AI. The request id is the idempotency key, so a retry never creates
     * a second Reel or object.
     */
    private suspend fun sync(entry: CompletedReel, onPhase: (SubmitPhase) -> Unit): DataResult<ProcessingJob> =
        syncMutex.withLock {
            val store = completed ?: return DataResult.Failure(DataFailure.CONFIGURATION, retryable = false)
            if (store.find(entry.requestId) == null) return DataResult.Failure(DataFailure.NOT_FOUND, retryable = false)
            val owner = withContext(Dispatchers.IO) { store.readOwner(entry.requestId) }
                ?: return DataResult.Failure(DataFailure.UNAUTHORIZED)
            if (owner.url != entry.url || !completionHandoff.authorize(owner))
                return DataResult.Failure(DataFailure.UNAUTHORIZED)
            // COMMITTED is checked before restaging: a committed attempt needs only the settlement
            // tail, never a second candidate write.
            when (val recovered = completionHandoff.completed(owner)) {
                is DataResult.Failure -> return recovered
                is DataResult.Success -> if (recovered.value != null) {
                    // The reel already exists in Room, so this is the last moment the bytes are
                    // still addressable. Adopt them before the staging area is deleted, then let the
                    // cloud continue — a device that died between commit and upload resumes here.
                    settle(owner, entry, store)
                    return DataResult.Success(recovered.value)
                }
            }
            when (val staged = completionHandoff.stage(owner, entry)) {
                is DataResult.Failure -> return staged
                is DataResult.Success -> Unit
            }
            onPhase(SubmitPhase.SYNCING)
            val syncStartedAt = System.currentTimeMillis()
            val result = completionSink.acknowledge(owner, entry)
            log("request=${entry.requestId} sync_ms=${System.currentTimeMillis() - syncStartedAt} " +
                "completion=local_room " +
                "outcome=${if (result is DataResult.Success) "ok reel=${result.value.reelId}" else "failed ${lastError?.code}"} " +
                "total_ms=${System.currentTimeMillis() - entry.startedAt.toEpochMilli()}")
            if (result is DataResult.Success) {
                settle(owner, entry, store)
            } else if (lastError == null) {
                lastError = ProcessingJobError("sync_failed", "", (result as DataResult.Failure).retryable, SYNC_STAGE)
            } else {
                lastError = lastError?.let { it.copy(stage = it.stage ?: SYNC_STAGE) }
            }
            result
        }

    /**
     * The tail of a successful completion: bytes into the durable media channel, staging dropped, then the
     * cloud continuation.
     *
     * The order is the invariant, not an optimisation. `CloudSync.pass()` uploads media before knowledge so
     * that a published document can reference media that exists; publishing here before the bytes are
     * adopted would break that from this side. A failed adoption therefore skips the publish and leaves the
     * work to the durable retry: [syncPending] finds the committed attempt, adopts, and settles again.
     */
    private suspend fun settle(owner: CompletionOwner, entry: CompletedReel, store: CompletedReelStore) {
        if (!adoptMedia(owner, entry)) return
        withContext(Dispatchers.IO) { store.remove(entry.requestId) }
        val continuation = completionContinuation ?: return
        if (!continuation.publish(owner)) {
            log("request=${entry.requestId} cloud_pass=deferred")
        }
    }

    /**
     * Moves the staged video and thumbnail into the durable media directory.
     *
     * @return true when the staging area may be cleaned up. A failure keeps the staging directory on
     *   purpose: the next attempt then has real bytes to adopt instead of a reel that silently has no
     *   media for the rest of its life.
     */
    private suspend fun adoptMedia(owner: CompletionOwner, entry: CompletedReel): Boolean {
        val channels = mediaChannels ?: return true
        val sources = buildList {
            add(MediaSlot.VIDEO to LocalMediaFile(entry.video, entry.videoMime))
            entry.thumbnail?.let { add(MediaSlot.THUMBNAIL to LocalMediaFile(it, entry.thumbnailMime ?: "image/jpeg")) }
        }
        return when (val adopted = withContext(Dispatchers.IO) { channels.adopt(owner.uid, entry.requestId, sources) }) {
            is MediaAdoption.Stored -> true
            is MediaAdoption.Failed -> {
                log("request=${entry.requestId} media_adoption=${adopted.code}")
                false
            }
        }
    }

    private fun AcquisitionStage.toPhase() = when (this) {
        AcquisitionStage.DETECTION -> SubmitPhase.DETECTING
        AcquisitionStage.EXTRACTION -> SubmitPhase.EXTRACTING
        AcquisitionStage.TRANSCRIPTION_MEDIA -> SubmitPhase.DOWNLOADING_TRANSCRIPTION_MEDIA
        AcquisitionStage.VIDEO -> SubmitPhase.DOWNLOADING_VIDEO
    }

    private companion object {
        /** Stage name for failures raised while acquiring media on the device. */
        const val ON_DEVICE_STAGE = "extraction"
        /** Stage name for failures persisting an already-completed result. */
        const val SYNC_STAGE = "sync"
        /** Stable logcat tag for the shipped pipeline log: stages, timings, ids, usage. Nothing else. */
        const val LOG_TAG = "ReelioPipeline"
    }
}

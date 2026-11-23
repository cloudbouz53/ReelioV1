package com.boz.reeliov1.data.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.boz.reeliov1.data.CredentialStore
import com.boz.reeliov1.data.EncryptedCredentialStore
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.MediaKind
import com.boz.reeliov1.data.processing.ProcessingJob
import com.boz.reeliov1.data.processing.ProcessingErrorCodes
import com.boz.reeliov1.data.processing.ProcessingRepository
import com.boz.reeliov1.data.processing.SubmitPhase
import com.boz.reeliov1.data.processing.RemoteProcessingRepository
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class HomeViewModel @JvmOverloads constructor(
    application: Application,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val credentialStore: CredentialStore = EncryptedCredentialStore(application),
    private val processingRepository: ProcessingRepository = RemoteProcessingRepository(application, credentialStore = credentialStore),
    private val reelioRepository: com.boz.reeliov1.data.library.LibraryDetailsRepository =
        com.boz.reeliov1.data.local.LibraryRepositoryProvider.create(application),
    private val reelLoader: suspend (String) -> DataResult<Reel> = { reelioRepository.loadReel(it) }
) : AndroidViewModel(application) {

    suspend fun resolveThumbnail(id: String) =
        reelioRepository.resolveMedia(id, MediaKind.THUMBNAIL)

    private val sessionLock = Any()
    private var generation = 0L
    private var duplicateLookupGeneration = 0L
    private var libraryGeneration = 0L
    private var libraryResult: Reel? = null

    private val _uiState = MutableStateFlow(
        HomeUiState(
            urlInput = savedStateHandle.get<String>(KEY_INPUT_URL) ?: "",
            activeJobId = savedStateHandle.get<String>(KEY_JOB_ID),
            isConfigured = runCatching { credentialStore.isProcessingConfigured() }.getOrDefault(false)
        )
    )
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
    // True while the repository runs on-device work (extraction, download, transcription, generation); cleared before the sync.
    @Volatile private var onDevice = false
    // True while an already-completed result is being persisted; cancelling then must keep that result.
    @Volatile private var syncing = false
    private var detectJob: Job? = null
    private var duplicateLookupJob: Job? = null
    private var categoryJob: Job? = null
    private var saveCategoryJob: Job? = null

    init {
        viewModelScope.launch {
            _uiState.map { it.stage.isBusy() }.distinctUntilChanged()
                .collect { com.boz.reeliov1.data.management.ProcessingActivity.active = it }
        }
        // Library state is cleared on a library session change. Processing is account scoped separately:
        // an authenticated-account change cancels a run (see onAccountChanged), never a library session change.
        viewModelScope.launch {
            credentialStore.owner.uidChanges.collect { uid -> onAccountChanged(uid) }
        }
        viewModelScope.launch {
            reelioRepository.sessionChanges.collect {
                synchronized(sessionLock) {
                    duplicateLookupGeneration++
                    libraryGeneration++
                    if (libraryResult != null && _uiState.value.completedReel === libraryResult) {
                        _uiState.update { it.copy(completedReel = null) }
                        savedStateHandle.remove<String>(KEY_COMPLETED_REEL_ID)
                    }
                    libraryResult = null
                    duplicateLookupJob?.cancel(); categoryJob?.cancel(); saveCategoryJob?.cancel()
                    _uiState.update { it.copy(duplicateLookupState = DuplicateLookupState.Idle,
                        categories = emptyList(), selectedCategoryId = null, categoriesLoading = false,
                        categoriesFailed = false, isSavingCategory = false, isCreateCategoryOpen = false) }
                }
            }
        }
        discardSavedRunOfAnotherAccount()
        val restoredJobId = savedStateHandle.get<String>(KEY_JOB_ID)
        val restoredReelId = savedStateHandle.get<String>(KEY_COMPLETED_REEL_ID)
        val isCancellingRestored = savedStateHandle.get<Boolean>(KEY_IS_CANCELLING) ?: false

        if (!restoredReelId.isNullOrBlank()) {
            loadAuthoritativeReel(restoredReelId)
        } else if (!restoredJobId.isNullOrBlank()) {
            // A committed completion is restored from Room; nothing is ever polled.
            _uiState.update {
                it.copy(
                    activeJobId = restoredJobId,
                    stage = HomeProcessingStage.PREPARING,
                    isCancelling = isCancellingRestored
                )
            }
            if (isCancellingRestored) finishLocalCancel() else restoreLocalCompletion(restoredJobId)
        } else if (isCancellingRestored) {
            // Killed while a local attempt was running: its work is gone with the process, so settle the cancel.
            finishLocalCancel()
        }
        if (!_uiState.value.stage.isBusy()) {
            // Results completed on the device before a failed sync or a restart are persisted without rerunning AI.
            viewModelScope.launch { processingRepository.syncPending() }
        }
    }

    private fun currentUid(): String? = runCatching { credentialStore.owner.currentUid() }.getOrNull()

    private fun hasSavedRun(): Boolean =
        !savedStateHandle.get<String>(KEY_JOB_ID).isNullOrBlank() ||
            savedStateHandle.get<Boolean>(KEY_IS_CANCELLING) == true

    /** A run saved before process death resumes only for the account that started it; a missing owner counts as a mismatch. */
    private fun discardSavedRunOfAnotherAccount() {
        if (!savedStateHandle.get<String>(KEY_COMPLETED_REEL_ID).isNullOrBlank() || !hasSavedRun()) return
        val uid = currentUid()
        if (uid == null || savedStateHandle.get<String>(KEY_JOB_OWNER) != uid) discardRun()
    }

    private fun onAccountChanged(uid: String?) {
        _uiState.update {
            it.copy(isConfigured = runCatching { credentialStore.isProcessingConfigured() }.getOrDefault(false))
        }
        val stage = _uiState.value.stage
        val showsRun = stage.isBusy() || stage == HomeProcessingStage.FAILED
        // Only a run that was started under some account has an owner; a restored completed reel is library state.
        val runOwner = savedStateHandle.get<String>(KEY_JOB_OWNER)
        if (showsRun && runOwner != null && runOwner != uid) discardRun()
    }

    /** Stops the run and returns Home to idle with no failure state. Cancelling the job aborts open provider calls. */
    private fun discardRun() {
        activeJob?.cancel()
        activeJob = null
        savedStateHandle.remove<String>(KEY_REQUEST_ID)
        savedStateHandle.remove<String>(KEY_JOB_ID)
        savedStateHandle.remove<Boolean>(KEY_ON_DEVICE)
        savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
        savedStateHandle.remove<Boolean>(KEY_NEEDS_FRESH_REQUEST_ID)
        savedStateHandle.remove<String>(KEY_JOB_OWNER)
        onDevice = false
        syncing = false
        _uiState.update {
            it.copy(
                stage = HomeProcessingStage.IDLE,
                stageDetail = null,
                activeJobId = null,
                isCancelling = false,
                failureReason = null,
                failureMessage = null,
                failureCode = null,
                failureStage = null,
                canRetry = false,
            )
        }
    }

    fun setUrl(url: String) {
        val trimmed = url.trim()
        if (trimmed == _uiState.value.urlInput) return
        val prevUrl = savedStateHandle.get<String>(KEY_INPUT_URL) ?: ""
        synchronized(sessionLock) {
            generation++
            detectJob?.cancel()
            detectJob = null
            duplicateLookupJob?.cancel()
            duplicateLookupJob = null
            categoryJob?.cancel()
            categoryJob = null
            saveCategoryJob?.cancel()
            saveCategoryJob = null
            if (trimmed != prevUrl) {
                savedStateHandle[KEY_INPUT_URL] = trimmed
                savedStateHandle[KEY_REQUEST_ID] = UUID.randomUUID().toString()
                savedStateHandle.remove<String>(KEY_JOB_ID)
                savedStateHandle.remove<String>(KEY_COMPLETED_REEL_ID)
                savedStateHandle.remove<Boolean>(KEY_NEEDS_FRESH_REQUEST_ID)
                savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
            }
        }
        val lookupState = if (isSupportedVideoUrl(trimmed)) DuplicateLookupState.Checking(trimmed)
            else DuplicateLookupState.Idle
        _uiState.update {
            it.copy(
                urlInput = trimmed,
                urlError = null,
                duplicateLookupState = lookupState,
                detectionState = DetectedVideoLoadState.Idle
            )
        }
    }

    fun clearUrl() {
        synchronized(sessionLock) {
            generation++
            detectJob?.cancel()
            detectJob = null
            duplicateLookupJob?.cancel()
            duplicateLookupJob = null
            categoryJob?.cancel()
            categoryJob = null
            saveCategoryJob?.cancel()
            saveCategoryJob = null
            savedStateHandle.remove<String>(KEY_INPUT_URL)
            savedStateHandle.remove<String>(KEY_REQUEST_ID)
            savedStateHandle.remove<String>(KEY_JOB_ID)
            savedStateHandle.remove<String>(KEY_COMPLETED_REEL_ID)
            savedStateHandle.remove<Boolean>(KEY_NEEDS_FRESH_REQUEST_ID)
            savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
        }
        _uiState.update {
            it.copy(
                urlInput = "",
                urlError = null,
                duplicateLookupState = DuplicateLookupState.Idle,
                detectionState = DetectedVideoLoadState.Idle
            )
        }
    }

    private fun isSupportedVideoUrl(url: String): Boolean =
        (SourceValidator.validate(url) as? SourceValidation.Valid)?.source?.route?.isVideo == true

    fun validateUrl(): Boolean = validatedProcessingUrl() != null

    /**
     * Runs [SourceValidator] on the Home input. Returns the validator's operational URL, the only
     * form ever handed to processing, or null after setting [HomeUiState.urlError].
     */
    private fun validatedProcessingUrl(): String? =
        when (val validation = SourceValidator.validate(_uiState.value.urlInput.trim())) {
            is SourceValidation.Valid -> {
                _uiState.update { it.copy(urlError = null) }
                validation.source.operationalUrl.toString()
            }
            is SourceValidation.Rejected -> {
                val error = when (validation.reason) {
                    SourceRejection.UNSUPPORTED_HOST -> "unsupported_platform"
                    SourceRejection.UNSUPPORTED_ROUTE -> "unsupported_route"
                    else -> "invalid_url"
                }
                _uiState.update { it.copy(urlError = error) }
                null
            }
        }

    fun prepareDetectedReel() {
        val trimmed = _uiState.value.urlInput.trim()
        if (trimmed.isEmpty()) return
        val currentGen = synchronized(sessionLock) { generation }
        _uiState.update { it.copy(detectionState = DetectedVideoLoadState.Detecting(trimmed)) }

        when (val validation = SourceValidator.validate(trimmed)) {
            is SourceValidation.Valid -> {
                val source = validation.source
                val route = source.route
                val preview: NativePreview = if (route is SourceRoute.InstagramRoute && route.isAmbiguous) {
                    NativePreview.Video(
                        platform = source.platform,
                        canonicalUrl = source.canonicalSourceUrl,
                        displayId = route.displayId,
                        isEligibleForProcessing = true,
                        isAmbiguous = true
                    )
                } else if (route.isVideo) {
                    NativePreview.Video(
                        platform = source.platform,
                        canonicalUrl = source.canonicalSourceUrl,
                        displayId = route.displayId,
                        isEligibleForProcessing = true,
                        isAmbiguous = false
                    )
                } else {
                    NativePreview.Post(
                        platform = source.platform,
                        canonicalUrl = source.canonicalSourceUrl,
                        postKind = route.javaClass.simpleName,
                        isEligibleForProcessing = false,
                        notice = "Reelio currently supports video content only. Photo and text posts cannot be processed."
                    )
                }
                synchronized(sessionLock) {
                    if (generation == currentGen) {
                        _uiState.update { it.copy(detectionState = DetectedVideoLoadState.Ready(preview, trimmed)) }
                    }
                }
            }
            is SourceValidation.Rejected -> {
                synchronized(sessionLock) {
                    if (generation == currentGen) {
                        _uiState.update {
                            it.copy(
                                detectionState = DetectedVideoLoadState.Error(
                                    message = "Unsupported link",
                                    url = trimmed,
                                    reason = DataFailure.VALIDATION
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    fun scheduleDuplicateLookup() {
        val trimmed = _uiState.value.urlInput.trim()
        if (!isSupportedVideoUrl(trimmed)) {
            _uiState.update { it.copy(duplicateLookupState = DuplicateLookupState.Idle) }
            return
        }
        when (val current = _uiState.value.duplicateLookupState) {
            is DuplicateLookupState.ExistingReel -> if (current.url == trimmed) return
            is DuplicateLookupState.NotFound -> if (current.url == trimmed) return
            else -> Unit
        }

        duplicateLookupJob?.cancel()
        _uiState.update {
            if (it.urlInput.trim() == trimmed) it.copy(duplicateLookupState = DuplicateLookupState.Checking(trimmed))
            else it
        }
        duplicateLookupJob = viewModelScope.launch {
            delay(300)
            checkIsDuplicate()
        }
    }

    fun continueFromHome(onExistingReel: (String) -> Unit) {
        val state = _uiState.value
        if (!state.canContinue) return
        when (val lookup = state.duplicateLookupState) {
            is DuplicateLookupState.ExistingReel -> onExistingReel(lookup.match.reel.id)
            is DuplicateLookupState.NotFound -> startProcessing()
            else -> Unit
        }
    }

    suspend fun checkIsDuplicate(): DuplicateCheckResult {
        val (currentGen, lookupGen, trimmed) = synchronized(sessionLock) {
            duplicateLookupGeneration++
            Triple(generation, duplicateLookupGeneration, _uiState.value.urlInput.trim())
        }
        val validation = SourceValidator.validate(trimmed)
        if (validation !is SourceValidation.Valid || !validation.source.route.isVideo) {
            synchronized(sessionLock) {
                if (generation == currentGen && duplicateLookupGeneration == lookupGen && _uiState.value.urlInput.trim() == trimmed) {
                    _uiState.update { it.copy(duplicateLookupState = DuplicateLookupState.Idle) }
                }
            }
            return DuplicateCheckResult.NotDuplicate
        }
        synchronized(sessionLock) {
            if (generation == currentGen && duplicateLookupGeneration == lookupGen && _uiState.value.urlInput.trim() == trimmed) {
                _uiState.update { it.copy(duplicateLookupState = DuplicateLookupState.Checking(trimmed)) }
            }
        }

        val aliases = linkedSetOf(trimmed).apply {
            add(validation.source.canonicalSourceUrl)
            add(validation.source.persistedInputUrl)
        }

        fun isCurrent(): Boolean = synchronized(sessionLock) {
            generation == currentGen && duplicateLookupGeneration == lookupGen && _uiState.value.urlInput.trim() == trimmed
        }

        fun finish(state: DuplicateLookupState, result: DuplicateCheckResult): DuplicateCheckResult {
            synchronized(sessionLock) {
                if (!isCurrent()) return DuplicateCheckResult.Stale
                _uiState.update { it.copy(duplicateLookupState = state) }
            }
            return result
        }

        return try {
            when (val lookupResult = reelioRepository.lookupAliases(aliases.toList())) {
                is DataResult.Success -> {
                    val reelIds = lookupResult.value
                    if (reelIds.isNotEmpty()) {
                        when (val reelResult = reelLoader(reelIds.first())) {
                            is DataResult.Success -> {
                                val categoryName = duplicateCategoryName(reelResult.value.id)
                                finish(
                                    DuplicateLookupState.ExistingReel(
                                        trimmed,
                                        DuplicateMatch(reel = reelResult.value, categoryName = categoryName)
                                    ),
                                    DuplicateCheckResult.Duplicate
                                )
                            }
                            is DataResult.Failure -> finish(
                                DuplicateLookupState.Error(trimmed),
                                DuplicateCheckResult.Unavailable
                            )
                        }
                    } else {
                        finish(DuplicateLookupState.NotFound(trimmed), DuplicateCheckResult.NotDuplicate)
                    }
                }
                is DataResult.Failure -> finish(
                    DuplicateLookupState.Error(trimmed),
                    DuplicateCheckResult.Unavailable
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            finish(DuplicateLookupState.Error(trimmed), DuplicateCheckResult.Failed)
        }
    }

    private suspend fun duplicateCategoryName(reelId: String): String? {
        val categoryId = (reelioRepository.loadMembership(reelId) as? DataResult.Success)?.value ?: return null
        return (reelioRepository.loadCategory(categoryId) as? DataResult.Success)?.value?.name
    }

    fun startProcessing() {
        if (_uiState.value.stage.isBusy() || _uiState.value.duplicateMatch != null) return

        val url = validatedProcessingUrl() ?: return

        val credential = runCatching { credentialStore.current() }.getOrNull()
        val openRouterKey = credential?.key.orEmpty()
        if (credential != null) savedStateHandle[KEY_JOB_OWNER] = credential.uid
        else savedStateHandle.remove<String>(KEY_JOB_OWNER)

        var requestId = savedStateHandle.get<String>(KEY_REQUEST_ID)
        if (requestId.isNullOrBlank()) {
            requestId = UUID.randomUUID().toString()
            savedStateHandle[KEY_REQUEST_ID] = requestId
        }

        savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
        savedStateHandle.remove<Boolean>(KEY_ON_DEVICE)
        onDevice = false
        syncing = false
        _uiState.update {
            it.copy(
                stage = HomeProcessingStage.PREPARING,
                stageDetail = "validation",
                urlError = null,
                failureReason = null,
                failureMessage = null,
                failureCode = null,
                failureStage = null,
                canRetry = false,
                isCancelling = false
            )
        }

        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            val submitResult = processingRepository.submitProcessing(url, requestId, openRouterKey) { phase ->
                onSubmitPhase(phase)
            }
            onDevice = false
            syncing = false
            savedStateHandle.remove<Boolean>(KEY_ON_DEVICE)
            if (submitResult is DataResult.Failure &&
                processingRepository.lastError?.code == ProcessingErrorCodes.ACCOUNT_CHANGED) {
                // The account changed mid-run: the new account must see neither the run nor a failure.
                discardRun()
                return@launch
            }
            when (submitResult) {
                is DataResult.Success -> {
                    val job = submitResult.value
                    savedStateHandle[KEY_JOB_ID] = job.jobId
                    _uiState.update { it.copy(activeJobId = job.jobId) }

                    val cancellationRequested = synchronized(sessionLock) {
                        _uiState.value.isCancelling || (savedStateHandle.get<Boolean>(KEY_IS_CANCELLING) == true)
                    }

                    when (job.processing.status) {
                        // A completion that is already committed wins over a late cancel request.
                        ProcessingStatus.COMPLETED -> {
                            if (cancellationRequested) clearCancelIntent()
                            loadAuthoritativeReel(job.reelId ?: job.jobId)
                        }
                        ProcessingStatus.FAILED -> {
                            if (cancellationRequested) clearCancelIntent()
                            handleJobFailure(job)
                        }
                        // The on-device repository only returns terminal jobs; anything else is not a result.
                        ProcessingStatus.PENDING, ProcessingStatus.PROCESSING ->
                            if (cancellationRequested) finishLocalCancel() else failInterrupted()
                    }
                }
                is DataResult.Failure -> {
                    val cancellationRequested = synchronized(sessionLock) {
                        _uiState.value.isCancelling || (savedStateHandle.get<Boolean>(KEY_IS_CANCELLING) == true)
                    }
                    val lastErr = processingRepository.lastError
                    if (cancellationRequested) {
                        _uiState.update { it.copy(isCancelling = false) }
                        savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
                        _uiState.update {
                            it.copy(
                                stage = HomeProcessingStage.FAILED,
                                failureReason = submitResult.reason,
                                failureCode = lastErr?.code ?: "processing_cancelled",
                                failureStage = lastErr?.stage,
                                failureMessage = lastErr?.message,
                                canRetry = submitResult.retryable
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(
                                stage = HomeProcessingStage.FAILED,
                                failureReason = submitResult.reason,
                                failureCode = lastErr?.code,
                                failureStage = lastErr?.stage,
                                failureMessage = lastErr?.message,
                                canRetry = submitResult.retryable
                            )
                        }
                    }
                }
            }
        }
    }

    fun retry() {
        val completedReelId = savedStateHandle.get<String>(KEY_COMPLETED_REEL_ID)
        val existingJobId = savedStateHandle.get<String>(KEY_JOB_ID)
        val needsFreshRequestId = savedStateHandle.get<Boolean>(KEY_NEEDS_FRESH_REQUEST_ID) ?: false

        when {
            !completedReelId.isNullOrBlank() -> {
                loadAuthoritativeReel(completedReelId)
            }
            !existingJobId.isNullOrBlank() -> {
                resumeLocalCompletion(existingJobId)
            }
            needsFreshRequestId -> {
                savedStateHandle[KEY_REQUEST_ID] = UUID.randomUUID().toString()
                savedStateHandle.remove<Boolean>(KEY_NEEDS_FRESH_REQUEST_ID)
                startProcessing()
            }
            else -> {
                startProcessing()
            }
        }
    }

    /**
     * Restart path for a locally-owned attempt.
     *
     * A committed completion is reopened from Room; an attempt that died before a complete payload
     * exists is an interrupted local job and offers an explicit retry. Neither case reruns paid AI
     * calls, and neither contacts a backend.
     */
    private fun restoreLocalCompletion(jobId: String) {
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            val restored = processingRepository.restoreCompleted(jobId)
            if (!coroutineContext.isActive || !_uiState.value.stage.isBusy()) return@launch
            if (restored is DataResult.Success && restored.value != null) {
                loadAuthoritativeReel(restored.value.reelId ?: jobId)
            } else {
                failInterrupted()
            }
        }
    }

    /** An attempt that never reached a committed completion: offer an explicit retry with a fresh request id. */
    private fun failInterrupted() {
        savedStateHandle.remove<String>(KEY_JOB_ID)
        savedStateHandle[KEY_NEEDS_FRESH_REQUEST_ID] = true
        _uiState.update {
            it.copy(
                stage = HomeProcessingStage.FAILED,
                activeJobId = null,
                failureReason = DataFailure.MEDIA_UNAVAILABLE,
                failureCode = "processing_interrupted",
                failureStage = "extraction",
                failureMessage = null,
                canRetry = true,
            )
        }
    }

    private fun clearCancelIntent() {
        _uiState.update { it.copy(isCancelling = false) }
        savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
    }

    /** Retry of a job id that was already issued: look its committed completion up again in Room. */
    private fun resumeLocalCompletion(jobId: String) {
        _uiState.update {
            it.copy(
                stage = HomeProcessingStage.PREPARING,
                activeJobId = jobId,
                failureReason = null,
                failureCode = null,
                failureMessage = null,
                failureStage = null,
                canRetry = false,
                isCancelling = false
            )
        }
        restoreLocalCompletion(jobId)
    }

    private fun loadAuthoritativeReel(reelId: String) {
        val expectedLibraryGeneration = libraryGeneration
        val expectedRequestId = savedStateHandle.get<String>(KEY_REQUEST_ID)
        val expectedUrl = _uiState.value.urlInput
        _uiState.update { it.copy(stage = HomeProcessingStage.SAVING, failureReason = null, failureCode = null) }
        activeJob?.cancel()
        categoryJob?.cancel()
        categoryJob = null
        saveCategoryJob?.cancel()
        saveCategoryJob = null
        activeJob = viewModelScope.launch {
            when (val reelResult = reelLoader(reelId)) {
                is DataResult.Success -> {
                    if (!coroutineContext.isActive) return@launch
                    val currentRequestId = savedStateHandle.get<String>(KEY_REQUEST_ID)
                    if (currentRequestId != expectedRequestId || _uiState.value.urlInput != expectedUrl) return@launch
                    if (_uiState.value.isCancelling || _uiState.value.stage == HomeProcessingStage.IDLE) return@launch

                    if (libraryGeneration != expectedLibraryGeneration) return@launch
                    val reel = reelResult.value
                    if (reel.id != reelId || reel.processing.status != ProcessingStatus.COMPLETED) {
                        savedStateHandle[KEY_COMPLETED_REEL_ID] = reelId
                        _uiState.update {
                            it.copy(
                                stage = HomeProcessingStage.FAILED,
                                failureReason = DataFailure.PERSISTENCE,
                                canRetry = true
                            )
                        }
                        return@launch
                    }

                    libraryResult = reel
                    savedStateHandle[KEY_COMPLETED_REEL_ID] = reelId
                    savedStateHandle.remove<String>(KEY_JOB_ID)
                    savedStateHandle.remove<Boolean>(KEY_NEEDS_FRESH_REQUEST_ID)
                    savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
                    _uiState.update {
                        it.copy(
                            stage = HomeProcessingStage.COMPLETED,
                            completedReel = reel,
                            activeJobId = null,
                            canRetry = false
                        )
                    }
                }
                is DataResult.Failure -> {
                    if (!coroutineContext.isActive) return@launch
                    val currentRequestId = savedStateHandle.get<String>(KEY_REQUEST_ID)
                    if (currentRequestId != expectedRequestId || _uiState.value.urlInput != expectedUrl || libraryGeneration != expectedLibraryGeneration) return@launch

                    savedStateHandle[KEY_COMPLETED_REEL_ID] = reelId
                    savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
                    _uiState.update {
                        it.copy(
                            stage = HomeProcessingStage.FAILED,
                            failureReason = reelResult.reason,
                            canRetry = reelResult.retryable
                        )
                    }
                }
            }
        }
    }

    fun cancelProcessing() {
        if (!_uiState.value.stage.isBusy() || _uiState.value.isCancelling) return

        // A job id exists only once the attempt returned: the completion is then already committed and wins.
        if (!_uiState.value.activeJobId.isNullOrBlank()) return
        _uiState.update { it.copy(isCancelling = true) }
        savedStateHandle[KEY_IS_CANCELLING] = true

        if (onDevice) {
            // Still on the device: stop extraction, download, transcription or generation now; scratch files are deleted.
            activeJob?.cancel()
            activeJob = null
            finishLocalCancel()
        } else if (syncing) {
            // The AI result is already saved locally: stop only the sync and keep the request id so a retry just syncs.
            activeJob?.cancel()
            activeJob = null
            syncing = false
            savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
            _uiState.update {
                it.copy(
                    stage = HomeProcessingStage.FAILED,
                    isCancelling = false,
                    failureCode = "sync_cancelled",
                    failureStage = "sync",
                    failureMessage = null,
                    canRetry = true,
                )
            }
        }
    }

    /** Called on a background thread for each real step: on-device work, then the sync of the completed result. */
    private fun onSubmitPhase(phase: SubmitPhase) {
        val local = phase != SubmitPhase.SYNCING
        syncing = !local
        if (onDevice != local) {
            onDevice = local
            viewModelScope.launch { if (local) savedStateHandle[KEY_ON_DEVICE] = true else savedStateHandle.remove<Boolean>(KEY_ON_DEVICE) }
        }
        _uiState.update {
            if (!it.stage.isBusy()) it else it.copy(
                stage = when (phase) {
                    SubmitPhase.DETECTING -> HomeProcessingStage.PREPARING
                    SubmitPhase.EXTRACTING, SubmitPhase.DOWNLOADING_TRANSCRIPTION_MEDIA,
                    SubmitPhase.DOWNLOADING_VIDEO -> HomeProcessingStage.EXTRACTING
                    SubmitPhase.TRANSCRIBING -> HomeProcessingStage.TRANSCRIBING
                    SubmitPhase.GENERATING -> HomeProcessingStage.GENERATING
                    SubmitPhase.SYNCING -> HomeProcessingStage.SAVING
                },
                stageDetail = phase.name.lowercase(),
            )
        }
    }

    private fun finishLocalCancel() {
        savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
        savedStateHandle.remove<Boolean>(KEY_ON_DEVICE)
        savedStateHandle[KEY_NEEDS_FRESH_REQUEST_ID] = true
        _uiState.update {
            it.copy(
                stage = HomeProcessingStage.FAILED,
                isCancelling = false,
                activeJobId = null,
                failureCode = "processing_cancelled",
                failureStage = "extraction",
                failureMessage = null,
                canRetry = true,
            )
        }
    }

    private fun handleJobFailure(job: ProcessingJob) {
        savedStateHandle.remove<String>(KEY_JOB_ID)
        savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
        savedStateHandle[KEY_NEEDS_FRESH_REQUEST_ID] = true
        val isCancelled = job.error?.code == "processing_cancelled" || job.processing.failureCode == "processing_cancelled"
        _uiState.update {
            it.copy(
                stage = HomeProcessingStage.FAILED,
                activeJobId = null,
                failureCode = if (isCancelled) "processing_cancelled" else (job.error?.code ?: job.processing.failureCode),
                failureMessage = job.error?.message,
                failureStage = job.error?.stage ?: job.processing.stage,
                canRetry = job.error?.retryable ?: isCancelled
            )
        }
    }

    fun reset() {
        activeJob?.cancel()
        activeJob = null
        detectJob?.cancel()
        detectJob = null
        duplicateLookupJob?.cancel()
        duplicateLookupJob = null
        categoryJob?.cancel()
        categoryJob = null
        saveCategoryJob?.cancel()
        saveCategoryJob = null
        synchronized(sessionLock) {
            generation++
        }
        savedStateHandle.remove<String>(KEY_JOB_ID)
        savedStateHandle.remove<String>(KEY_COMPLETED_REEL_ID)
        savedStateHandle.remove<String>(KEY_REQUEST_ID)
        savedStateHandle.remove<String>(KEY_INPUT_URL)
        savedStateHandle.remove<Boolean>(KEY_NEEDS_FRESH_REQUEST_ID)
        savedStateHandle.remove<Boolean>(KEY_IS_CANCELLING)
        savedStateHandle.remove<Boolean>(KEY_ON_DEVICE)
        savedStateHandle.remove<String>(KEY_JOB_OWNER)
        onDevice = false
        _uiState.update {
            HomeUiState(isConfigured = runCatching { credentialStore.isProcessingConfigured() }.getOrDefault(false))
        }
    }

    fun resetHome() = reset()

    fun loadCategoriesForSelection() {
        val (capturedGen, capturedReelId) = synchronized(sessionLock) {
            generation to _uiState.value.completedReel?.id
        }
        categoryJob?.cancel()
        _uiState.update { it.copy(categoriesLoading = true, categoriesFailed = false) }
        categoryJob = viewModelScope.launch {
            when (val result = reelioRepository.libraryCategories("", true, null)) {
                is DataResult.Success -> {
                    val options = result.value.items.map { HomeCategoryOption(it.id, it.name, it.count) }
                    synchronized(sessionLock) {
                        if (generation != capturedGen || _uiState.value.stage == HomeProcessingStage.IDLE || _uiState.value.completedReel?.id != capturedReelId) {
                            return@launch
                        }
                        _uiState.update {
                            it.copy(
                                categories = options,
                                categoriesLoading = false,
                                categoriesFailed = false
                            )
                        }
                    }
                }
                is DataResult.Failure -> {
                    synchronized(sessionLock) {
                        if (generation != capturedGen || _uiState.value.stage == HomeProcessingStage.IDLE || _uiState.value.completedReel?.id != capturedReelId) {
                            return@launch
                        }
                        _uiState.update { it.copy(categoriesLoading = false, categoriesFailed = true) }
                    }
                }
            }
        }
    }

    fun selectCategory(categoryId: String?) {
        _uiState.update { it.copy(selectedCategoryId = categoryId) }
    }

    fun openCreateCategoryDialog(open: Boolean) {
        _uiState.update { it.copy(isCreateCategoryOpen = open, newCategoryError = false) }
    }

    fun createAndSelectCategory(name: String, onCreated: ((String) -> Unit)? = null) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 32) return
        val (capturedGen, capturedReelId) = synchronized(sessionLock) {
            generation to _uiState.value.completedReel?.id
        }
        categoryJob?.cancel()
        categoryJob = viewModelScope.launch {
            val newId = UUID.randomUUID().toString()
            when (val result = reelioRepository.createCategory(newId, trimmed)) {
                is DataResult.Success -> {
                    val created = result.value
                    synchronized(sessionLock) {
                        if (generation != capturedGen || _uiState.value.stage == HomeProcessingStage.IDLE || _uiState.value.completedReel?.id != capturedReelId) {
                            return@launch
                        }
                        _uiState.update { state ->
                            state.copy(
                                categories = state.categories + HomeCategoryOption(created.id, created.name, 0),
                                selectedCategoryId = created.id,
                                isCreateCategoryOpen = false,
                                newCategoryError = false
                            )
                        }
                    }
                    onCreated?.invoke(created.id)
                }
                is DataResult.Failure -> {
                    synchronized(sessionLock) {
                        if (generation != capturedGen || _uiState.value.stage == HomeProcessingStage.IDLE || _uiState.value.completedReel?.id != capturedReelId) {
                            return@launch
                        }
                        _uiState.update { it.copy(newCategoryError = true) }
                    }
                }
            }
        }
    }

    fun saveReelToSelectedCategory(onSuccess: () -> Unit) {
        saveReelToCategory(_uiState.value.selectedCategoryId, onSuccess)
    }

    fun saveReelToCategory(categoryId: String?, onSuccess: () -> Unit) {
        val reelId = _uiState.value.completedReel?.id ?: return
        if (_uiState.value.isSavingCategory) return
        val (capturedGen, capturedReelId) = synchronized(sessionLock) {
            generation to reelId
        }
        saveCategoryJob?.cancel()
        _uiState.update { it.copy(isSavingCategory = true) }
        saveCategoryJob = viewModelScope.launch {
            when (reelioRepository.setCategory(reelId, categoryId)) {
                is DataResult.Success -> {
                    synchronized(sessionLock) {
                        if (generation != capturedGen || _uiState.value.stage == HomeProcessingStage.IDLE || _uiState.value.completedReel?.id != capturedReelId) {
                            return@launch
                        }
                        _uiState.update { it.copy(isSavingCategory = false) }
                    }
                    onSuccess()
                }
                is DataResult.Failure -> {
                    synchronized(sessionLock) {
                        if (generation != capturedGen || _uiState.value.stage == HomeProcessingStage.IDLE || _uiState.value.completedReel?.id != capturedReelId) {
                            return@launch
                        }
                        _uiState.update { it.copy(isSavingCategory = false) }
                    }
                    // Even if category assignment fails, allow user to proceed
                    onSuccess()
                }
            }
        }
    }

    companion object {
        private const val KEY_INPUT_URL = "home_input_url"
        private const val KEY_REQUEST_ID = "home_request_id"
        private const val KEY_JOB_ID = "home_job_id"
        private const val KEY_COMPLETED_REEL_ID = "home_completed_reel_id"
        private const val KEY_NEEDS_FRESH_REQUEST_ID = "home_needs_fresh_request_id"
        private const val KEY_IS_CANCELLING = "home_is_cancelling"
        private const val KEY_ON_DEVICE = "home_on_device"
        /** The uid whose OpenRouter key started the saved run. A run is resumed only for this account. */
        private const val KEY_JOB_OWNER = "home_job_owner"
    }

    override fun onCleared() {
        com.boz.reeliov1.data.management.ProcessingActivity.active = false
        super.onCleared()
    }
}

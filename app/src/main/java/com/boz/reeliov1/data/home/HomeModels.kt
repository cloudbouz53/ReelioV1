package com.boz.reeliov1.data.home

import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.Reel

enum class HomeProcessingStage {
    IDLE,
    PREPARING,
    EXTRACTING,
    TRANSCRIBING,
    GENERATING,
    SAVING,
    COMPLETED,
    FAILED;

    fun isBusy(): Boolean = this in setOf(PREPARING, EXTRACTING, TRANSCRIBING, GENERATING, SAVING)
}

sealed interface DetectedVideoLoadState {
    data object Idle : DetectedVideoLoadState
    data class Detecting(val url: String) : DetectedVideoLoadState
    data class Ready(val preview: NativePreview, val url: String) : DetectedVideoLoadState
    data class Error(val message: String, val url: String, val reason: DataFailure = DataFailure.VALIDATION) : DetectedVideoLoadState
}

sealed interface NativePreview {
    data class Video(
        val platform: Platform,
        val canonicalUrl: String,
        val displayId: String?,
        val title: String? = null,
        val creator: String? = null,
        val durationSeconds: Long? = null,
        val thumbnailUrl: String? = null,
        val isEligibleForProcessing: Boolean = true,
        val isAmbiguous: Boolean = false
    ) : NativePreview

    data class Post(
        val platform: Platform,
        val canonicalUrl: String,
        val postKind: String,
        val isEligibleForProcessing: Boolean = false,
        val notice: String? = null
    ) : NativePreview
}

data class DuplicateMatch(
    val reel: Reel,
    val categoryName: String? = null
)

sealed interface DuplicateLookupState {
    data object Idle : DuplicateLookupState
    data class Checking(val url: String) : DuplicateLookupState
    data class ExistingReel(val url: String, val match: DuplicateMatch) : DuplicateLookupState
    data class NotFound(val url: String) : DuplicateLookupState
    data class Error(val url: String) : DuplicateLookupState
}

enum class DuplicateCheckResult {
    Duplicate,
    NotDuplicate,
    Unavailable,
    Failed,
    Stale
}

data class HomeCategoryOption(
    val id: String,
    val name: String,
    val count: Int = 0
)

data class HomeUiState(
    // Existing fields preserved for backward compatibility with existing tests/callers
    val urlInput: String = "",
    val urlError: String? = null,
    val stage: HomeProcessingStage = HomeProcessingStage.IDLE,
    val stageDetail: String? = null,
    val activeJobId: String? = null,
    val completedReel: Reel? = null,
    val failureReason: DataFailure? = null,
    val failureMessage: String? = null,
    val failureCode: String? = null,
    val failureStage: String? = null,
    val canRetry: Boolean = false,
    val isCancelling: Boolean = false,
    val isConfigured: Boolean = true,

    // Parity fields for multi-screen detection & duplicate flow
    val duplicateLookupState: DuplicateLookupState = DuplicateLookupState.Idle,
    val detectionState: DetectedVideoLoadState = DetectedVideoLoadState.Idle,

    // Parity fields for category selection flow
    val categories: List<HomeCategoryOption> = emptyList(),
    val selectedCategoryId: String? = null,
    val categoriesLoading: Boolean = false,
    val categoriesFailed: Boolean = false,
    val isSavingCategory: Boolean = false,
    val isCreateCategoryOpen: Boolean = false,
    val newCategoryError: Boolean = false
) {
    // Computed getter aliases so data class copy() never leaves them stale
    val videoUrl: String get() = urlInput
    val isUrlError: Boolean get() = urlError != null
    val duplicateMatch: DuplicateMatch? get() =
        (duplicateLookupState as? DuplicateLookupState.ExistingReel)?.match
    val isDuplicate: Boolean get() = duplicateMatch != null
    val duplicateCheckedUrl: String? get() = when (val lookup = duplicateLookupState) {
        is DuplicateLookupState.ExistingReel -> lookup.url
        is DuplicateLookupState.NotFound -> lookup.url
        else -> null
    }
    val canContinue: Boolean get() {
        if (stage.isBusy()) return false
        return when (val lookup = duplicateLookupState) {
            is DuplicateLookupState.NotFound -> lookup.url == urlInput.trim()
            else -> false
        }
    }

    val processingStage: Int get() = when (stage) {
        HomeProcessingStage.PREPARING, HomeProcessingStage.EXTRACTING -> 1
        HomeProcessingStage.TRANSCRIBING, HomeProcessingStage.GENERATING -> 2
        HomeProcessingStage.SAVING, HomeProcessingStage.COMPLETED -> 3
        else -> 0
    }
}

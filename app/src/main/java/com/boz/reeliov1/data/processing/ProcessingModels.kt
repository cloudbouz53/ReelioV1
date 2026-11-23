package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.library.ReelProcessing

data class ProcessingJobError(
    val code: String,
    val message: String,
    val retryable: Boolean = false,
    val stage: String? = null
)

data class ProcessingJob(
    val jobId: String,
    val reelId: String?,
    val processing: ReelProcessing,
    val error: ProcessingJobError? = null,
    val alreadyExisted: Boolean = false
)

/** Real processing steps, in order. Everything before SYNCING runs on the device. */
enum class SubmitPhase { DETECTING, EXTRACTING, DOWNLOADING_TRANSCRIPTION_MEDIA, DOWNLOADING_VIDEO, TRANSCRIBING, GENERATING, SYNCING }

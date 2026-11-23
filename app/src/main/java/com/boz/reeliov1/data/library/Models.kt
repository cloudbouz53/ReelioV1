package com.boz.reeliov1.data.library

import com.boz.reeliov1.data.AppLanguage

enum class Platform { YOUTUBE, INSTAGRAM, FACEBOOK, TIKTOK }
enum class ContentType { VIDEO, IMAGE, POST }
enum class ProcessingStatus { PENDING, PROCESSING, COMPLETED, FAILED }
enum class MediaState { SOURCE, PENDING, PERSISTED, FAILED }

data class ReelIdentity(
    val platform: Platform,
    val platformContentId: String?,
    val canonicalIdentity: String?,
    val contentType: ContentType = ContentType.VIDEO,
    val originalUrl: String,
    val canonicalUrl: String,
    val aliases: List<String> = emptyList()
)

data class ReelMetadata(
    val title: String? = null,
    val description: String? = null,
    val creator: String? = null,
    val creatorId: String? = null,
    val durationMs: Long? = null,
    val publishedAt: String? = null
) {
    val duration: String get() = formatDuration(durationMs)
}

/** Stable logical bucket/key. Signed playback URLs belong only to ResolvedMedia. */
data class R2Reference(
    val objectKey: String,
    val mimeType: String,
    val sizeBytes: Long,
    val persistedAt: String,
    val sha256: String? = null,
    val bucket: String = "primary"
)

data class MediaReference(
    val state: MediaState = MediaState.PENDING,
    val sourceUrl: String? = null,
    val sourceExpiresAt: String? = null,
    val persistent: R2Reference? = null
)

data class ReelMedia(val thumbnail: MediaReference? = null, val video: MediaReference? = null)
data class TranscriptSegment(val text: String, val startMs: Long, val endMs: Long)
data class Transcript(
    val text: String,
    val language: String? = null,
    val provider: String? = null,
    val providerModel: String? = null,
    val startedAt: String? = null,
    val completedAt: String? = null,
    val segments: List<TranscriptSegment> = emptyList()
)

data class LanguageResult(
    val explanation: String,
    val summary: String,
    val keyPoints: List<String>,
    val tags: List<String> = emptyList(),
    val title: String? = null
)
data class ReelProcessing(
    val status: ProcessingStatus = ProcessingStatus.PENDING,
    val version: Int = 1,
    val stage: String? = null,
    val groqModel: String? = null,
    val startedAt: String? = null,
    val completedAt: String? = null,
    val failureCode: String? = null,
    val ar: LanguageResult? = null,
    val en: LanguageResult? = null
) {
    /** Pure presentation selection: no repository, network or provider dependency. */
    fun forLanguage(language: AppLanguage): LanguageResult? = when (language) {
        AppLanguage.ARABIC -> ar
        AppLanguage.ENGLISH -> en
    }
}

data class ReelNote(val id: String, val text: String, val createdAt: String, val updatedAt: String)

data class Reel(
    val id: String,
    val identity: ReelIdentity,
    val metadata: ReelMetadata = ReelMetadata(),
    val media: ReelMedia = ReelMedia(),
    val transcript: Transcript? = null,
    val processing: ReelProcessing = ReelProcessing(),
    val schemaVersion: Int = 1,
    val revision: Int = 0,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val notes: List<ReelNote> = emptyList(),
    val links: RelatedLinks = RelatedLinks(),
    /** Set when the stored links could not be fully read (see `RelatedLinksCodec`). */
    val linksErrorCode: String? = null
)

fun Reel.displayTitle(language: AppLanguage): String =
    processing.forLanguage(language)?.title?.takeIf(String::isNotBlank)
        ?: metadata.title?.takeIf(String::isNotBlank) ?: identity.canonicalUrl

data class Category(val id: String, val name: String, val createdAt: String, val updatedAt: String)
data class Page<T>(val items: List<T>, val offset: Int, val limit: Int)
enum class MediaKind(val path: String) { VIDEO("video"), THUMBNAIL("thumbnail") }
data class ResolvedMedia(
    val url: String, val persistent: Boolean, val expiresAt: String?,
    val objectKey: String?, val mimeType: String?
)

enum class DataFailure {
    BACKEND_UNAVAILABLE, REDIS_UNAVAILABLE, NOT_FOUND, VALIDATION,
    MALFORMED_RESPONSE, MEDIA_UNAVAILABLE, PERSISTENCE, CONFIGURATION, CONFLICT, UNAUTHORIZED
}

sealed interface DataResult<out T> {
    data class Success<T>(val value: T) : DataResult<T>
    data class Failure(val reason: DataFailure, val retryable: Boolean = false) : DataResult<Nothing>
}

data class ReelDetailsState(
    val reelId: String? = null,
    val isLoading: Boolean = false,
    val reel: Reel? = null,
    val failure: DataFailure? = null,
    val resolvedVideoUrl: String? = null,
    val isResolvingVideo: Boolean = false,
    val videoResolveFailure: DataFailure? = null,
    /** A Notes mutation is in flight; the editor stays open until the backend confirms. */
    val isSavingNote: Boolean = false,
    /** A related-link edit is in flight; further link edits are ignored until it settles. */
    val isSavingLink: Boolean = false,
    val noteFailure: DataFailure? = null
)


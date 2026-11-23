package com.boz.platformdetector.extraction.facebook.post

import com.boz.platformdetector.extraction.*
import okhttp3.HttpUrl

internal data class FbPhoto(val id: String, val uri: HttpUrl, val width: Int?, val height: Int?) {
    override fun toString() = "FbPhoto(metadata=<redacted>)"
}
internal data class FacebookPostCandidate(val postId: String?, val photoId: String?, val text: String?, val author: String?,
    val createdAtSeconds: Long?, val photos: List<FbPhoto>, val videoId: String?, val textOnly: Boolean?) {
    val viable: Boolean get() = !text.isNullOrBlank() || photos.isNotEmpty() || videoId != null
    fun merge(other: FacebookPostCandidate): FacebookPostCandidate = copy(
        text = text ?: other.text, author = author ?: other.author, createdAtSeconds = createdAtSeconds ?: other.createdAtSeconds,
        photos = (photos + other.photos).distinctBy { it.id }, videoId = videoId ?: other.videoId)
    fun sameIdentity(other: FacebookPostCandidate): Boolean =
        postId != null && postId == other.postId || photoId != null && photoId == other.photoId
    fun media(target: FacebookPostTarget, strategy: String): UnifiedMedia {
        val id = postId?.takeIf { it.matches(Regex("[0-9]{1,30}")) }
            ?: (target as? FacebookPostTarget.Photo)?.let { "photo_${it.fbid}" }
            ?: (target as? FacebookPostTarget.Story)?.let { it.storyId ?: it.pfbid }
            ?: throw ExtractionException(ErrorMapper.error(ErrorCategory.PARSE_DRIFT).copy(detail = "missing-content-id"))
        val images = photos.mapIndexed { index, photo -> MediaImage(photo.uri, photo.width, photo.height,
            itemIndex = index.takeIf { photos.size > 1 }) }
        return UnifiedMedia(Platform.FACEBOOK, id,
            when (images.size) { 0 -> ContentType.TEXT; 1 -> ContentType.IMAGE; else -> ContentType.CAROUSEL },
            caption = text, creator = author, publishedAt = createdAtSeconds?.times(1000),
            thumbnailUrl = images.firstOrNull()?.url, images = images, requestContext = RequestContext(),
            sourceClient = "desktop-navigation", strategy = strategy)
    }
    override fun toString() = "FacebookPostCandidate(photos=${photos.size}, metadata=<redacted>)"
}

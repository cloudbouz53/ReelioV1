package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.home.SourceRoute
import com.boz.reeliov1.data.home.SourceValidation
import com.boz.reeliov1.data.home.SourceValidator
import com.boz.reeliov1.data.home.ValidatedSource
import com.boz.reeliov1.data.local.AliasKinds

/**
 * The identities a submitted link has *before* a byte is downloaded or a paid call is made.
 *
 * This is deliberately the same alias vocabulary the completion commit writes
 * ([AliasKinds.CANONICAL_URL] for URL spellings, [AliasKinds.PLATFORM_ID] for `platform:contentId`),
 * so a pre-flight lookup and the commit-time uniqueness check can never disagree about what "the same
 * video" means.
 *
 * Only *reliable* identities are produced:
 *  - [inputUrl] is the text the user submitted, exactly as the commit stores it as `original_url`;
 *  - [canonicalUrl] is the normalised form the source validator already trusts for routing;
 *  - [platformId] comes from a route that carries a platform content id literally in the URL. Routes
 *    whose id only exists after resolution (share links, stories, photo posts) yield null: an
 *    unresolved token is not an identity, and matching on one would risk declaring two different
 *    videos equal.
 */
internal data class VideoIdentity(
    val inputUrl: String,
    val canonicalUrl: String?,
    val platformId: String?,
) {
    /** Alias inputs in the exact `(kind, value)` shape the alias table is keyed by. */
    val aliases: List<Pair<String, String>>
        get() = buildList {
            add(AliasKinds.CANONICAL_URL to inputUrl)
            canonicalUrl?.takeIf { it != inputUrl }?.let { add(AliasKinds.CANONICAL_URL to it) }
            platformId?.let { add(AliasKinds.PLATFORM_ID to it) }
        }

    /** The strongest identity available, used only to serialise in-process claims. */
    val key: String
        get() = platformId ?: canonicalUrl ?: inputUrl

    companion object {
        /**
         * @return null when the link is not a supported video source. Null means "no reliable identity",
         *   which routes the caller to its previous behaviour rather than to a guess.
         */
        fun of(url: String): VideoIdentity? {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return null
            val validation = SourceValidator.validate(trimmed)
            if (validation !is SourceValidation.Valid) return null
            val source = validation.source
            if (!source.route.isVideo) return null
            return VideoIdentity(
                inputUrl = trimmed,
                canonicalUrl = source.canonicalSourceUrl,
                platformId = contentId(source),
            )
        }

        /** `platform:contentId`, matching the `canonical_identity` the acquisition records at commit time. */
        private fun contentId(source: ValidatedSource): String? {
            val id = when (val route = source.route) {
                is SourceRoute.YoutubeVideo -> route.videoId
                is SourceRoute.InstagramRoute -> route.shortcode
                is SourceRoute.TiktokItem -> route.itemId.takeIf { !route.isPhoto }
                is SourceRoute.FacebookVideo -> route.videoId
                // Share links, stories, photo posts and post links carry a token, not a content id.
                is SourceRoute.FacebookVideoLink, is SourceRoute.FacebookStory,
                is SourceRoute.FacebookPostLink, is SourceRoute.FacebookPhoto,
                is SourceRoute.TiktokLink -> return null
            } ?: return null
            if (id.isBlank() || id.length > MAX_CONTENT_ID_LENGTH) return null
            return "${source.platform.name}:$id"
        }

        private const val MAX_CONTENT_ID_LENGTH = 128
    }
}

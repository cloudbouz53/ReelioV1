package com.boz.platformdetector.extraction

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Host-only detection result; no content-ID parsing occurs here. */
data class DetectedUrl(val platform: Platform, val url: HttpUrl) {
    override fun toString(): String = "DetectedUrl(platform=$platform, url=${UrlSanitizer.origin(url)})"
}

/** Accepts HTTP(S) and scheme-less public platform URLs; throws a typed error otherwise.
 * Only documented hosts and presentation prefixes are accepted, never arbitrary subdomains.
 */
object PlatformDetector {
    fun detect(input: String): DetectedUrl {
        val value = input.trim()
        val hasScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(value)
        val hostWithPort = Regex("^[^/?#]+:[0-9]+(?:[/?#]|$)").containsMatchIn(value)
        val candidate = when {
            value.startsWith("//") -> "https:$value"
            hostWithPort -> "https://$value"
            hasScheme -> value
            else -> "https://$value"
        }
        val url = candidate.toHttpUrlOrNull()
            ?: throw ExtractionException(ErrorMapper.error(ErrorCategory.INVALID_URL))
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || value.isEmpty()) {
            throw ExtractionException(ErrorMapper.error(ErrorCategory.INVALID_URL))
        }
        return DetectedUrl(classify(url) ?: throw ExtractionException(ErrorMapper.error(ErrorCategory.UNSUPPORTED_URL)), url)
    }

    fun classify(url: HttpUrl): Platform? {
        val host = url.host.removeSuffix(".")
        val base = host.removePrefix("www.").removePrefix("m.").removePrefix("mobile.").removePrefix("web.")
        return when (base) {
            "youtube.com", "youtu.be", "youtube-nocookie.com", "music.youtube.com" -> Platform.YOUTUBE
            "instagram.com", "instagr.am" -> Platform.INSTAGRAM
            "facebook.com", "fb.watch" -> Platform.FACEBOOK
            "tiktok.com", "vm.tiktok.com", "vt.tiktok.com" -> Platform.TIKTOK
            else -> null
        }
    }
}

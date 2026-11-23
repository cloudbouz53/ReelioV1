package com.boz.reeliov1.data.library

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * A validated absolute http(s) URL. The single validator for detected and pasted links.
 * [value] is what is stored and opened; [normalized] is only for duplicate detection.
 */
class RelatedLinkUrl private constructor(
    val value: String,
    /** Lowercase host without a leading `www.`, for display and grounding. */
    val host: String,
    val normalized: String,
    val pathSegments: List<String>
) {
    companion object {
        const val MAX_LENGTH = 2048
        private val SCHEME_LIKE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:(?!\\d)")
        private val SCHEME_NAME = Regex("^[A-Za-z][A-Za-z0-9+.-]*$")
        private val HOST = Regex("^[\\p{L}\\p{N}]([\\p{L}\\p{N}-]*[\\p{L}\\p{N}])?(\\.[\\p{L}\\p{N}]([\\p{L}\\p{N}-]*[\\p{L}\\p{N}])?)+$")
        private val ACCEPTED_SCHEMES = setOf("http", "https")

        /** Returns null for anything that is not an accepted link. Adds `https://` when no scheme is given. */
        fun parse(raw: String): RelatedLinkUrl? {
            val text = raw.trim()
            if (text.isEmpty() || text.any { it.isWhitespace() || it.isISOControl() }) return null
            val candidate = withScheme(text) ?: return null
            if (candidate.length > MAX_LENGTH) return null
            val uri = try { URI(candidate) } catch (_: URISyntaxException) { return null }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme !in ACCEPTED_SCHEMES) return null
            val fullHost = uri.host?.lowercase(Locale.ROOT)?.takeIf(HOST::matches) ?: return null
            val path = uri.rawPath.orEmpty().trimEnd('/')
            val port = if (uri.port == -1) "" else ":${uri.port}"
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            return RelatedLinkUrl(
                value = candidate,
                host = fullHost.removePrefix("www."),
                normalized = "$scheme://$fullHost$port$path$query",
                pathSegments = path.split('/').filter(String::isNotEmpty)
            )
        }

        private fun withScheme(text: String): String? {
            val separator = text.indexOf("://")
            return when {
                separator >= 0 -> text.takeIf { SCHEME_NAME.matches(it.substring(0, separator)) }
                SCHEME_LIKE.containsMatchIn(text) -> null
                else -> "https://$text"
            }
        }
    }
}

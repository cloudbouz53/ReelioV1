package com.boz.platformdetector.extraction.instagram

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ExtractionError
import com.boz.platformdetector.extraction.ExtractionException
import java.math.BigInteger
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal data class InstagramUrl(val shortcode: String, val canonical: HttpUrl) {
    override fun toString(): String = "InstagramUrl(url=${com.boz.platformdetector.extraction.UrlSanitizer.origin(canonical)}, shortcode=<redacted>)"

    val mediaPk: String get() = shortcode.fold(BigInteger.ZERO) { value, char ->
        value.shiftLeft(6).add(BigInteger.valueOf(ALPHABET.indexOf(char).toLong()))
    }.toString()

    companion object {
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        private val shortcodePattern = Regex("[A-Za-z0-9_-]{1,11}")
        private val usernamePattern = Regex("[A-Za-z0-9._]{1,30}")
        fun isHost(url: HttpUrl): Boolean = url.host in setOf(
            "instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am", "www.instagr.am",
        )

        fun parse(url: HttpUrl): InstagramUrl {
            if (!isHost(url) || url.port != (if (url.isHttps) 443 else 80) ||
                url.username.isNotEmpty() || url.password.isNotEmpty()) invalid()
            val parts = url.encodedPath.removePrefix("/").removeSuffix("/").split('/')
            val offset = when (parts.size) {
                2 -> 0
                3 -> if (usernamePattern.matches(parts[0])) 1 else invalid()
                else -> invalid()
            }
            val route = parts[offset]
            val code = parts[offset + 1]
            if (route !in setOf("reel", "reels", "p", "tv") || !shortcodePattern.matches(code)) invalid()
            val normalizedRoute = if (route == "reels") "reel" else route
            return InstagramUrl(code, "https://www.instagram.com/$normalizedRoute/$code/".toHttpUrl())
        }
    }
}

internal fun invalid(): Nothing = fail(ErrorCategory.INVALID_URL, "invalid-instagram-url")

internal fun fail(category: ErrorCategory, detail: String, status: Int? = null): Nothing =
    throw ExtractionException(ExtractionError(category, category.name.lowercase().replace('_', ' '), status, detail))

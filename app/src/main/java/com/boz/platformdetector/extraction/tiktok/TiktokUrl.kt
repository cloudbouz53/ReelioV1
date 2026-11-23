package com.boz.platformdetector.extraction.tiktok

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ErrorMapper
import com.boz.platformdetector.extraction.ExtractionException
import okhttp3.HttpUrl

internal fun tiktokFailure(category: ErrorCategory, detail: String, status: Int? = null): Nothing =
    throw ExtractionException(ErrorMapper.error(category, status).copy(detail = detail))

internal data class TiktokUrl(val url: HttpUrl, val id: String?) {
    override fun toString(): String = "TiktokUrl(url=${com.boz.platformdetector.extraction.UrlSanitizer.origin(url)}, id=<redacted>)"

    companion object {
        private val hosts = setOf("tiktok.com", "www.tiktok.com", "m.tiktok.com", "vm.tiktok.com", "vt.tiktok.com")
        fun hostSupported(url: HttpUrl) = url.host in hosts
        fun parse(url: HttpUrl): TiktokUrl {
            if (!hostSupported(url) || url.username.isNotEmpty() || url.password.isNotEmpty()) invalid()
            val path = url.encodedPath.removeSuffix("/")
            val id = when (url.host) {
                "vm.tiktok.com", "vt.tiktok.com" -> {
                    if (!Regex("/[A-Za-z0-9]+", RegexOption.IGNORE_CASE).matches(path)) invalid()
                    null
                }
                "m.tiktok.com" -> Regex("/v/([0-9]+)\\.html").matchEntire(path)?.groupValues?.get(1) ?: invalid()
                else -> {
                    if (Regex("/t/[A-Za-z0-9]+").matches(path)) null
                    else Regex("/@[^/]+/(?:video|photo)/([0-9]+)").matchEntire(path)?.groupValues?.get(1) ?: invalid()
                }
            }
            return TiktokUrl(url.newBuilder().query(null).fragment(null).build(), id)
        }
        private fun invalid(): Nothing = tiktokFailure(ErrorCategory.INVALID_URL, "unsupported-post-url")
    }
}

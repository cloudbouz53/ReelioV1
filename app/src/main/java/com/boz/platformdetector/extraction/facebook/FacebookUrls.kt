package com.boz.platformdetector.extraction.facebook

import okhttp3.HttpUrl

internal data class FacebookUrl(val url: HttpUrl, val id: String?) {
    override fun toString(): String = "FacebookUrl(url=${com.boz.platformdetector.extraction.UrlSanitizer.origin(url)}, id=<redacted>)"
}

internal object FacebookUrls {
    private val hosts = setOf("facebook.com", "www.facebook.com", "m.facebook.com", "web.facebook.com")
    private val number = Regex("[0-9]{1,30}")
    private val token = Regex("[A-Za-z0-9_-]{1,200}")

    fun parse(url: HttpUrl): FacebookUrl? {
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val parts = url.pathSegments.filter(String::isNotEmpty)
        if (url.host == "fb.watch") {
            return if (parts.size == 1 && token.matches(parts[0])) FacebookUrl(url, null) else null
        }
        if (url.host !in hosts) return null
        val id = when {
            parts.size == 2 && parts[0] == "reel" -> parts[1]
            parts == listOf("watch") -> url.queryParameter("v")
            parts.size == 3 && parts[1] == "videos" -> parts[2]
            parts.size == 3 && parts[0] == "share" && parts[1] in setOf("r", "v") && token.matches(parts[2]) ->
                return FacebookUrl(url.newBuilder().host("www.facebook.com").fragment(null).build(), null)
            else -> return null
        } ?: return null
        if (!number.matches(id)) return null
        return FacebookUrl(url.newBuilder().host("www.facebook.com").query(null).fragment(null)
            .apply { if (parts == listOf("watch")) addQueryParameter("v", id) }.build(), id)
    }

    fun isLogin(url: HttpUrl): Boolean = url.host in hosts &&
        url.pathSegments.firstOrNull() in setOf("login", "login.php", "login.php/")
}

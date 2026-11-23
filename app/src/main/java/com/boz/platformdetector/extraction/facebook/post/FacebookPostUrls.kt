package com.boz.platformdetector.extraction.facebook.post

import com.boz.platformdetector.extraction.facebook.FacebookUrls
import okhttp3.HttpUrl

internal sealed interface FacebookPostTarget {
    val url: HttpUrl
    data class Story(override val url: HttpUrl, val storyId: String?, val pfbid: String?) : FacebookPostTarget
    data class Photo(override val url: HttpUrl, val fbid: String, val setId: String?) : FacebookPostTarget
    data class Share(override val url: HttpUrl, val token: String) : FacebookPostTarget
}

internal object FacebookPostUrls {
    private val hosts = setOf("facebook.com", "www.facebook.com", "m.facebook.com", "web.facebook.com")
    private val number = Regex("[0-9]{1,30}")
    private val postId = Regex("(?:[0-9]{1,30}|pfbid[A-Za-z0-9]{1,123})")
    private val token = Regex("[A-Za-z0-9_-]{1,200}")

    fun parse(url: HttpUrl): FacebookPostTarget? {
        if (url.host !in hosts || url.username.isNotEmpty() || url.password.isNotEmpty() || FacebookUrls.parse(url) != null) return null
        val parts = url.pathSegments.filter(String::isNotEmpty)
        val clean = url.newBuilder().host("www.facebook.com").query(null).fragment(null)
        fun semantic(vararg keys: String): HttpUrl {
            keys.forEach { key -> url.queryParameter(key)?.let { clean.addQueryParameter(key, it) } }
            return clean.build()
        }
        val story = when {
            parts.size == 3 && parts[1] == "posts" -> parts[2]
            parts.size == 4 && parts[0] == "groups" && parts[2] in setOf("posts", "permalink") -> parts[3]
            parts.size == 1 && parts[0] in setOf("permalink.php", "story.php") -> url.queryParameter("story_fbid")
            else -> null
        }
        if (story != null && postId.matches(story)) return FacebookPostTarget.Story(semantic("story_fbid", "id"),
            story.takeIf(number::matches), story.takeIf { it.startsWith("pfbid") })
        val photo = when {
            parts.size == 1 && parts[0] in setOf("photo", "photo.php") -> url.queryParameter("fbid")
            parts.size == 4 && parts[1] == "photos" -> parts[3]
            else -> null
        }
        if (photo != null && number.matches(photo)) return FacebookPostTarget.Photo(semantic("fbid", "set"), photo,
            if (parts.size == 4) parts[2] else url.queryParameter("set"))
        val share = when {
            parts.size == 3 && parts.take(2) == listOf("share", "p") -> parts[2]
            parts.size == 2 && parts[0] == "share" && parts[1] !in setOf("r", "v", "p") -> parts[1]
            else -> null
        }
        return share?.takeIf(token::matches)?.let { FacebookPostTarget.Share(clean.build(), it) }
    }
}

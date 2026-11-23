package com.boz.reeliov1.data.home

import com.boz.reeliov1.data.library.Platform
import java.net.URLDecoder
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class SourceRejection {
    EMPTY, TOO_LONG, FORBIDDEN_CHARACTER, MALFORMED, CREDENTIALS, SCHEME, PORT,
    UNSUPPORTED_HOST, UNSUPPORTED_ROUTE, ENCODED_STRUCTURE, AMBIGUOUS_QUERY
}

enum class LinkForm { WATCH, SHARE_R, SHARE_V }

sealed class SourceRoute {
    abstract val isVideo: Boolean
    abstract val isAmbiguous: Boolean
    abstract val displayId: String?

    data class InstagramRoute(val routeName: String, val shortcode: String) : SourceRoute() {
        override val isVideo: Boolean get() = routeName != "p" || isAmbiguous
        override val isAmbiguous: Boolean get() = routeName == "p"
        override val displayId: String get() = shortcode
    }

    data class FacebookVideo(val videoId: String) : SourceRoute() {
        override val isVideo: Boolean get() = true
        override val isAmbiguous: Boolean get() = false
        override val displayId: String get() = videoId
    }

    data class FacebookVideoLink(val form: LinkForm, val token: String) : SourceRoute() {
        override val isVideo: Boolean get() = true
        override val isAmbiguous: Boolean get() = false
        override val displayId: String get() = token
    }

    data class FacebookStory(val storyId: String?, val pfbid: String?) : SourceRoute() {
        override val isVideo: Boolean get() = false
        override val isAmbiguous: Boolean get() = false
        override val displayId: String? get() = storyId ?: pfbid
    }

    data class FacebookPhoto(val fbid: String) : SourceRoute() {
        override val isVideo: Boolean get() = false
        override val isAmbiguous: Boolean get() = false
        override val displayId: String get() = fbid
    }

    data class FacebookPostLink(val token: String) : SourceRoute() {
        override val isVideo: Boolean get() = false
        override val isAmbiguous: Boolean get() = false
        override val displayId: String get() = token
    }

    data class TiktokItem(val itemId: String, val isPhoto: Boolean = false) : SourceRoute() {
        override val isVideo: Boolean get() = !isPhoto
        override val isAmbiguous: Boolean get() = false
        override val displayId: String get() = itemId
    }

    data class TiktokLink(val host: String, val token: String) : SourceRoute() {
        override val isVideo: Boolean get() = true
        override val isAmbiguous: Boolean get() = false
        override val displayId: String get() = token
    }

    data class YoutubeVideo(val videoId: String) : SourceRoute() {
        override val isVideo: Boolean get() = true
        override val isAmbiguous: Boolean get() = false
        override val displayId: String get() = videoId
    }

    final override fun toString(): String = javaClass.simpleName
}

class ValidatedSource internal constructor(
    val platform: Platform,
    val route: SourceRoute,
    val input: String,
    val operationalUrl: HttpUrl,
    val canonicalSourceUrl: String
) {
    val persistedInputUrl: String = operationalUrl.newBuilder().query(null).fragment(null).build().toString()

    override fun toString(): String = "ValidatedSource(platform=$platform, route=${route.javaClass.simpleName})"
}

sealed interface SourceValidation {
    data class Valid(val source: ValidatedSource) : SourceValidation
    data class Rejected(val reason: SourceRejection) : SourceValidation
}

/**
 * Pure, lightweight source validation file under data/home.
 * Zero dependency on Android extraction engine; uses existing Platform enum and OkHttp HttpUrl.
 */
object SourceValidator {
    private val instagram = setOf("instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am", "www.instagr.am")
    private val facebook = setOf("facebook.com", "www.facebook.com", "m.facebook.com", "web.facebook.com")
    private val tiktok = setOf("tiktok.com", "www.tiktok.com", "m.tiktok.com", "vm.tiktok.com", "vt.tiktok.com")
    private val youtube = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com", "mobile.youtube.com", "music.youtube.com",
        "youtu.be", "www.youtu.be", "youtube-nocookie.com", "www.youtube-nocookie.com"
    )

    private val number = Regex("[0-9]{1,30}")
    private val token = Regex("[A-Za-z0-9_-]{1,200}")
    private val pfbid = Regex("pfbid[A-Za-z0-9]{1,123}")
    private val shortcode = Regex("[A-Za-z0-9_-]{1,11}")
    private val ytId = Regex("[A-Za-z0-9_-]{11}")
    private val username = Regex("[A-Za-z0-9._]{1,30}")
    private val reserved = setOf("p", "reel", "reels", "tv", "stories", "explore", "accounts", "direct")

    private class Reject(val reason: SourceRejection) : RuntimeException()
    private fun reject(reason: SourceRejection): Nothing = throw Reject(reason)

    fun validate(input: String): SourceValidation = try {
        SourceValidation.Valid(parse(input))
    } catch (failure: Reject) {
        SourceValidation.Rejected(failure.reason)
    } catch (_: Exception) {
        SourceValidation.Rejected(SourceRejection.MALFORMED)
    }

    private fun parse(raw: String): ValidatedSource {
        val input = raw.trim { outerSpace(it.code) }
        if (input.isEmpty()) reject(SourceRejection.EMPTY)
        if (input.length > 4096) reject(SourceRejection.TOO_LONG)
        if (forbidden(input)) reject(SourceRejection.FORBIDDEN_CHARACTER)

        val candidate = when {
            input.startsWith("//") -> "https:$input"
            Regex("^[^/?#]+:[0-9]+(?:[/?#]|$)").containsMatchIn(input) -> "https://$input"
            Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(input) -> input
            else -> "https://$input"
        }

        val scheme = candidate.substringBefore(":").lowercase()
        if (scheme !in setOf("http", "https")) reject(SourceRejection.SCHEME)
        if (!candidate.startsWith("$scheme://", ignoreCase = true)) reject(SourceRejection.MALFORMED)

        val rest = candidate.substringAfter("://")
        val authority = rest.takeWhile { it !in "/?#" }
        if ('@' in authority) reject(SourceRejection.CREDENTIALS)
        if (authority.any { it.code > 127 }) reject(SourceRejection.UNSUPPORTED_HOST)

        val literalHost = authority.substringBefore(':').lowercase()
        if (literalHost.endsWith("..") || '%' in literalHost) reject(SourceRejection.UNSUPPORTED_HOST)
        val host = literalHost.removeSuffix(".")

        val explicitPort = authority.substringAfter(':', "")
        if (':' in authority && explicitPort.toIntOrNull() != if (scheme == "https") 443 else 80) {
            reject(SourceRejection.PORT)
        }

        val url = candidate.toHttpUrlOrNull() ?: reject(SourceRejection.MALFORMED)
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) reject(SourceRejection.CREDENTIALS)
        if (url.port != if (scheme == "https") 443 else 80) reject(SourceRejection.PORT)
        if (url.host.removeSuffix(".") != host) reject(SourceRejection.UNSUPPORTED_HOST)

        val platform = when (host) {
            in instagram -> Platform.INSTAGRAM
            in facebook, "fb.watch" -> Platform.FACEBOOK
            in tiktok -> Platform.TIKTOK
            in youtube -> Platform.YOUTUBE
            else -> reject(SourceRejection.UNSUPPORTED_HOST)
        }

        val pathAndQuery = rest.drop(authority.length).substringBefore('#')
        if (forbidden(decode(pathAndQuery))) reject(SourceRejection.FORBIDDEN_CHARACTER)

        val rawPath = pathAndQuery.substringBefore('?').ifEmpty { "/" }
        val rawParts = rawPath.removePrefix("/").removeSuffix("/").split('/')
        if (rawParts.any { it.isEmpty() || it == "." || it == ".." || decode(it).lowercase() in setOf(".", "..") }) {
            reject(SourceRejection.UNSUPPORTED_ROUTE)
        }

        val parts = url.encodedPathSegments.let { if (it.lastOrNull() == "") it.dropLast(1) else it }
        if (parts != rawParts) reject(SourceRejection.ENCODED_STRUCTURE)

        val semantic = when (platform) {
            Platform.FACEBOOK -> setOf("v", "story_fbid", "fbid")
            Platform.YOUTUBE -> setOf("v")
            else -> emptySet()
        }

        val queryParts = url.encodedQuery?.split('&').orEmpty()
        val counts = mutableMapOf<String, Int>()
        for (part in queryParts) {
            val name = part.substringBefore('=')
            val decoded = decode(name)
            if (decoded.lowercase() in semantic) {
                if (name !in semantic || counts.put(name, (counts[name] ?: 0) + 1) != null) {
                    reject(SourceRejection.AMBIGUOUS_QUERY)
                }
                val value = part.substringAfter('=', "")
                if ('%' in value) reject(SourceRejection.AMBIGUOUS_QUERY)
                val pattern = if (platform == Platform.YOUTUBE) ytId else if (name == "story_fbid") Regex("(?:[0-9]{1,30}|pfbid[A-Za-z0-9]{1,123})") else number
                if (!pattern.matches(value)) reject(SourceRejection.UNSUPPORTED_ROUTE)
            }
        }

        val opaqueSlots = when {
            platform == Platform.FACEBOOK && parts.size == 3 && parts[1] in setOf("posts", "videos") -> setOf(0)
            platform == Platform.FACEBOOK && parts.size == 4 && parts[0] == "groups" && parts[2] in setOf("posts", "permalink") -> setOf(1)
            platform == Platform.FACEBOOK && parts.size == 4 && parts[1] == "photos" -> setOf(0)
            platform == Platform.TIKTOK && parts.size == 3 && parts[0].startsWith('@') -> setOf(0)
            else -> emptySet()
        }

        fun literal(index: Int): String {
            val value = parts.getOrNull(index) ?: reject(SourceRejection.UNSUPPORTED_ROUTE)
            if ('%' in value && index !in opaqueSlots) reject(SourceRejection.ENCODED_STRUCTURE)
            return value
        }

        fun id(index: Int, pattern: Regex): String =
            literal(index).takeIf(pattern::matches) ?: reject(SourceRejection.UNSUPPORTED_ROUTE)

        fun linkToken(index: Int, prefix: String, pattern: Regex = token): String {
            val value = id(index, pattern)
            if (prefix.length + value.length > 200) reject(SourceRejection.UNSUPPORTED_ROUTE)
            return value
        }

        fun query(name: String): String = url.queryParameter(name) ?: reject(SourceRejection.UNSUPPORTED_ROUTE)

        var retained = emptySet<String>()
        var keepQuery = false
        var canonicalPath: String? = null

        val route: SourceRoute = when (platform) {
            Platform.INSTAGRAM -> {
                val offset = if (parts.size == 3 && username.matches(parts[0]) && parts[0].lowercase() !in reserved) 1 else 0
                if (parts.size != offset + 2) reject(SourceRejection.UNSUPPORTED_ROUTE)
                val word = literal(offset)
                if (word !in setOf("p", "reel", "reels", "tv")) reject(SourceRejection.UNSUPPORTED_ROUTE)
                val normalized = if (word == "reels") "reel" else word
                val code = id(offset + 1, shortcode)
                canonicalPath = "/$normalized/$code/"
                SourceRoute.InstagramRoute(normalized, code)
            }
            Platform.FACEBOOK -> when {
                host == "fb.watch" && parts.size == 1 -> {
                    keepQuery = true
                    SourceRoute.FacebookVideoLink(LinkForm.WATCH, linkToken(0, "watch."))
                }
                host == "fb.watch" -> reject(SourceRejection.UNSUPPORTED_ROUTE)
                parts.size == 2 && literal(0) == "reel" -> SourceRoute.FacebookVideo(id(1, number))
                parts == listOf("watch") -> {
                    retained = setOf("v")
                    SourceRoute.FacebookVideo(query("v"))
                }
                parts.size == 3 && literal(1) == "videos" -> SourceRoute.FacebookVideo(id(2, number))
                parts.size == 3 && literal(0) == "share" && literal(1) in setOf("r", "v") -> {
                    keepQuery = true
                    SourceRoute.FacebookVideoLink(if (parts[1] == "r") LinkForm.SHARE_R else LinkForm.SHARE_V, linkToken(2, "share_r."))
                }
                parts.size == 3 && literal(0) == "share" && literal(1) == "p" -> SourceRoute.FacebookPostLink(linkToken(2, "post."))
                parts.size == 2 && literal(0) == "share" && literal(1) !in setOf("r", "v", "p") -> SourceRoute.FacebookPostLink(linkToken(1, "post."))
                (parts.size == 3 && literal(1) == "posts") ||
                    (parts.size == 4 && literal(0) == "groups" && literal(2) in setOf("posts", "permalink")) ||
                    (parts.size == 1 && literal(0) in setOf("permalink.php", "story.php")) -> {
                    val value = if (parts.size == 1) query("story_fbid") else id(parts.lastIndex, Regex("(?:[0-9]{1,30}|pfbid[A-Za-z0-9]{1,123})"))
                    retained = setOf("story_fbid", "id")
                    SourceRoute.FacebookStory(value.takeIf(number::matches), value.takeIf(pfbid::matches))
                }
                (parts.size == 1 && literal(0) in setOf("photo", "photo.php")) || (parts.size == 4 && literal(1) == "photos") -> {
                    retained = setOf("fbid", "set")
                    if (parts.size == 4) literal(2)
                    SourceRoute.FacebookPhoto(if (parts.size == 1) query("fbid") else id(3, number))
                }
                else -> reject(SourceRejection.UNSUPPORTED_ROUTE)
            }
            Platform.TIKTOK -> when {
                host in setOf("vm.tiktok.com", "vt.tiktok.com") && parts.size == 1 ->
                    SourceRoute.TiktokLink(host, linkToken(0, "$host.", Regex("[A-Za-z0-9]{1,200}")))
                host in setOf("vm.tiktok.com", "vt.tiktok.com") -> reject(SourceRejection.UNSUPPORTED_ROUTE)
                host == "m.tiktok.com" && parts.size == 2 && literal(0) == "v" -> {
                    val value = literal(1).removeSuffix(".html")
                    if (!literal(1).endsWith(".html") || !number.matches(value)) reject(SourceRejection.UNSUPPORTED_ROUTE)
                    SourceRoute.TiktokItem(value)
                }
                host == "m.tiktok.com" -> reject(SourceRejection.UNSUPPORTED_ROUTE)
                parts.size == 2 && literal(0) == "t" ->
                    SourceRoute.TiktokLink("www.tiktok.com", linkToken(1, "www.tiktok.com.", Regex("[A-Za-z0-9]{1,200}")))
                parts.size == 3 && parts[0].startsWith('@') && parts[0].length > 1 && literal(1) in setOf("video", "photo") ->
                    SourceRoute.TiktokItem(id(2, number), isPhoto = literal(1) == "photo")
                else -> reject(SourceRejection.UNSUPPORTED_ROUTE)
            }
            Platform.YOUTUBE -> {
                if (host in setOf("youtu.be", "www.youtu.be") && parts.size != 1) reject(SourceRejection.UNSUPPORTED_ROUTE)
                val value = when {
                    host in setOf("youtu.be", "www.youtu.be") && parts.size == 1 -> id(0, ytId)
                    parts == listOf("watch") -> {
                        retained = setOf("v")
                        query("v")
                    }
                    parts.size == 2 && literal(0) in setOf("shorts", "live", "embed") -> id(1, ytId)
                    else -> reject(SourceRejection.UNSUPPORTED_ROUTE)
                }
                SourceRoute.YoutubeVideo(value)
            }
        }

        val canonicalHost = when (platform) {
            Platform.INSTAGRAM -> "www.instagram.com"
            Platform.FACEBOOK -> if (host == "fb.watch") host else "www.facebook.com"
            Platform.TIKTOK -> if (host == "tiktok.com") "www.tiktok.com" else host
            Platform.YOUTUBE -> host
        }

        val operational = url.newBuilder().scheme("https").port(443).host(canonicalHost).fragment(null).apply {
            canonicalPath?.let { encodedPath(it) }
            if (!keepQuery) {
                query(null)
                queryParts.filter {
                    val name = it.substringBefore('=')
                    val value = it.substringAfter('=', "")
                    name in retained && when (name) {
                        "id" -> number.matches(value)
                        "set" -> Regex("a\\.[0-9]{1,30}").matches(value)
                        else -> true
                    }
                }.forEach { part ->
                    addEncodedQueryParameter(part.substringBefore('='), part.substringAfter('=', ""))
                }
            } else if (platform == Platform.FACEBOOK) {
                for ((name, pattern) in listOf("id" to number, "set" to Regex("a\\.[0-9]{1,30}"))) {
                    if (queryParts.any { it.substringBefore('=') == name && !pattern.matches(it.substringAfter('=', "")) }) {
                        removeAllQueryParameters(name)
                    }
                }
            }
        }.build()

        val stored = operational.newBuilder().apply { if (keepQuery) query(null) }.build()
        if (stored.toString().length > 4096) reject(SourceRejection.TOO_LONG)
        return ValidatedSource(platform, route, input, operational, stored.toString())
    }

    private fun decode(value: String): String = try {
        URLDecoder.decode(Regex("%(?![0-9A-Fa-f]{2})").replace(value, "%25").replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        value
    }

    private fun outerSpace(cp: Int): Boolean =
        cp in 9..13 || cp in setOf(0x20, 0x85, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000) || cp in 0x2000..0x200A

    private fun forbidden(value: String): Boolean {
        var offset = 0
        while (offset < value.length) {
            val cp = value.codePointAt(offset)
            val type = Character.getType(cp)
            if (cp == 92 || cp == 32 || type in setOf(
                    Character.SPACE_SEPARATOR.toInt(), Character.LINE_SEPARATOR.toInt(),
                    Character.PARAGRAPH_SEPARATOR.toInt(), Character.CONTROL.toInt(), Character.FORMAT.toInt(),
                    Character.SURROGATE.toInt(), Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt()
                ) ||
                cp == 0x034F || cp in 0x115F..0x1160 || cp in 0x17B4..0x17B5 || cp in 0x180B..0x180D ||
                cp in setOf(0x2800, 0x3164, 0xFFA0) || cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF
            ) return true
            offset += Character.charCount(cp)
        }
        return false
    }
}

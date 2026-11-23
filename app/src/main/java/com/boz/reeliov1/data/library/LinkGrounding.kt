package com.boz.reeliov1.data.library

import java.util.Locale

/** A link proposed by the generation call. Not trusted until [LinkGrounding] checks it against the source text. */
data class LinkCandidate(val url: String, val kind: String?)

data class DetectedLink(val url: String, val kind: LinkKind)

/**
 * Code, not the model, decides which links are kept: a candidate survives only if its host
 * (and, for code hosts, owner/repo) literally appears in the transcript or description.
 * Performs no network access.
 */
object LinkGrounding {
    private val CODE_HOSTS = setOf("github.com", "gitlab.com")
    private val NOT_LETTER_OR_DIGIT_BEFORE = "(?<![\\p{L}\\p{N}])"
    private val NOT_LETTER_OR_DIGIT_AFTER = "(?![\\p{L}\\p{N}])"
    private val SPOKEN_SLASH = Regex(
        "\\s*$NOT_LETTER_OR_DIGIT_BEFORE(?:(?:forward\\s+)?slash|سلاش)$NOT_LETTER_OR_DIGIT_AFTER\\s*"
    )
    private val SPOKEN_DOT = Regex("\\s*$NOT_LETTER_OR_DIGIT_BEFORE(?:dot|دوت|نقطة)$NOT_LETTER_OR_DIGIT_AFTER\\s*")
    private val WWW = Regex("(?<![a-z0-9])www\\.")
    private val SOURCE_URL = Regex(
        "(?i:https?)://[^\\s<>\"'`]+|" +
            "(?<![@\\w./-])(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\\.)+[a-z]{2,24}(?::\\d+)?(?:/[^\\s<>\"'`]*)?"
    )
    private val TRAILING_PUNCTUATION = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"', '…', '،', '؟')
    private val FILE_EXTENSIONS = setOf(
        "md", "html", "htm", "js", "ts", "kt", "py", "txt", "json", "png", "jpg", "jpeg", "gif",
        "mp4", "mp3", "pdf", "xml", "css", "java", "sh", "yml", "yaml", "zip"
    )

    fun ground(candidates: List<LinkCandidate>, transcript: String, description: String?): List<DetectedLink> {
        val haystack = normalizeSource("$transcript\n${description.orEmpty()}")
        val fromDescription = description?.let(::extractFromDescription).orEmpty()
            .map { it to null as String? }
        val fromModel = candidates.mapNotNull { candidate ->
            RelatedLinkUrl.parse(candidate.url)?.takeIf { isGrounded(it, haystack) }?.let { it to candidate.kind }
        }
        return (fromDescription + fromModel)
            .distinctBy { (url, _) -> url.normalized }
            .take(RelatedLinks.MAX_DETECTED)
            .map { (url, modelKind) -> DetectedLink(url.value, kindOf(url, modelKind)) }
    }

    private fun normalizeSource(text: String): String =
        text.lowercase(Locale.ROOT)
            .let { SPOKEN_SLASH.replace(it, "/") }
            .let { SPOKEN_DOT.replace(it, ".") }
            .let { WWW.replace(it, "") }

    private fun extractFromDescription(description: String): List<RelatedLinkUrl> =
        SOURCE_URL.findAll(description).mapNotNull { match ->
            val token = match.value.trimEnd(*TRAILING_PUNCTUATION)
            val isBare = !token.contains("://")
            val extension = token.substringBefore('/').substringAfterLast('.').lowercase(Locale.ROOT)
            if (isBare && extension in FILE_EXTENSIONS) null else RelatedLinkUrl.parse(token)
        }.toList()

    private fun isGrounded(url: RelatedLinkUrl, haystack: String): Boolean {
        val host = Regex.escape(url.host)
        val pattern = if (url.host in CODE_HOSTS) {
            val (owner, repo) = url.pathSegments.take(2).takeIf { it.size == 2 } ?: return false
            val repoName = repo.lowercase(Locale.ROOT).removeSuffix(".git")
            "$host/${Regex.escape(owner.lowercase(Locale.ROOT))}/${Regex.escape(repoName)}" +
                "(?![a-z0-9_-]|\\.(?!git(?![a-z0-9]))[a-z0-9])"
        } else {
            "$host(?![a-z0-9-]|\\.[a-z0-9])"
        }
        return Regex("(?<![a-z0-9.-])$pattern").containsMatchIn(haystack)
    }

    /** Kind for a link from any source; [modelKind] is only a hint and never overrides the host. */
    fun kindOf(url: RelatedLinkUrl, modelKind: String? = null): LinkKind = when {
        url.host in CODE_HOSTS -> LinkKind.GITHUB
        url.host.startsWith("docs.") || url.pathSegments.any { it.equals("docs", ignoreCase = true) } -> LinkKind.DOCS
        else -> modelKind?.let { runCatching { LinkKind.valueOf(it.uppercase(Locale.ROOT)) }.getOrNull() }
            ?.takeIf { it != LinkKind.GITHUB } ?: LinkKind.WEBSITE
    }
}

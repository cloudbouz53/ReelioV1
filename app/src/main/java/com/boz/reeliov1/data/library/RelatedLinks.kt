package com.boz.reeliov1.data.library

enum class LinkKind { GITHUB, WEBSITE, DOCS, OTHER }
enum class LinkOrigin { DETECTED, USER }
enum class LinkDetection { DONE, NOT_RUN }
enum class LinkFailure { INVALID, DUPLICATE, LIMIT_REACHED }

/** Stored form of an empty, not-yet-analyzed link list; also the Room column default. */
object RelatedLinksStorage {
    const val NOT_RUN_JSON = "{\"detection\":\"NOT_RUN\",\"items\":[]}"
    const val NOT_RUN_SQL_DEFAULT = "'$NOT_RUN_JSON'"
}

data class RelatedLink(
    val id: String,
    val url: String,
    val kind: LinkKind,
    val origin: LinkOrigin,
    val createdAtMs: Long
)

sealed interface AddLinkOutcome {
    data class Added(val links: RelatedLinks) : AddLinkOutcome
    data class Rejected(val failure: LinkFailure) : AddLinkOutcome
}

/** A reel's link list and whether detection ran. Immutable: every change returns a new value. */
data class RelatedLinks(
    val detection: LinkDetection = LinkDetection.NOT_RUN,
    val items: List<RelatedLink> = emptyList()
) {
    fun add(link: RelatedLink): AddLinkOutcome {
        val parsed = RelatedLinkUrl.parse(link.url) ?: return AddLinkOutcome.Rejected(LinkFailure.INVALID)
        if (items.any { RelatedLinkUrl.parse(it.url)?.normalized == parsed.normalized }) {
            return AddLinkOutcome.Rejected(LinkFailure.DUPLICATE)
        }
        if (items.size >= MAX_ITEMS) return AddLinkOutcome.Rejected(LinkFailure.LIMIT_REACHED)
        return AddLinkOutcome.Added(copy(items = items + link))
    }

    fun remove(id: String): RelatedLinks = copy(items = items.filterNot { it.id == id })

    companion object {
        const val MAX_ITEMS = 20
        const val MAX_DETECTED = 5
    }
}

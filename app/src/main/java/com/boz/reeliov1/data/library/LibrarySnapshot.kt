package com.boz.reeliov1.data.library

import java.util.Locale

data class LocalLibrarySnapshot(
    val categories: List<Category> = emptyList(),
    val reels: List<Reel> = emptyList(),
    val memberships: Map<String, String> = emptyMap()
) {
    fun categoryPage(query: String, recent: Boolean): CategoryPage {
        val normalized = query.trim().lowercase(Locale.ROOT)
        val categoryNames = categories.associate { it.id to it.name }
        val members = reels.groupBy { memberships[it.id] }
        val items = categories.filter { normalized in it.name.lowercase(Locale.ROOT) }.map { category ->
            val categoryReels = members[category.id].orEmpty()
            LibraryCategory(category.id, category.name, categoryReels.size, category.createdAt,
                category.updatedAt, categoryReels.maxOfOrNull { parseLibraryTime(requireNotNull(it.createdAt)) })
        }.sortedWith(if (recent) {
            compareByDescending<LibraryCategory> { parseLibraryTime(it.createdAt) }.thenBy { it.id }
        } else {
            compareBy<LibraryCategory> { it.name.lowercase(Locale.ROOT) }.thenBy { it.id }
        })
        val unfiled = members[null].orEmpty()
        return CategoryPage(items, null, categories.size, reels.size, unfiled.size,
            unfiled.maxOfOrNull { parseLibraryTime(requireNotNull(it.createdAt)) })
    }

    fun reelPage(categoryId: String, query: String, newest: Boolean): LibraryPage<ReelItem> {
        val names = categories.associate { it.id to it.name }
        val members = reels.filter { reel ->
            val membership = memberships[reel.id]
            if (categoryId == UNFILED) membership == null else membership == categoryId
        }
        val matching = members.filter { it.matches(query, names[memberships[it.id]].orEmpty()) }
        val comparator = compareBy<ReelItem> { parseLibraryTime(it.createdAt) }.thenBy { it.id }
        return LibraryPage(matching.map { it.toItem(memberships[it.id], names) }
            .sortedWith(if (newest) comparator.reversed() else comparator), null, members.size, matching.size)
    }

    fun search(query: String): List<ReelItem> {
        val normalized = query.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return emptyList()
        val names = categories.associate { it.id to it.name }
        return reels.mapNotNull { reel ->
            val categoryId = memberships[reel.id]
            val categoryName = names[categoryId].orEmpty()
            if (!reel.matches(normalized, categoryName)) return@mapNotNull null
            val title = reel.metadata.title.orEmpty().lowercase(Locale.ROOT)
            val creator = reel.metadata.creator.orEmpty().lowercase(Locale.ROOT)
            val rank = (if (title == normalized) 100 else 0) + (if (normalized in title) 50 else 0) +
                (if (normalized in categoryName.lowercase(Locale.ROOT)) 24 else 0) +
                (if (normalized in creator) 18 else 0) + 10
            SearchMatch(rank, parseLibraryTime(requireNotNull(reel.createdAt)), reel.id,
                reel.toItem(categoryId, names))
        }.sortedWith(compareByDescending<SearchMatch> { it.rank }.thenBy { it.createdAt }.thenBy { it.id })
            .take(6).map { it.item }
    }

    fun reel(id: String): Reel? = reels.find { it.id == id }
    fun category(id: String): Category? = categories.find { it.id == id }

    private fun Reel.matches(query: String, categoryName: String): Boolean {
        val normalized = query.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return true
        val parts = mutableListOf(metadata.title, metadata.creator, identity.platform.name, categoryName)
        listOfNotNull(processing.ar, processing.en).forEach { result ->
            parts += result.title
            parts += result.explanation
            parts += result.summary
            parts += result.keyPoints
            parts += result.tags
        }
        return normalized in parts.filterNotNull().joinToString(" ").lowercase(Locale.ROOT)
    }

    private fun Reel.toItem(categoryId: String?, names: Map<String, String>) = ReelItem(
        id, metadata.title.orEmpty(), metadata.creator.orEmpty(), identity.platform.label(),
        metadata.durationMs, requireNotNull(createdAt), categoryId, names[categoryId],
        media.thumbnail?.let { it.persistent != null || it.sourceUrl != null } == true,
        processing.ar?.title, processing.en?.title)

    private data class SearchMatch(val rank: Int, val createdAt: Long, val id: String, val item: ReelItem)
}

internal fun Platform.label(): String = when (this) {
    Platform.YOUTUBE -> "YouTube"
    Platform.INSTAGRAM -> "Instagram"
    Platform.FACEBOOK -> "Facebook"
    Platform.TIKTOK -> "TikTok"
}

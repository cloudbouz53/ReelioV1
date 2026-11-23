package com.boz.reeliov1.data.library

import java.text.SimpleDateFormat
import java.text.ParsePosition
import java.util.Calendar
import java.util.Date
import com.boz.reeliov1.data.AppLanguage
import java.util.Locale
import org.json.JSONObject

const val UNFILED = "unfiled"

data class LibraryCategory(
    val id: String, val name: String, val count: Int,
    val createdAt: String = "", val updatedAt: String = "", val recentAt: Long? = null
) {
    val icon: String get() = "hgi-folder-01"
    val desc: String get() = ""
    val recent: String get() = recentAt?.let(::libraryDate) ?: "New"
}

fun formatDuration(durationMs: Long?): String = durationMs?.takeIf { it > 0 }?.let {
    if (it >= 3600000) {
        String.format(Locale.US, "%02d:%02d:%02d", it / 3600000, (it % 3600000) / 60000, (it % 60000) / 1000)
    } else {
        String.format(Locale.US, "%02d:%02d", it / 60000, (it % 60000) / 1000)
    }
}.orEmpty()

/** Only fields actually displayed by Library cards, move rows and autocomplete. */
data class ReelItem(
    val id: String, val title: String, val creator: String, val platform: String,
    val durationMs: Long?, val createdAt: String, val categoryId: String?,
    val categoryName: String? = null, val hasThumbnail: Boolean = false,
    val titleAr: String? = null, val titleEn: String? = null
) {
    fun displayTitle(language: AppLanguage): String =
        (if (language == AppLanguage.ARABIC) titleAr else titleEn)?.takeIf(String::isNotBlank) ?: title
    val meta: String get() = listOf(creator, platform).filter(String::isNotBlank).joinToString(" · ")
    val duration: String get() = formatDuration(durationMs)
    val date: String get() = if (createdAt.isBlank()) "" else libraryDate(parseLibraryTime(createdAt))
    val icon: String get() = "hgi-play"
}

data class LibraryPage<T>(val items: List<T>, val nextCursor: String?, val totalCount: Int = items.size, val matchCount: Int = totalCount)
data class CategoryPage(
    val items: List<LibraryCategory>, val nextCursor: String?, val categoryCount: Int,
    val reelCount: Int, val unfiledCount: Int, val unfiledRecentAt: Long?
)
data class BatchResult(val succeeded: Set<String>, val failed: Map<String, DataFailure>)

interface LibraryRepository {
    /** Identity boundary, distinct from data invalidations: consumers must discard all old visible state. */
    val sessionChanges: kotlinx.coroutines.flow.Flow<Unit> get() = kotlinx.coroutines.flow.emptyFlow()
    /** Local committed changes only. Legacy repositories keep their explicit refresh behavior. */
    val changes: kotlinx.coroutines.flow.Flow<Unit> get() = kotlinx.coroutines.flow.emptyFlow()
    suspend fun libraryCategories(query: String, recent: Boolean, cursor: String?): DataResult<CategoryPage>
    suspend fun libraryReels(categoryId: String, query: String, newest: Boolean, cursor: String?): DataResult<LibraryPage<ReelItem>>
    suspend fun searchLibrary(query: String): DataResult<List<ReelItem>>
    suspend fun createCategory(id: String, name: String): DataResult<Category>
    suspend fun renameCategory(id: String, name: String): DataResult<Category>
    suspend fun loadCategory(id: String): DataResult<Category>
    suspend fun setCategory(reelId: String, categoryId: String?): DataResult<String?>
    /** Current Category of a Reel (null = Unfiled); NOT_FOUND once the Reel is gone. */
    suspend fun loadMembership(reelId: String): DataResult<String?>
    suspend fun libraryBatch(operation: String, ids: Set<String>, sourceId: String? = null,
                             destinationId: String? = null): DataResult<BatchResult>
    suspend fun resolveMedia(reelId: String, kind: MediaKind): DataResult<ResolvedMedia>
}

/**
 * A repository that can execute a whole category-deletion policy as one local command (DI-04).
 *
 * Optional on purpose: the Firebase router can commit contents and identities inside a single fenced
 * Room transaction, while legacy repositories keep their existing staged behavior. The ViewModel
 * uses this capability when present and never coordinates destructive stages across transactions.
 */
interface CategoryDeletionRepository {
    /** Deletes the selected categories (and, per [deleteContents], their effective contents) atomically. */
    suspend fun deleteLibraryCategories(ids: Set<String>, deleteContents: Boolean): DataResult<BatchResult>
}

/** Outcome of a related-link edit: the new list, a typed refusal, or a storage failure. */
sealed interface LinkEditResult {
    data class Done(val links: RelatedLinks) : LinkEditResult
    data class Rejected(val failure: LinkFailure) : LinkEditResult
    data class Failed(val failure: DataFailure) : LinkEditResult
}

/**
 * Optional capability, like [CategoryDeletionRepository]: only the Room-backed repositories offer it.
 * Edits commit locally first; whether the reel becomes eligible for sync follows the note rule
 * (a device-only reel stays device-only).
 */
interface RelatedLinksRepository {
    /** [rawUrl] is user text (for example the clipboard); it is validated here. */
    suspend fun addRelatedLink(reelId: String, rawUrl: String): LinkEditResult
    suspend fun deleteRelatedLink(reelId: String, linkId: String): LinkEditResult
}

/**
 * Capabilities the Library ViewModels need beyond [LibraryRepository]: details, notes and the optional local mirror.
 * Implemented by the Room-backed repository.
 */
interface LibraryDetailsRepository : LibraryRepository {
    /** True when the backing store is a remote one mirrored locally (legacy); false when it is the local database itself. */
    val mirrorsRemote: Boolean
    suspend fun localSnapshot(): LocalLibrarySnapshot?
    suspend fun clearLocal()
    suspend fun synchronizeLocal(): DataResult<LocalLibrarySnapshot>
    suspend fun loadReel(id: String): DataResult<Reel>
    suspend fun lookupAliases(aliases: List<String>): DataResult<List<String>>
    suspend fun saveNote(reelId: String, noteId: String, text: String): DataResult<List<ReelNote>>
    suspend fun deleteNote(reelId: String, noteId: String): DataResult<List<ReelNote>>
}

internal fun JSONObject.count(key: String): Int = number(key).checkedInt().also { require(it >= 0) }
internal fun JSONObject.epoch(key: String): Long? {
    require(has(key))
    return optionalText(key)?.let(::parseLibraryTime)
}
internal fun JSONObject.requiredString(key: String): String = get(key) as? String ?: throw MalformedResponseException()
internal fun parseLibraryTime(value: String): Long {
    val normalized = value.replace(Regex("\\.\\d+(?=Z|[+-]\\d\\d:\\d\\d$)"), "")
    val position = ParsePosition(0)
    val parsed = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply { isLenient = false }.parse(normalized, position)
    require(parsed != null && position.index == normalized.length)
    return parsed.time
}
internal fun libraryDate(timestamp: Long): String {
    val day = SimpleDateFormat("yyyy-DDD", Locale.US)
    val now = Calendar.getInstance()
    if (day.format(Date(timestamp)) == day.format(now.time)) return "Today"
    now.add(Calendar.DAY_OF_YEAR, -1)
    if (day.format(Date(timestamp)) == day.format(now.time)) return "Yesterday"
    // Reference LibraryEntryMapper.displayDate: English month names in every app language.
    return SimpleDateFormat("MMM d", Locale.US).format(Date(timestamp))
}

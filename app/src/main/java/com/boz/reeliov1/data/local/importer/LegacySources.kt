package com.boz.reeliov1.data.local.importer

import com.boz.reeliov1.data.library.Category
import com.boz.reeliov1.data.library.CategoryDto
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.Page
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelDto
import com.boz.reeliov1.data.library.validId
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Parses legacy `categories` / `reels` / `memberships` JSON per record. A malformed record is REPORTED (location + exception
 * class only), never dropped. Cross-record validation follows the migration plan: ambiguity halts the import.
 */
internal object LegacyParser {
    fun parseData(data: JSONObject): ParsedLegacy {
        val issues = mutableListOf<SourceIssue>()
        val categories = mutableListOf<Category>()
        val reels = mutableListOf<Reel>()
        val memberships = linkedMapOf<String, String>()
        data.getJSONArray("categories").let { a ->
            for (i in 0 until a.length()) try { categories += CategoryDto(a.getJSONObject(i)).toModel() }
            catch (e: Exception) { issues += SourceIssue(IssueCode.MALFORMED_RECORD, "categories[$i]", e.javaClass.simpleName) }
        }
        data.getJSONArray("reels").let { a ->
            for (i in 0 until a.length()) try { reels += ReelDto(a.getJSONObject(i)).toModel() }
            catch (e: Exception) { issues += SourceIssue(IssueCode.MALFORMED_RECORD, "reels[$i]", e.javaClass.simpleName) }
        }
        val m = data.getJSONObject("memberships")
        m.keys().forEach { reelId ->
            try { memberships[reelId.validId()] = m.getString(reelId).validId() }
            catch (e: Exception) { issues += SourceIssue(IssueCode.MALFORMED_MEMBERSHIP, "memberships[#${reelId.hashCode()}]", e.javaClass.simpleName) }
        }
        val snapshot = LocalLibrarySnapshot(categories, reels, memberships)
        return ParsedLegacy(snapshot, issues + validate(snapshot))
    }

    fun validate(s: LocalLibrarySnapshot): List<SourceIssue> {
        val issues = mutableListOf<SourceIssue>()
        s.categories.groupBy { it.id }.filterValues { it.size > 1 }.keys.forEach { issues += SourceIssue(IssueCode.DUPLICATE_CATEGORY_ID, it) }
        s.reels.groupBy { it.id }.filterValues { it.size > 1 }.keys.forEach { issues += SourceIssue(IssueCode.DUPLICATE_REEL_ID, it) }
        s.reels.flatMap { r -> r.notes.map { it.id } }.groupBy { it }.filterValues { it.size > 1 }.keys
            .forEach { issues += SourceIssue(IssueCode.DUPLICATE_NOTE_ID, it) }
        val cats = s.categories.map { it.id }.toSet(); val reels = s.reels.map { it.id }.toSet()
        s.memberships.forEach { (reel, cat) ->
            if (reel !in reels) issues += SourceIssue(IssueCode.MEMBERSHIP_UNKNOWN_REEL, reel)
            if (cat !in cats) issues += SourceIssue(IssueCode.MEMBERSHIP_UNKNOWN_CATEGORY, reel, "category=$cat")
        }
        return issues
    }
}

/** Existing `library-snapshot.json` (schema_version 1). Read-only: bytes are only read, never written. */
class SnapshotFileSource(private val file: File, private val io: CoroutineDispatcher = Dispatchers.IO) : LegacySource {
    override val label = "snapshot-file"
    override suspend fun load(): SourceLoad = withContext(io) {
        if (!file.isFile) return@withContext SourceLoad.Failed(SourceFailure.NOT_FOUND)
        val json = try { JSONObject(file.readText(Charsets.UTF_8)) }
        catch (_: java.io.IOException) { return@withContext SourceLoad.Failed(SourceFailure.UNREADABLE) }
        catch (_: Exception) { return@withContext SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE) }
        if (json.optInt("schema_version", -1) != 1) return@withContext SourceLoad.Failed(SourceFailure.UNSUPPORTED_VERSION)
        try { SourceLoad.Loaded(LegacyParser.parseData(json)) } catch (_: Exception) { SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE) }
    }
}

/** Existing export ZIP (`reelio-backup` v1, `manifest.json` with `data`). Media entries are ignored (R2 is untouched). */
class ExportZipSource(private val file: File, private val io: CoroutineDispatcher = Dispatchers.IO) : LegacySource {
    override val label = "export-zip"
    override suspend fun load(): SourceLoad = withContext(io) {
        if (!file.isFile) return@withContext SourceLoad.Failed(SourceFailure.NOT_FOUND)
        val json = try {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("manifest.json") ?: return@withContext SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE)
                if (entry.size !in 1..MAX_MANIFEST_BYTES) return@withContext SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE)
                JSONObject(zip.getInputStream(entry).use { it.readBytes() }.toString(Charsets.UTF_8))
            }
        } catch (_: java.util.zip.ZipException) { return@withContext SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE) }
        catch (_: java.io.IOException) { return@withContext SourceLoad.Failed(SourceFailure.UNREADABLE) }
        catch (_: Exception) { return@withContext SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE) }
        try {
            if (json.optString("format") != "reelio-backup" || json.optInt("version", -1) != 1)
                return@withContext SourceLoad.Failed(SourceFailure.UNSUPPORTED_VERSION)
            SourceLoad.Loaded(LegacyParser.parseData(json.getJSONObject("data")))
        } catch (_: Exception) { SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE) }
    }
    private companion object { const val MAX_MANIFEST_BYTES = 64L * 1024 * 1024 }
}

/** Minimal paged read API of the retired backend, kept so the importer can still read through a paged source. */
interface LegacyPagedApi {
    suspend fun categories(offset: Int, limit: Int): DataResult<Page<Category>>
    suspend fun reels(offset: Int, limit: Int): DataResult<Page<Reel>>
    suspend fun categoryReels(categoryId: String, offset: Int, limit: Int): DataResult<Page<Reel>>
}

/**
 * Paginated HTTP source. ANY failed page fails the whole load (a partial or failed response is never an import,
 * and never evidence that records are absent). Memberships come from category content pages (no N+1).
 */
class PagedHttpSource(
    private val api: LegacyPagedApi,
    private val pageSize: Int = 200,
    private val maxPages: Int = 10_000
) : LegacySource {
    override val label = "paged-http"

    private sealed interface Fetch<out T> { data class Ok<T>(val v: List<T>) : Fetch<T>; data class Fail(val f: SourceLoad.Failed) : Fetch<Nothing> }

    private suspend fun <T> all(call: suspend (Int, Int) -> DataResult<Page<T>>): Fetch<T> {
        val out = mutableListOf<T>(); var offset = 0
        repeat(maxPages) {
            when (val r = call(offset, pageSize)) {
                is DataResult.Failure -> return Fetch.Fail(SourceLoad.Failed(SourceFailure.UNAVAILABLE, r.retryable))
                is DataResult.Success -> {
                    out += r.value.items; offset += r.value.items.size
                    if (r.value.items.size < pageSize) return Fetch.Ok(out)
                }
            }
        }
        return Fetch.Fail(SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE)) // runaway pagination
    }

    override suspend fun load(): SourceLoad {
        val cats = when (val c = all(api::categories)) { is Fetch.Fail -> return c.f; is Fetch.Ok -> c.v }
        val reels = when (val r = all(api::reels)) { is Fetch.Fail -> return r.f; is Fetch.Ok -> r.v }
        val memberships = linkedMapOf<String, String>()
        val issues = mutableListOf<SourceIssue>()
        for (c in cats) {
            val members = when (val m = all { o, l -> api.categoryReels(c.id, o, l) }) { is Fetch.Fail -> return m.f; is Fetch.Ok -> m.v }
            members.forEach { r ->
                val prev = memberships.put(r.id, c.id)
                if (prev != null && prev != c.id) issues += SourceIssue(IssueCode.MALFORMED_MEMBERSHIP, r.id, "multiple categories")
            }
        }
        val snapshot = LocalLibrarySnapshot(cats, reels, memberships)
        return SourceLoad.Loaded(ParsedLegacy(snapshot, issues + LegacyParser.validate(snapshot)))
    }
}

package com.boz.reeliov1.data.management

import java.io.File
import org.json.JSONObject

/** One reel of a validated archive. Deleted rows are never included. */
internal data class ArchiveReel(
    val id: String, val url: String, val platform: String, val platformContentId: String?,
    val canonicalIdentity: String?, val canonicalUrl: String?, val contentType: String,
    val metadata: JSONObject, val transcript: JSONObject?, val content: JSONObject,
    val video: File?, val thumbnail: File?,
    /** Related links as exported; untrusted until [RoomBackupImporter] decodes them. Null for backups made before links were exported. */
    val links: JSONObject? = null,
)
internal data class ArchiveCategory(val id: String, val name: String)
internal data class ArchiveNote(val id: String, val reelId: String, val text: String)
internal data class ArchiveMembership(val reelId: String, val categoryId: String)
internal data class ArchiveContents(
    val reels: List<ArchiveReel>, val categories: List<ArchiveCategory>,
    val notes: List<ArchiveNote>, val memberships: List<ArchiveMembership>,
)

/**
 * Turns an untrusted ZIP into [ArchiveContents]. Everything is validated (size, strict STORED layout,
 * entry allow-list, manifest format/version, per-entry SHA-256, relationships) before a single row is
 * returned, so a caller can never write half of a bad archive.
 */
internal object RoomArchiveReader {
    private const val MAX_ARCHIVE_BYTES = 256L * 1024 * 1024

    fun read(zip: File, staging: File, fence: () -> Unit = {}): ArchiveContents {
        if (zip.length() !in 1..MAX_ARCHIVE_BYTES) throw DataManagementException(DataIssue.TOO_LARGE)
        val staged = try {
            PortableZipImportExtractor.validateAndExtract(zip, staging, fence)
        } catch (failure: IllegalStateException) {
            throw DataManagementException(classify(failure.message.orEmpty()))
        } catch (_: org.json.JSONException) {
            throw DataManagementException(DataIssue.INVALID_BACKUP)
        } catch (_: java.io.IOException) {
            throw DataManagementException(DataIssue.INVALID_BACKUP)
        }
        return try {
            parse(JSONObject(staged.dataFile.readText(Charsets.UTF_8)), staged.contentFiles.associate { it.name to it.stagedFile },
                JSONObject(staged.manifestFile.readText(Charsets.UTF_8)))
        } catch (failure: DataManagementException) {
            throw failure
        } catch (_: Exception) {
            throw DataManagementException(DataIssue.INVALID_BACKUP)
        }
    }

    private fun classify(message: String) = when {
        message.startsWith("UNSUPPORTED_ARCHIVE_VERSION") || message.startsWith("UNSUPPORTED_PROJECTION_SCHEMA") ||
            message.startsWith("UNSUPPORTED_ROOM_SCHEMA") -> DataIssue.UNSUPPORTED_VERSION
        message.startsWith("ARCHIVE_OVERSIZED") || message.startsWith("ARCHIVE_EXCEEDS") || message.startsWith("ENTRY_TOO_LARGE") -> DataIssue.TOO_LARGE
        else -> DataIssue.INVALID_BACKUP
    }

    internal fun parse(data: JSONObject, content: Map<String, File>, manifest: JSONObject): ArchiveContents {
        if (data.getInt("schema") != 1 || data.getInt("roomSchema") != 4) throw DataManagementException(DataIssue.UNSUPPORTED_VERSION)
        fun JSONObject.live() = !has("deletedAtMs") || isNull("deletedAtMs")
        fun JSONObject.text(key: String) = if (has(key) && !isNull(key)) getString(key) else null
        fun rows(key: String) = data.optJSONArray(key)?.let { a -> (0 until a.length()).map(a::getJSONObject) }.orEmpty()
        val categories = rows("categories").filter { it.live() }.map { ArchiveCategory(it.getString("id"), it.getString("name")) }
        val reels = rows("reels").filter { it.live() }.map { row ->
            val media = row.getJSONObject("media")
            fun file(kind: String) = media.getString(kind).takeIf { it.startsWith("LOCAL:") }
                ?.let { content[it.removePrefix("LOCAL:")] ?: throw DataManagementException(DataIssue.INVALID_BACKUP) }
            ArchiveReel(row.getString("id"), row.getString("originalUrl"), row.getString("platform"),
                row.text("platformContentId"), row.text("canonicalIdentity"), row.text("canonicalUrl"),
                row.optString("contentType", "video"), row.optJSONObject("metadata") ?: JSONObject(),
                row.optJSONObject("transcript"), row.optJSONObject("content") ?: JSONObject(), file("video"), file("thumbnail"),
                row.optJSONObject("links"))
        }
        val liveIds = reels.map { it.id }.toSet()
        val categoryIds = categories.map { it.id }.toSet()
        val notes = rows("notes").filter { it.live() && it.getString("reelId") in liveIds }
            .map { ArchiveNote(it.getString("id"), it.getString("reelId"), it.getString("text")) }
        val memberships = rows("memberships").filter { it.live() && it.getString("reelId") in liveIds }
            .mapNotNull { m -> m.text("categoryId")?.takeIf { it in categoryIds }?.let { ArchiveMembership(m.getString("reelId"), it) } }
        return ArchiveContents(reels, categories, notes, memberships)
    }
}

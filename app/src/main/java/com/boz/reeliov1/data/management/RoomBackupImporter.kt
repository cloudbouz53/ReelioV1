package com.boz.reeliov1.data.management

import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
import java.util.UUID

internal enum class Presence { LIVE, TOMBSTONED, ABSENT }

/** Why one reel was not imported. Codes only: they are logged and must never carry user content. */
internal enum class ImportReason { MISSING_VIDEO, TRANSCRIPT_MISSING, CONTENT_INCOMPLETE, OWNER_REJECTED, STORE_FAILED, NOT_COMMITTED, LINKS_NOT_RESTORED }

/** Result of staging one reel. */
internal sealed interface StageOutcome {
    data object Staged : StageOutcome
    data object MissingVideo : StageOutcome
    data class Rejected(val reason: ImportReason) : StageOutcome
}

/** What the importer needs from the library; the Android implementation is [RoomImportPorts]. */
internal interface ImportPorts {
    suspend fun reelPresence(id: String): Presence
    suspend fun isDuplicate(reel: ArchiveReel): Boolean
    /** Stages one reel with its media for the normal completion pipeline. Nothing is visible until [commitStaged]. */
    suspend fun stageReel(reel: ArchiveReel, id: String): StageOutcome
    /** Commits every staged reel (queued for sync like any completed reel) and returns the ids that are now live. */
    suspend fun commitStaged(): Set<String>
    suspend fun categoryPresence(id: String): Presence
    suspend fun createCategory(id: String, name: String): Boolean
    suspend fun setCategory(reelId: String, categoryId: String): Boolean
    suspend fun notePresence(id: String): Presence
    suspend fun addNote(reelId: String, noteId: String, text: String): Boolean
    /** Applies the backup's related links to an already committed reel through the normal local write path. */
    suspend fun restoreLinks(reelId: String, links: RelatedLinks): Boolean
}

/**
 * Merge-only restore (spec "Import merges without overwriting"). Existing items are never touched:
 * a live id or a duplicate source link is skipped, a tombstoned id gets a fresh identity (the tombstone
 * stays), and memberships and notes follow whatever identity their reel and category ended up with.
 */
internal class RoomBackupImporter(
    private val ports: ImportPorts,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val log: ImportLog = ImportLog.None,
) {
    suspend fun import(archive: ArchiveContents, onProgress: () -> Unit = {}): DataSummary {
        var imported = 0; var alreadyPresent = 0; var missingVideo = 0; var damaged = 0
        val categoryIds = HashMap<String, String?>()
        for (category in archive.categories) {
            onProgress()
            when (ports.categoryPresence(category.id)) {
                Presence.LIVE -> { categoryIds[category.id] = category.id; alreadyPresent++ }
                Presence.ABSENT -> if (ports.createCategory(category.id, category.name)) { categoryIds[category.id] = category.id; imported++ } else damaged++
                Presence.TOMBSTONED -> newId().let { fresh ->
                    if (ports.createCategory(fresh, category.name)) { categoryIds[category.id] = fresh; imported++ } else damaged++
                }
            }
        }
        val staged = HashMap<String, String>() // archive id -> id the reel will have
        for (reel in archive.reels) {
            onProgress()
            val presence = ports.reelPresence(reel.id)
            when {
                presence == Presence.LIVE || ports.isDuplicate(reel) -> alreadyPresent++
                reel.video == null -> { missingVideo++; log.reelNotImported(ImportReason.MISSING_VIDEO, reel.id) } // the pipeline needs the video bytes
                else -> {
                    val id = if (presence == Presence.TOMBSTONED) newId() else reel.id
                    when (val outcome = ports.stageReel(reel, id)) {
                        StageOutcome.Staged -> staged[reel.id] = id
                        StageOutcome.MissingVideo -> { missingVideo++; log.reelNotImported(ImportReason.MISSING_VIDEO, reel.id) }
                        is StageOutcome.Rejected -> { damaged++; log.reelNotImported(outcome.reason, reel.id) }
                    }
                }
            }
        }
        val committed = ports.commitStaged()
        val reelIds = staged.filterValues { it in committed }
        imported += reelIds.size
        staged.filterValues { it !in committed }.forEach { (archiveId, _) ->
            damaged++; log.reelNotImported(ImportReason.NOT_COMMITTED, archiveId)
        }
        // A failed link restore leaves the reel itself restored, so it is logged but not counted as damaged.
        for (reel in archive.reels) {
            val reelId = reelIds[reel.id] ?: continue
            val links = reel.links?.let { RelatedLinksCodec.decode(it.toString()).links } ?: continue
            if (links == RelatedLinks()) continue
            if (!ports.restoreLinks(reelId, links)) log.reelNotImported(ImportReason.LINKS_NOT_RESTORED, reel.id)
        }
        for (membership in archive.memberships) {
            val reelId = reelIds[membership.reelId] ?: continue
            val categoryId = categoryIds[membership.categoryId]
            if (categoryId == null) { damaged++; continue }
            if (ports.setCategory(reelId, categoryId)) imported++ else damaged++
        }
        for (note in archive.notes) {
            val reelId = reelIds[note.reelId] ?: continue
            val noteId = if (ports.notePresence(note.id) == Presence.ABSENT) note.id else newId()
            if (ports.addNote(reelId, noteId, note.text)) imported++ else damaged++
        }
        return DataSummary(status = "complete", imported = imported, skipped = alreadyPresent, failed = missingVideo + damaged,
            alreadyPresent = alreadyPresent, missingVideo = missingVideo, damaged = damaged)
    }
}

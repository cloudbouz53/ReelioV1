package com.boz.reeliov1.data.management

import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.LinkEditResult
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.local.AliasInput
import com.boz.reeliov1.data.local.FirebaseLibraryRouter
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.processing.AcquiredMedia
import com.boz.reeliov1.data.processing.BilingualResult
import com.boz.reeliov1.data.processing.CompletedReelStore
import com.boz.reeliov1.data.processing.CompletionHandoff
import com.boz.reeliov1.data.processing.CompletionOwner
import com.boz.reeliov1.data.processing.LocalTranscript
import com.boz.reeliov1.data.processing.ProcessingRepository
import com.boz.reeliov1.data.processing.VideoIdentity
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.sync.SyncRuntime
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Library access for [RoomBackupImporter]. Reels go through the same staged-completion pipeline a freshly
 * processed reel uses (owner binding, candidate commit, media adoption, cloud publish), so they are queued
 * for sync exactly like any reel. Categories, memberships and notes use the router's normal writes.
 */
internal class RoomImportPorts(
    private val runtime: () -> SyncRuntime?,
    private val router: FirebaseLibraryRouter,
    private val store: CompletedReelStore,
    private val handoff: CompletionHandoff,
    private val processing: ProcessingRepository,
    private val workDir: File,
) : ImportPorts {
    private val owners = LinkedHashMap<String, CompletionOwner>()

    private suspend fun <T> library(block: suspend (ReelioDatabase, String) -> T): T {
        val active = runtime() ?: throw DataManagementException(DataIssue.AUTH)
        val session = active.session.value ?: throw DataManagementException(DataIssue.AUTH)
        return active.access(session) { block(session.db, session.uid) }
    }

    override suspend fun reelPresence(id: String): Presence = library { db, uid ->
        val lib = db.libraryDao(); val remote = db.firebaseSyncDao()
        val row = lib.reel(uid, id)
        val base = remote.base(uid, "reels", id); val draft = remote.draft(uid, "reels", id)
        when {
            row != null && row.deletedAtMs == null -> Presence.LIVE
            base != null && !base.deleted -> Presence.LIVE
            draft != null && !draft.deleted -> Presence.LIVE
            row != null || lib.tombstone(uid, "REEL", id) != null || base != null || draft != null -> Presence.TOMBSTONED
            else -> Presence.ABSENT
        }
    }

    override suspend fun isDuplicate(reel: ArchiveReel): Boolean {
        val aliases = VideoIdentity.of(reel.url)?.aliases?.map { AliasInput(it.first, it.second) }.orEmpty()
        if (aliases.isEmpty()) return false
        return library { db, uid -> LocalWriteStore(db).findDuplicates(uid, aliases).isNotEmpty() }
    }

    override suspend fun stageReel(reel: ArchiveReel, id: String): StageOutcome = withContext(Dispatchers.IO) {
        val sourceVideo = reel.video ?: return@withContext StageOutcome.MissingVideo
        val transcript = guarded { LocalTranscript.fromJson(requireNotNull(reel.transcript)) }
            ?: return@withContext StageOutcome.Rejected(ImportReason.TRANSCRIPT_MISSING)
        val content = reel.content
        val result = guarded {
            fun language(key: String) = content.getJSONObject(key).let { json ->
                LanguageResult(json.getString("explanation"), json.getString("summary"),
                    json.getJSONArray("key_points").let { a -> (0 until a.length()).map(a::getString) },
                    json.optJSONArray("tags")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty(),
                    json.optString("title").takeIf { !json.isNull("title") && it.isNotBlank() })
            }
            BilingualResult(language("ar"), language("en"), content.optString("groq_model", "imported"),
                reel.metadata.optString("title"))
        } ?: return@withContext StageOutcome.Rejected(ImportReason.CONTENT_INCOMPLETE)
        val startedAt = guarded {
            content.optString("started_at").takeIf { it.isNotBlank() }?.let(Instant::parse) ?: transcript.startedAt
        } ?: return@withContext StageOutcome.Rejected(ImportReason.CONTENT_INCOMPLETE)
        val acquired = guarded {
            val identity = JSONObject().put("platform", reel.platform)
                .put("platform_content_id", reel.platformContentId ?: JSONObject.NULL)
                .put("canonical_identity", reel.canonicalIdentity ?: JSONObject.NULL)
                .put("content_type", reel.contentType).put("original_url", reel.url)
                .put("canonical_url", reel.canonicalUrl ?: reel.url).put("aliases", JSONArray())
            val dir = File(workDir, "stage-$id").also { check(it.mkdirs()) }
            val video = File(dir, "video").also { sourceVideo.copyTo(it) }
            val thumbnail = reel.thumbnail?.let { File(dir, "thumbnail").also { target -> it.copyTo(target) } }
            AcquiredMedia(identity.toString(), reel.metadata.toString(), video, mimeOf(video, video = true), video,
                mimeOf(video, video = true), null, null, dir, thumbnail, thumbnail?.let { mimeOf(it, video = false) })
        } ?: return@withContext StageOutcome.Rejected(ImportReason.STORE_FAILED)
        val owner = guarded { (handoff.begin(id, reel.url) as? DataResult.Success)?.value }
            ?: return@withContext StageOutcome.Rejected(ImportReason.OWNER_REJECTED)
        guarded {
            store.bindOwner(owner)
            store.save(id, reel.url, acquired, transcript, result, startedAt)
            owners[id] = owner
            true
        } ?: return@withContext StageOutcome.Rejected(ImportReason.STORE_FAILED)
        StageOutcome.Staged
    }

    /** Runs [block]; any failure other than cancellation yields null, and the caller names the reason. */
    private inline fun <T : Any> guarded(block: () -> T?): T? = try {
        block()
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    override suspend fun commitStaged(): Set<String> {
        processing.syncPending()
        return owners.filter { (_, owner) ->
            (handoff.completed(owner) as? DataResult.Success)?.value != null
        }.keys.toSet()
    }

    override suspend fun categoryPresence(id: String): Presence = library { db, uid ->
        val lib = db.libraryDao(); val remote = db.firebaseSyncDao()
        val row = lib.category(uid, id); val base = remote.base(uid, "categories", id)
        when {
            row != null && row.deletedAtMs == null -> Presence.LIVE
            base != null && !base.deleted -> Presence.LIVE
            row != null || base != null || lib.tombstone(uid, "CATEGORY", id) != null -> Presence.TOMBSTONED
            else -> Presence.ABSENT
        }
    }

    override suspend fun createCategory(id: String, name: String) = router.createCategory(id, name) is DataResult.Success
    override suspend fun setCategory(reelId: String, categoryId: String) = router.setCategory(reelId, categoryId) is DataResult.Success

    override suspend fun notePresence(id: String): Presence = library { db, uid ->
        val lib = db.libraryDao()
        if (lib.note(uid, id) != null || lib.tombstone(uid, "NOTE", id) != null) Presence.LIVE else Presence.ABSENT
    }

    override suspend fun addNote(reelId: String, noteId: String, text: String) = router.saveNote(reelId, noteId, text) is DataResult.Success

    override suspend fun restoreLinks(reelId: String, links: RelatedLinks) =
        router.restoreRelatedLinks(reelId, links) is LinkEditResult.Done

    private fun mimeOf(file: File, video: Boolean): String {
        val head = ByteArray(12).also { file.inputStream().use { input -> input.read(it) } }
        fun starts(vararg bytes: Int) = bytes.indices.all { head[it] == bytes[it].toByte() }
        return when {
            video && starts(0x1A, 0x45, 0xDF, 0xA3) -> "video/webm"
            video -> "video/mp4"
            starts(0x89, 0x50, 0x4E, 0x47) -> "image/png"
            starts(0x52, 0x49, 0x46, 0x46) -> "image/webp"
            else -> "image/jpeg"
        }
    }
}

internal fun newImportWorkId() = UUID.randomUUID().toString()

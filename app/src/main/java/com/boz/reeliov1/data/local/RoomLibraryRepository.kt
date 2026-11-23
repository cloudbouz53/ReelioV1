package com.boz.reeliov1.data.local

import androidx.room.withTransaction
import com.boz.reeliov1.data.library.BatchResult
import com.boz.reeliov1.data.library.Category
import com.boz.reeliov1.data.library.CategoryPage
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.LibraryCategory
import com.boz.reeliov1.data.library.LibraryDetailsRepository
import com.boz.reeliov1.data.library.LibraryPage
import com.boz.reeliov1.data.library.LinkEditResult
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksRepository
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.MediaKind
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.data.library.ReelMetadata
import com.boz.reeliov1.data.library.ReelNote
import com.boz.reeliov1.data.library.ResolvedMedia
import com.boz.reeliov1.data.library.UNFILED
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Identity of the single local user until Stage 5 decides authentication (legacy storage has no user identity). */
const val LOCAL_USER_ID = "local"

/**
 * Room-backed [LibraryDetailsRepository] (Stage 4). Room is the only store this class touches for library data:
 * no network, no Firebase, no legacy reads. Every write is a [LocalWriteStore] transaction (data + durable queue row),
 * so it is persisted locally before any future synchronisation. List/search semantics (ordering, ranking, counts,
 * UNFILED handling) are NOT re-implemented: the pure logic of [LocalLibrarySnapshot] is reused on a Room-built snapshot.
 *
 * Differences from the remote contract, all deliberate: single page (`nextCursor == null`, like the legacy offline mirror);
 * [clearLocal] / [synchronizeLocal] are no-ops (an empty or failed server answer can never wipe Room data);
 * media URLs still come from [mediaResolver] (R2 signing stays in the backend).
 */
class RoomLibraryRepository(
    private val db: ReelioDatabase,
    private val store: LocalWriteStore = LocalWriteStore(db),
    private val userId: String = LOCAL_USER_ID,
    private val newCommandId: () -> String = { UUID.randomUUID().toString() },
    private val now: () -> Long = System::currentTimeMillis,
    private val mediaResolver: suspend (String, MediaKind) -> DataResult<ResolvedMedia> = { _, _ -> DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE) },
    private val cpu: CoroutineDispatcher = Dispatchers.Default
) : LibraryDetailsRepository, RelatedLinksRepository {
    private val lib = db.libraryDao()

    override val changes: Flow<Unit> = db.invalidationTracker.createFlow(
        "reel", "category", "membership", "note", emitInitialState = true
    ).map { Unit }

    override val mirrorsRemote: Boolean get() = false
    /** Hydration from a separate local mirror is meaningless here: Room already is the local store. */
    override suspend fun localSnapshot(): LocalLibrarySnapshot? = null
    /** Intentionally never deletes Room data (data safety); legacy "clear local mirror" semantics do not apply. */
    override suspend fun clearLocal() {}
    override suspend fun synchronizeLocal(): DataResult<LocalLibrarySnapshot> = DataResult.Success(snapshot(light = true))

    // ------------------------------------------------------------------ reads
    private suspend fun <T> guarded(block: suspend () -> DataResult<T>): DataResult<T> = try {
        withContext(cpu) { block() }
    } catch (c: CancellationException) {
        throw c
    } catch (_: IllegalArgumentException) {
        DataResult.Failure(DataFailure.MALFORMED_RESPONSE) // a stored row failed product validation: surfaced, never hidden
    } catch (_: org.json.JSONException) {
        DataResult.Failure(DataFailure.MALFORMED_RESPONSE)
    } catch (_: Exception) {
        DataResult.Failure(DataFailure.PERSISTENCE)
    }

    private class Rows(val reels: List<ReelEntity>, val categories: List<CategoryEntity>, val members: List<MembershipEntity>)

    /** One consistent read transaction (3 queries), mapping on the CPU dispatcher. */
    private suspend fun snapshot(light: Boolean): LocalLibrarySnapshot {
        val rows = db.withTransaction {
            Rows(lib.liveReels(userId, MAX_ROWS), lib.liveCategories(userId, MAX_ROWS), lib.liveMemberships(userId, MAX_ROWS))
        }
        return withContext(cpu) { build(rows, light) }
    }

    private fun build(rows: Rows, light: Boolean): LocalLibrarySnapshot {
        val liveReels = rows.reels.mapTo(HashSet()) { it.id }
        val liveCategories = rows.categories.mapTo(HashSet()) { it.id }
        return LocalLibrarySnapshot(
            rows.categories.map(RoomReelMapper::toCategory),
            rows.reels.map { RoomReelMapper.toReel(it, emptyList(), light) },
            rows.members.filter { it.reelId in liveReels && it.categoryId in liveCategories }.associate { it.reelId to it.categoryId!! }
        )
    }

    /** Live observable library state; re-emits when reels, categories or memberships change (notes: see [observeReel]). */
    fun observeLibrary(): Flow<LocalLibrarySnapshot> = combine(
        lib.observeReels(userId, MAX_ROWS), lib.observeCategories(userId, MAX_ROWS), lib.observeMemberships(userId, MAX_ROWS)
    ) { r, c, m -> Rows(r, c, m) }.map { build(it, light = true) }.flowOn(cpu)

    fun observeReel(id: String): Flow<Reel?> = combine(lib.observeReel(userId, id), lib.observeNotes(userId, id, MAX_NOTES)) { r, n ->
        r?.let { RoomReelMapper.toReel(it, n) }
    }.flowOn(cpu)

    override suspend fun libraryCategories(query: String, recent: Boolean, cursor: String?): DataResult<CategoryPage> = guarded {
        DataResult.Success(snapshot(light = true).categoryPage(query, recent))
    }

    override suspend fun libraryReels(categoryId: String, query: String, newest: Boolean, cursor: String?): DataResult<LibraryPage<ReelItem>> = guarded {
        val snap = snapshot(light = true)
        if (categoryId != UNFILED && snap.category(categoryId) == null) DataResult.Failure(DataFailure.NOT_FOUND)
        else DataResult.Success(snap.reelPage(categoryId, query, newest))
    }

    override suspend fun searchLibrary(query: String): DataResult<List<ReelItem>> = guarded { DataResult.Success(snapshot(light = true).search(query)) }

    override suspend fun loadCategory(id: String): DataResult<Category> = guarded {
        lib.category(userId, id)?.takeIf { it.deletedAtMs == null }?.let { DataResult.Success(RoomReelMapper.toCategory(it)) }
            ?: DataResult.Failure(DataFailure.NOT_FOUND)
    }

    override suspend fun loadMembership(reelId: String): DataResult<String?> = guarded {
        val (reel, membership) = db.withTransaction { lib.reel(userId, reelId) to lib.membership(userId, reelId) }
        if (reel == null || reel.deletedAtMs != null) DataResult.Failure(DataFailure.NOT_FOUND)
        else DataResult.Success(membership?.takeIf { it.deletedAtMs == null }?.categoryId)
    }

    override suspend fun loadReel(id: String): DataResult<Reel> = guarded {
        val (reel, notes) = db.withTransaction { lib.reel(userId, id) to lib.notesOf(userId, id, MAX_NOTES) }
        if (reel == null || reel.deletedAtMs != null) DataResult.Failure(DataFailure.NOT_FOUND)
        else DataResult.Success(withContext(cpu) { RoomReelMapper.toReel(reel, notes) })
    }

    override suspend fun resolveMedia(reelId: String, kind: MediaKind): DataResult<ResolvedMedia> = mediaResolver(reelId, kind)

    /** Alias lookup (duplicate detection). Aliases of deleted reels are removed with the reel, so only live reels match. */
    override suspend fun lookupAliases(aliases: List<String>): DataResult<List<String>> = guarded {
        val found = store.findDuplicates(userId, aliases.filter(String::isNotBlank).flatMap {
            listOf(AliasInput(AliasKinds.CANONICAL_URL, it), AliasInput(AliasKinds.PLATFORM_ID, it))
        })
        DataResult.Success(found.map { it.existingReelId }.distinct())
    }

    // ------------------------------------------------------------------ writes
    private fun failure(reason: RejectReason) = when (reason) {
        RejectReason.NOT_FOUND -> DataFailure.NOT_FOUND
        RejectReason.ALREADY_EXISTS, RejectReason.TOMBSTONED, RejectReason.ALREADY_DELETED, RejectReason.DUPLICATE,
        RejectReason.RECOVERY_SOURCE_ARCHIVED, RejectReason.MEDIA_RECOVERY_PINNED -> DataFailure.CONFLICT
        RejectReason.QUEUE_FULL -> DataFailure.PERSISTENCE
        RejectReason.LINK_INVALID -> DataFailure.VALIDATION
        RejectReason.LINK_DUPLICATE, RejectReason.LINK_LIMIT_REACHED -> DataFailure.CONFLICT
    }

    private inline fun <T> written(result: WriteResult, ok: () -> DataResult<T>): DataResult<T> = when (result) {
        is WriteResult.Rejected -> DataResult.Failure(failure(result.reason))
        else -> ok()
    }

    override suspend fun createCategory(id: String, name: String): DataResult<Category> = guarded {
        if (!validId(id) || !validName(name)) return@guarded DataResult.Failure(DataFailure.VALIDATION)
        written(store.createCategory(userId, newCommandId(), id, name)) { loadCategory(id) }
    }

    override suspend fun renameCategory(id: String, name: String): DataResult<Category> = guarded {
        if (!validName(name)) return@guarded DataResult.Failure(DataFailure.VALIDATION)
        written(store.renameCategory(userId, newCommandId(), id, name)) { loadCategory(id) }
    }

    suspend fun deleteCategory(id: String): DataResult<Unit> = guarded {
        when (val r = store.deleteCategory(userId, newCommandId(), id)) {
            // A repeated delete has already reached its intended state (backend parity).
            is WriteResult.Rejected -> if (r.reason == RejectReason.NOT_FOUND || r.reason == RejectReason.ALREADY_DELETED) DataResult.Success(Unit) else DataResult.Failure(failure(r.reason))
            else -> DataResult.Success(Unit)
        }
    }

    override suspend fun setCategory(reelId: String, categoryId: String?): DataResult<String?> = guarded {
        written(store.setCategory(userId, newCommandId(), reelId, categoryId)) { DataResult.Success(categoryId) }
    }

    override suspend fun libraryBatch(operation: String, ids: Set<String>, sourceId: String?, destinationId: String?): DataResult<BatchResult> = guarded {
        if (operation !in setOf("move_reels", "delete_reels", "delete_categories") || ids.isEmpty()) return@guarded DataResult.Failure(DataFailure.VALIDATION)
        val ok = linkedSetOf<String>(); val bad = linkedMapOf<String, DataFailure>()
        for (id in ids) {
            val r: DataResult<*> = when (operation) {
                "move_reels" -> moveIfAt(id, sourceId, destinationId)
                "delete_reels" -> deleteReel(id)
                else -> deleteCategory(id)
            }
            if (r is DataResult.Success) ok += id else bad[id] = (r as DataResult.Failure).reason
        }
        DataResult.Success(BatchResult(ok, bad))
    }

    /** Compare-and-set like the backend's `move_membership`: the move only applies if the reel is still in [source]. */
    private suspend fun moveIfAt(reelId: String, source: String?, destination: String?): DataResult<String?> = db.withTransaction {
        val current = loadMembership(reelId)
        if (current is DataResult.Failure) return@withTransaction current
        if ((current as DataResult.Success).value != source) return@withTransaction DataResult.Failure(DataFailure.CONFLICT)
        setCategory(reelId, destination)
    }

    // ------- reels
    suspend fun saveReel(reel: Reel): DataResult<Reel> = guarded {
        val entity = RoomReelMapper.toEntity(userId, reel, now())
        val aliases = com.boz.reeliov1.data.local.importer.LegacyMapper.aliases(reel)
        written(store.saveReel(userId, newCommandId(), entity, aliases, rejectDuplicates = true)) { loadReel(reel.id) }
    }

    /** Optimistic concurrency like the backend: [Reel.revision] must equal the stored revision, else CONFLICT. */
    suspend fun updateReel(reel: Reel): DataResult<Reel> = guarded {
        try {
            val result = store.updateReel(userId, newCommandId(), reel.id) { old ->
                if (old.revision != reel.revision.toLong() || old.canonicalIdentity != reel.identity.canonicalIdentity ||
                    !old.platform.equals(reel.identity.platform.name, ignoreCase = true)) throw RevisionMismatch // rolls the transaction back
                RoomReelMapper.apply(old, reel)
            }
            written(result) { loadReel(reel.id) }
        } catch (_: RevisionMismatch) {
            DataResult.Failure(DataFailure.CONFLICT)
        }
    }

    suspend fun updateMetadata(id: String, expectedRevision: Int, metadata: ReelMetadata): DataResult<Reel> = guarded {
        val current = (loadReel(id) as? DataResult.Success)?.value ?: return@guarded DataResult.Failure(DataFailure.NOT_FOUND)
        updateReel(current.copy(revision = expectedRevision, metadata = metadata))
    }

    suspend fun deleteReel(id: String): DataResult<Unit> = guarded {
        when (val r = store.deleteReel(userId, newCommandId(), id)) {
            is WriteResult.Rejected -> if (r.reason == RejectReason.NOT_FOUND || r.reason == RejectReason.ALREADY_DELETED) DataResult.Success(Unit) else DataResult.Failure(failure(r.reason))
            else -> DataResult.Success(Unit)
        }
    }

    // ------- notes
    override suspend fun saveNote(reelId: String, noteId: String, text: String): DataResult<List<ReelNote>> = guarded { db.withTransaction {
        if (!validId(noteId) || text.isBlank() || text.length > MAX_NOTE_CHARS) return@withTransaction DataResult.Failure(DataFailure.VALIDATION)
        val existing = lib.note(userId, noteId)
        val result = if (existing != null && existing.reelId == reelId && existing.deletedAtMs == null) {
            store.editNote(userId, newCommandId(), noteId, text)
        } else {
            if (lib.notesOf(userId, reelId, MAX_NOTES).size >= MAX_NOTES) return@withTransaction DataResult.Failure(DataFailure.CONFLICT)
            val t = now()
            store.addNote(userId, newCommandId(), NoteEntity(noteId, reelId, userId, text, t, t, null, SyncStates.PENDING, 0))
        }
        written(result) { notes(reelId) }
    } }

    override suspend fun deleteNote(reelId: String, noteId: String): DataResult<List<ReelNote>> = guarded {
        val existing = lib.note(userId, noteId)
        // The note must belong to this reel; an unknown/already-deleted note is an idempotent success (backend parity).
        if (existing != null && existing.reelId == reelId) {
            val r = store.deleteNote(userId, newCommandId(), noteId)
            if (r is WriteResult.Rejected && r.reason != RejectReason.ALREADY_DELETED) return@guarded DataResult.Failure(failure(r.reason))
        }
        notes(reelId)
    }

    // ------- related links
    override suspend fun addRelatedLink(reelId: String, rawUrl: String): LinkEditResult =
        editLinks(reelId) { current -> RelatedLinkEdits.add(current, rawUrl, newCommandId(), now()) }

    override suspend fun deleteRelatedLink(reelId: String, linkId: String): LinkEditResult =
        editLinks(reelId) { current -> LocalWriteStore.LinkEdit.Apply(current.remove(linkId)) }

    private suspend fun editLinks(reelId: String, edit: (RelatedLinks) -> LocalWriteStore.LinkEdit): LinkEditResult {
        val written = guarded { DataResult.Success(store.editReelLinks(userId, newCommandId(), reelId, edit)) }
        return when (written) {
            is DataResult.Failure -> LinkEditResult.Failed(written.reason)
            is DataResult.Success -> RelatedLinkEdits.result(written.value, ::failure) { reloadLinks(reelId) }
        }
    }

    private suspend fun reloadLinks(reelId: String): LinkEditResult =
        when (val reel = loadReel(reelId)) {
            is DataResult.Success -> LinkEditResult.Done(reel.value.links)
            is DataResult.Failure -> LinkEditResult.Failed(reel.reason)
        }

    private suspend fun notes(reelId: String): DataResult<List<ReelNote>> {
        val reel = lib.reel(userId, reelId)
        if (reel == null || reel.deletedAtMs != null) return DataResult.Failure(DataFailure.NOT_FOUND)
        return DataResult.Success(lib.notesOf(userId, reelId, MAX_NOTES).map(RoomReelMapper::toNote))
    }

    private fun validId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    private fun validName(name: String) = name.isNotBlank() && name.length <= 128

    private object RevisionMismatch : RuntimeException(null, null, false, false)

    companion object {
        const val MAX_ROWS = Int.MAX_VALUE
        const val MAX_NOTES = 200
        const val MAX_NOTE_CHARS = 65_536
    }
}

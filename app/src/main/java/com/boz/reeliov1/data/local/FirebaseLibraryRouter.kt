package com.boz.reeliov1.data.local

import com.boz.reeliov1.data.library.LinkEditResult
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
import com.boz.reeliov1.data.library.RelatedLinksRepository
import com.boz.reeliov1.data.library.*
import com.boz.reeliov1.data.sync.AccountSession
import com.boz.reeliov1.data.sync.MediaSlot
import com.boz.reeliov1.data.sync.MediaWire
import com.boz.reeliov1.data.sync.SyncRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Application library boundary, not a mirror of legacy tables. One verified session owns each call.
 * Protocol base + durable draft are the Room read model; only explicit commands create intents.
 * Local content is read separately and is never serialized by the metadata sender.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirebaseLibraryRouter internal constructor(
    runtime: SyncRuntime? = null,
    /** Owner-checked local/authenticated media read; unavailable by default (never legacy signing). */
    private val media: suspend (AccountSession, String, MediaKind) -> DataResult<ResolvedMedia> =
        { _, _, _ -> DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE) },
    /**
     * Cheap, network-free "this device can serve a thumbnail". A completion keeps its bytes in the
     * durable media channel *before* the cloud tier writes a persisted reference, so a card keyed only
     * on `mediaJson` would hide media the device actually holds.
     */
    private val localThumbnail: suspend (AccountSession, String) -> Boolean = { _, _ -> false }
) : LibraryDetailsRepository, CategoryDeletionRepository, RelatedLinksRepository {
    private val runtimes = MutableStateFlow(runtime)
    internal fun bind(runtime: SyncRuntime) { runtimes.value = runtime }
    private val sessions = runtimes.flatMapLatest { it?.session ?: flowOf(null) }
    override val mirrorsRemote = false
    override val sessionChanges = sessions.map { it?.generation }.distinctUntilChanged().drop(1).map { Unit }
    override val changes = sessions.flatMapLatest { s ->
        if (s == null) emptyFlow() else s.db.invalidationTracker.createFlow(
            // Canonical `category`/`membership` are part of the merged read model (C9): a mutation that
            // only touched them used to leave the observing screen stale until an unrelated change fired.
            "firebase_base", "firebase_draft", "firebase_local_note", "completion_handoff", "tombstone",
            "reel", "note", "category", "membership", emitInitialState = true
        ).mapNotNull { if (runtimes.value?.session?.value === s) Unit else null }
    }

    private suspend fun <T> access(write: Boolean = false, block: suspend (AccountSession) -> T): DataResult<T> {
        val runtime = runtimes.value ?: return DataResult.Failure(DataFailure.UNAUTHORIZED)
        val s = runtime.session.value ?: return DataResult.Failure(DataFailure.UNAUTHORIZED)
        return try {
            val result = runtime.access(s) { block(s) }
            if (write) runtime.schedule(s)
            DataResult.Success(result)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: IllegalArgumentException) { DataResult.Failure(DataFailure.VALIDATION) }
        catch (mediaFailure: MediaFailure) { DataResult.Failure(mediaFailure.reason) }
        catch (error: IllegalStateException) {
            DataResult.Failure(when (error.message) {
                "STALE_SESSION", "AUTH_REQUIRED" -> DataFailure.UNAUTHORIZED
                "NOT_FOUND" -> DataFailure.NOT_FOUND
                "LOCAL_CONTENT_UNAVAILABLE" -> DataFailure.MEDIA_UNAVAILABLE
                "QUEUE_FULL" -> DataFailure.PERSISTENCE
                else -> DataFailure.CONFLICT
            })
        } catch (_: Exception) { DataResult.Failure(DataFailure.PERSISTENCE) }
    }

    /**
     * One owner-scoped read of both representations, shared by every decision in one command.
     *
     * Raw bases/drafts are kept because the effective-identity resolver needs tombstone state that the
     * filtered [MetadataLibraryProjection] deliberately discards.
     */
    private class Projection(
        val bases: List<FirebaseBase>,
        val drafts: List<FirebaseDraft>,
        val records: List<MetadataLibraryRecord>
    )

    private suspend fun projection(s: AccountSession): Projection {
        val dao = s.db.firebaseSyncDao()
        val bases = dao.readBases(s.uid)
        val drafts = dao.readDrafts(s.uid)
        check(bases.size <= 2000 && drafts.size <= 5000) { "PROJECTION_SCOPE_EXCEEDED" }
        return Projection(bases, drafts, MetadataLibraryProjection.project(s.uid, bases, drafts))
    }
    private fun Projection.list() = records

    /** Effective category identity: canonical-only rows are real, tombstones on either side win. */
    private suspend fun categoryState(s: AccountSession, p: Projection, id: String) =
        FirebaseLibraryState.category(
            id, s.uid, p.bases, p.drafts,
            s.db.libraryDao().category(s.uid, id),
            s.db.libraryDao().tombstone(s.uid, EntityTypes.CATEGORY, id) != null
        )

    /** Effective reel identity: a canonical tombstone hides a live metadata card and vice versa. */
    private suspend fun reelState(s: AccountSession, p: Projection, id: String) =
        FirebaseLibraryState.reel(
            id, s.uid, p.bases, p.drafts,
            s.db.libraryDao().reel(s.uid, id),
            s.db.libraryDao().tombstone(s.uid, EntityTypes.REEL, id) != null,
            s.db.recoveryDao().sourceArchived(s.uid, id)
        )

    /** Effective membership: a projected record (including explicit null) wins over canonical fallback. */
    private suspend fun membershipState(s: AccountSession, p: Projection, reelId: String) =
        FirebaseLibraryState.membership(reelId, s.uid, p.bases, p.drafts, s.db.libraryDao().membership(s.uid, reelId))

    private fun MetadataLibraryRecord.text(key: String) = payload.getValue(key).jsonPrimitive.content
    private suspend fun localReels(s: AccountSession) = s.db.completionDao().localReels(s.uid, 501).also {
        check(it.size <= 500) { "LOCAL_COMPLETION_SCOPE_EXCEEDED" }
    }
    private suspend fun isLocal(s: AccountSession, id: String) = localReels(s).any { it.id == id }

    /** Every admitted live canonical Room row (completions, imports, knowledge, recovery). */
    private suspend fun liveReels(s: AccountSession) = s.db.libraryDao().liveReels(s.uid, 501).also {
        check(it.size <= 500) { "LIBRARY_SCOPE_EXCEEDED" }
    }
    private suspend fun liveCategories(s: AccountSession) =
        s.db.libraryDao().liveCategories(s.uid, 501).also { check(it.size <= 500) { "LIBRARY_SCOPE_EXCEEDED" } }
    private suspend fun canonicalReel(s: AccountSession, id: String) =
        s.db.libraryDao().reel(s.uid, id)?.takeIf { it.deletedAtMs == null }

    /**
     * T12: committed recovery targets and fully applied knowledge rows. The count is checked before
     * the page so a bounded read can never silently truncate the library.
     */
    private suspend fun managedKnowledge(s: AccountSession): List<ReelEntity> {
        val recovery = s.db.recoveryDao()
        check(recovery.managedKnowledgeReelCount(s.uid) <= 500) { "RECOVERY_SCOPE_EXCEEDED" }
        val ids = recovery.managedKnowledgeReels(s.uid, 501)
        check(ids.size <= 500) { "RECOVERY_SCOPE_EXCEEDED" }
        val library = s.db.libraryDao()
        return ids.mapNotNull { library.reel(s.uid, it) }
            .filter { it.deletedAtMs == null && !recovery.sourceArchived(s.uid, it.id) }
    }
    private suspend fun isManagedKnowledge(s: AccountSession, id: String) =
        managedKnowledge(s).any { it.id == id }

    private suspend fun requireReel(s: AccountSession, id: String, p: Projection? = null) {
        // A committed copy archives its source as read-only history; no router writer may revive it.
        check(!s.db.recoveryDao().sourceArchived(s.uid, id)) { "RECOVERY_SOURCE_ARCHIVED" }
        // Any live canonical row is real library content: local completions, verified imports,
        // knowledge-managed rows and recovery targets. A live metadata projection is content identity
        // only (no fabricated body). A tombstone on either representation means the Reel is gone.
        check(reelState(s, p ?: projection(s), id).live) { "NOT_FOUND" }
    }
    /** Device-only relations are held drafts, never eligible immutable operations or auto-promoted. */
    private suspend fun localDraft(s: AccountSession, kind: String, id: String, payload: JsonObject, delete: Boolean = false) {
        MetadataSyncPolicy.validate(kind, id, if (delete) buildJsonObject {} else payload, delete)
        val dao = s.db.firebaseSyncDao()
        val old = dao.draft(s.uid, kind, id)
        check(old == null || old.reason in setOf("LOCAL_ONLY_COMPLETION", "QUEUED", "PENDING_SUCCESSOR")) { "EXISTING_CONTENT_REQUIRES_REVIEW" }
        check(old != null || dao.readDrafts(s.uid).size < 5000) { "QUEUE_FULL" }
        dao.draft(FirebaseDraft(s.uid, kind, id, (old?.version ?: 0) + 1, delete,
            (if (delete) buildJsonObject {} else payload).toString(), 0, "LOCAL_ONLY_COMPLETION"))
    }
    private suspend fun items(s: AccountSession, p: Projection): List<ReelItem> {
        val rows = p.records
        val categories = categoryNames(s, p)
        // A committed Save-as-New archives its source; it is history, not a live library row.
        val archived = s.db.recoveryDao().archivedSourceIds(s.uid, 501).toSet()
        // Read once and reuse: the metadata projection below is what renders a card for an id that
        // also has a canonical row (the canonical row is deduplicated out), so the card's thumbnail
        // flag has to be read from that row's media document rather than from the metadata payload.
        val canonicalRows = liveReels(s)
        val canonicalById = canonicalRows.associateBy { it.id }
        suspend fun thumbnailFor(id: String): Boolean = canonicalById[id]?.let { row ->
            MediaWire.isPersisted(row.mediaJson, MediaSlot.THUMBNAIL) || localThumbnail(s, id)
        } ?: false
        // Exactly the value `loadMembership()` reports: projected record first (explicit null stays
        // null), canonical fallback second, and an assignment to a no-longer-live category reads as
        // Uncategorized instead of resurrecting a deleted destination.
        suspend fun categoryOf(id: String): String? =
            FirebaseLibraryState.liveCategory(membershipState(s, p, id).takeIf { it.live }?.categoryId, categories.keys)
        val remote = rows.filter { it.kind == "reels" && it.id !in archived && reelState(s, p, it.id).live }.map {
            val category = categoryOf(it.id)
            ReelItem(it.id, it.text("title"), "", it.text("platform"), null, "", category, categories[category],
                hasThumbnail = thumbnailFor(it.id))
        }
        // Completion-ledger rows are scoped separately (they are the only rows a completion projection owns).
        val local = localReels(s).filter { it.id !in archived && reelState(s, p, it.id).live }
            .map { row -> itemOf(s, row, categories, categoryOf(row.id)) }
        val existing = remote.filter { item -> local.none { it.id == item.id } } + local
        val known = existing.mapTo(hashSetOf()) { it.id }
        // Every admitted live canonical Room row — imported history included — is visible offline and
        // deduplicated by reel id against the metadata and completion projections above.
        val canonical = canonicalRows.filter { it.id !in archived && it.id !in known && reelState(s, p, it.id).live }
            .map { row -> itemOf(s, row, categories, categoryOf(row.id)) }
        return existing + canonical
    }

    /** Effectively live category names, deduplicated by id; a tombstone on either side removes it. */
    private suspend fun categoryNames(s: AccountSession, p: Projection): Map<String, String> {
        val canonical = s.db.libraryDao().liveCategories(s.uid, 501)
            .also { check(it.size <= 500) { "LIBRARY_SCOPE_EXCEEDED" } }
        val projected = p.records.filter { it.kind == "categories" }.map { it.id }
        val names = LinkedHashMap<String, String>()
        for (id in (canonical.map { it.id } + projected).distinct()) {
            val state = categoryState(s, p, id)
            if (state.live) names[id] = state.name
        }
        return names
    }

    private suspend fun itemOf(
        s: AccountSession,
        row: ReelEntity,
        categories: Map<String, String>,
        category: String?
    ): ReelItem {
        val meta = org.json.JSONObject(row.metadataJson)
        val processing = org.json.JSONObject(row.processingJson)
        fun title(language: String) = processing.optJSONObject(language)?.let { result ->
            if (result.isNull("title")) null else result.optString("title").takeIf(String::isNotBlank)
        }
        return ReelItem(row.id, meta.optString("title"), meta.optString("creator").takeUnless { it == "null" }.orEmpty(),
            row.platform, meta.optLong("duration_ms").takeIf { it > 0 }, RoomReelMapper.iso(row.createdAtMs), category, categories[category],
            hasThumbnail = MediaWire.isPersisted(row.mediaJson, MediaSlot.THUMBNAIL) || localThumbnail(s, row.id),
            titleAr = title("ar"), titleEn = title("en"))
    }

    private fun Category.toLibrary(count: Int) = LibraryCategory(id, name, count, createdAt, updatedAt)

    override suspend fun localSnapshot(): LocalLibrarySnapshot? = null
    override suspend fun clearLocal() { /* Never purge account data as a legacy cache operation. */ }
    override suspend fun synchronizeLocal(): DataResult<LocalLibrarySnapshot> = DataResult.Failure(DataFailure.CONFIGURATION)

    override suspend fun libraryCategories(query: String, recent: Boolean, cursor: String?) = access { s ->
        val p = projection(s)
        val reels = items(s, p)
        // Canonical rows keep their timestamps; a metadata-only category has no local creation time.
        val canonical = s.db.libraryDao().liveCategories(s.uid, 501).associateBy { it.id }
        val categories = categoryNames(s, p).map { (id, name) ->
            canonical[id]?.let(RoomReelMapper::toCategory)?.copy(name = name) ?: Category(id, name, "", "")
        }
        val filtered = categories.filter { it.name.contains(query, true) }.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
        CategoryPage(filtered.map { it.toLibrary(reels.count { r -> r.categoryId == it.id }) }, null,
            categories.size, reels.size, reels.count { it.categoryId == null }, null)
    }
    override suspend fun libraryReels(categoryId: String, query: String, newest: Boolean, cursor: String?) = access { s ->
        val p = projection(s)
        // A canonical-only category is a real, addressable destination; a tombstoned one is gone.
        check(categoryId == UNFILED || categoryState(s, p, categoryId).live) { "NOT_FOUND" }
        val all = items(s, p).filter { it.categoryId == categoryId.takeUnless { it == UNFILED } }
        val found = all.filter { it.title.contains(query, true) }.sortedBy { it.id }
        LibraryPage(found, null, all.size, found.size)
    }
    override suspend fun searchLibrary(query: String) = access { s ->
        items(s, projection(s)).filter { it.title.contains(query, true) }.sortedBy { it.id }
    }
    override suspend fun loadCategory(id: String) = access { s ->
        val state = categoryState(s, projection(s), id)
        check(state.live) { "NOT_FOUND" }
        s.db.libraryDao().category(s.uid, id)?.takeIf { it.deletedAtMs == null }
            ?.let(RoomReelMapper::toCategory)?.copy(name = state.name) ?: Category(id, state.name, "", "")
    }
    override suspend fun loadMembership(reelId: String) = access { s ->
        val p = projection(s)
        requireReel(s, reelId, p)
        // One answer shared with list rendering and batch source validation: the metadata projection is
        // the synchronizing authority (including a pending, unacknowledged move) with canonical fallback
        // only when no projected record exists; an assignment to a deleted category is Uncategorized.
        val state = membershipState(s, p, reelId)
        if (!state.live) return@access null
        FirebaseLibraryState.liveCategory(state.categoryId, categoryNames(s, p).keys)
    }

    /** Explicit metadata command, also used by the debug integration harness; never called by processing. */
    suspend fun saveMetadata(kind: String, id: String, payload: JsonObject): DataResult<Unit> = access(write = true) { s ->
        edit(s, kind, id, payload)
    }
    private suspend fun edit(s: AccountSession, kind: String, id: String, payload: JsonObject, delete: Boolean = false) {
        MetadataSyncPolicy.validate(kind, id, if (delete) buildJsonObject {} else payload, delete)
        s.store.edit(kind, id, payload, delete)
    }
    override suspend fun createCategory(id: String, name: String) = access(write = true) { s ->
        val state = categoryState(s, projection(s), id)
        // A tombstoned id is terminal: creating it again would publish a live document over a local
        // deletion that the resolver (correctly) keeps showing as gone.
        check(state.state != FirebaseLibraryState.State.DELETED) { "TOMBSTONED" }
        check(!state.live) { "ALREADY_EXISTS" }
        edit(s, "categories", id, buildJsonObject { put("name", name) })
        loadCategoryValue(s, id)
    }
    override suspend fun renameCategory(id: String, name: String) = access(write = true) { s ->
        val p = projection(s)
        check(categoryState(s, p, id).live) { "NOT_FOUND" }
        if (p.records.any { it.kind == "categories" && it.id == id }) {
            edit(s, "categories", id, buildJsonObject { put("name", name) })
        } else {
            // Canonical-only (imported/local) category: a device-only rename. Manufacturing a metadata
            // draft here would publish an identity the user never opted into the cloud.
            val outcome = LocalWriteStore(s.db).renameCategory(s.uid, "router-rename-${UUID.randomUUID()}", id, name)
            if (outcome is WriteResult.Rejected) error(outcome.reason.name)
        }
        loadCategoryValue(s, id)
    }
    private suspend fun loadCategoryValue(s: AccountSession, id: String): Category {
        val state = categoryState(s, projection(s), id)
        return s.db.libraryDao().category(s.uid, id)?.takeIf { it.deletedAtMs == null }
            ?.let(RoomReelMapper::toCategory)?.copy(name = state.name) ?: Category(id, state.name, "", "")
    }
    override suspend fun setCategory(reelId: String, categoryId: String?) = access(write = true) { s ->
        move(s, reelId, categoryId, projection(s)); categoryId
    }
    private suspend fun move(s: AccountSession, reelId: String, categoryId: String?, p: Projection) {
        requireReel(s, reelId, p)
        // Destination identity is resolved the same way as a visible category (DI-05/C1): a live
        // canonical-only category is writable, an effectively deleted one is not, and `null` is
        // Uncategorized — the `unfiled` sentinel is never persisted.
        if (categoryId != null) check(categoryState(s, p, categoryId).live) { "NOT_FOUND" }
        val payload = buildJsonObject { put("reelId", reelId); put("categoryId", categoryId?.let(::JsonPrimitive) ?: JsonNull) }
        val canonical = canonicalReel(s, reelId)
        // The canonical assignment is part of the command, not a view cache: without it a later
        // projection absence would restore the category the user just moved away from.
        if (canonical != null) writeCanonicalMembership(s, p, reelId, categoryId)
        val destinationIsPrivate = categoryId != null &&
            p.bases.none { it.kind == "categories" && it.id == categoryId } &&
            p.drafts.none { it.kind == "categories" && it.id == categoryId && it.reason != "LOCAL_ONLY_COMPLETION" }
        val hasRemoteMembership = p.bases.any { it.kind == "memberships" && it.id == reelId && !it.deleted } ||
            p.drafts.any { it.kind == "memberships" && it.id == reelId && it.reason != "LOCAL_ONLY_COMPLETION" }
        val hasRemoteReel = p.bases.any { it.kind == "reels" && it.id == reelId && !it.deleted } ||
            p.bases.any { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == reelId && !it.deleted }
        val isDeviceOnlyReel = !hasRemoteMembership && !hasRemoteReel && (
            (canonical != null && canonical.syncState in LOCAL_ONLY_TIERS) ||
            isLocal(s, reelId)
        )
        when {
            // A private destination keeps the membership device-only; publishing a membership naming a
            // private category would cause eternal PARENT_PENDING retries in the transport (D5).
            destinationIsPrivate -> localDraft(s, "memberships", reelId, payload)
            // The canonical projection is the only path that reaches Firestore. `LocalWriteStore`'s
            // `pending_mutation` ledger is a Room-only queue that no production synchronizer drains,
            // so using it here persisted the move locally and silently stranded it.
            hasRemoteMembership || hasRemoteReel || (canonical != null && canonical.syncState !in LOCAL_ONLY_TIERS) ->
                edit(s, "memberships", reelId, payload)
            // Verified imports and local-only completions owe the cloud nothing until an explicit
            // opt-in promotes them; their membership stays a device-only draft.
            isDeviceOnlyReel -> localDraft(s, "memberships", reelId, payload)
            else -> edit(s, "memberships", reelId, payload)
        }
    }

    /**
     * Persists the canonical half of a move in the command transaction.
     *
     * A canonical membership row has a RESTRICT foreign key to `category`, so a destination that only
     * exists as a metadata projection is materialized with the identical owner-scoped identity first.
     * That is local admission for the FK — never a cloud publication; the category's own draft/outbox
     * state remains the only thing that can publish it.
     */
    private suspend fun writeCanonicalMembership(s: AccountSession, p: Projection, reelId: String, categoryId: String?) {
        val lib = s.db.libraryDao()
        val now = System.currentTimeMillis()
        if (categoryId != null && lib.category(s.uid, categoryId) == null) {
            val name = categoryState(s, p, categoryId).name
            lib.insertCategory(CategoryEntity(categoryId, s.uid, name, now, now, null, SyncStates.SYNCED, 0, 1))
        }
        val reel = lib.reel(s.uid, reelId)
        val deviceOnly = reel == null || reel.syncState in LOCAL_ONLY_TIERS
        lib.upsertMembership(MembershipEntity(
            reelId, s.uid, categoryId, now, null,
            if (deviceOnly) SyncStates.PENDING else SyncStates.SYNCED
        ))
    }
    override suspend fun libraryBatch(operation: String, ids: Set<String>, sourceId: String?, destinationId: String?) = access(write = true) { s ->
        require(ids.isNotEmpty() && ids.size <= 500 && operation in setOf("move_reels", "delete_reels", "delete_categories"))
        // Whole command commits or rolls back locally. Server still independently validates references/CAS.
        for (id in ids) {
            val p = projection(s)
            when (operation) {
                "move_reels" -> {
                    // Compare against the same effective membership `loadMembership()` returns (C7): the
                    // old projection-only check called a canonical assignment "changed" and refused a
                    // move the UI had just shown as valid.
                    val current = membershipState(s, p, id)
                    val effective = if (current.live) {
                        FirebaseLibraryState.liveCategory(current.categoryId, categoryNames(s, p).keys)
                    } else null
                    check(effective == sourceId) { "MEMBERSHIP_CHANGED" }
                    move(s, id, destinationId, p)
                }
                "delete_reels" -> deleteReel(s, id)
                else -> deleteCategoryKeepReels(s, id)
            }
        }
        BatchResult(ids, emptyMap())
    }

    /**
     * The complete permanent-Reel deletion domain operation (DI-03).
     *
     * Canonical content, notes, aliases and membership are tombstoned in one Room transaction by the
     * local mutation writer; every existing or pending metadata representation (the Reel document, its
     * membership and its notes) is scheduled for deletion through the durable outbox. A metadata-only
     * Reel has no canonical body to fabricate, an already-deleted Reel is a settled no-op, and an
     * archived recovery source stays a protected refusal. No R2 object is purged: logical deletion is
     * not physical erasure.
     */
    private suspend fun deleteReel(s: AccountSession, id: String) {
        check(!s.db.recoveryDao().sourceArchived(s.uid, id)) { "RECOVERY_SOURCE_ARCHIVED" }
        var p = projection(s)
        if (!reelState(s, p, id).live) return
        val lib = s.db.libraryDao()
        if (lib.reel(s.uid, id) != null) {
            val outcome = LocalWriteStore(s.db).deleteReel(s.uid, "router-delete-${UUID.randomUUID()}", id)
            if (outcome is WriteResult.Rejected && outcome.reason != RejectReason.ALREADY_DELETED) error(outcome.reason.name)
            val hasRemoteKnowledge = s.db.recoveryDao().managedKnowledgeReels(s.uid, 501).contains(id) ||
                p.bases.any { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == id && !it.deleted }
            if (!hasRemoteKnowledge) {
                s.db.syncDao().deleteMutationsFor(s.uid, EntityTypes.REEL, id, MutationOps.DELETE)
            }
        }
        p = projection(s)
        // A permanently deleted Reel must not leave a live protocol child behind: a later category
        // deletion would otherwise wait on (or conflict with) an orphan it cannot detach.
        if (p.records.any { it.kind == "reels" && it.id == id } || p.bases.any { it.kind == "reels" && it.id == id }) {
            s.store.requestMetadataDelete("reels", id)
        }
        if (p.records.any { it.kind == "memberships" && it.id == id } || p.bases.any { it.kind == "memberships" && it.id == id }) {
            s.store.requestMetadataDelete("memberships", id)
        }
        p.records.filter { it.kind == "notes" && it.text("reelId") == id }
            .forEach { s.store.requestMetadataDelete("notes", it.id) }
    }

    /**
     * Keep-Reels category deletion: the category identity (both representations) is deleted, every
     * association is detached to Uncategorized, and Reel content — transcript, processing, tags,
     * notes, media references — is left exactly as it was.
     */
    private suspend fun deleteCategoryKeepReels(s: AccountSession, id: String) {
        val p = projection(s)
        if (!categoryState(s, p, id).live) return // already deleted/missing: idempotent settlement
        val lib = s.db.libraryDao()
        val now = System.currentTimeMillis()
        // Canonical detachment first: the membership FK is RESTRICT and these rows are the durable
        // local assignment, including for Reels that have no metadata representation at all.
        lib.membershipsOfCategory(s.uid, id, 500).forEach { membership ->
            lib.upsertMembership(membership.copy(categoryId = null, updatedAtMs = now, syncState = SyncStates.PENDING))
        }
        val membershipReelIds = (p.records.filter { it.kind == "memberships" && it.payload["categoryId"] == JsonPrimitive(id) }.map { it.text("reelId") } +
            p.drafts.filter { it.kind == "memberships" && !it.deleted && runCatching { Json.parseToJsonElement(it.payload).jsonObject["categoryId"] == JsonPrimitive(id) }.getOrDefault(false) }.map { it.id }).distinct()
        membershipReelIds.forEach { reelId ->
            if (reelState(s, p, reelId).live) {
                val canonical = canonicalReel(s, reelId)
                val draft = p.drafts.firstOrNull { it.kind == "memberships" && it.id == reelId }
                val hasRemoteMembership = p.bases.any { it.kind == "memberships" && it.id == reelId && !it.deleted } ||
                    p.drafts.any { it.kind == "memberships" && it.id == reelId && it.reason != "LOCAL_ONLY_COMPLETION" }
                val hasRemoteReel = p.bases.any { it.kind == "reels" && it.id == reelId && !it.deleted } ||
                    p.bases.any { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == reelId && !it.deleted }
                val isDeviceOnly = !hasRemoteMembership && !hasRemoteReel && (
                    (canonical != null && canonical.syncState in LOCAL_ONLY_TIERS) ||
                    draft?.reason == "LOCAL_ONLY_COMPLETION" ||
                    (isLocal(s, reelId) && (canonical == null || canonical.syncState in LOCAL_ONLY_TIERS))
                )
                val payload = buildJsonObject { put("reelId", reelId); put("categoryId", JsonNull) }
                if (isDeviceOnly) {
                    localDraft(s, "memberships", reelId, payload)
                } else {
                    edit(s, "memberships", reelId, payload)
                }
            } else {
                // The parent is already gone; a live-parent move would be the very NOT_FOUND this
                // path used to throw. A membership tombstone needs no live parent.
                s.store.requestMetadataDelete("memberships", reelId)
            }
        }
        if (p.records.any { it.kind == "categories" && it.id == id } || p.bases.any { it.kind == "categories" && it.id == id }) {
            s.store.requestMetadataDelete("categories", id)
        }
        // A canonical-only category (imported/local) gets a local identity tombstone only; it is never
        // published to the cloud just so that it can be deleted.
        val row = lib.category(s.uid, id)
        if (row != null && row.deletedAtMs == null) {
            val revision = maxOf(row.revision, row.remoteVersion) + 1
            lib.updateCategory(row.copy(deletedAtMs = now, updatedAtMs = now, revision = revision, syncState = SyncStates.PENDING))
            lib.putTombstone(TombstoneEntity(s.uid, EntityTypes.CATEGORY, id, revision, now))
        }
    }

    /**
     * One atomic category-deletion policy at the repository boundary (DI-04).
     *
     * The content stage and the identity stage commit or roll back together: the old ViewModel path
     * could commit every Reel and then fail the category stage, leaving an empty ghost category. The
     * effective contents are snapshotted before any mutation, so a Reel detached by the category step
     * is never recaptured as "newly Uncategorized". `unfiled` is virtual: its contents are always
     * deleted because that is the existing destructive UI copy, and it never gets a category document.
     */
    override suspend fun deleteLibraryCategories(ids: Set<String>, deleteContents: Boolean): DataResult<BatchResult> = access(write = true) { s ->
        require(ids.isNotEmpty() && ids.size <= 500)
        val live = items(s, projection(s))
        val reelIds = linkedSetOf<String>()
        for (id in ids) {
            if (id == UNFILED) {
                reelIds += live.filter { it.categoryId == null }.map { it.id }
            } else if (deleteContents) {
                reelIds += live.filter { it.categoryId == id }.map { it.id }
            }
        }
        for (reelId in reelIds) deleteReel(s, reelId)
        for (id in ids) if (id != UNFILED) deleteCategoryKeepReels(s, id)
        BatchResult(ids, emptyMap())
    }

    /** What a clear removed and what it could not. [remaining] > 0 means "clear again". */
    data class ClearOutcome(val deletedReels: Int, val deletedCategories: Int, val remaining: Int)

    /**
     * Clears the whole library with the existing delete semantics (tombstones plus durable outbox),
     * so the deletions reach every device. Reels first (cascading notes, aliases and membership), then
     * the now-empty categories. Reels go in batches of [CLEAR_BATCH]; each delete is its own
     * transaction, so an interrupted clear is finished by running it again. No R2 object is touched (D11).
     */
    suspend fun clearLibrary(): DataResult<ClearOutcome> = access(write = true) { s ->
        var reels = 0
        var categories = 0
        var live = items(s, projection(s)).map { it.id }
        while (live.isNotEmpty()) {
            live.take(CLEAR_BATCH).forEach { deleteReel(s, it); reels++ }
            val next = items(s, projection(s)).map { it.id }
            if (next.size >= live.size) break // no progress: report what remains instead of looping
            live = next
        }
        val p = projection(s)
        for (id in categoryNames(s, p).keys) { deleteCategoryKeepReels(s, id); categories++ }
        val after = projection(s)
        ClearOutcome(reels, categories, items(s, after).size + categoryNames(s, after).size)
    }

    /** Full details require actual same-owner local content. Metadata alone is not a fabricated Reel. */
    override suspend fun loadReel(id: String) = access { s ->
        requireReel(s, id)
        val metadata = projection(s).records.firstOrNull { it.kind == "reels" && it.id == id }
        val local = s.db.libraryDao().reel(s.uid, id)?.takeIf { it.deletedAtMs == null } ?: error("LOCAL_CONTENT_UNAVAILABLE")
        RoomReelMapper.toReel(local, emptyList()).let { reel ->
            // A managed knowledge/recovery row can be fully usable offline with no metadata document.
            reel.copy(metadata = reel.metadata.copy(title = metadata?.text("title") ?: reel.metadata.title), notes = notes(s, id))
        }
    }
    suspend fun metadata(kind: String, id: String): DataResult<MetadataLibraryRecord> = access { s ->
        val dao = s.db.firebaseSyncDao(); val lib = s.db.libraryDao()
        val localNote = if (kind == "notes") dao.localNote(s.uid, id) else null
        MetadataLibraryProjection.project(s.uid, listOfNotNull(dao.base(s.uid, kind, id)), listOfNotNull(dao.draft(s.uid, kind, id)),
            if (kind == "reels") listOfNotNull(lib.reel(s.uid, id)) else emptyList(),
            if (kind == "notes") listOfNotNull(lib.note(s.uid, id)) else emptyList(),
            if (kind == "reels") lib.aliasesOf(s.uid, id, 501).also { check(it.size <= 500) } else emptyList()).singleOrNull()?.let { record ->
            val canonical = if (kind == "notes") lib.note(s.uid, id) else null
            when {
                // A canonical row is the durable authority; a deleted one is not an active note.
                canonical != null && canonical.reelId == record.text("reelId") -> {
                    if (canonical.deletedAtMs != null) error("NOT_FOUND")
                    record.copy(noteBody = DeviceContent.StoredLocally(canonical.text))
                }
                // Side rows remain readable for metadata-only parents until reconciliation adopts them.
                localNote != null && localNote.reelId == record.text("reelId") ->
                    record.copy(noteBody = DeviceContent.StoredLocally(localNote.text))
                else -> record
            }
        } ?: error("NOT_FOUND")
    }
    override suspend fun resolveMedia(reelId: String, kind: MediaKind): DataResult<ResolvedMedia> = access { s ->
        requireReel(s, reelId)
        // A metadata-only projection has no local content to resolve; that is "media unavailable",
        // not "reel not found", and it never falls back to legacy signing.
        if (canonicalReel(s, reelId) == null) throw MediaFailure(DataFailure.MEDIA_UNAVAILABLE)
        // Owner-checked local bytes first, then an authenticated Worker read into a private cache.
        // Never legacy ID-only signing, and never a URL that needs an Authorization header.
        when (val resolved = media(s, reelId, kind)) {
            is DataResult.Success -> resolved.value
            is DataResult.Failure -> throw MediaFailure(resolved.reason)
        }
    }

    /** Carries a precise media failure through [access]'s success-wrapping shape. */
    private class MediaFailure(val reason: DataFailure) : Exception()
    override suspend fun lookupAliases(aliases: List<String>) = access { s ->
        val live = items(s, projection(s)).mapTo(hashSetOf()) { it.id }
        s.db.libraryDao().aliasesByHash(s.uid, aliases.flatMap { value ->
            listOf(AliasHasher.hash(AliasKinds.CANONICAL_URL, value), AliasHasher.hash(AliasKinds.PLATFORM_ID, value))
        }).map { it.reelId }.filter { it in live }.distinct()
    }
    /**
     * Idempotent reconciliation of device-side note bodies into canonical `NoteEntity` rows.
     *
     * The canonical row (and its tombstone) is the durable authority. A side row is adopted only when
     * no canonical row and no tombstone exists; once adopted, the side row is retained as history but no
     * longer read. A conflicting body is left to the canonical row, which is what publication sees.
     */
    private suspend fun reconcileNotes(s: AccountSession, reelId: String) {
        if (canonicalReel(s, reelId) == null) return
        val side = s.db.firebaseSyncDao().localNotesForReel(s.uid, reelId)
        if (side.isEmpty()) return
        val lib = s.db.libraryDao()
        val store = LocalWriteStore(s.db)
        for (row in side) {
            if (lib.note(s.uid, row.id) != null) continue          // canonical wins
            if (lib.tombstone(s.uid, EntityTypes.NOTE, row.id) != null) continue // deletion wins
            val created = runCatching { java.time.Instant.parse(row.createdAt).toEpochMilli() }
                .getOrDefault(System.currentTimeMillis())
            val updated = runCatching { java.time.Instant.parse(row.updatedAt).toEpochMilli() }
                .getOrDefault(created)
            val outcome = runCatching {
                store.addNote(s.uid, "reconcile-note-${UUID.randomUUID()}", NoteEntity(
                    row.id, reelId, s.uid, row.text, created, updated, null, SyncStates.PENDING, 0, 1
                ))
            }.getOrNull()
            // A rejected adoption (tombstone, race, note cap) is not retried destructively: reconciliation
            // is idempotent and the side row remains available as history.
            if (outcome is WriteResult.Rejected) continue
        }
    }

    private suspend fun notes(s: AccountSession, reelId: String): List<ReelNote> {
        reconcileNotes(s, reelId)
        val dao = s.db.firebaseSyncDao()
        val metadata = projection(s).records.filter { it.kind == "notes" && it.text("reelId") == reelId }
        val knownIds = (dao.readBases(s.uid).filter { it.kind == "notes" }.map { it.id } +
            dao.readDrafts(s.uid).filter { it.kind == "notes" }.map { it.id }).toSet()
        val canonical = s.db.libraryDao().notesOf(s.uid, reelId, RoomLibraryRepository.MAX_NOTES + 1)
        val localOnly = canonical.filter { it.id !in knownIds }.map(RoomReelMapper::toNote)
        check(localOnly.size + metadata.size <= RoomLibraryRepository.MAX_NOTES) { "NOTE_SCOPE_EXCEEDED" }
        return localOnly + metadata.mapNotNull { row ->
            val canonicalRow = s.db.libraryDao().note(s.uid, row.id)
            if (canonicalRow != null) {
                // Reconciled side rows are not read: the canonical row (or its deletion) decides.
                canonicalRow.takeIf { it.reelId == reelId && it.deletedAtMs == null }?.let(RoomReelMapper::toNote)
            } else {
                dao.localNote(s.uid, row.id)?.takeIf { it.reelId == reelId }
                    ?.let { ReelNote(it.id, it.text, it.createdAt, it.updatedAt) }
            }
        }
    }

    override suspend fun saveNote(reelId: String, noteId: String, text: String) = access(write = true) { s ->
        requireReel(s, reelId)
        require(text.isNotBlank() && text.length <= RoomLibraryRepository.MAX_NOTE_CHARS)
        if (canonicalReel(s, reelId) != null) {
            // Every reel with canonical Room content — local completion, import or knowledge copy —
            // persists through the real Room mutation. Success means the local commit; publication is
            // asynchronous and is the knowledge pump's decision, not the editor's.
            reconcileNotes(s, reelId)
            val commandId = "router-note-${UUID.randomUUID()}"
            val library = LocalWriteStore(s.db)
            val existing = s.db.libraryDao().note(s.uid, noteId)
            val outcome = if (existing != null && existing.reelId == reelId && existing.deletedAtMs == null) {
                library.editNote(s.uid, commandId, noteId, text)
            } else {
                val now = System.currentTimeMillis()
                library.addNote(s.uid, commandId, NoteEntity(
                    noteId, reelId, s.uid, text, now, now, null, SyncStates.PENDING, 0, 1
                ))
            }
            when (outcome) {
                is WriteResult.Rejected -> error(outcome.reason.name)
                else -> return@access notes(s, reelId)
            }
        }
        // Metadata-only parent: retain the device-side body + metadata intent (never upload the body).
        val dao = s.db.firebaseSyncDao(); val prior = dao.localNote(s.uid, noteId)
        check(prior == null || prior.reelId == reelId) { "NOTE_PARENT_CHANGED" }
        val existingRecord = projection(s).records.firstOrNull { it.kind == "notes" && it.id == noteId }
        check(existingRecord == null || existingRecord.text("reelId") == reelId) { "NOTE_PARENT_CHANGED" }
        val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        dao.localNote(FirebaseLocalNote(s.uid, noteId, reelId, text, prior?.createdAt ?: now, now))
        if (existingRecord == null) {
            val payload = buildJsonObject { put("reelId", reelId) }
            if (isLocal(s, reelId)) localDraft(s, "notes", noteId, payload) else edit(s, "notes", noteId, payload)
        }
        notes(s, reelId)
    }

    // ------------------------------------------------------------------ related links
    override suspend fun addRelatedLink(reelId: String, rawUrl: String): LinkEditResult =
        editLinks(reelId) { RelatedLinkEdits.add(it, rawUrl, UUID.randomUUID().toString(), System.currentTimeMillis()) }

    override suspend fun deleteRelatedLink(reelId: String, linkId: String): LinkEditResult =
        editLinks(reelId) { LocalWriteStore.LinkEdit.Apply(it.remove(linkId)) }

    /** Import-only: replaces a reel's whole link list (ids, origins, order, detection state) in one write. */
    suspend fun restoreRelatedLinks(reelId: String, links: RelatedLinks): LinkEditResult =
        editLinks(reelId) { LocalWriteStore.LinkEdit.Apply(links) }

    /** Links live on the canonical Room row; a metadata-only parent has no local content to attach them to. */
    private suspend fun editLinks(reelId: String, edit: (RelatedLinks) -> LocalWriteStore.LinkEdit): LinkEditResult {
        val outcome = access(write = true) { s ->
            requireReel(s, reelId)
            canonicalReel(s, reelId) ?: error("LOCAL_CONTENT_UNAVAILABLE")
            val written = LocalWriteStore(s.db).editReelLinks(s.uid, "router-link-${UUID.randomUUID()}", reelId, edit)
            RelatedLinkEdits.result(written, ::linkFailure) {
                LinkEditResult.Done(RelatedLinksCodec.decode(canonicalReel(s, reelId)?.linksJson.orEmpty()).links)
            }
        }
        return when (outcome) {
            is DataResult.Success -> outcome.value
            is DataResult.Failure -> LinkEditResult.Failed(outcome.reason)
        }
    }

    private fun linkFailure(reason: RejectReason) = when (reason) {
        RejectReason.NOT_FOUND -> DataFailure.NOT_FOUND
        RejectReason.QUEUE_FULL -> DataFailure.PERSISTENCE
        else -> DataFailure.CONFLICT
    }

    override suspend fun deleteNote(reelId: String, noteId: String) = access(write = true) { s ->
        requireReel(s, reelId)
        if (canonicalReel(s, reelId) != null) {
            reconcileNotes(s, reelId)
            val canonical = s.db.libraryDao().note(s.uid, noteId)
            if (canonical != null && canonical.reelId == reelId && canonical.deletedAtMs == null) {
                val outcome = LocalWriteStore(s.db).deleteNote(
                    s.uid, "router-note-delete-${UUID.randomUUID()}", noteId
                )
                if (outcome is WriteResult.Rejected && outcome.reason != RejectReason.ALREADY_DELETED) {
                    error(outcome.reason.name)
                }
            }
            // The side row is retained as history; the canonical tombstone hides it from active reads.
            return@access notes(s, reelId)
        }
        val existingRecord = projection(s).records.firstOrNull { it.kind == "notes" && it.id == noteId }
        if (existingRecord != null) {
            check(existingRecord.text("reelId") == reelId) { "NOTE_PARENT_CHANGED" }
            if (isLocal(s, reelId)) localDraft(s, "notes", noteId, buildJsonObject {}, true)
            else edit(s, "notes", noteId, buildJsonObject {}, true)
        }
        // Body retained locally; the metadata tombstone hides it. No destructive content deletion.
        notes(s, reelId)
    }

    private companion object {
        /** Ledger tiers that have not been opted into cloud publication (privacy contract). */
        val LOCAL_ONLY_TIERS = setOf(SyncStates.IMPORTED, SyncStates.LOCAL_ONLY)
    }
}

private const val CLEAR_BATCH = 200

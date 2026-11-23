package com.boz.reeliov1.data.library

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Hand-written in-memory library double (no mocking library).
 *
 * Behaves like a small Room-backed repository over [snapshot]. For failure and ordering cases a test can:
 *  - push canned results onto [script]; each repository call consumes the next one first (FIFO),
 *  - set [gate] to suspend inside every call, or [handler] to answer/suspend per call (stale-response races),
 *  - read [calls] to assert what was asked.
 */
class InMemoryLibraryRepository(initial: LocalLibrarySnapshot = LocalLibrarySnapshot()) :
    LibraryDetailsRepository, CategoryDeletionRepository, RelatedLinksRepository {

    data class Call(val operation: String, val args: List<Any?>)

    @Volatile var snapshot: LocalLibrarySnapshot = initial
    val script = ArrayDeque<DataResult<*>>()
    val calls = CopyOnWriteArrayList<Call>()
    @Volatile var gate: (suspend (Call) -> Unit)? = null
    /** Per-call override: return a result to answer the call, or null to fall through to [script] and the in-memory state. */
    @Volatile var handler: (suspend (Call) -> DataResult<*>?)? = null
    @Volatile var linkResult: LinkEditResult? = null
    @Volatile var deleteCategoriesResult: DataResult<BatchResult>? = null

    private val sessions = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    private val changeEvents = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override val sessionChanges: kotlinx.coroutines.flow.Flow<Unit> get() = sessions
    override val changes: kotlinx.coroutines.flow.Flow<Unit> get() = changeEvents
    fun emitSessionChange() { sessions.tryEmit(Unit) }
    fun emitChange() { changeEvents.tryEmit(Unit) }

    fun callsTo(operation: String): List<Call> = calls.filter { it.operation == operation }

    fun queue(vararg results: DataResult<*>) = synchronized(script) { results.forEach(script::addLast) }

    override val mirrorsRemote: Boolean get() = false

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> step(operation: String, vararg args: Any?, fallback: () -> DataResult<T>): DataResult<T> {
        val call = Call(operation, args.toList())
        calls += call
        gate?.invoke(call)
        handler?.invoke(call)?.let { return it as DataResult<T> }
        val scripted = synchronized(script) { script.removeFirstOrNull() }
        return if (scripted != null) scripted as DataResult<T> else fallback()
    }

    private fun mutate(transform: (LocalLibrarySnapshot) -> LocalLibrarySnapshot) {
        snapshot = transform(snapshot)
        changeEvents.tryEmit(Unit)
    }

    private fun <T> notFound(): DataResult<T> = DataResult.Failure(DataFailure.NOT_FOUND)

    // Like the Room repository: the store is the local database itself, so there is no separate mirror.
    override suspend fun localSnapshot(): LocalLibrarySnapshot? = null
    override suspend fun clearLocal() {}
    override suspend fun synchronizeLocal(): DataResult<LocalLibrarySnapshot> =
        step("synchronizeLocal") { DataResult.Success(snapshot) }

    override suspend fun libraryCategories(query: String, recent: Boolean, cursor: String?): DataResult<CategoryPage> =
        step("libraryCategories", query, recent, cursor) { DataResult.Success(snapshot.categoryPage(query, recent)) }

    override suspend fun libraryReels(categoryId: String, query: String, newest: Boolean, cursor: String?): DataResult<LibraryPage<ReelItem>> =
        step("libraryReels", categoryId, query, newest, cursor) { DataResult.Success(snapshot.reelPage(categoryId, query, newest)) }

    override suspend fun searchLibrary(query: String): DataResult<List<ReelItem>> =
        step("searchLibrary", query) { DataResult.Success(snapshot.search(query)) }

    override suspend fun createCategory(id: String, name: String): DataResult<Category> =
        step("createCategory", id, name) {
            val category = Category(id, name, STAMP, STAMP)
            mutate { it.copy(categories = it.categories.filterNot { c -> c.id == id } + category) }
            DataResult.Success(category)
        }

    override suspend fun renameCategory(id: String, name: String): DataResult<Category> =
        step("renameCategory", id, name) {
            val existing = snapshot.category(id) ?: return@step notFound()
            val renamed = existing.copy(name = name, updatedAt = STAMP)
            mutate { it.copy(categories = it.categories.map { c -> if (c.id == id) renamed else c }) }
            DataResult.Success(renamed)
        }

    override suspend fun loadCategory(id: String): DataResult<Category> =
        step("loadCategory", id) { snapshot.category(id)?.let { DataResult.Success(it) } ?: notFound() }

    override suspend fun setCategory(reelId: String, categoryId: String?): DataResult<String?> =
        step("setCategory", reelId, categoryId) {
            if (snapshot.reel(reelId) == null) return@step notFound()
            mutate {
                it.copy(memberships = if (categoryId == null) it.memberships - reelId else it.memberships + (reelId to categoryId))
            }
            DataResult.Success(categoryId)
        }

    override suspend fun loadMembership(reelId: String): DataResult<String?> =
        step("loadMembership", reelId) {
            if (snapshot.reel(reelId) == null) notFound() else DataResult.Success(snapshot.memberships[reelId])
        }

    override suspend fun libraryBatch(operation: String, ids: Set<String>, sourceId: String?, destinationId: String?): DataResult<BatchResult> =
        step("libraryBatch", operation, ids, sourceId, destinationId) {
            mutate { current ->
                when (operation) {
                    "delete_reels" -> current.copy(reels = current.reels.filterNot { it.id in ids },
                        memberships = current.memberships - ids)
                    "delete_categories" -> current.copy(categories = current.categories.filterNot { it.id in ids },
                        memberships = current.memberships.filterValues { it !in ids })
                    "move_reels" -> current.copy(memberships = current.memberships - ids +
                        if (destinationId == null) emptyMap() else ids.associateWith { destinationId })
                    else -> current
                }
            }
            DataResult.Success(BatchResult(ids, emptyMap()))
        }

    override suspend fun deleteLibraryCategories(ids: Set<String>, deleteContents: Boolean): DataResult<BatchResult> {
        calls += Call("deleteLibraryCategories", listOf(ids, deleteContents))
        deleteCategoriesResult?.let { return it }
        mutate { current ->
            val members = current.memberships.filterValues { it in ids }.keys
            current.copy(
                categories = current.categories.filterNot { it.id in ids },
                reels = if (deleteContents) current.reels.filterNot { it.id in members } else current.reels,
                memberships = current.memberships - members,
            )
        }
        return DataResult.Success(BatchResult(ids, emptyMap()))
    }

    override suspend fun resolveMedia(reelId: String, kind: MediaKind): DataResult<ResolvedMedia> =
        step("resolveMedia", reelId, kind) { DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE) }

    override suspend fun loadReel(id: String): DataResult<Reel> =
        step("loadReel", id) { snapshot.reel(id)?.let { DataResult.Success(it) } ?: notFound() }

    override suspend fun lookupAliases(aliases: List<String>): DataResult<List<String>> =
        step("lookupAliases", aliases) {
            val wanted = aliases.toSet()
            DataResult.Success(snapshot.reels.filter { reel -> reel.identity.aliases.any { it in wanted } }.map { it.id })
        }

    override suspend fun saveNote(reelId: String, noteId: String, text: String): DataResult<List<ReelNote>> =
        step("saveNote", reelId, noteId, text) {
            val reel = snapshot.reel(reelId) ?: return@step notFound()
            val note = ReelNote(noteId, text, reel.notes.find { it.id == noteId }?.createdAt ?: STAMP, STAMP)
            val notes = reel.notes.filterNot { it.id == noteId } + note
            replaceNotes(reelId, notes)
            DataResult.Success(notes)
        }

    override suspend fun deleteNote(reelId: String, noteId: String): DataResult<List<ReelNote>> =
        step("deleteNote", reelId, noteId) {
            val reel = snapshot.reel(reelId) ?: return@step notFound()
            val notes = reel.notes.filterNot { it.id == noteId }
            replaceNotes(reelId, notes)
            DataResult.Success(notes)
        }

    private fun replaceNotes(reelId: String, notes: List<ReelNote>) =
        mutate { it.copy(reels = it.reels.map { reel -> if (reel.id == reelId) reel.copy(notes = notes) else reel }) }

    override suspend fun addRelatedLink(reelId: String, rawUrl: String): LinkEditResult {
        calls += Call("addRelatedLink", listOf(reelId, rawUrl))
        return linkResult ?: snapshot.reel(reelId)?.let { LinkEditResult.Done(it.links) }
            ?: LinkEditResult.Failed(DataFailure.NOT_FOUND)
    }

    override suspend fun deleteRelatedLink(reelId: String, linkId: String): LinkEditResult {
        calls += Call("deleteRelatedLink", listOf(reelId, linkId))
        return linkResult ?: snapshot.reel(reelId)?.let { LinkEditResult.Done(it.links) }
            ?: LinkEditResult.Failed(DataFailure.NOT_FOUND)
    }

    private companion object {
        const val STAMP = "2026-10-26T00:00:00Z"
    }
}

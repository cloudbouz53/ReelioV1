package com.boz.reeliov1.data.library

import androidx.lifecycle.ViewModelStore
import com.boz.reeliov1.R
import com.boz.reeliov1.data.ReelioNotificationEvent
import com.boz.reeliov1.data.ReelioNotificationType
import com.boz.reeliov1.data.ReelioText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

private const val STAMP = "2026-10-25T12:00:00Z"
private const val A = "00000000-0000-4000-8000-000000000001"
private const val B = "00000000-0000-4000-8000-000000000002"
private const val R1 = "00000000-0000-4000-8000-000000000003"
private const val R2 = "00000000-0000-4000-8000-000000000004"
private const val R3 = "00000000-0000-4000-8000-000000000005"

internal class FakeLibraryRepository : LibraryRepository {
    var categories = listOf(LibraryCategory(A, "Ideas", 2, STAMP, STAMP), LibraryCategory(B, "Learning", 0, STAMP, STAMP))
    var reels = listOf(ReelItem(R1, "One", "Creator", "YouTube", 12000, STAMP, A), ReelItem(R2, "Two", "Creator", "YouTube", null, STAMP, A))
    var root: (suspend (String, Boolean, String?) -> DataResult<CategoryPage>)? = null
    var contents: (suspend (String, String?) -> DataResult<LibraryPage<ReelItem>>)? = null
    var failure: DataFailure? = null
    var batchFailed = emptySet<String>()
    var batchCalls = 0
    var rootCalls = 0
    val reelQueries = mutableListOf<Pair<String,Boolean>>()
    var search: (suspend (String) -> DataResult<List<ReelItem>>)? = null
    var batch: (suspend (String, Set<String>) -> DataResult<BatchResult>?)? = null
    val batchRequests = mutableListOf<Triple<String, String?, String?>>()
    val membershipReads = mutableListOf<String>()
    var membershipFailure: DataFailure? = null
    val batchChunks = mutableListOf<Int>()
    val changeFlow = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val changes: kotlinx.coroutines.flow.Flow<Unit> get() = changeFlow
    /** Mirrors the backend's (created_at, id) index order instead of returning list order. */
    var serverOrder = false
    override suspend fun libraryCategories(query: String, recent: Boolean, cursor: String?): DataResult<CategoryPage> {
        rootCalls++
        return root?.invoke(query, recent, cursor) ?: failure?.let { DataResult.Failure(it) } ?: DataResult.Success(CategoryPage(categories, null, categories.size, reels.size, 0, null))
    }
    override suspend fun libraryReels(categoryId: String, query: String, newest: Boolean, cursor: String?): DataResult<LibraryPage<ReelItem>> {
        reelQueries += query to newest
        val members = reels.filter { if (categoryId == UNFILED) it.categoryId == null else it.categoryId == categoryId }.let { members ->
            if (!serverOrder) members else members.sortedWith(compareBy({ parseLibraryTime(it.createdAt) }, { it.id }))
                .let { if (newest) it.reversed() else it }
        }
        return contents?.invoke(categoryId, cursor) ?: failure?.let { DataResult.Failure(it) } ?: DataResult.Success(LibraryPage(members, null))
    }
    override suspend fun searchLibrary(query: String) = search?.invoke(query) ?: DataResult.Success(reels.filter { it.title.contains(query, true) })
    override suspend fun loadCategory(id: String): DataResult<Category> = failure?.let { DataResult.Failure(it) }
        ?: categories.find { it.id == id }?.let { DataResult.Success(Category(it.id, it.name, STAMP, STAMP)) }
        ?: DataResult.Failure(DataFailure.NOT_FOUND)
    override suspend fun createCategory(id: String, name: String): DataResult<Category> {
        failure?.let { return DataResult.Failure(it) }
        categories += LibraryCategory(id, name, 0, STAMP, STAMP)
        return DataResult.Success(Category(id, name, STAMP, STAMP))
    }
    override suspend fun renameCategory(id: String, name: String): DataResult<Category> {
        failure?.let { return DataResult.Failure(it) }
        categories = categories.map { if (it.id == id) it.copy(name = name) else it }
        return DataResult.Success(Category(id, name, STAMP, STAMP))
    }
    override suspend fun setCategory(reelId: String, categoryId: String?): DataResult<String?> {
        failure?.let { return DataResult.Failure(it) }
        reels = reels.map { if (it.id == reelId) it.copy(categoryId = categoryId) else it }
        return DataResult.Success(categoryId)
    }
    override suspend fun libraryBatch(operation: String, ids: Set<String>, sourceId: String?, destinationId: String?): DataResult<BatchResult> {
        batchCalls++; batchChunks += ids.size; batchRequests += Triple(operation, sourceId, destinationId)
        failure?.let { return DataResult.Failure(it) }
        batch?.invoke(operation, ids)?.let { return it }
        val succeeded = ids - batchFailed
        when (operation) {
            "delete_categories" -> { categories = categories.filterNot { it.id in succeeded }; reels = reels.map { if (it.categoryId in succeeded) it.copy(categoryId = null) else it } }
            "delete_reels" -> reels = reels.filterNot { it.id in succeeded }
            "move_reels" -> reels = reels.map { if (it.id in succeeded) it.copy(categoryId = destinationId) else it }
        }
        return DataResult.Success(BatchResult(succeeded, (ids intersect batchFailed).associateWith { DataFailure.CONFLICT }))
    }
    override suspend fun loadMembership(reelId: String): DataResult<String?> {
        membershipReads += reelId
        membershipFailure?.let { return DataResult.Failure(it, true) }
        return reels.find { it.id == reelId }?.let { DataResult.Success(it.categoryId) } ?: DataResult.Failure(DataFailure.NOT_FOUND)
    }
    override suspend fun resolveMedia(reelId: String, kind: MediaKind): DataResult<ResolvedMedia> = DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
    /** Keyset pages ordered by id, like the backend's cursor: a deleted anchor never invalidates later cursors. */
    fun keyset(size: Int = 2) {
        contents = { categoryId, cursor ->
            val members = reels.filter { it.categoryId == categoryId }.sortedBy { it.id }
            val rest = members.filter { cursor == null || it.id > cursor }
            val page = rest.take(size)
            DataResult.Success(LibraryPage(page, if (rest.size > size) page.last().id else null, members.size))
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelTest {
    @Test fun dataManagementInvalidatesLibraryAndRefreshesAfterResetAndImport() = runTest {
        val repository = FakeLibraryRepository()
        val vm = LibraryViewModel(repository)
        vm.openLibrary(); advanceUntilIdle()
        assertEquals(2, vm.uiState.value.reelCount)
        vm.openCategory(A); advanceUntilIdle()
        repository.categories = emptyList(); repository.reels = emptyList()
        vm.dataChanged()
        assertTrue(vm.uiState.value.categoryReels.isEmpty())
        assertNull(vm.uiState.value.activeCategoryId)
        assertNull(vm.reelDetails.value.reelId)
        advanceUntilIdle()
        assertEquals(0, vm.uiState.value.reelCount)
        assertTrue(vm.uiState.value.categories.isEmpty())
        repository.categories = listOf(LibraryCategory(A, "Restored", 1, STAMP, STAMP))
        repository.reels = listOf(ReelItem(R1, "Restored", "Creator", "YouTube", 12000, STAMP, A))
        vm.dataChanged(); advanceUntilIdle()
        assertEquals(1, vm.uiState.value.reelCount)
        assertEquals("Restored", vm.uiState.value.categories.single().name)
    }

    private lateinit var repo: FakeLibraryRepository
    private val store = ViewModelStore()
    @Before fun setup() { Dispatchers.setMain(StandardTestDispatcher()); repo = FakeLibraryRepository() }
    @After fun cleanup() { store.clear(); Dispatchers.resetMain() }
    private fun vm() = LibraryViewModel(repo).also { store.put("library", it); it.openLibrary() }

    @Test fun oldOwnerUndoActionCannotMutateNewOwner() = runTest {
        val sessions = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val observed = object : LibraryRepository by repo { override val sessionChanges = sessions }
        val vm = LibraryViewModel(observed).also { store.put("undo-session", it) }
        vm.openLibrary(); advanceUntilIdle()
        vm.moveReels(A, setOf(R1), B); advanceUntilIdle()
        val event = vm.notificationEvents.first()
        assertNotNull(event.action)
        val calls = repo.batchCalls
        sessions.emit(Unit); advanceUntilIdle()
        event.action!!.onAction(); advanceUntilIdle()
        assertEquals(calls, repo.batchCalls)
    }

    @Test fun sessionBoundaryFencesNonCancellableMutationReadbackAndOutcome() = runTest {
        val sessions = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val observed = object : LibraryRepository by repo { override val sessionChanges = sessions }
        val vm = LibraryViewModel(observed).also { store.put("mutation-session", it) }
        vm.openLibrary(); advanceUntilIdle()
        val release = CompletableDeferred<Unit>()
        repo.batch = { _, _ ->
            withContext(NonCancellable) { release.await() }
            DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE)
        }
        vm.moveReels(A, setOf(R1), B); runCurrent()
        assertEquals(1, repo.batchCalls)

        repo.categories = listOf(LibraryCategory(B, "New owner", 1))
        repo.reels = listOf(ReelItem(R1, "New owner Reel", "Creator", "YouTube", null, STAMP, B))
        sessions.emit(Unit); runCurrent()
        vm.openCategory(B); runCurrent()
        assertEquals("New owner Reel", vm.uiState.value.categoryReels.single().title)
        val notifications = mutableListOf<ReelioNotificationEvent>()
        val observer = launch { vm.notificationEvents.collect(notifications::add) }
        release.complete(Unit); advanceUntilIdle()

        assertTrue("an old mutation must not read back the new owner", repo.membershipReads.isEmpty())
        assertEquals("the old result must not remove the new owner's card", 1, vm.uiState.value.categoryReels.size)
        assertEquals("New owner Reel", vm.uiState.value.categoryReels.single().title)
        assertNull(vm.uiState.value.operationFailure)
        assertTrue("no old-owner success or failure notification may escape", notifications.isEmpty())
        observer.cancel()
    }

    @Test fun sessionBoundaryClearsVisibleStateAndFencesDelayedPreviousOwner() = runTest {
        val sessions = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val observed = object : LibraryRepository by repo { override val sessionChanges = sessions }
        val vm = LibraryViewModel(observed).also { store.put("session", it) }
        vm.openLibrary(); advanceUntilIdle()
        assertEquals(2, vm.uiState.value.categories.size)
        val release = CompletableDeferred<Unit>()
        repo.root = { _, _, _ ->
            withContext(NonCancellable) { release.await() }
            DataResult.Success(CategoryPage(listOf(LibraryCategory(A, "OLD OWNER", 0)), null, 1, 0, 0, null))
        }
        vm.reload(); runCurrent()
        repo.root = null; repo.categories = emptyList(); repo.reels = emptyList()
        sessions.emit(Unit); runCurrent()
        assertTrue(vm.uiState.value.categories.isEmpty())
        release.complete(Unit); advanceUntilIdle()
        assertTrue(vm.uiState.value.categories.isEmpty())
        repo.categories = listOf(LibraryCategory(B, "New owner", 0))
        sessions.emit(Unit); advanceUntilIdle()
        assertEquals("New owner", vm.uiState.value.categories.single().name)
        assertNull(vm.reelDetails.value.reel)
    }

    @Test fun committedChangesRefreshVisibleLibraryAndCategoryWithoutManualReload() = runTest {
        val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val observed = object : LibraryRepository by repo { override val changes = changes }
        val vm = LibraryViewModel(observed).also { store.put("observed", it) }
        vm.openLibrary(); vm.openCategory(A); advanceUntilIdle()
        repo.categories = repo.categories.map { it.copy(name = "Changed") }
        repo.reels = repo.reels.take(1).map { it.copy(title = "Remote update") }
        changes.emit(Unit); advanceUntilIdle()
        assertEquals("Changed", vm.uiState.value.categories.first().name)
        assertEquals("Remote update", vm.uiState.value.categoryReels.single().title)
        assertEquals(1, vm.uiState.value.reelCount)
    }

    @Test fun committedChangeObservationSurvivesDataInvalidationAndStopsWithOwner() = runTest {
        val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val observed = object : LibraryRepository by repo { override val changes = changes }
        val vm = LibraryViewModel(observed).also { store.put("observed", it) }
        vm.openLibrary(); advanceUntilIdle()
        vm.dataChanged(); advanceUntilIdle()
        assertEquals(1, changes.subscriptionCount.value)
        repo.reels = emptyList()
        changes.emit(Unit); advanceUntilIdle()
        assertEquals(0, vm.uiState.value.reelCount)
        store.clear(); advanceUntilIdle()
        assertEquals(0, changes.subscriptionCount.value)
    }

    @Test fun initialLoadingSuccessAndEmptyLibrary() = runTest {
        val vm = vm()
        assertTrue(vm.uiState.value.isLoading)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isLoading); assertEquals(2, vm.uiState.value.categories.size)
        repo.categories = emptyList(); repo.reels = emptyList()
        vm.reload(); advanceUntilIdle()
        assertTrue(vm.uiState.value.categories.isEmpty()); assertFalse(vm.uiState.value.loadFailed)
    }
    @Test fun loadFailureReloadAndRefreshKeepsMemoryVisible() = runTest {
        repo.failure = DataFailure.REDIS_UNAVAILABLE
        val vm = vm(); advanceUntilIdle()
        assertTrue(vm.uiState.value.loadFailed); assertFalse(vm.uiState.value.isLoading)
        repo.failure = null; vm.reload(); advanceUntilIdle()
        val before = vm.uiState.value.categories
        repo.failure = DataFailure.BACKEND_UNAVAILABLE; vm.reload(); advanceUntilIdle()
        assertTrue(vm.uiState.value.loadFailed); assertEquals(before, vm.uiState.value.categories)
        repo.failure = null; vm.reload(); advanceUntilIdle(); assertFalse(vm.uiState.value.loadFailed)
    }
    @Test fun paginationDeduplicatesGuardsRepeatedCallsAndKeepsItemsOnFailure() = runTest {
        repo.root = { _, _, cursor -> if (cursor == null) DataResult.Success(CategoryPage(repo.categories.take(1), "next", 2, 2, 0, null))
            else DataResult.Success(CategoryPage(repo.categories, null, 2, 2, 0, null)) }
        val vm = vm(); advanceUntilIdle()
        vm.loadMoreCategories(); vm.loadMoreCategories(); advanceUntilIdle()
        assertEquals(2, repo.rootCalls); assertEquals(listOf(A, B), vm.uiState.value.categories.map { it.id })
        vm.loadMoreCategories(); advanceUntilIdle(); assertEquals(2, repo.rootCalls)
        // A refresh refetches both retained pages instead of collapsing to page 1.
        vm.reload(); advanceUntilIdle()
        assertEquals(4, repo.rootCalls); assertEquals(listOf(A, B), vm.uiState.value.categories.map { it.id })
        vm.toggleLibrarySort(); advanceUntilIdle(); assertEquals(listOf(A), vm.uiState.value.categories.map { it.id })
        repo.root = { _, _, _ -> DataResult.Failure(DataFailure.REDIS_UNAVAILABLE) }
        vm.loadMoreCategories(); advanceUntilIdle()
        assertEquals(listOf(A), vm.uiState.value.categories.map { it.id }); assertTrue(vm.uiState.value.loadFailed)
    }
    @Test fun staleRootAndAutocompleteResponsesCannotReplaceNewerQueries() = runTest {
        val old = CompletableDeferred<DataResult<CategoryPage>>()
        repo.root = { query, _, _ -> if (query.isEmpty()) withContext(NonCancellable) { old.await() }
            else DataResult.Success(CategoryPage(listOf(repo.categories[1]), null, 2, 2, 0, null)) }
        val vm = vm(); runCurrent()
        vm.setLibrarySearchQuery("new"); advanceUntilIdle()
        old.complete(DataResult.Success(CategoryPage(listOf(repo.categories[0]), null, 2, 2, 0, null)))
        advanceUntilIdle(); assertEquals(B, vm.uiState.value.categories.single().id)
        val oldSearch = CompletableDeferred<DataResult<List<ReelItem>>>()
        repo.search = { query -> if (query == "old") withContext(NonCancellable) { oldSearch.await() } else DataResult.Success(listOf(repo.reels[1])) }
        vm.setLibrarySearchQuery("old"); advanceTimeBy(201); runCurrent()
        vm.setLibrarySearchQuery("newer"); advanceUntilIdle()
        oldSearch.complete(DataResult.Success(listOf(repo.reels[0]))); advanceUntilIdle()
        assertEquals(R2, vm.uiState.value.autocompleteResults.single().id)
    }
    @Test fun categoryLoadEmptyFailureAndStaleCategoryProtection() = runTest {
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        assertEquals(2, vm.uiState.value.categoryReels.size)
        vm.openCategory(B); advanceUntilIdle(); assertTrue(vm.uiState.value.categoryReels.isEmpty())
        repo.failure = DataFailure.REDIS_UNAVAILABLE
        vm.reloadCategory(); advanceUntilIdle(); assertEquals(DataFailure.REDIS_UNAVAILABLE, vm.uiState.value.categoryFailure)
        repo.failure = null
        val old = CompletableDeferred<DataResult<LibraryPage<ReelItem>>>()
        repo.contents = { id, _ -> if (id == A) withContext(NonCancellable) { old.await() } else DataResult.Success(LibraryPage(emptyList(), null)) }
        vm.openCategory(A); runCurrent(); vm.openCategory(B); advanceUntilIdle()
        old.complete(DataResult.Success(LibraryPage(repo.reels, null))); advanceUntilIdle()
        vm.leaveCategory(A)
        assertEquals(B, vm.uiState.value.activeCategoryId); assertTrue(vm.uiState.value.categoryReels.isEmpty())
    }
    @Test fun categoryPagingDuplicateProtectionAndRepeatedCursorFailure() = runTest {
        repo.contents = { _, cursor -> DataResult.Success(LibraryPage(if (cursor == null) repo.reels.take(1) else repo.reels, if (cursor == null) "next" else null, 2)) }
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.loadMoreReels(); vm.loadMoreReels(); advanceUntilIdle()
        assertEquals(listOf(R1, R2), vm.uiState.value.categoryReels.map { it.id })
        repo.contents = { _, _ -> DataResult.Success(LibraryPage(repo.reels, "same", 2)) }
        vm.reloadCategory(); advanceUntilIdle(); vm.loadMoreReels(); advanceUntilIdle()
        assertEquals(DataFailure.MALFORMED_RESPONSE, vm.uiState.value.categoryFailure)
    }
    @Test fun categoryCreateRenameAndDeletePreserveStableIdentityAndReels() = runTest {
        val vm = vm(); advanceUntilIdle(); vm.openCreateCategoryDialog()
        vm.createCategory("  Custom  "); vm.createCategory("Duplicate tap"); advanceUntilIdle()
        assertFalse(vm.uiState.value.isCreateCategoryDialogOpen); assertEquals(3, repo.categories.size)
        val id = repo.categories.last().id
        vm.renameCategory(id, "  Renamed  "); advanceUntilIdle()
        assertEquals("Renamed", vm.uiState.value.categories.find { it.id == id }!!.name)
        vm.toggleCategorySelection(A); vm.deleteCategories(setOf(A)); advanceUntilIdle()
        assertFalse(vm.uiState.value.categories.any { it.id == A }); assertEquals(2, repo.reels.size)
        assertTrue(repo.reels.all { it.categoryId == null }); assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty())
    }
    @Test fun createAndRenameFailureKeepDialogAndAuthoritativeState() = runTest {
        val vm = vm(); advanceUntilIdle(); repo.failure = DataFailure.REDIS_UNAVAILABLE
        vm.openCreateCategoryDialog(); vm.createCategory("New"); advanceUntilIdle()
        assertTrue(vm.uiState.value.isCreateCategoryDialogOpen); assertEquals(2, repo.categories.size)
        vm.openRenameCategoryDialog(repo.categories[0]); vm.renameCategory(A, "Changed"); advanceUntilIdle()
        assertNotNull(vm.uiState.value.renameCategoryTarget); assertEquals("Ideas", repo.categories[0].name)
        assertEquals(DataFailure.REDIS_UNAVAILABLE, vm.uiState.value.operationFailure)
    }
    @Test fun assignMoveRemoveMembershipAndSelectionClearing() = runTest {
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.toggleReelSelection(R1); vm.toggleReelSelection(R2); assertEquals(2, vm.uiState.value.selectedReelIds.size)
        vm.toggleReelSelection(R2); assertEquals(setOf(R1), vm.uiState.value.selectedReelIds)
        vm.moveReels(A, setOf(R1), B); advanceUntilIdle()
        assertTrue(vm.uiState.value.selectedReelIds.isEmpty()); assertEquals(listOf(R2), vm.uiState.value.categoryReels.map { it.id })
        assertEquals(B, repo.reels.find { it.id == R1 }!!.categoryId)
        vm.assignReel(R1, A); advanceUntilIdle(); assertEquals(A, repo.reels.find { it.id == R1 }!!.categoryId)
        vm.assignReel(R1, null); advanceUntilIdle(); assertNull(repo.reels.find { it.id == R1 }!!.categoryId)
        vm.toggleReelSelection(R2); vm.clearReelSelection(); assertTrue(vm.uiState.value.selectedReelIds.isEmpty())
        vm.toggleReelSelection(R2); vm.leaveCategory(); assertTrue(vm.uiState.value.selectedReelIds.isEmpty())
    }
    @Test fun deleteReelPartialFailureRetainsFailedCardAndSelection() = runTest {
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.toggleReelSelection(R1); vm.toggleReelSelection(R2); repo.batchFailed = setOf(R2)
        vm.deleteReels(A, setOf(R1, R2)); vm.deleteReels(A, setOf(R1, R2)); advanceUntilIdle()
        assertEquals(1, repo.batchCalls); assertEquals(setOf(R2), vm.uiState.value.selectedReelIds)
        assertEquals(listOf(R2), vm.uiState.value.categoryReels.map { it.id }); assertEquals(DataFailure.CONFLICT, vm.uiState.value.operationFailure)
        repo.batchFailed = emptySet(); vm.deleteReels(A, setOf(R2)); advanceUntilIdle()
        assertTrue(vm.uiState.value.selectedReelIds.isEmpty()); assertTrue(vm.uiState.value.categoryReels.isEmpty())
    }
    @Test fun deleteCategoryFailureRetainsCategoryAndDoesNotNavigate() = runTest {
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        repo.batchFailed = setOf(A); var navigated = false
        vm.deleteCategory(A) { navigated = true }; advanceUntilIdle()
        assertFalse(navigated); assertTrue(vm.uiState.value.categories.any { it.id == A })
        repo.batchFailed = emptySet(); vm.deleteCategory(A) { navigated = true }; advanceUntilIdle()
        assertTrue(navigated); assertNull(vm.uiState.value.activeCategoryId); assertEquals(2, repo.reels.size)
    }
    @Test fun viewModelClearingCancelsNetworkAndDoesNotPublishLateState() = runTest {
        var cancelled = false
        repo.root = { _, _, _ -> try { awaitCancellation() } finally { cancelled = true } }
        vm(); runCurrent(); store.clear(); runCurrent(); assertTrue(cancelled)
    }
    @Test fun blankLongAndDuplicateCategoryNamesDoNotCreateRecords() = runTest {
        val vm=vm();advanceUntilIdle();vm.openCreateCategoryDialog()
        vm.createCategory("   ");vm.createCategory("a".repeat(33));vm.createCategory("  IDEAS  ")
        advanceUntilIdle()
        assertEquals(2,repo.categories.size);assertTrue(vm.uiState.value.isCreateCategoryDialogOpen)
    }

    @Test fun moveDialogReadsAllMembershipInSavedOrderIndependentlyOfSearchAndOffersUndo() = runTest {
        val vm=vm();advanceUntilIdle();vm.openCategory(A);advanceUntilIdle()
        vm.setCategorySearchQuery("filtered");advanceUntilIdle()
        vm.openMoveReelsDialog(repo.categories.first());advanceUntilIdle()
        assertEquals("" to false,repo.reelQueries.last())
        assertEquals(2,vm.uiState.value.moveReels.size)
        vm.toggleMoveSelection(R1);vm.selectMoveDestination(B)
        vm.moveReels(A,setOf(R1),B);advanceUntilIdle()
        assertEquals(B,repo.reels.find { it.id==R1 }!!.categoryId)
        val moved=vm.notificationEvents.first()
        assertNotNull(moved.action);moved.action!!.onAction();advanceUntilIdle()
        assertEquals(A,repo.reels.find { it.id==R1 }!!.categoryId)
        assertNull(vm.notificationEvents.first().action)
    }

    @Test fun moveDialogListsReelsOldestFirstLikeReferenceRegardlessOfScreenSort() = runTest {
        repo.serverOrder = true
        repo.reels = listOf(ReelItem(R2, "Second Reel", "Creator", "Instagram", null, "2026-10-25T12:00:01Z", A),
            ReelItem(R1, "First Reel", "Creator", "YouTube", null, STAMP, A))
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        assertEquals(listOf(R2, R1), vm.uiState.value.categoryReels.map { it.id })
        vm.openMoveReelsDialog(repo.categories.first()); advanceUntilIdle()
        assertEquals(listOf("First Reel", "Second Reel"), vm.uiState.value.moveReels.map { it.title })
        vm.closeMoveReelsDialog(); vm.toggleCategorySort(); advanceUntilIdle()
        vm.openMoveReelsDialog(repo.categories.first()); advanceUntilIdle()
        assertEquals(listOf(R1, R2), vm.uiState.value.moveReels.map { it.id })
        // Equal timestamps fall back to identity, as the reference falls back to localId.
        repo.reels = repo.reels.map { it.copy(createdAt = STAMP) }
        vm.closeMoveReelsDialog(); vm.openMoveReelsDialog(repo.categories.first()); advanceUntilIdle()
        assertEquals(listOf(R1, R2), vm.uiState.value.moveReels.map { it.id })
    }

    @Test fun moveDialogRequestsOldestForSourceAndKeepsRepositoryOrderWhateverTheScreenSort() = runTest {
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        val requested = mutableListOf<String>()
        val served = listOf(repo.reels[1], repo.reels[0])
        repo.contents = { id, _ -> requested += id; DataResult.Success(LibraryPage(served, null)) }
        for (mode in listOf("newest", "oldest")) {
            assertEquals(mode, vm.uiState.value.categorySortMode)
            requested.clear(); val before = repo.reelQueries.size
            vm.openMoveReelsDialog(repo.categories.first()); advanceUntilIdle()
            assertEquals(listOf(A), requested); assertEquals(listOf("" to false), repo.reelQueries.drop(before))
            assertEquals(served.map { it.id }, vm.uiState.value.moveReels.map { it.id })
            vm.closeMoveReelsDialog(); vm.toggleCategorySort(); advanceUntilIdle()
        }
    }

    @Test fun queryChangeKeepsVisibleCardsUntilReplacementAndDiscardsThemOnFailure() = runTest {
        val pending = CompletableDeferred<DataResult<CategoryPage>>()
        repo.root = { query, _, _ -> if (query.isEmpty()) DataResult.Success(CategoryPage(repo.categories, null, 2, 2, 0, null)) else pending.await() }
        val vm = vm(); advanceUntilIdle()
        vm.setLibrarySearchQuery("lea"); runCurrent()
        assertFalse(vm.uiState.value.isLoading); assertTrue(vm.uiState.value.rootRefreshing)
        assertEquals(listOf(A, B), vm.uiState.value.categories.map { it.id })
        pending.complete(DataResult.Success(CategoryPage(listOf(repo.categories[1]), null, 2, 2, 0, null))); advanceUntilIdle()
        assertEquals(listOf(B), vm.uiState.value.categories.map { it.id }); assertFalse(vm.uiState.value.rootRefreshing)
        repo.root = { _, _, _ -> DataResult.Failure(DataFailure.REDIS_UNAVAILABLE) }
        vm.setLibrarySearchQuery("x")
        assertEquals(listOf(B), vm.uiState.value.categories.map { it.id }); assertFalse(vm.uiState.value.isLoading)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.categories.isEmpty()); assertTrue(vm.uiState.value.loadFailed)
        assertNull(vm.uiState.value.nextCategoryCursor); assertFalse(vm.uiState.value.previousCategories)

        repo.root = null; vm.setLibrarySearchQuery(""); advanceUntilIdle()
        vm.openCategory(A); assertTrue(vm.uiState.value.categoryLoading)
        advanceUntilIdle(); assertEquals(2, vm.uiState.value.categoryReels.size)
        val gate = CompletableDeferred<DataResult<LibraryPage<ReelItem>>>()
        repo.contents = { _, _ -> gate.await() }
        vm.setCategorySearchQuery("one"); runCurrent()
        assertFalse(vm.uiState.value.categoryLoading); assertTrue(vm.uiState.value.categoryRefreshing)
        assertEquals(2, vm.uiState.value.categoryReels.size)
        gate.complete(DataResult.Success(LibraryPage(listOf(repo.reels[0]), null))); advanceUntilIdle()
        assertEquals(listOf(R1), vm.uiState.value.categoryReels.map { it.id })
        repo.contents = { _, _ -> DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE) }
        vm.toggleCategorySort(); advanceUntilIdle()
        assertTrue(vm.uiState.value.categoryReels.isEmpty()); assertEquals(DataFailure.BACKEND_UNAVAILABLE, vm.uiState.value.categoryFailure)
        // A plain refresh of the same query still keeps cards in memory on failure.
        repo.contents = null; vm.reloadCategory(); advanceUntilIdle(); assertEquals(2, vm.uiState.value.categoryReels.size)
        repo.failure = DataFailure.REDIS_UNAVAILABLE; vm.reloadCategory(); advanceUntilIdle()
        assertEquals(2, vm.uiState.value.categoryReels.size); assertEquals(DataFailure.REDIS_UNAVAILABLE, vm.uiState.value.categoryFailure)
    }

    @Test fun keystrokesBeyondQueryLimitDoNotRestartLoads() = runTest {
        val max = "a".repeat(256)
        val vm = vm(); advanceUntilIdle()
        vm.setLibrarySearchQuery(max); advanceUntilIdle(); val roots = repo.rootCalls
        vm.setLibrarySearchQuery(max + "b"); advanceUntilIdle()
        assertEquals(roots, repo.rootCalls); assertEquals(max, vm.uiState.value.librarySearchQuery)
        vm.setLibrarySearchQuery(""); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.setCategorySearchQuery(max); advanceUntilIdle(); val reads = repo.reelQueries.size
        vm.setCategorySearchQuery(max + "b"); advanceUntilIdle()
        assertEquals(reads, repo.reelQueries.size); assertEquals(max, vm.uiState.value.categorySearchQuery)
    }

    @Test fun wholeBatchRedisOutageFailsWholeOperationKeepsSelectionAndReloads() = runTest {
        val events = mutableListOf<ReelioNotificationEvent>()
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.notificationEvents.toList(events) }
        advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.toggleReelSelection(R1); vm.toggleReelSelection(R2)
        // A storage outage during the batch surfaces as this retryable failure.
        repo.batch = { _, _ -> DataResult.Failure(DataFailure.REDIS_UNAVAILABLE, true) }
        val roots = repo.rootCalls; val reads = repo.reelQueries.size
        vm.deleteReels(A, setOf(R1, R2)); advanceUntilIdle()
        assertEquals(setOf(R1, R2), vm.uiState.value.selectedReelIds); assertEquals(listOf(R1, R2), vm.uiState.value.categoryReels.map { it.id })
        assertEquals(2, repo.reels.size); assertEquals(DataFailure.REDIS_UNAVAILABLE, vm.uiState.value.operationFailure)
        assertFalse(vm.uiState.value.mutating); assertTrue(repo.rootCalls > roots); assertTrue(repo.reelQueries.size > reads)
        vm.clearReelSelection()
        vm.openMoveReelsDialog(repo.categories[0]); advanceUntilIdle(); vm.toggleMoveSelection(R1); vm.selectMoveDestination(B)
        vm.moveReels(A, setOf(R1), B); advanceUntilIdle()
        assertNotNull(vm.uiState.value.moveReelsTarget); assertEquals(setOf(R1), vm.uiState.value.moveSelectedIds)
        assertEquals(A, repo.reels.find { it.id == R1 }!!.categoryId); assertEquals(2, vm.uiState.value.moveReels.size)
        vm.leaveCategory(); vm.toggleCategorySelection(A); vm.toggleCategorySelection(B)
        vm.deleteCategories(setOf(A, B)); advanceUntilIdle()
        assertEquals(setOf(A, B), vm.uiState.value.selectedCategoryIds); assertEquals(2, vm.uiState.value.categories.size)
        assertEquals(List(3) { ReelioNotificationType.Error }, events.map { it.type })
    }

    @Test fun deleteChunksAt200AndLossMidOperationKeepsOnlyUnconfirmedReelsSelected() = runTest {
        val many = (1..450).map { "00000000-0000-4000-8000-%012d".format(100 + it) }
        repo.reels = many.map { ReelItem(it, "Reel $it", "Creator", "YouTube", null, STAMP, A) }
        var call = 0
        repo.batch = { _, _ -> if (++call == 2) DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, true) else null }
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        many.forEach(vm::toggleReelSelection)
        vm.deleteReels(A, many.toSet()); advanceUntilIdle()
        assertEquals(listOf(200, 200), repo.batchChunks)
        assertEquals(many.drop(200).toSet(), vm.uiState.value.selectedReelIds)
        assertEquals(250, repo.reels.size); assertEquals(250, vm.uiState.value.categoryReels.size)
        assertEquals(DataFailure.BACKEND_UNAVAILABLE, vm.uiState.value.operationFailure)
        vm.deleteReels(A, vm.uiState.value.selectedReelIds); advanceUntilIdle()
        assertEquals(listOf(200, 200, 200, 50), repo.batchChunks)
        assertTrue(vm.uiState.value.selectedReelIds.isEmpty()); assertTrue(repo.reels.isEmpty())
    }

    @Test fun undoPressedDuringAnotherMutationRunsOnceItSettles() = runTest {
        val events = mutableListOf<ReelioNotificationEvent>()
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.notificationEvents.toList(events) }
        advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.moveReels(A, setOf(R1), B); advanceUntilIdle()
        val undo = events.single().action!!
        val gate = CompletableDeferred<Unit>()
        repo.batch = { op, _ -> if (op == "delete_reels") gate.await(); null }
        vm.deleteReels(A, setOf(R2)); runCurrent()
        assertTrue(vm.uiState.value.mutating)
        undo.onAction(); runCurrent()
        assertEquals(listOf("move_reels", "delete_reels"), repo.batchRequests.map { it.first })
        assertEquals(B, repo.reels.find { it.id == R1 }!!.categoryId)
        gate.complete(Unit); advanceUntilIdle()
        // The reverse move keeps its own expected source (B) and runs after the delete.
        assertEquals(Triple("move_reels", B, A), repo.batchRequests.last()); assertEquals(3, repo.batchRequests.size)
        assertEquals(A, repo.reels.find { it.id == R1 }!!.categoryId); assertFalse(vm.uiState.value.mutating)
        assertEquals(R.plurals.notification_reels_restored, (events.last().message as ReelioText.Plural).id)
        assertEquals(listOf(R1), vm.uiState.value.categoryReels.map { it.id })
    }

    @Test fun mutationRefreshKeepsPagedWindowAndOnlyDeliberateChangesReset() = runTest {
        val ids = (1..15).map { "00000000-0000-4000-8000-%012d".format(100 + it) }
        repo.reels = ids.map { ReelItem(it, "Reel $it", "Creator", "YouTube", null, STAMP, A) }; repo.keyset()
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        repeat(2) { vm.loadMoreReels(); advanceUntilIdle() }
        assertEquals(ids.take(6), vm.uiState.value.categoryReels.map { it.id })
        vm.deleteReels(A, setOf(ids[4])); advanceUntilIdle()
        // Pages 1-3 survive minus the deleted card; page 3 backfills and the next cursor continues without gaps.
        assertEquals(ids.take(7) - ids[4], vm.uiState.value.categoryReels.map { it.id })
        assertEquals(ids[6], vm.uiState.value.nextReelCursor)
        vm.loadMoreReels(); advanceUntilIdle()
        assertEquals(ids.take(9) - ids[4], vm.uiState.value.categoryReels.map { it.id })
        // Deep window: earlier pages were evicted; a refresh keeps the evicted cursors and the retained span.
        repeat(3) { vm.loadMoreReels(); advanceUntilIdle() }
        assertTrue(vm.uiState.value.previousReels)
        val retained = vm.uiState.value.categoryReels.map { it.id }
        vm.deleteReels(A, setOf(ids[12])); advanceUntilIdle()
        assertEquals(retained - ids[12], vm.uiState.value.categoryReels.map { it.id })
        assertTrue(vm.uiState.value.previousReels)
        vm.loadPreviousReels(); advanceUntilIdle()
        assertEquals(ids[2], vm.uiState.value.categoryReels.first().id)
        // The open move dialog list keeps its pages too (a failed ID keeps it open).
        vm.openMoveReelsDialog(repo.categories.first()); advanceUntilIdle()
        repeat(2) { vm.loadMoveReels(more = true); advanceUntilIdle() }
        assertEquals((ids - ids[4] - ids[12]).take(6), vm.uiState.value.moveReels.map { it.id })
        repo.batchFailed = setOf(ids[0]); vm.moveReels(A, setOf(ids[0], ids[5]), B); advanceUntilIdle()
        assertNotNull(vm.uiState.value.moveReelsTarget)
        assertEquals((ids - ids[4] - ids[12] - ids[5]).take(6), vm.uiState.value.moveReels.map { it.id })
        vm.closeMoveReelsDialog()
        // A deliberate query change resets to page 1.
        vm.setCategorySearchQuery("Reel"); advanceUntilIdle()
        assertFalse(vm.uiState.value.previousReels); assertEquals(2, vm.uiState.value.categoryReels.size)
    }

    @Test fun uncertainWritesDeselectOnlyIdsConfirmedGone() = runTest {
        repo.reels += ReelItem(R3, "Three", "Creator", "YouTube", null, STAMP, A)
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.toggleReelSelection(R1); vm.toggleReelSelection(R2)
        // The backend commits R1's delete, then the reply is lost.
        repo.batch = { op, _ -> if (op == "delete_reels") { repo.reels = repo.reels.filterNot { it.id == R1 }
            DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, true) } else null }
        vm.deleteReels(A, setOf(R1, R2)); advanceUntilIdle()
        assertEquals(setOf(R2), vm.uiState.value.selectedReelIds); assertEquals(setOf(R1, R2), repo.membershipReads.toSet())
        assertEquals(listOf(R2, R3), vm.uiState.value.categoryReels.map { it.id })
        assertEquals(DataFailure.BACKEND_UNAVAILABLE, vm.uiState.value.operationFailure)
        // Move: R2 committed to B before the transport failure; R3 still sits in the source.
        vm.clearReelSelection(); vm.toggleReelSelection(R2); vm.toggleReelSelection(R3)
        vm.openMoveReelsDialog(repo.categories[0]); advanceUntilIdle()
        vm.toggleMoveSelection(R2); vm.toggleMoveSelection(R3); vm.selectMoveDestination(B)
        repo.batch = { op, _ -> if (op == "move_reels") { repo.reels = repo.reels.map { if (it.id == R2) it.copy(categoryId = B) else it }
            DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, true) } else null }
        vm.moveReels(A, setOf(R2, R3), B); advanceUntilIdle()
        assertEquals(setOf(R3), vm.uiState.value.moveSelectedIds); assertEquals(setOf(R3), vm.uiState.value.selectedReelIds)
        assertEquals(listOf(R3), vm.uiState.value.moveReels.map { it.id }); assertNotNull(vm.uiState.value.moveReelsTarget)
        vm.closeMoveReelsDialog(); vm.leaveCategory()
        // Categories: A's delete committed; B was not reached.
        vm.toggleCategorySelection(A); vm.toggleCategorySelection(B)
        repo.batch = { op, _ -> if (op == "delete_categories") { repo.categories = repo.categories.filterNot { it.id == A }
            DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, true) } else null }
        vm.deleteCategories(setOf(A, B)); advanceUntilIdle()
        assertEquals(setOf(B), vm.uiState.value.selectedCategoryIds); assertEquals(listOf(B), vm.uiState.value.categories.map { it.id })
        // A definite server refusal is not uncertain: nothing is read back. (redis_unavailable is: see below.)
        val reads = repo.membershipReads.size
        repo.batch = { _, _ -> DataResult.Failure(DataFailure.VALIDATION) }
        vm.deleteReels(A, setOf(R3)); advanceUntilIdle(); assertEquals(reads, repo.membershipReads.size)
    }

    private fun TestScope.collect(vm: LibraryViewModel) = mutableListOf<ReelioNotificationEvent>().also { events ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.notificationEvents.toList(events) }
    }

    @Test fun wholeRedisUnavailableAfterCommitIsReconciledLikeALostReply() = runTest {
        repo.reels += ReelItem(R3, "Three", "Creator", "YouTube", null, STAMP, A)
        val vm = vm(); val events = collect(vm); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.toggleReelSelection(R1); vm.toggleReelSelection(R2)
        // HTTP 503 redis_unavailable: R1's Lua delete committed, then its Redis reply was lost.
        repo.batch = { op, _ -> if (op == "delete_reels") { repo.reels = repo.reels.filterNot { it.id == R1 }
            DataResult.Failure(DataFailure.REDIS_UNAVAILABLE, true) } else null }
        vm.deleteReels(A, setOf(R1, R2)); advanceUntilIdle()
        assertEquals(setOf(R1, R2), repo.membershipReads.toSet())
        assertEquals(setOf(R2), vm.uiState.value.selectedReelIds)
        assertEquals(listOf(R2, R3), vm.uiState.value.categoryReels.map { it.id })
        assertEquals(DataFailure.REDIS_UNAVAILABLE, vm.uiState.value.operationFailure)
        // The delete error stands, but the read-back proves R1 is gone, and that settled deletion is
        // reported once (C10/DI-06: an already-gone ID is a success/no-op, not a stale error).
        assertEquals(listOf(ReelioNotificationType.Error, ReelioNotificationType.Success), events.map { it.type })
        // Same for a move: R2 reached B before the 503; R3 still sits in A.
        vm.clearReelSelection(); vm.toggleReelSelection(R2); vm.toggleReelSelection(R3)
        repo.batch = { op, _ -> if (op == "move_reels") { repo.reels = repo.reels.map { if (it.id == R2) it.copy(categoryId = B) else it }
            DataResult.Failure(DataFailure.REDIS_UNAVAILABLE, true) } else null }
        vm.moveReels(A, setOf(R2, R3), B); advanceUntilIdle()
        assertEquals(setOf(R3), vm.uiState.value.selectedReelIds); assertEquals(listOf(R3), vm.uiState.value.categoryReels.map { it.id })
        // R2's read-back confirms the requested destination, so the uncertain move settles as one
        // successful move; R3 is still in the source and stays selected.
        assertEquals(listOf(ReelioNotificationType.Error, ReelioNotificationType.Success,
            ReelioNotificationType.Error, ReelioNotificationType.Success), events.map { it.type })
    }

    @Test fun moveReadBackThirdCategoryBecomesConflictAndIsNotReportedAsSuccess() = runTest {
        // X09: Third category read-back must be a CONFLICT, not a move success
        val C = "00000000-0000-4000-8000-000000000003"
        val vm = vm(); val events = collect(vm); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.toggleReelSelection(R1)
        // Batch returns retryable failure, and reel is actually in category C
        repo.batch = { op, _ ->
            if (op == "move_reels") {
                repo.reels = repo.reels.map { if (it.id == R1) it.copy(categoryId = C) else it }
                DataResult.Failure(DataFailure.REDIS_UNAVAILABLE, true)
            } else null
        }
        vm.moveReels(A, setOf(R1), B); advanceUntilIdle()
        assertEquals("third category outcome must be recorded as CONFLICT",
            DataFailure.CONFLICT, vm.uiState.value.operationFailure)
        assertTrue("no success toast should be emitted for third category conflict",
            events.none { it.type == ReelioNotificationType.Success })
        assertEquals(setOf(R1), vm.uiState.value.selectedReelIds)
    }

    @Test fun moveReadBackAbsentReelClearsSelectionWithoutClaimingMoveSuccess() = runTest {
        // X09: Absent Reel in read-back clears selection without claiming move success
        val vm = vm(); val events = collect(vm); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.toggleReelSelection(R1)
        // Batch returns retryable failure, and reel was deleted elsewhere (absent)
        repo.batch = { op, _ ->
            if (op == "move_reels") {
                repo.reels = repo.reels.filterNot { it.id == R1 }
                DataResult.Failure(DataFailure.REDIS_UNAVAILABLE, true)
            } else null
        }
        vm.moveReels(A, setOf(R1), B); advanceUntilIdle()
        assertTrue("absent reel is cleared from selection", vm.uiState.value.selectedReelIds.isEmpty())
        assertTrue("no success toast should be emitted for absent reel move",
            events.none { it.type == ReelioNotificationType.Success })
    }

    @Test fun moveDialogSelectionPrunedWhenMembershipGone() = runTest {
        // D9: moveSelectedIds and moveReels are pruned when reel vanishes
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.openMoveReelsDialog(repo.categories.first()); advanceUntilIdle()
        vm.toggleMoveSelection(R1)
        assertEquals(setOf(R1), vm.uiState.value.moveSelectedIds)
        assertTrue(vm.uiState.value.selectedReelIds.isEmpty())
        assertTrue(vm.uiState.value.moveReels.any { it.id == R1 })

        // R1 vanishes from repository
        repo.reels = repo.reels.filterNot { it.id == R1 }
        // Repository change fires
        repo.changeFlow.emit(Unit); advanceUntilIdle()

        assertTrue("moveSelectedIds must be pruned when reel is gone",
            vm.uiState.value.moveSelectedIds.isEmpty())
        assertTrue("moveReels card list must be pruned when reel is gone",
            vm.uiState.value.moveReels.none { it.id == R1 })
    }

    @Test fun observeCommittedChangesReloadsMoveReelsWhenMoveTargetIsOpen() = runTest {
        // D9: External commit while move dialog is open reloads the moveReels list
        val vm = vm(); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.openMoveReelsDialog(repo.categories.first()); advanceUntilIdle()
        assertEquals(2, vm.uiState.value.moveReels.size)

        // Add a new reel to category A externally
        val newReelId = "00000000-0000-4000-8000-000000000099"
        repo.reels += ReelItem(newReelId, "New Title", "Creator", "YouTube", null, STAMP, A)

        // Repository change fires from background sync
        repo.changeFlow.emit(Unit); advanceUntilIdle()

        assertEquals("moveReels must be reloaded to contain 3 reels", 3, vm.uiState.value.moveReels.size)
        assertTrue("new reel must be visible in move dialog", vm.uiState.value.moveReels.any { it.id == newReelId })
    }

    @Test fun categoryNotFoundInDetailsScreenTriggersLeaveCategoryAndNotFoundFailure() = runTest {
        // D9: Category returning NOT_FOUND clears active category and sets categoryFailure for back-navigation
        val vm = vm(); advanceUntilIdle(); vm.openCategory("GONE_CAT"); advanceUntilIdle()
        assertNull("activeCategoryId must be cleared", vm.uiState.value.activeCategoryId)
        assertEquals("categoryFailure must be NOT_FOUND", DataFailure.NOT_FOUND, vm.uiState.value.categoryFailure)
    }

    @Test fun perItemRedisUnavailableInValidBatchIsReconciledAndRefusalsAreNot() = runTest {
        val r4 = "00000000-0000-4000-8000-000000000006"
        repo.reels += listOf(ReelItem(R3, "Three", "Creator", "YouTube", null, STAMP, A), ReelItem(r4, "Four", "Creator", "YouTube", null, STAMP, A))
        val vm = vm(); val events = collect(vm); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        listOf(R1, R2, R3, r4).forEach(vm::toggleReelSelection)
        // HTTP 200: R1 succeeded; R2 committed but its reply was lost, so the backend lists R2 and the never-attempted
        // R3 as redis_unavailable. r4 was refused before commit (definite), so it is not read back.
        repo.batch = { op, _ -> if (op == "delete_reels") { repo.reels = repo.reels.filterNot { it.id == R1 || it.id == R2 }
            DataResult.Success(BatchResult(setOf(R1), mapOf(r4 to DataFailure.CONFLICT, R2 to DataFailure.REDIS_UNAVAILABLE,
                R3 to DataFailure.REDIS_UNAVAILABLE))) } else null }
        vm.deleteReels(A, setOf(R1, R2, R3, r4)); advanceUntilIdle()
        // R2/R3 are the uncertain read-back; the trailing reads are the bounded selection validation
        // after the authoritative refresh (DI-06).
        assertEquals(listOf(R2, R3, R3, r4), repo.membershipReads)
        assertEquals(setOf(R3, r4), vm.uiState.value.selectedReelIds)
        assertEquals(listOf(R3, r4), vm.uiState.value.categoryReels.map { it.id })
        // Exactly one success (server-confirmed R1 only, no Undo for deletes) and one error.
        assertEquals(listOf(ReelioNotificationType.Error, ReelioNotificationType.Success), events.map { it.type })
        // R1 was confirmed by the reply; R2's read-back proves its commit landed, so both settle.
        assertEquals(2, (events[1].message as ReelioText.Plural).quantity)
    }

    @Test fun redisStillDownDuringReadBackKeepsSelectionAndAddsNoToasts() = runTest {
        val vm = vm(); val events = collect(vm); advanceUntilIdle(); vm.openCategory(A); advanceUntilIdle()
        vm.toggleReelSelection(R1); vm.toggleReelSelection(R2)
        repo.batch = { _, _ -> DataResult.Failure(DataFailure.REDIS_UNAVAILABLE, true) }
        repo.membershipFailure = DataFailure.REDIS_UNAVAILABLE
        vm.deleteReels(A, setOf(R1, R2)); advanceUntilIdle()
        // The first unreadable ID stops both the reconcile and the bounded selection validation;
        // nothing is deselected and the one operation error stands.
        assertEquals(setOf(R1), repo.membershipReads.toSet())
        assertEquals(setOf(R1, R2), vm.uiState.value.selectedReelIds)
        assertEquals(listOf(ReelioNotificationType.Error), events.map { it.type })
        assertFalse(vm.uiState.value.mutating)
    }

    @Test fun mutationCancellingQueryResetNeverReusesOldScopeCursor() = runTest {
        // Like the backend, a cursor is only valid for the query/order that issued it (422 validation otherwise).
        repo.categories = (1..14).map { LibraryCategory("00000000-0000-4000-8000-%012d".format(1000 + it),
            if (it % 2 == 0) "New $it" else "Old $it", 0, STAMP, STAMP) }
        val requests = mutableListOf<Pair<String, String?>>()
        val held = CompletableDeferred<DataResult<CategoryPage>>()
        var fresh = 0
        repo.root = root@{ query, recent, cursor ->
            requests += query to cursor
            val anchor = cursor?.split("|")
            if (anchor != null && (anchor.size != 3 || anchor[0] != query || anchor[1] != "$recent")) return@root DataResult.Failure(DataFailure.VALIDATION)
            if (query == "new" && cursor == null) when (++fresh) {
                1 -> return@root held.await()
                2 -> return@root DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, true)
            }
            val matching = repo.categories.filter { it.name.contains(query, true) }
            val rest = matching.filter { anchor == null || it.id > anchor[2] }
            val page = rest.take(2)
            DataResult.Success(CategoryPage(page, if (rest.size > 2) "$query|$recent|${page.last().id}" else null, matching.size, 0, 0, null))
        }
        val vm = vm(); advanceUntilIdle()
        repeat(5) { vm.loadMoreCategories(); advanceUntilIdle() }
        assertTrue(vm.uiState.value.previousCategories); assertEquals(10, vm.uiState.value.categories.size)
        vm.setLibrarySearchQuery("new"); runCurrent()
        assertTrue(vm.uiState.value.rootRefreshing); assertEquals(10, vm.uiState.value.categories.size)
        val victim = vm.uiState.value.categories.first().id
        vm.toggleCategorySelection(victim); vm.deleteCategories(setOf(victim)); advanceUntilIdle()
        assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty()); assertFalse(repo.categories.any { it.id == victim })
        // The cancelled reset is redone from page 1 (failing transiently here), not resumed with an old cursor.
        assertEquals("new" to null, requests.last()); assertEquals(DataFailure.BACKEND_UNAVAILABLE, vm.uiState.value.rootFailure)
        vm.reload(); advanceUntilIdle()
        assertEquals("new" to null, requests.last())
        val expected = repo.categories.filter { it.name.startsWith("New") }
        assertNull(vm.uiState.value.rootFailure); assertFalse(vm.uiState.value.loadFailed)
        assertEquals(expected.take(2), vm.uiState.value.categories); assertFalse(vm.uiState.value.previousCategories)
        vm.loadMoreCategories(); advanceUntilIdle()
        assertEquals(expected.take(4), vm.uiState.value.categories)
        // An ordinary refresh under the same scope still keeps the paged span.
        vm.reload(); advanceUntilIdle(); assertEquals(expected.take(4), vm.uiState.value.categories)
        assertTrue(requests.none { (query, cursor) -> cursor != null && !cursor.startsWith("$query|") })
        held.complete(DataResult.Success(CategoryPage(emptyList(), null, 0, 0, 0, null))); advanceUntilIdle()
        assertEquals(expected.take(4), vm.uiState.value.categories); assertNull(vm.uiState.value.rootFailure)
    }

    @Test fun searchQueriesFollowReferenceScopeAndKeepSelection() = runTest {
        val vm = vm(); advanceUntilIdle()
        vm.toggleCategorySelection(A); vm.setLibrarySearchQuery("ide"); advanceUntilIdle()
        assertEquals(setOf(A), vm.uiState.value.selectedCategoryIds)
        vm.clearCategorySelection(); vm.setLibrarySearchQuery(""); advanceUntilIdle()
        vm.openCategory(A); advanceUntilIdle(); vm.setCategorySearchQuery("one"); advanceUntilIdle()
        vm.leaveCategory(); vm.openCategory(B); advanceUntilIdle()
        assertEquals("one", vm.uiState.value.categorySearchQuery); assertEquals("one" to true, repo.reelQueries.last())
    }

    // --- Categories created in the current session (no reload) must behave like persisted ones. ---
    private fun TestScope.create(vm: LibraryViewModel, vararg names: String): List<String> {
        val known = repo.categories.map { it.id }.toSet()
        names.forEach { vm.openCreateCategoryDialog(); vm.createCategory(it); advanceUntilIdle() }
        return repo.categories.map { it.id }.filterNot { it in known }
    }
    private fun captureBatchIds() = mutableListOf<Pair<String, Set<String>>>().also { sent ->
        repo.batch = { op, ids -> sent += op to ids; null }
    }

    @Test fun freshCategoriesBatchDeleteSendsServerAssignedIdsAndClearsSelection() = runTest {
        val events = mutableListOf<ReelioNotificationEvent>()
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.notificationEvents.toList(events) }
        advanceUntilIdle()
        val (x, y) = create(vm, "Fresh X", "Fresh Y")
        val sent = captureBatchIds(); events.clear()
        vm.toggleCategorySelection(x); vm.toggleCategorySelection(y)
        vm.deleteCategories(vm.uiState.value.selectedCategoryIds); advanceUntilIdle()
        assertEquals(listOf("delete_categories" to setOf(x, y)), sent)
        assertFalse(vm.uiState.value.categories.any { it.id == x || it.id == y })
        assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty()); assertNull(vm.uiState.value.operationFailure)
        assertTrue(events.none { it.type == ReelioNotificationType.Error }); assertEquals(1, repo.batchCalls)
    }

    @Test fun renameUnfiledMovesAllPagesAndOpensRegularCategoryWithoutChangingReelContent() = runTest {
        repo.reels = repo.reels.map { it.copy(categoryId = null) } +
            ReelItem(R3, "Categorized", "Creator", "YouTube", null, STAMP, A)
        val original = repo.reels
        repo.contents = { categoryId, cursor ->
            val members = repo.reels.filter { it.categoryId == categoryId.takeUnless { it == UNFILED } }
                .sortedBy { it.id }.filter { cursor == null || it.id > cursor }
            DataResult.Success(LibraryPage(members.take(1), members.firstOrNull()?.id.takeIf { members.size > 1 }))
        }
        val vm = vm(); advanceUntilIdle(); vm.openCategory(UNFILED); advanceUntilIdle()
        vm.setCategorySearchQuery("One"); advanceUntilIdle()
        vm.openRenameCategoryDialog(vm.uiState.value.activeCategory!!)
        var destination: String? = null
        vm.renameCategory(UNFILED, "  Favorites  ") { destination = it }; advanceUntilIdle()
        val created = repo.categories.single { it.name == "Favorites" }
        assertEquals(created.id, destination)
        assertNotEquals(UNFILED, destination)
        assertNull(vm.uiState.value.renameCategoryTarget)
        assertEquals(original.map { if (it.categoryId == null) it.copy(categoryId = destination) else it }, repo.reels)
        assertEquals(Triple("move_reels", null, destination), repo.batchRequests.single())
    }

    @Test fun renameUnfiledPartialFailureRetriesSameDestination() = runTest {
        repo.reels = repo.reels.map { it.copy(categoryId = null) }
        val vm = vm(); advanceUntilIdle(); vm.openCategory(UNFILED); advanceUntilIdle()
        vm.openRenameCategoryDialog(vm.uiState.value.activeCategory!!)
        repo.batchFailed = setOf(R2)
        var navigated = false
        vm.renameCategory(UNFILED, "Favorites") { navigated = true }; advanceUntilIdle()
        assertFalse(navigated)
        assertNotNull(vm.uiState.value.renameCategoryTarget)
        val destination = repo.categories.single { it.name == "Favorites" }.id
        assertEquals(destination, repo.reels.first { it.id == R1 }.categoryId)
        assertNull(repo.reels.first { it.id == R2 }.categoryId)
        repo.batchFailed = emptySet()
        vm.renameCategory(UNFILED, "Renamed favorites") { navigated = true }; advanceUntilIdle()
        assertTrue(navigated)
        assertEquals(3, repo.categories.size)
        assertEquals("Renamed favorites", repo.categories.single { it.id == destination }.name)
        assertTrue(repo.reels.all { it.categoryId == destination })
    }

    @Test fun renameUnfiledLostCreateReplyReusesCommittedCategory() = runTest {
        repo.reels = repo.reels.map { it.copy(categoryId = null) }
        var creates = 0
        val repository = object : LibraryRepository by repo {
            override suspend fun createCategory(id: String, name: String): DataResult<Category> {
                creates++
                repo.createCategory(id, name)
                return DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE)
            }
        }
        val vm = LibraryViewModel(repository).also { store.put("library", it) }
        vm.openCategory(UNFILED); advanceUntilIdle()
        var destination: String? = null
        vm.renameCategory(UNFILED, "Favorites") { destination = it }; advanceUntilIdle()
        assertNull(destination)
        assertEquals(3, repo.categories.size)
        assertTrue(repo.reels.all { it.categoryId == null })
        vm.renameCategory(UNFILED, "Favorites") { destination = it }; advanceUntilIdle()
        assertEquals(1, creates)
        assertEquals(repo.categories.single { it.name == "Favorites" }.id, destination)
        assertTrue(repo.reels.all { it.categoryId == destination })
    }

    @Test fun renameUnfiledReadFailureDoesNotCreateOrMoveAnything() = runTest {
        val vm = vm(); advanceUntilIdle(); vm.openCategory(UNFILED); advanceUntilIdle()
        repo.failure = DataFailure.REDIS_UNAVAILABLE
        vm.renameCategory(UNFILED, "Favorites"); advanceUntilIdle()
        assertEquals(2, repo.categories.size)
        assertEquals(0, repo.batchCalls)
        assertEquals(DataFailure.REDIS_UNAVAILABLE, vm.uiState.value.operationFailure)
    }

    @Test fun deleteUnfiledFromDetailsClosesDialogAndNavigatesOnlyAfterAllReelsDeleted() = runTest {
        repo.reels += ReelItem(R3, "Loose", "Creator", "YouTube", null, STAMP, null)
        val vm = vm(); advanceUntilIdle(); vm.openCategory(UNFILED); advanceUntilIdle()
        vm.openDeleteCategoryDialog(vm.uiState.value.activeCategory!!)
        repo.batchFailed = setOf(R3)
        var navigated = false
        vm.deleteCategory(UNFILED) { navigated = true }; advanceUntilIdle()
        assertFalse(navigated)
        assertNotNull(vm.uiState.value.deleteCategoryTarget)
        repo.batchFailed = emptySet()
        vm.deleteCategory(UNFILED) { navigated = true }; advanceUntilIdle()
        assertTrue(navigated)
        assertNull(vm.uiState.value.deleteCategoryTarget)
        assertNull(vm.uiState.value.activeCategoryId)
        assertEquals(setOf(R1, R2), repo.reels.map { it.id }.toSet())
        assertTrue(repo.batchRequests.all { it.first == "delete_reels" })
    }

    @Test fun unfiledSelectionTogglesAndDeletesOnlyCurrentUnfiledReels() = runTest {
        repo.reels += ReelItem(R3, "Loose", "Creator", "YouTube", null, STAMP, null)
        val vm = vm(); advanceUntilIdle()
        vm.toggleCategorySelection(UNFILED)
        assertEquals(setOf(UNFILED), vm.uiState.value.selectedCategoryIds)
        vm.toggleCategorySelection(UNFILED)
        assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty())
        vm.toggleCategorySelection(UNFILED)
        vm.deleteCategories(vm.uiState.value.selectedCategoryIds); advanceUntilIdle()
        assertFalse(repo.reels.any { it.id == R3 })
        assertEquals(setOf(A, B), repo.categories.map { it.id }.toSet())
        assertEquals("delete_reels", repo.batchRequests.single().first)
        assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty())
    }

    @Test fun mixedUnfiledAndCategoryDeleteKeepsCategoryReelsAndNeverSendsSyntheticIdAsCategory() = runTest {
        repo.reels += ReelItem(R3, "Loose", "Creator", "YouTube", null, STAMP, null)
        val sent = mutableListOf<Pair<String, Set<String>>>()
        repo.batch = { op, ids -> sent += op to ids; null }
        val vm = vm(); advanceUntilIdle()
        vm.toggleCategorySelection(UNFILED); vm.toggleCategorySelection(A); vm.toggleCategorySelection(B)
        vm.deleteCategories(vm.uiState.value.selectedCategoryIds); advanceUntilIdle()
        assertEquals(listOf("delete_reels", "delete_categories"), repo.batchRequests.map { it.first })
        assertEquals(listOf("delete_reels" to setOf(R3), "delete_categories" to setOf(A, B)), sent)
        assertFalse(repo.reels.any { it.id == R3 })
        assertTrue(repo.reels.filter { it.id == R1 || it.id == R2 }.all { it.categoryId == null })
        assertTrue(repo.categories.isEmpty())
        assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty())
    }
    @Test fun deletingAllLibraryCardsLeavesNoCategoriesOrReelsAfterReload() = runTest {
        repo.keyset(size = 1)
        val vm = vm(); advanceUntilIdle()
        vm.deleteCategories(setOf(A, B), deleteContents = true); advanceUntilIdle()
        vm.reload(); advanceUntilIdle()
        assertTrue(repo.categories.isEmpty()); assertTrue(repo.reels.isEmpty())
        assertTrue(vm.uiState.value.categories.isEmpty())
        assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty())
    }

    @Test fun deletingLibraryCardsIncludesUnfiledAndLeavesUnselectedContents() = runTest {
        repo.reels = repo.reels.map { if (it.id == R2) it.copy(categoryId = B) else it }
        repo.reels += ReelItem(R3, "Loose", "Creator", "YouTube", null, STAMP, null)
        val vm = vm(); advanceUntilIdle()
        vm.deleteCategories(setOf(A, UNFILED), deleteContents = true); advanceUntilIdle()
        assertEquals(listOf(B), repo.categories.map { it.id })
        assertEquals(listOf(R2), repo.reels.map { it.id })
        assertEquals(B, repo.reels.single().categoryId)
    }

    @Test fun failedLibraryReelDeleteKeepsCategoryAndSelectionForRetry() = runTest {
        val vm = vm(); advanceUntilIdle()
        vm.toggleCategorySelection(A)
        repo.batchFailed = setOf(R2)
        vm.deleteCategories(setOf(A), deleteContents = true); advanceUntilIdle()
        assertTrue(repo.categories.any { it.id == A })
        assertEquals(A, repo.reels.single().categoryId)
        assertEquals(setOf(A), vm.uiState.value.selectedCategoryIds)
        repo.batchFailed = emptySet()
        vm.deleteCategories(setOf(A), deleteContents = true); advanceUntilIdle()
        assertFalse(repo.categories.any { it.id == A }); assertTrue(repo.reels.isEmpty())
    }

    @Test fun libraryContentsReadFailureDoesNotDeleteAnything() = runTest {
        val vm = vm(); advanceUntilIdle()
        repo.contents = { _, _ -> DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE) }
        vm.deleteCategories(setOf(A, B), deleteContents = true); advanceUntilIdle()
        assertEquals(0, repo.batchCalls)
        assertEquals(2, repo.categories.size); assertEquals(2, repo.reels.size)
    }

    @Test fun freshCategoryCreateThenImmediateSingleDelete() = runTest {
        val vm = vm(); advanceUntilIdle()
        val (x) = create(vm, "Fresh X")
        vm.deleteCategory(x); advanceUntilIdle()
        assertFalse(vm.uiState.value.categories.any { it.id == x }); assertNull(vm.uiState.value.operationFailure)
    }
    @Test fun freshCategoryCreateThenImmediateRename() = runTest {
        val vm = vm(); advanceUntilIdle()
        val (x) = create(vm, "Fresh X")
        vm.renameCategory(x, "Renamed"); advanceUntilIdle()
        assertEquals("Renamed", vm.uiState.value.categories.find { it.id == x }!!.name); assertNull(vm.uiState.value.operationFailure)
    }
    @Test fun mixedPersistedAndFreshCategoriesBatchDelete() = runTest {
        val vm = vm(); advanceUntilIdle()
        val (x) = create(vm, "Fresh X")
        val sent = captureBatchIds()
        vm.toggleCategorySelection(B); vm.toggleCategorySelection(x)
        vm.deleteCategories(setOf(B, x)); advanceUntilIdle()
        assertEquals(listOf("delete_categories" to setOf(B, x)), sent)
        assertEquals(listOf(A), vm.uiState.value.categories.map { it.id }); assertNull(vm.uiState.value.operationFailure)
    }
    @Test fun threeFreshCategoriesBatchDeleteAll() = runTest {
        val vm = vm(); advanceUntilIdle()
        val ids = create(vm, "Fresh X", "Fresh Y", "Fresh Z"); assertEquals(3, ids.size)
        ids.forEach(vm::toggleCategorySelection)
        vm.deleteCategories(ids.toSet()); advanceUntilIdle()
        assertEquals(listOf(A, B), vm.uiState.value.categories.map { it.id }); assertTrue(vm.uiState.value.selectedCategoryIds.isEmpty())
    }
    @Test fun freshCategoryWithAssignedReelDeleteKeepsReel() = runTest {
        val vm = vm(); advanceUntilIdle()
        val (x) = create(vm, "Fresh X")
        vm.assignReel(R1, x); advanceUntilIdle()
        assertEquals(x, repo.reels.find { it.id == R1 }!!.categoryId)
        vm.deleteCategory(x); advanceUntilIdle()
        assertFalse(vm.uiState.value.categories.any { it.id == x })
        assertTrue(repo.reels.any { it.id == R1 }); assertNull(repo.reels.find { it.id == R1 }!!.categoryId)
    }
    @Test fun freshCategoriesBatchTransportFailureKeepsThemAndReportsWriteFailedWithoutSuccess() = runTest {
        val events = mutableListOf<ReelioNotificationEvent>()
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.notificationEvents.toList(events) }
        advanceUntilIdle()
        val (x, y) = create(vm, "Fresh X", "Fresh Y"); events.clear()
        repo.batch = { _, _ -> DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, true) }
        vm.toggleCategorySelection(x); vm.toggleCategorySelection(y)
        vm.deleteCategories(setOf(x, y)); advanceUntilIdle()
        assertTrue(vm.uiState.value.categories.any { it.id == x } && vm.uiState.value.categories.any { it.id == y })
        assertEquals(DataFailure.BACKEND_UNAVAILABLE, vm.uiState.value.operationFailure)
        assertEquals(setOf(x, y), vm.uiState.value.selectedCategoryIds)
        assertEquals(listOf(ReelioNotificationType.Error), events.map { it.type })
        assertEquals(ReelioText.Resource(R.string.notification_library_write_failed), events.single().message)
    }
    @Test fun repeatedDeleteTapsIssueOneBatchRequest() = runTest {
        val vm = vm(); advanceUntilIdle()
        val (x, y) = create(vm, "Fresh X", "Fresh Y")
        val sent = captureBatchIds()
        vm.deleteCategories(setOf(x, y)); vm.deleteCategories(setOf(x, y)); advanceUntilIdle()
        assertEquals(1, sent.size); assertEquals(1, repo.batchCalls)
    }

    @Test fun aCapabilityAwareRepositoryReceivesOneAtomicCategoryPolicyCall() = runTest {
        val policy = PolicyLibraryRepository(repo)
        val vm = LibraryViewModel(policy).also { store.put("library", it); it.openLibrary() }
        advanceUntilIdle()

        vm.deleteCategories(setOf(A), deleteContents = true); advanceUntilIdle()

        // The whole policy is one repository command: no staged delete_reels/delete_categories pair.
        assertEquals(listOf(setOf(A) to true), policy.policyCalls)
        assertEquals(0, repo.batchCalls)
        assertEquals(0, repo.batchChunks.size)
        assertFalse(vm.uiState.value.mutating)
        assertTrue(vm.uiState.value.categories.none { it.id == A })
    }

    @Test fun aFailedAtomicCategoryPolicyKeepsActionableSelectionAndReportsTheFailure() = runTest {
        val policy = PolicyLibraryRepository(repo)
        val vm = LibraryViewModel(policy).also { store.put("library", it); it.openLibrary() }
        advanceUntilIdle()
        val events = collect(vm); events.clear()
        policy.failure = DataFailure.PERSISTENCE
        vm.toggleCategorySelection(A)
        vm.deleteCategories(setOf(A), deleteContents = true); advanceUntilIdle()

        assertEquals(DataFailure.PERSISTENCE, vm.uiState.value.operationFailure)
        assertEquals(setOf(A), vm.uiState.value.selectedCategoryIds)
        assertTrue(vm.uiState.value.categories.any { it.id == A })
        assertEquals(listOf(ReelioNotificationType.Error), events.map { it.type })
        assertFalse(vm.uiState.value.mutating)
    }
}

/**
 * A repository that advertises the atomic category-deletion capability (DI-04) without touching the
 * staging fake's behavior: exactly one policy call, and no independent content stage.
 */
private class PolicyLibraryRepository(private val delegate: FakeLibraryRepository) :
    LibraryRepository by delegate, CategoryDeletionRepository {
    val policyCalls = mutableListOf<Pair<Set<String>, Boolean>>()
    var failure: DataFailure? = null

    override suspend fun deleteLibraryCategories(ids: Set<String>, deleteContents: Boolean): DataResult<BatchResult> {
        policyCalls += ids to deleteContents
        failure?.let { return DataResult.Failure(it) }
        delegate.categories = delegate.categories.filterNot { it.id in ids }
        return DataResult.Success(BatchResult(ids, emptyMap()))
    }
}

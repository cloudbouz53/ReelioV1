package com.boz.reeliov1.data.library

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.boz.reeliov1.R
import com.boz.reeliov1.data.ReelioNotificationAction
import com.boz.reeliov1.data.ReelioNotificationEvent
import com.boz.reeliov1.data.ReelioNotificationType
import com.boz.reeliov1.data.ReelioText
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

data class LibraryUiState(
    val isLoading: Boolean = true, val loadFailed: Boolean = false,
    val rootFailure: DataFailure? = null, val rootRefreshing: Boolean = false, val loadingMore: Boolean = false,
    val nextCategoryCursor: String? = null, val previousCategories: Boolean = false, val categories: List<LibraryCategory> = emptyList(),
    val categoryCount: Int = 0, val reelCount: Int = 0,
    val unfiledCount: Int = 0, val unfiledRecentAt: Long? = null,
    val libraryRecentSort: Boolean = true, val librarySearchQuery: String = "",
    val autocompleteResults: List<ReelItem> = emptyList(), val searching: Boolean = false,
    val searchFailure: DataFailure? = null,
    val activeCategoryId: String? = null, val activeCategory: LibraryCategory? = null,
    val categoryReels: List<ReelItem> = emptyList(), val categoryRefreshing: Boolean = false, val categoryLoading: Boolean = false,
    val categoryFailure: DataFailure? = null, val categoryLoadingMore: Boolean = false,
    val nextReelCursor: String? = null, val previousReels: Boolean = false, val matchCount: Int = 0, val categorySearchQuery: String = "",
    val categorySortMode: String = "newest",
    val destinations: List<LibraryCategory> = emptyList(), val destinationCursor: String? = null, val previousDestinations: Boolean = false,
    val destinationsLoading: Boolean = false, val destinationFailure: DataFailure? = null,
    val selectedCategoryIds: Set<String> = emptySet(), val selectedReelIds: Set<String> = emptySet(),
    val isCreateCategoryDialogOpen: Boolean = false,
    val renameCategoryTarget: LibraryCategory? = null, val deleteCategoryTarget: LibraryCategory? = null,
    val moveReelsTarget: LibraryCategory? = null,
    val moveSelectedIds: Set<String> = emptySet(), val moveDestinationId: String? = null,
    val moveReels: List<ReelItem> = emptyList(), val moveCursor: String? = null,
    val previousMoveReels: Boolean = false, val moveLoading: Boolean = false, val moveFailure: DataFailure? = null,
    val mutating: Boolean = false, val operationFailure: DataFailure? = null
)

class LibraryViewModel(private val repository: LibraryRepository) : ViewModel() {
    constructor(application: Application) : this(com.boz.reeliov1.data.local.LibraryRepositoryProvider.create(application))

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { LibraryViewModel(checkNotNull(this[APPLICATION_KEY])) }
        }
    }

    private val _uiState = MutableStateFlow(LibraryUiState())
    val uiState = _uiState.asStateFlow()
    private val _reelDetails = MutableStateFlow(ReelDetailsState())
    val reelDetails = _reelDetails.asStateFlow()
    private var detailsJob: Job? = null
    private var detailsVersion = 0L
    private var playbackJob: Job? = null
    private var playbackVersion = 0L
    private val events = Channel<ReelioNotificationEvent>(Channel.BUFFERED)
    val notificationEvents = events.receiveAsFlow()
    private val rootPages = LibraryPageWindow<LibraryCategory>(LibraryCategory::id)
    private val reelPages = LibraryPageWindow<ReelItem>(ReelItem::id)
    private val destinationPages = LibraryPageWindow<LibraryCategory>(LibraryCategory::id)
    private val movePages = LibraryPageWindow<ReelItem>(ReelItem::id)
    private var moveJob: Job? = null
    private var moveVersion = 0L
    private var rootJob: Job? = null
    private var categoryJob: Job? = null
    private var searchJob: Job? = null
    private var destinationJob: Job? = null
    private var syncJob: Job? = null
    private var rootVersion = 0L
    private var categoryVersion = 0L
    private var searchVersion = 0L
    private var destinationVersion = 0L
    // Reuse the destination after a partial move or an uncertain create response.
    private var unfiledRenameId: String? = null
    private val queuedUndos = ArrayDeque<() -> Unit>()
    private var repositoryGeneration = 0L
    private var sessionJob: Job? = null
    init {
        observeCommittedChanges()
        sessionJob = viewModelScope.launch {
            repository.sessionChanges.collect { dataChanged() }
        }
    }

    private fun observeCommittedChanges() {
        viewModelScope.launch {
            repository.changes.collect {
                // A commit can arrive while our own mutation is still updating UI state.
                // Wait rather than dropping that notification.
                uiState.first { !it.mutating }
                loadRoot(reset = false)
                if (_uiState.value.activeCategoryId != null) loadCategory(reset = false)
                if (_uiState.value.selectedReelIds.isNotEmpty() || _uiState.value.moveSelectedIds.isNotEmpty()) {
                    pruneSelectedReels(categoryVersion)
                }
                if (_uiState.value.moveReelsTarget != null) {
                    loadMoveReels()
                }
                search(_uiState.value.librarySearchQuery)
                _reelDetails.value.reelId?.let { loadReelDetails(it, refresh = true) }
            }
        }
    }

    fun dataChanged(clearLocal: Boolean = false) {
        repositoryGeneration++
        while (events.tryReceive().isSuccess) { /* Old-owner notification actions must not survive. */ }
        // Keep the identity observer alive; restarting it could miss or replay a boundary.
        viewModelScope.coroutineContext[Job]?.children?.filter { it !== sessionJob }?.forEach { it.cancel() }
        observeCommittedChanges()
        rootJob?.cancel(); categoryJob?.cancel(); searchJob?.cancel()
        destinationJob?.cancel(); moveJob?.cancel()
        rootVersion++; categoryVersion++; searchVersion++; destinationVersion++; moveVersion++
        clearReelDetails()
        rootPages.replace(emptyList(), null); reelPages.replace(emptyList(), null)
        destinationPages.replace(emptyList(), null); movePages.replace(emptyList(), null)
        queuedUndos.clear()
        unfiledRenameId = null
        _uiState.value = LibraryUiState()
        if (clearLocal && repository is LibraryDetailsRepository) {
            viewModelScope.launch {
                repository.clearLocal()
                loadRoot(reset = true)
                synchronizeLocal()
            }
        } else {
            loadRoot(reset = true)
            synchronizeLocal()
        }
    }

    fun openLibrary() {
        if (!_uiState.value.mutating) {
            loadRoot(reset = false)
            synchronizeLocal()
        }
    }
    fun leaveLibrary() { _uiState.update { it.copy(selectedCategoryIds = emptySet(), isCreateCategoryDialogOpen = false) } }

    fun reload() {
        if (_uiState.value.mutating) return
        loadRoot(reset = false)
        if (_uiState.value.activeCategoryId != null) loadCategory(reset = false)
        search(_uiState.value.librarySearchQuery)
        synchronizeLocal()
    }

    private fun synchronizeLocal() {
        if (repository !is LibraryDetailsRepository || !repository.mirrorsRemote || syncJob?.isActive == true) return
        syncJob = viewModelScope.launch { repository.synchronizeLocal() }
    }

    /** [reset]: the query/order changed. Durable local results hydrate the new scope before its remote refresh. */
    private fun loadRoot(reset: Boolean, more: Boolean = false, previous: Boolean = false) {
        val state = _uiState.value
        val scope = listOf(state.librarySearchQuery, state.libraryRecentSort)
        if ((more || previous) && (state.isLoading || state.loadingMore || state.rootRefreshing || rootPages.scope != scope)) return
        if (more && state.nextCategoryCursor == null || previous && !rootPages.hasPrevious) return
        @Suppress("NAME_SHADOWING") val reset = reset || !more && !previous && rootPages.scope != scope
        val cursor = if (previous) rootPages.previousCursor else if (more) state.nextCategoryCursor else null
        val version = ++rootVersion
        rootJob?.cancel()
        _uiState.update { it.copy(isLoading = !more && it.categories.isEmpty(),
            loadingMore = more || previous, rootRefreshing = !more && !previous, loadFailed = false, rootFailure = null) }
        rootJob = viewModelScope.launch {
            var localRetained = false
            if (reset && !more && !previous && repository is LibraryDetailsRepository) {
                val local = repository.localSnapshot()
                coroutineContext.ensureActive()
                if (version != rootVersion) return@launch
                if (local != null) {
                    val page = local.categoryPage(state.librarySearchQuery, state.libraryRecentSort)
                    rootPages.replace(page.items, null, scope)
                    localRetained = true
                    _uiState.update { it.copy(isLoading = false, categories = page.items,
                        previousCategories = false, nextCategoryCursor = null, categoryCount = page.categoryCount,
                        reelCount = page.reelCount, unfiledCount = page.unfiledCount,
                        unfiledRecentAt = page.unfiledRecentAt) }
                }
            }
            val result = span(rootPages, reset, more || previous, cursor, { repository.libraryCategories(state.librarySearchQuery,
                state.libraryRecentSort, it) }) { it.items to it.nextCursor }
            coroutineContext.ensureActive()
            if (version != rootVersion) return@launch
            when (result) {
                is DataResult.Success -> {
                    val (chunks, page) = result.value
                    rootPages.accept(chunks, more, previous, scope)
                    _uiState.update { it.copy(isLoading = false, loadingMore = false, rootRefreshing = false,
                        categories = rootPages.items, previousCategories = rootPages.hasPrevious,
                        nextCategoryCursor = rootPages.nextCursor, categoryCount = page.categoryCount,
                        reelCount = page.reelCount, unfiledCount = page.unfiledCount,
                        unfiledRecentAt = page.unfiledRecentAt) }
                    // A selected category deleted on another device must stop being an actionable
                    // selection. Existence decides that, not the current filtered/paged window.
                    if (!_uiState.value.mutating) pruneSelectedCategories(version)
                }
                is DataResult.Failure -> rootError(result.reason, discard = reset && !localRetained)
            }
        }
    }
    private fun rootError(reason: DataFailure, discard: Boolean = false) {
        if (discard) rootPages.replace(emptyList(), null)
        _uiState.update { it.copy(isLoading = false, loadingMore = false, rootRefreshing = false, loadFailed = true, rootFailure = reason,
            categories = if (discard) emptyList() else it.categories, previousCategories = !discard && it.previousCategories,
            nextCategoryCursor = if (discard) null else it.nextCategoryCursor) }
    }
    fun loadMoreCategories() { if (!_uiState.value.mutating) loadRoot(reset = false, more = true) }
    fun loadPreviousCategories() { if (!_uiState.value.mutating) loadRoot(reset = false, previous = true) }
    fun setLibrarySearchQuery(query: String) {
        val bounded = query.take(256)
        if (bounded == _uiState.value.librarySearchQuery) return
        // Reference keeps the root selection while the filter changes.
        _uiState.update { it.copy(librarySearchQuery = bounded) }
        loadRoot(reset = true); search(bounded)
    }
    fun toggleLibrarySort() {
        _uiState.update { it.copy(libraryRecentSort = !it.libraryRecentSort) }; loadRoot(reset = true)
    }
    private fun search(query: String) {
        searchJob?.cancel()
        val version = ++searchVersion
        _uiState.update { it.copy(autocompleteResults = emptyList(), searching = query.isNotBlank(), searchFailure = null) }
        if (query.isBlank()) return
        searchJob = viewModelScope.launch {
            delay(200)
            val result = safely { repository.searchLibrary(query) }
            val local = if (result is DataResult.Failure && repository is LibraryDetailsRepository) {
                repository.localSnapshot()?.search(query).orEmpty()
            } else emptyList()
            coroutineContext.ensureActive()
            if (version != searchVersion) return@launch
            _uiState.update { it.copy(searching = false,
                autocompleteResults = (result as? DataResult.Success)?.value ?: local,
                searchFailure = (result as? DataResult.Failure)?.reason) }
        }
    }

    fun openCategory(id: String) {
        if (id == _uiState.value.activeCategoryId) return
        moveJob?.cancel(); moveVersion++
        destinationJob?.cancel(); destinationVersion++
        val state = _uiState.value
        val category = if (id == UNFILED) LibraryCategory(id, "", state.unfiledCount, recentAt = state.unfiledRecentAt)
            else state.categories.find { it.id == id }
        // categorySearchQuery is VM-wide in the reference: the new category loads filtered by it.
        _uiState.update { it.copy(activeCategoryId = id, activeCategory = category,
            selectedReelIds = emptySet(), categoryReels = emptyList(),
            nextReelCursor = null, previousReels = false, moveLoading = false, destinationsLoading = false,
            renameCategoryTarget = null, deleteCategoryTarget = null, moveReelsTarget = null) }
        loadCategory(reset = true)
    }
    fun leaveCategory(expectedId: String? = null) {
        if (expectedId != null && _uiState.value.activeCategoryId != expectedId) return
        categoryJob?.cancel(); categoryVersion++
        moveJob?.cancel(); moveVersion++
        destinationJob?.cancel(); destinationVersion++
        _uiState.update { it.copy(activeCategoryId = null, activeCategory = null, categoryReels = emptyList(),
            categoryLoading = false, categoryLoadingMore = false, categoryRefreshing = false, selectedReelIds = emptySet(), moveLoading = false, destinationsLoading = false,
            renameCategoryTarget = null, deleteCategoryTarget = null, moveReelsTarget = null) }
    }
    private fun loadCategory(reset: Boolean, more: Boolean = false, previous: Boolean = false) {
        val state = _uiState.value
        val id = state.activeCategoryId ?: return
        val scope = listOf(id, state.categorySearchQuery, state.categorySortMode)
        if ((more || previous) && (state.categoryLoading || state.categoryLoadingMore || state.categoryRefreshing || reelPages.scope != scope)) return
        if (more && state.nextReelCursor == null || previous && !reelPages.hasPrevious) return
        @Suppress("NAME_SHADOWING") val reset = reset || !more && !previous && reelPages.scope != scope
        val cursor = if (previous) reelPages.previousCursor else if (more) state.nextReelCursor else null
        categoryJob?.cancel()
        val version = ++categoryVersion
        // Same [reset] contract as loadRoot; openCategory clears another category's cards before calling this.
        _uiState.update { it.copy(categoryLoading = !more && it.categoryReels.isEmpty(),
            categoryLoadingMore = more || previous, categoryRefreshing = !more && !previous, categoryFailure = null) }
        categoryJob = viewModelScope.launch {
            var localRetained = false
            if (reset && !more && !previous && repository is LibraryDetailsRepository) {
                val local = repository.localSnapshot()
                coroutineContext.ensureActive()
                if (version != categoryVersion) return@launch
                if (local != null) {
                    val page = local.reelPage(id, state.categorySearchQuery, state.categorySortMode == "newest")
                    val root = local.categoryPage("", true)
                    val category = if (id == UNFILED) LibraryCategory(id, "", page.totalCount, recentAt = root.unfiledRecentAt)
                        else root.items.find { it.id == id }?.copy(count = page.totalCount)
                    reelPages.replace(page.items, null, scope)
                    localRetained = true
                    _uiState.update { it.copy(categoryLoading = false, categoryReels = page.items,
                        previousReels = false, nextReelCursor = null, matchCount = page.matchCount,
                        activeCategory = category ?: it.activeCategory?.copy(count = page.totalCount)) }
                }
            }
            if (!more && !previous) {
                if (id == UNFILED) {
                    _uiState.update { it.copy(activeCategory = LibraryCategory(id, "", it.unfiledCount)) }
                } else {
                    when (val category = safely { repository.loadCategory(id) }) {
                        is DataResult.Success -> {
                            coroutineContext.ensureActive()
                            if (version != categoryVersion) return@launch
                            _uiState.update { it.copy(activeCategory = LibraryCategory(id, category.value.name,
                                it.activeCategory?.count ?: 0, category.value.createdAt, category.value.updatedAt)) }
                        }
                        is DataResult.Failure -> {
                            categoryError(category.reason, version, reset && !localRetained)
                            return@launch
                        }
                    }
                }
            }
            val result = span(reelPages, reset, more || previous, cursor, { repository.libraryReels(id, state.categorySearchQuery,
                state.categorySortMode == "newest", it) }) { it.items to it.nextCursor }
            coroutineContext.ensureActive()
            if (version != categoryVersion) return@launch
            when (result) {
                is DataResult.Success -> {
                    val (chunks, page) = result.value
                    reelPages.accept(chunks, more, previous, scope)
                    _uiState.update { it.copy(categoryLoading = false, categoryLoadingMore = false, categoryRefreshing = false,
                        categoryReels = reelPages.items, previousReels = reelPages.hasPrevious,
                        nextReelCursor = reelPages.nextCursor, matchCount = page.matchCount,
                        activeCategory = it.activeCategory?.copy(count = page.totalCount)) }
                    if (!_uiState.value.mutating) pruneSelectedReels(version)
                }
                is DataResult.Failure -> categoryError(result.reason, version, reset && !localRetained)
            }
        }
    }

    /**
     * Bounded existence check for the current category selection (DI-06). An unreadable entry keeps
     * the selection: only positive evidence of deletion removes it.
     */
    private suspend fun pruneSelectedCategories(version: Long) {
        val selected = _uiState.value.selectedCategoryIds.filter { it != UNFILED }
        if (selected.isEmpty()) return
        val gone = mutableSetOf<String>()
        for (id in selected) {
            coroutineContext.ensureActive()
            when (val read = safely { repository.loadCategory(id) }) {
                is DataResult.Failure -> if (read.reason == DataFailure.NOT_FOUND) gone += id else return
                is DataResult.Success -> Unit
            }
        }
        if (gone.isEmpty() || version != rootVersion) return
        _uiState.update { it.copy(
            selectedCategoryIds = it.selectedCategoryIds - gone,
            categories = it.categories.filterNot { category -> category.id in gone },
            deleteCategoryTarget = it.deleteCategoryTarget?.takeUnless { category -> category.id in gone }
        ) }
    }

    /** The same bounded existence check for a Reel selection inside the open category and move dialog. */
    private suspend fun pruneSelectedReels(version: Long) {
        val selected = (_uiState.value.selectedReelIds + _uiState.value.moveSelectedIds).toSet()
        if (selected.isEmpty()) return
        val gone = mutableSetOf<String>()
        for (id in selected) {
            coroutineContext.ensureActive()
            when (val read = safely { repository.loadMembership(id) }) {
                is DataResult.Failure -> if (read.reason == DataFailure.NOT_FOUND) gone += id else return
                is DataResult.Success -> Unit
            }
        }
        if (gone.isEmpty() || version != categoryVersion) return
        _uiState.update { it.copy(
            selectedReelIds = it.selectedReelIds - gone,
            categoryReels = it.categoryReels.filterNot { reel -> reel.id in gone },
            moveSelectedIds = it.moveSelectedIds - gone,
            moveReels = it.moveReels.filterNot { reel -> reel.id in gone }
        ) }
    }
    private fun categoryError(reason: DataFailure, version: Long, discard: Boolean = false) {
        if (version != categoryVersion) return
        if (reason == DataFailure.NOT_FOUND && !_uiState.value.mutating) {
            // The open category was deleted elsewhere: return to the library instead of leaving a
            // selection that can only produce NOT_FOUND for every later command.
            leaveCategory()
            _uiState.update { it.copy(categoryFailure = reason) }
            return
        }
        if (discard) reelPages.replace(emptyList(), null)
        _uiState.update { it.copy(categoryLoading = false, categoryLoadingMore = false, categoryRefreshing = false,
            categoryFailure = reason, categoryReels = if (discard) emptyList() else it.categoryReels,
            previousReels = !discard && it.previousReels, nextReelCursor = if (discard) null else it.nextReelCursor) }
    }
    fun reloadCategory() { if (!_uiState.value.mutating) loadCategory(reset = false) }
    fun loadMoreReels() { if (!_uiState.value.mutating) loadCategory(reset = false, more = true) }
    fun loadPreviousReels() { if (!_uiState.value.mutating) loadCategory(reset = false, previous = true) }
    fun setCategorySearchQuery(query: String) {
        val bounded = query.take(256)
        if (bounded == _uiState.value.categorySearchQuery) return
        _uiState.update { it.copy(categorySearchQuery = bounded) }; loadCategory(reset = true)
    }
    fun toggleCategorySort() {
        _uiState.update { it.copy(categorySortMode = if (it.categorySortMode == "newest") "oldest" else "newest") }
        loadCategory(reset = true)
    }

    fun toggleCategorySelection(id: String) {
        if (!_uiState.value.mutating) _uiState.update {
            it.copy(selectedCategoryIds = it.selectedCategoryIds.toggle(id))
        }
    }
    fun toggleReelSelection(id: String) {
        if (!_uiState.value.mutating) _uiState.update { it.copy(selectedReelIds = it.selectedReelIds.toggle(id)) }
    }
    fun clearCategorySelection() { if (!_uiState.value.mutating) _uiState.update { it.copy(selectedCategoryIds = emptySet()) } }
    fun clearReelSelection() { if (!_uiState.value.mutating) _uiState.update { it.copy(selectedReelIds = emptySet()) } }
    private fun Set<String>.toggle(id: String) = if (id in this) this - id else this + id

    fun openCreateCategoryDialog() { _uiState.update { it.copy(isCreateCategoryDialogOpen = true) } }
    fun closeCreateCategoryDialog() { if (!_uiState.value.mutating) _uiState.update { it.copy(isCreateCategoryDialogOpen = false) } }
    fun openRenameCategoryDialog(category: LibraryCategory) { _uiState.update { it.copy(renameCategoryTarget = category) } }
    fun closeRenameCategoryDialog() { if (!_uiState.value.mutating) _uiState.update { it.copy(renameCategoryTarget = null) } }
    fun openDeleteCategoryDialog(category: LibraryCategory) { _uiState.update { it.copy(deleteCategoryTarget = category) } }
    fun closeDeleteCategoryDialog() { if (!_uiState.value.mutating) _uiState.update { it.copy(deleteCategoryTarget = null) } }
    fun openMoveReelsDialog(category: LibraryCategory) {
        _uiState.update { it.copy(moveReelsTarget = category, moveSelectedIds = emptySet(), moveDestinationId = null,
            destinations = emptyList(), destinationCursor = null, previousDestinations = false,
            moveReels = emptyList(), moveCursor = null, previousMoveReels = false, moveLoading = false, destinationsLoading = false) }
        movePages.replace(emptyList(), null)
        loadDestinations()
        loadMoveReels()
    }
    fun toggleMoveSelection(id: String) {
        if (_uiState.value.mutating) return
        _uiState.update {
            // Deselect stays available for selections hidden by paging; select is admitted only for
            // an id the authoritative dialog window still renders, so a stale card callback cannot
            // resurrect a Reel deleted elsewhere.
            val present = id in it.moveSelectedIds || it.moveReels.any { reel -> reel.id == id }
            if (present) it.copy(moveSelectedIds = it.moveSelectedIds.toggle(id)) else it
        }
    }
    fun selectMoveDestination(id: String) {
        if (!_uiState.value.mutating) _uiState.update { it.copy(moveDestinationId = id) }
    }
    fun closeMoveReelsDialog() {
        if (_uiState.value.mutating) return
        destinationJob?.cancel(); destinationVersion++
        moveJob?.cancel(); moveVersion++
        _uiState.update { it.copy(moveReelsTarget = null, moveSelectedIds = emptySet(), moveDestinationId = null, destinationsLoading = false, moveLoading = false) }
    }
    fun loadMoveReels(more: Boolean = false, previous: Boolean = false) {
        val state = _uiState.value
        val id = state.moveReelsTarget?.id ?: return
        if (state.moveLoading || more && state.moveCursor == null || previous && !movePages.hasPrevious) return
        if ((more || previous) && movePages.scope != id) return
        val cursor = if (previous) movePages.previousCursor else if (more) state.moveCursor else null
        moveJob?.cancel(); val version = ++moveVersion
        _uiState.update { it.copy(moveLoading = true, moveFailure = null) }
        moveJob = viewModelScope.launch {
            // Reference lists the whole category oldest-first (created_at, id), ignoring the screen's search and sort.
            val result = span(movePages, movePages.scope != id, more || previous, cursor,
                { repository.libraryReels(id, "", newest = false, cursor = it) }) { it.items to it.nextCursor }
            coroutineContext.ensureActive()
            if (version != moveVersion) return@launch
            when (result) {
                is DataResult.Success -> {
                    movePages.accept(result.value.first, more, previous, id)
                    _uiState.update { it.copy(moveLoading = false, moveReels = movePages.items,
                        moveCursor = movePages.nextCursor, previousMoveReels = movePages.hasPrevious) }
                }
                is DataResult.Failure -> _uiState.update { it.copy(moveLoading = false, moveFailure = result.reason) }
            }
        }
    }

    fun loadDestinations(more: Boolean = false, previous: Boolean = false) {
        val state = _uiState.value
        if (state.destinationsLoading || more && state.destinationCursor == null || previous && !destinationPages.hasPrevious) return
        destinationJob?.cancel(); val version = ++destinationVersion
        val cursor = if (previous) destinationPages.previousCursor else if (more) state.destinationCursor else null
        _uiState.update { it.copy(destinationsLoading = true, destinationFailure = null) }
        destinationJob = viewModelScope.launch {
            val result = safely { repository.libraryCategories("", true, cursor) }
            coroutineContext.ensureActive()
            if (version != destinationVersion) return@launch
            when (result) {
                is DataResult.Success -> {
                    if (cursor != null && cursor == result.value.nextCursor) {
                        _uiState.update { it.copy(destinationsLoading = false, destinationFailure = DataFailure.MALFORMED_RESPONSE) }
                        return@launch
                    }
                    when {
                        previous -> destinationPages.prepend(cursor, result.value.items, result.value.nextCursor)
                        more -> destinationPages.append(cursor, result.value.items, result.value.nextCursor)
                        else -> destinationPages.replace(result.value.items, result.value.nextCursor)
                    }
                    _uiState.update { it.copy(destinationsLoading = false, destinations = destinationPages.items,
                        destinationCursor = destinationPages.nextCursor, previousDestinations = destinationPages.hasPrevious) }
                }
                is DataResult.Failure -> _uiState.update { it.copy(destinationsLoading = false, destinationFailure = result.reason) }
            }
        }
    }

    fun createCategory(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 32) return
        mutate {
            var cursor: String? = null
            do {
                when (val page = safely { repository.libraryCategories(trimmed, true, cursor) }) {
                    is DataResult.Success -> {
                        if (page.value.items.any { it.name.equals(trimmed, true) }) return@mutate
                        val next = page.value.nextCursor
                        if (next != null && next == cursor) { operationError(DataFailure.MALFORMED_RESPONSE); return@mutate }
                        cursor = next
                    }
                    is DataResult.Failure -> { operationError(page.reason); return@mutate }
                }
            } while (cursor != null)
            when (val result = safely { repository.createCategory(UUID.randomUUID().toString(), trimmed) }) {
                is DataResult.Success -> {
                    _uiState.update { it.copy(isCreateCategoryDialogOpen = false) }
                    notifyResource(R.string.notification_category_created)
                }
                is DataResult.Failure -> operationError(result.reason)
            }
        }
    }
    fun renameCategory(id: String, name: String, onRenamed: (String) -> Unit = {}) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 32) return
        mutate {
            if (id == UNFILED) {
                renameUnfiled(trimmed, onRenamed)
                return@mutate
            }
            when (val result = safely { repository.renameCategory(id, trimmed) }) {
                is DataResult.Success -> {
                    _uiState.update { state -> state.copy(renameCategoryTarget = null,
                        categories = state.categories.map { if (it.id == id) it.copy(name = result.value.name) else it },
                        activeCategory = state.activeCategory?.let { if (it.id == id) it.copy(name = result.value.name) else it }) }
                    notifyResource(R.string.notification_category_renamed)
                }
                is DataResult.Failure -> operationError(result.reason)
            }
        }
    }
    private suspend fun renameUnfiled(name: String, onRenamed: (String) -> Unit) {
        // Snapshot every page before moving: changing membership invalidates page boundaries.
        val ids = when (val result = loadAllReelIds(UNFILED)) {
            is DataResult.Success -> result.value
            is DataResult.Failure -> { operationError(result.reason); return }
        }
        val previousId = unfiledRenameId
        val destination = previousId ?: UUID.randomUUID().toString().also { unfiledRenameId = it }
        val existing = if (previousId != null) safely { repository.loadCategory(destination) } else null
        val category = when {
            existing is DataResult.Success -> if (existing.value.name == name) existing
                else safely { repository.renameCategory(destination, name) }
            existing is DataResult.Failure && existing.reason != DataFailure.NOT_FOUND -> existing
            else -> safely { repository.createCategory(destination, name) }
        }
        if (category is DataResult.Failure) { operationError(category.reason); return }
        if (ids.isNotEmpty()) {
            val result = batch("move_reels", ids, destination = destination)
            if (result.settled != ids) return
        }
        unfiledRenameId = null
        _uiState.update { it.copy(renameCategoryTarget = null) }
        notifyResource(R.string.notification_category_renamed)
        if (_uiState.value.activeCategoryId == UNFILED) onRenamed(destination)
    }

    fun deleteCategory(id: String, onDeleted: () -> Unit = {}) = deleteCategories(setOf(id), onDeleted)
    fun deleteCategories(ids: Set<String>, onDeleted: () -> Unit = {}, deleteContents: Boolean = false) {
        if (ids.isEmpty()) return
        // One repository command owns the whole policy when the backend can commit it atomically
        // (DI-04). The staged path below must never run irreversible content and identity stages in
        // separate transactions for a Firebase-backed library.
        val policy = repository as? CategoryDeletionRepository
        if (policy != null) { deleteCategoriesAtomically(policy, ids, onDeleted, deleteContents); return }
        mutate {
            if (deleteContents) {
                val reelIds = linkedSetOf<String>()
                for (categoryId in ids) {
                    when (val reels = loadAllReelIds(categoryId)) {
                        is DataResult.Success -> reelIds += reels.value
                        is DataResult.Failure -> { operationError(reels.reason); return@mutate }
                    }
                }
                if (reelIds.isNotEmpty()) {
                    val result = batch("delete_reels", reelIds)
                    if (result.succeeded.isNotEmpty()) notifyPlural(R.plurals.notification_reels_deleted, result.succeeded.size)
                    // Keep cards selected for retry if any Reel could not be deleted.
                    if (result.settled != reelIds) return@mutate
                }
            }
            var unfiledSettled = UNFILED !in ids || deleteContents
            if (UNFILED in ids && !deleteContents) {
                when (val reels = loadAllReelIds(UNFILED)) {
                    is DataResult.Success -> {
                        val result = if (reels.value.isEmpty()) null else batch("delete_reels", reels.value)
                        unfiledSettled = result == null || result.settled == reels.value
                        if (result?.succeeded?.isNotEmpty() == true) notifyPlural(R.plurals.notification_reels_deleted, result.succeeded.size)
                    }
                    is DataResult.Failure -> operationError(reels.reason)
                }
            }
            val categoryIds = ids - UNFILED
            val result = if (categoryIds.isEmpty()) null else batch("delete_categories", categoryIds)
            val settled = result?.settled.orEmpty() + if (UNFILED in ids && unfiledSettled) setOf(UNFILED) else emptySet()
            _uiState.update { it.copy(categories = it.categories.filterNot { c -> c.id in settled },
                selectedCategoryIds = it.selectedCategoryIds - settled - if (unfiledSettled) setOf(UNFILED) else emptySet(),
                deleteCategoryTarget = it.deleteCategoryTarget?.takeUnless { c -> c.id in settled }) }
            if (result?.succeeded?.isNotEmpty() == true) notifyPlural(R.plurals.notification_categories_deleted, result.succeeded.size)
            if (_uiState.value.activeCategoryId in settled) { leaveCategory(); onDeleted() }
        }
    }

    /**
     * The Firebase path: one durable command, one local transaction.
     *
     * Distinct from the legacy staged path in what it does **not** do — it never calls
     * `loadAllReelIds()`/`batch("delete_reels")` first, so a committed Reel stage can no longer leave
     * an empty ghost category behind when the category stage fails.
     */
    private fun deleteCategoriesAtomically(
        policy: CategoryDeletionRepository,
        ids: Set<String>,
        onDeleted: () -> Unit,
        deleteContents: Boolean
    ) = mutate {
        when (val result = safely { policy.deleteLibraryCategories(ids, deleteContents) }) {
            is DataResult.Success -> {
                val settled = result.value.succeeded
                if (result.value.failed.isNotEmpty()) operationError(result.value.failed.values.first())
                _uiState.update { state ->
                    state.copy(
                        categories = state.categories.filterNot { category -> category.id in settled },
                        selectedCategoryIds = state.selectedCategoryIds - settled,
                        deleteCategoryTarget = state.deleteCategoryTarget?.takeUnless { category -> category.id in settled },
                        categoryReels = if (state.activeCategoryId in settled) emptyList() else state.categoryReels,
                        selectedReelIds = if (state.activeCategoryId in settled) emptySet() else state.selectedReelIds
                    )
                }
                if (settled.isNotEmpty()) notifyPlural(R.plurals.notification_categories_deleted, settled.size)
                if (_uiState.value.activeCategoryId in settled) { leaveCategory(); onDeleted() }
            }
            is DataResult.Failure -> operationError(result.reason)
        }
    }

    private suspend fun loadAllReelIds(categoryId: String): DataResult<Set<String>> {
        val ids = linkedSetOf<String>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            when (val result = safely { repository.libraryReels(categoryId, "", true, cursor) }) {
                is DataResult.Success -> {
                    ids += result.value.items.map(ReelItem::id)
                    cursor = result.value.nextCursor
                    if (cursor != null && !cursors.add(cursor)) return DataResult.Failure(DataFailure.MALFORMED_RESPONSE)
                }
                is DataResult.Failure -> return result
            }
        } while (cursor != null)
        return DataResult.Success(ids)
    }
    fun deleteReels(categoryId: String, ids: Set<String>) {
        if (ids.isEmpty()) return
        mutate {
            val result = batch("delete_reels", ids)
            _uiState.update { it.copy(categoryReels = it.categoryReels.filterNot { r -> r.id in result.settled },
                selectedReelIds = it.selectedReelIds - result.settled) }
            if (result.succeeded.isNotEmpty()) notifyPlural(R.plurals.notification_reels_deleted, result.succeeded.size)
        }
    }
    fun moveReels(source: String, ids: Set<String>, destination: String) = move(source, ids, destination, false)
    private fun move(source: String, ids: Set<String>, destination: String, restoring: Boolean) {
        if (ids.isEmpty() || source == destination) return
        mutate {
            val result = batch("move_reels", ids, source.takeUnless { it == UNFILED }, destination.takeUnless { it == UNFILED })
            _uiState.update { it.copy(categoryReels = it.categoryReels.filterNot { r -> r.id in result.settled },
                selectedReelIds = it.selectedReelIds - result.settled,
                moveReelsTarget = if (result.failed.isEmpty()) null else it.moveReelsTarget,
                moveSelectedIds = it.moveSelectedIds - result.settled,
                moveReels = it.moveReels.filterNot { reel -> reel.id in result.settled }) }
            if (result.succeeded.isNotEmpty()) {
                if (restoring) {
                    notifyPlural(R.plurals.notification_reels_restored, result.succeeded.size)
                    return@mutate
                }
                val name: Any = if (destination == UNFILED) ReelioText.Resource(R.string.library_unfiled)
                    else (_uiState.value.destinations + _uiState.value.categories).find { it.id == destination }?.name.orEmpty()
                notifyPlural(R.plurals.notification_reels_moved, result.succeeded.size,
                    listOf(result.succeeded.size, name), ReelioNotificationAction(ReelioText.Resource(R.string.undo)) {
                        // The toast is consumed on tap, so an Undo pressed during another write waits for it instead.
                        val undo = { move(destination, result.succeeded, source, true) }
                        if (_uiState.value.mutating) queuedUndos.addLast(undo) else undo()
                    })
            }
        }
    }
    /** Same narrow operation supports assignment and removing membership; no Reel fields are rebuilt. */
    fun assignReel(id: String, destination: String?) {
        mutate {
            when (val result = safely { repository.setCategory(id, destination) }) {
                is DataResult.Success -> _uiState.update { it.copy(categoryReels = it.categoryReels.filterNot { r -> r.id == id }, selectedReelIds = it.selectedReelIds - id) }
                is DataResult.Failure -> operationError(result.reason)
            }
        }
    }
    /**
     * [gone]: IDs whose write outcome was unknown but whose follow-up read proves the requested state
     * already holds (a move reached its destination, a deletion is already gone). [cleared]: IDs that
     * must leave the selection without being reported as a success (an absent Reel is not a move).
     */
    private class Outcome(
        val succeeded: Set<String>,
        val failed: Map<String, DataFailure>,
        val gone: Set<String> = emptySet(),
        val cleared: Set<String> = emptySet()
    ) {
        val settled get() = succeeded + gone + cleared
    }
    private suspend fun batch(op: String, ids: Set<String>, source: String? = null, destination: String? = null): Outcome {
        val succeeded = mutableSetOf<String>(); val failed = mutableMapOf<String, DataFailure>()
        val uncertain = mutableSetOf<String>()
        for (chunk in ids.chunked(200)) {
            when (val result = safely { repository.libraryBatch(op, chunk.toSet(), source, destination) }) {
                is DataResult.Success -> {
                    succeeded += result.value.succeeded; failed += result.value.failed
                    // A reply lost after its write committed still lists the ID (and the rest of the chunk) as failed.
                    uncertain += result.value.failed.filterValues { !it.refusal }.keys
                }
                is DataResult.Failure -> {
                    // A lost, unreadable or interrupted reply may follow a commit; later chunks were never sent.
                    if (!result.reason.refusal) uncertain += chunk
                    (ids - succeeded - failed.keys).forEach { failed[it] = result.reason }; break
                }
            }
        }
        val readback = reconcile(op, uncertain, source, destination)
        val stillFailed = (failed - readback.settled - readback.cleared) +
            readback.conflicted.associateWith { DataFailure.CONFLICT }
        if (stillFailed.isNotEmpty()) {
            operationError(stillFailed.values.first())
        }
        return Outcome(succeeded + readback.settled, stillFailed, gone = emptySet(), cleared = readback.cleared)
    }
    /** Failures that prove the write was refused before it could commit; any other outcome is unknown. */
    private val DataFailure.refusal get() = this == DataFailure.NOT_FOUND || this == DataFailure.CONFLICT ||
        this == DataFailure.VALIDATION || this == DataFailure.UNAUTHORIZED || this == DataFailure.CONFIGURATION
    private class Readback(val settled: Set<String>, val cleared: Set<String>, val conflicted: Set<String>)

    /**
     * Reads back only the uncertain IDs; one still in place, or unreadable (e.g. storage still failing),
     * stays selected.
     *
     * Movement is reconciled against the **requested destination**, not "anything different from the
     * source" (C8): a third category means an external edit won, which is a conflict, not a successful
     * move to B — and an absent Reel clears a stale selection without claiming the move happened.
     */
    private suspend fun reconcile(op: String, ids: Set<String>, source: String?, destination: String?): Readback {
        val settled = mutableSetOf<String>(); val cleared = mutableSetOf<String>(); val conflicted = mutableSetOf<String>()
        for (id in ids) {
            val read: DataResult<Any?> = if (op == "delete_categories") safely { repository.loadCategory(id) }
                else safely { repository.loadMembership(id) }
            when {
                read is DataResult.Failure && read.reason == DataFailure.NOT_FOUND -> {
                    // A deletion that is already gone holds the requested state (idempotent success);
                    // an absent Reel only clears the stale selection.
                    if (op == "move_reels") cleared += id else settled += id
                }
                read is DataResult.Failure -> break
                op == "move_reels" -> when ((read as DataResult.Success).value) {
                    destination -> settled += id
                    source -> Unit // still owed; stays selected for the user to see
                    else -> conflicted += id
                }
                else -> Unit // deletion still present: stays selected
            }
        }
        return Readback(settled, cleared, conflicted)
    }
    private fun mutate(action: suspend () -> Unit) {
        if (_uiState.value.mutating) return
        val generation = repositoryGeneration
        rootJob?.cancel(); rootVersion++
        categoryJob?.cancel(); categoryVersion++
        searchJob?.cancel(); searchVersion++
        moveJob?.cancel(); moveVersion++
        _uiState.update { it.copy(mutating = true, operationFailure = null, isLoading = false,
            loadingMore = false, rootRefreshing = false, categoryLoading = false, categoryLoadingMore = false, categoryRefreshing = false, searching = false, moveLoading = false) }
        viewModelScope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            finally {
                if (generation == repositoryGeneration) _uiState.update { it.copy(mutating = false) }
                // A queued Undo starts its own mutation, which refreshes when it settles.
                if (generation == repositoryGeneration && coroutineContext[kotlinx.coroutines.Job]?.isActive == true) queuedUndos.removeFirstOrNull()?.invoke()
                if (generation == repositoryGeneration && coroutineContext[kotlinx.coroutines.Job]?.isActive == true && !_uiState.value.mutating) {
                    loadRoot(reset = false)
                    if (_uiState.value.activeCategoryId != null) loadCategory(reset = false)
                    search(_uiState.value.librarySearchQuery)
                    if (_uiState.value.moveReelsTarget != null) loadMoveReels()
                }
            }
        }
    }
    private fun operationError(reason: DataFailure) {
        _uiState.update { it.copy(operationFailure = reason) }
        notifyResource(libraryFailureMessage(reason), ReelioNotificationType.Error)
    }
    fun requestReelDetails(id: String) {
        if (runCatching { UUID.fromString(id) }.isSuccess) {
            loadReelDetails(id)
        }
    }

    fun loadReelDetails(id: String) = loadReelDetails(id, refresh = false)

    private fun loadReelDetails(id: String, refresh: Boolean) {
        if (!refresh && _reelDetails.value.reelId == id && (_reelDetails.value.reel != null || _reelDetails.value.isLoading)) return
        val version = ++detailsVersion
        detailsJob?.cancel()
        if (!refresh) {
            playbackJob?.cancel()
            playbackVersion++
        }
        _reelDetails.update {
            if (it.reelId == id) {
                if (refresh) it.copy(failure = null)
                else it.copy(isLoading = true, failure = null, resolvedVideoUrl = null, videoResolveFailure = null)
            } else {
                ReelDetailsState(reelId = id, isLoading = true)
            }
        }
        detailsJob = viewModelScope.launch {
            if (repository is LibraryDetailsRepository) {
                val local = repository.localSnapshot()?.reel(id)
                coroutineContext.ensureActive()
                if (version != detailsVersion || _reelDetails.value.reelId != id) return@launch
                if (local != null) {
                    _reelDetails.update { it.copy(isLoading = false, reel = local, failure = null) }
                }
            }
            val result = safely {
                if (repository is LibraryDetailsRepository) repository.loadReel(id)
                else DataResult.Failure(DataFailure.NOT_FOUND)
            }
            coroutineContext.ensureActive()
            if (version != detailsVersion || _reelDetails.value.reelId != id) return@launch
            when (result) {
                is DataResult.Success -> {
                    _reelDetails.update {
                        if (version == detailsVersion && it.reelId == id) {
                            it.copy(isLoading = false, reel = result.value, failure = null)
                        } else {
                            it
                        }
                    }
                }
                is DataResult.Failure -> {
                    _reelDetails.update {
                        if (version == detailsVersion && it.reelId == id) {
                            it.copy(isLoading = false, failure = result.reason,
                                reel = if (result.reason == DataFailure.NOT_FOUND) null else it.reel)
                        } else {
                            it
                        }
                    }
                }
            }
        }
    }

    /**
     * Create (noteId == null) or edit a Note. The shown Notes change only after the backend confirms,
     * so a network failure never looks like a saved or empty collection; the editor keeps the text.
     */
    fun saveNote(reelId: String, noteId: String?, text: String, onDone: (Boolean) -> Unit = {}) =
        mutateNotes(reelId, onDone) { repo -> repo.saveNote(reelId, noteId ?: UUID.randomUUID().toString(), text.trim()) }

    fun deleteNote(reelId: String, noteId: String, onDone: (Boolean) -> Unit = {}) =
        mutateNotes(reelId, onDone) { repo -> repo.deleteNote(reelId, noteId) }

    fun clearNoteFailure() = _reelDetails.update { it.copy(noteFailure = null) }

    /** [rawUrl] is user text such as the clipboard; the repository validates it. */
    fun addRelatedLink(reelId: String, rawUrl: String, onResult: (LinkEditResult) -> Unit = {}) =
        editRelatedLinks(reelId, onResult) { repo -> repo.addRelatedLink(reelId, rawUrl) }

    fun deleteRelatedLink(reelId: String, linkId: String, onResult: (LinkEditResult) -> Unit = {}) =
        editRelatedLinks(reelId, onResult) { repo -> repo.deleteRelatedLink(reelId, linkId) }

    private fun editRelatedLinks(
        reelId: String,
        onResult: (LinkEditResult) -> Unit,
        call: suspend (RelatedLinksRepository) -> LinkEditResult
    ) {
        val repo = repository as? RelatedLinksRepository
            ?: return onResult(LinkEditResult.Failed(DataFailure.CONFIGURATION))
        val current = _reelDetails.value
        if (current.reelId != reelId || current.reel == null) return onResult(LinkEditResult.Failed(DataFailure.NOT_FOUND))
        if (current.isSavingLink) return onResult(LinkEditResult.Failed(DataFailure.CONFLICT))
        val generation = repositoryGeneration
        _reelDetails.update { it.copy(isSavingLink = true) }
        viewModelScope.launch {
            val result = try {
                call(repo).also { coroutineContext.ensureActive() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { LinkEditResult.Failed(DataFailure.PERSISTENCE) }
            if (generation != repositoryGeneration) return@launch
            _reelDetails.update { state ->
                if (state.reelId != reelId) state else state.copy(
                    isSavingLink = false,
                    reel = if (result is LinkEditResult.Done) state.reel?.copy(links = result.links, linksErrorCode = null) else state.reel
                )
            }
            onResult(result)
        }
    }

    private fun mutateNotes(reelId: String, onDone: (Boolean) -> Unit,
                            call: suspend (LibraryDetailsRepository) -> DataResult<List<ReelNote>>) {
        val repo = repository as? LibraryDetailsRepository ?: return onDone(false)
        if (_reelDetails.value.reelId != reelId || _reelDetails.value.isSavingNote) return onDone(false)
        val generation = repositoryGeneration
        _reelDetails.update { it.copy(isSavingNote = true, noteFailure = null) }
        viewModelScope.launch {
            val result = safely { call(repo) }
            coroutineContext.ensureActive()
            if (generation != repositoryGeneration) return@launch
            _reelDetails.update { state ->
                if (state.reelId != reelId) state else when (result) {
                    is DataResult.Success -> state.copy(isSavingNote = false,
                        reel = state.reel?.copy(notes = result.value))
                    is DataResult.Failure -> state.copy(isSavingNote = false, noteFailure = result.reason)
                }
            }
            onDone(result is DataResult.Success)
        }
    }

    fun resolveVideoPlayback(id: String) {
        if (_reelDetails.value.reelId != null && _reelDetails.value.reelId != id) {
            return
        }
        val version = ++playbackVersion
        playbackJob?.cancel()
        _reelDetails.update {
            it.copy(
                reelId = it.reelId ?: id,
                isResolvingVideo = true,
                videoResolveFailure = null
            )
        }
        playbackJob = viewModelScope.launch {
            val result = safely { repository.resolveMedia(id, MediaKind.VIDEO) }
            coroutineContext.ensureActive()
            if (version != playbackVersion || _reelDetails.value.reelId != id) return@launch
            when (result) {
                is DataResult.Success -> {
                    _reelDetails.update {
                        if (version == playbackVersion && it.reelId == id) {
                            it.copy(isResolvingVideo = false, resolvedVideoUrl = result.value.url, videoResolveFailure = null)
                        } else {
                            it
                        }
                    }
                }
                is DataResult.Failure -> {
                    _reelDetails.update {
                        if (version == playbackVersion && it.reelId == id) {
                            it.copy(isResolvingVideo = false, videoResolveFailure = result.reason)
                        } else {
                            it
                        }
                    }
                }
            }
        }
    }

    fun consumeResolvedVideoPlayback(expectedUrl: String? = null) {
        _reelDetails.update { current ->
            if (expectedUrl == null || current.resolvedVideoUrl == expectedUrl) {
                current.copy(resolvedVideoUrl = null)
            } else {
                current
            }
        }
    }

    fun clearPlaybackState(expectedReelId: String? = null) {
        if (expectedReelId != null && _reelDetails.value.reelId != null && _reelDetails.value.reelId != expectedReelId) {
            return
        }
        playbackJob?.cancel()
        playbackVersion++
        _reelDetails.update {
            if (expectedReelId == null || it.reelId == null || it.reelId == expectedReelId) {
                it.copy(
                    isResolvingVideo = false,
                    resolvedVideoUrl = null,
                    videoResolveFailure = null
                )
            } else {
                it
            }
        }
    }

    fun clearReelDetails() {
        detailsJob?.cancel()
        playbackJob?.cancel()
        detailsVersion++
        playbackVersion++
        _reelDetails.update { ReelDetailsState() }
    }
    suspend fun resolveThumbnail(id: String): DataResult<ResolvedMedia> = safely { repository.resolveMedia(id, MediaKind.THUMBNAIL) }

    /** [paging]: the one chunk at [cursor]. Otherwise page 1 on [reset], else the window's retained span; a span
     *  that came back empty past page 1 (its records all went) restarts at page 1. The second value is the last reply. */
    private suspend fun <T, P> span(window: LibraryPageWindow<T>, reset: Boolean, paging: Boolean, cursor: String?,
                                    fetch: suspend (String?) -> DataResult<P>, parts: (P) -> Pair<List<T>, String?>
    ): DataResult<Pair<List<LibraryPageWindow.Chunk<T>>, P>> {
        if (paging) return chunks(cursor, 1, fetch, parts)
        if (reset || window.retainedFrom == null) return chunks(null, if (reset) 1 else window.retainedCount, fetch, parts)
        val retained = chunks(window.retainedFrom, window.retainedCount, fetch, parts)
        if (retained is DataResult.Success && retained.value.first.all { it.items.isEmpty() }) return chunks(null, 1, fetch, parts)
        return retained
    }
    private suspend fun <T, P> chunks(from: String?, count: Int, fetch: suspend (String?) -> DataResult<P>,
                                      parts: (P) -> Pair<List<T>, String?>): DataResult<Pair<List<LibraryPageWindow.Chunk<T>>, P>> {
        val chunks = mutableListOf<LibraryPageWindow.Chunk<T>>()
        var cursor = from
        var last: P
        do {
            when (val result = safely { fetch(cursor) }) {
                is DataResult.Success -> {
                    val (items, next) = parts(result.value)
                    if (cursor != null && next == cursor) return DataResult.Failure(DataFailure.MALFORMED_RESPONSE)
                    chunks += LibraryPageWindow.Chunk(cursor, next, items); last = result.value; cursor = next
                }
                is DataResult.Failure -> return result
            }
        } while (cursor != null && chunks.size < count)
        return DataResult.Success(chunks to last)
    }
    private fun <T> LibraryPageWindow<T>.accept(chunks: List<LibraryPageWindow.Chunk<T>>, more: Boolean, previous: Boolean, scope: Any) {
        val chunk = chunks.first()
        when {
            previous -> prepend(chunk.cursor, chunk.items, chunk.next)
            more -> append(chunk.cursor, chunk.items, chunk.next)
            else -> refresh(chunks, scope)
        }
    }
    private suspend fun <T> safely(action: suspend () -> DataResult<T>): DataResult<T> = try {
        action().also { coroutineContext.ensureActive() }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, true) }

    private fun notifyResource(id: Int, type: ReelioNotificationType = ReelioNotificationType.Success) {
        events.trySend(ReelioNotificationEvent(ReelioText.Resource(id), type))
    }
    private fun notifyPlural(id: Int, count: Int, args: List<Any> = listOf(count), action: ReelioNotificationAction? = null) {
        val generation = repositoryGeneration
        val fencedAction = action?.let { original ->
            original.copy(onAction = { if (generation == repositoryGeneration) original.onAction() })
        }
        events.trySend(ReelioNotificationEvent(ReelioText.Plural(id, count, args), ReelioNotificationType.Success, fencedAction))
    }
}

fun libraryFailureMessage(reason: DataFailure?): Int = when (reason) {
    DataFailure.NOT_FOUND -> R.string.library_error_not_found
    DataFailure.CONFLICT -> R.string.library_error_conflict
    DataFailure.VALIDATION -> R.string.library_error_validation
    DataFailure.MALFORMED_RESPONSE -> R.string.library_error_response
    DataFailure.MEDIA_UNAVAILABLE -> R.string.library_error_media
    else -> R.string.notification_library_write_failed
}

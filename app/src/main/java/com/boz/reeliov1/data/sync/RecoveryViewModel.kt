package com.boz.reeliov1.data.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.boz.reeliov1.data.local.RecoveryActionStates
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * T12 recovery presentation state.
 *
 * Room is the replay authority: the visible action identity is persisted by the service before the
 * UI ever learns its result, and a recreated ViewModel re-reads the durable row instead of trusting
 * SavedState. Every account/session change is answered by the capability returning
 * unavailable/refused, which clears prior-owner content rather than leaving it on screen.
 */
data class RecoveryUiState(
    val available: Boolean = false,
    val loading: Boolean = true,
    val items: List<RecoveryListItem> = emptyList(),
    val nextCursor: RecoveryCursor? = null,
    val total: Int = 0,
    val selectedReview: RecoveryReview? = null,
    val selectedAliasPolicy: RecoveryAliasPolicy = RecoveryAliasPolicy.REQUIRE_AVAILABLE,
    val actionId: String? = null,
    /** SAVED_PENDING_SYNC, SYNCED, or a stable block/reason code. */
    val actionStatus: String? = null,
    val busy: Boolean = false,
    val messageCode: String? = null
)

class RecoveryViewModel(
    private val capability: RecoveryCapability = RecoveryProvider.capability()
) : ViewModel() {
    private val _state = MutableStateFlow(RecoveryUiState(available = capability.available))
    val state: StateFlow<RecoveryUiState> = _state.asStateFlow()

    init { refresh() }

    fun refresh() = viewModelScope.launch {
        val current = capability
        if (!current.available) {
            _state.value = RecoveryUiState(available = false, loading = false)
            return@launch
        }
        _state.value = _state.value.copy(loading = true, messageCode = null)
        try {
            val page = current.list(null)
            _state.value = _state.value.copy(
                available = true, loading = false, items = page.items,
                nextCursor = page.nextCursor, total = page.total
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            // A missing/fenced session is not a crash: show the capability state, keep no content.
            _state.value = RecoveryUiState(available = false, loading = false, messageCode = codeOf(failure))
        }
    }

    fun open(reelId: String) = viewModelScope.launch {
        val current = capability
        if (!current.available) return@launch
        try {
            val review = current.reviewForCopy(reelId)
            val action = current.actionForReview(review.reviewId)
            _state.value = _state.value.copy(
                selectedReview = review,
                actionId = action?.actionId,
                actionStatus = action?.state,
                selectedAliasPolicy = RecoveryAliasPolicy.REQUIRE_AVAILABLE,
                messageCode = null
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            _state.value = _state.value.copy(messageCode = codeOf(failure))
        }
    }

    fun useSeparateCopyPolicy() {
        _state.value = _state.value.copy(
            selectedAliasPolicy = RecoveryAliasPolicy.SEPARATE_COPY_KEEP_ALIASES
        )
    }

    /**
     * One durable action per reviewed recovery. Reusing the persisted action id is what makes a
     * second tap (or a recreated screen) converge instead of creating a second copy.
     */
    fun saveAsNew() = viewModelScope.launch {
        val review = _state.value.selectedReview ?: return@launch
        val current = capability
        if (!current.available || _state.value.busy) return@launch
        val actionId = _state.value.actionId ?: UUID.randomUUID().toString()
        _state.value = _state.value.copy(actionId = actionId, busy = true, messageCode = null)
        try {
            val result = current.saveAsNew(
                review.reviewId, review.digest, actionId, _state.value.selectedAliasPolicy
            )
            val status = when (result) {
                is RecoveryResult.Saved ->
                    if (result.awaitingSync) STATUS_SAVED_PENDING_SYNC else STATUS_SYNCED
                is RecoveryResult.Blocked -> result.code
                is RecoveryResult.NeedsReview -> result.code
                is RecoveryResult.Retried -> STATUS_RETRIED
            }
            _state.value = _state.value.copy(busy = false, actionStatus = status)
            refreshAction(actionId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            _state.value = _state.value.copy(busy = false, actionStatus = codeOf(failure))
        }
    }

    /** Called after a sync pass or on screen recreation; ACKED is the only Synced state. */
    fun refreshAction(actionId: String? = _state.value.actionId) = viewModelScope.launch {
        val id = actionId ?: return@launch
        val action = try {
            capability.action(id)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            return@launch
        } ?: return@launch
        _state.value = _state.value.copy(
            actionStatus = if (action.state == RecoveryActionStates.ACKED) STATUS_SYNCED else _state.value.actionStatus ?: action.state
        )
    }

    fun clearSelection() {
        _state.value = _state.value.copy(selectedReview = null, actionStatus = null, messageCode = null)
    }

    private fun codeOf(failure: Exception): String =
        (failure as? RecoveryRefused)?.code ?: failure.message?.takeIf { it.matches(STABLE_CODE) } ?: "RECOVERY_UNAVAILABLE"

    private companion object {
        const val STATUS_SAVED_PENDING_SYNC = "SAVED_PENDING_SYNC"
        const val STATUS_SYNCED = "SYNCED"
        const val STATUS_RETRIED = "RETRIED"
        val STABLE_CODE = Regex("[A-Z0-9_]{1,64}")
    }
}

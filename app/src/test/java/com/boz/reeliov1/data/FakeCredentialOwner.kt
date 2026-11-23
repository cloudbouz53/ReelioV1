package com.boz.reeliov1.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** Hand-written mutable owner. [uid] changes are visible to both the synchronous read and the flow. */
class FakeCredentialOwner(initial: String? = null, private val emitChanges: Boolean = true) : CredentialOwner {
    private val state = MutableStateFlow(initial)
    /** Runs before each [currentUid] read, so a test can flip the owner at an exact point. */
    var onRead: (() -> Unit)? = null
    var uid: String?
        get() = state.value
        set(value) { state.value = value }
    override fun currentUid(): String? { onRead?.invoke(); return state.value }
    override val uidChanges: Flow<String?> get() = if (emitChanges) state else kotlinx.coroutines.flow.emptyFlow()
}

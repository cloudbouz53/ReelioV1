package com.boz.reeliov1.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** Hand-written mutable owner for instrumented tests; no Firebase account is created or contacted. */
class FakeCredentialOwner(initial: String? = "test-uid") : CredentialOwner {
    private val state = MutableStateFlow(initial)
    var uid: String?
        get() = state.value
        set(value) { state.value = value }
    override fun currentUid(): String? = state.value
    override val uidChanges: Flow<String?> get() = state
}

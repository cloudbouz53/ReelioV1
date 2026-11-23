package com.boz.reeliov1.data

import androidx.activity.ComponentActivity
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.enableSavedStateHandles
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner

/** Both ViewModels AND SavedStateHandles belong to this server session, never the activity. */
class BackendSessionOwner(private val activity: ComponentActivity) :
    ViewModelStoreOwner, SavedStateRegistryOwner, HasDefaultViewModelProviderFactory {
    override val viewModelStore = ViewModelStore()
    private val registry = SavedStateRegistryController.create(this)
    private val sessionLifecycle = LifecycleRegistry(this)
    override val lifecycle get() = sessionLifecycle
    override val savedStateRegistry get() = registry.savedStateRegistry
    override val defaultViewModelProviderFactory get() = activity.defaultViewModelProviderFactory
    override val defaultViewModelCreationExtras get() = MutableCreationExtras(activity.defaultViewModelCreationExtras).apply {
        this[SAVED_STATE_REGISTRY_OWNER_KEY] = this@BackendSessionOwner
        this[VIEW_MODEL_STORE_OWNER_KEY] = this@BackendSessionOwner
    }
    init {
        registry.performAttach()
        enableSavedStateHandles()
        registry.performRestore(null)
        sessionLifecycle.currentState = Lifecycle.State.CREATED
    }
    fun close() {
        sessionLifecycle.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
    }
}

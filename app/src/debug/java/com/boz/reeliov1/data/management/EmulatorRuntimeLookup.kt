package com.boz.reeliov1.data.management

import com.boz.reeliov1.data.sync.SyncRuntime

import com.boz.reeliov1.data.sync.EmulatorSyncRuntime

/** Debug variant: the Firebase emulator runtime is an explicit test fallback. */
internal object EmulatorRuntimeLookup {
    fun current(): SyncRuntime? = EmulatorSyncRuntime.current()
    /** Instrumentation only: names the project for a fake runtime that has no Firebase configuration. */
    @Volatile var testProject: String? = null
    fun projectOf(runtime: SyncRuntime): String? = (runtime as? EmulatorSyncRuntime)?.endpoints?.project ?: testProject
}

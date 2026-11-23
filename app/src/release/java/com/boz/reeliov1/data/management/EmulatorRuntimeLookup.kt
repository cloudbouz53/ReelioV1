package com.boz.reeliov1.data.management

import com.boz.reeliov1.data.sync.SyncRuntime

/** Release variant: there is no emulator runtime. */
internal object EmulatorRuntimeLookup {
    fun current(): SyncRuntime? = null
    fun projectOf(runtime: SyncRuntime): String? = null
}

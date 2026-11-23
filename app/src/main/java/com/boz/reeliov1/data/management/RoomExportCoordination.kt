package com.boz.reeliov1.data.management

import android.app.Application
import com.boz.reeliov1.data.local.RoomFeatureGates
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import com.boz.reeliov1.data.sync.SyncRuntime

/** Builds the Room export controller from the active runtime. Missing sessions fail closed. */
internal object RoomExportCoordination {
    /** Instrumentation observation only; never consulted for authorization or publication. */
    @Volatile var pickerResultObserver: ((android.net.Uri?) -> Unit)? = null
    @Volatile var preparedJobObserver: ((String) -> Unit)? = null

    fun create(application: Application): PrivateExportController? = select(
        enabled = RoomFeatureGates.EXPORT_ENABLED,
        runtime = activeRuntime(),
    ) { runtime, session -> LiveRoomExportCoordinator.create(application, runtime, session) }

    /** Pure selection rule: a controller exists only for an enabled export with an admitted session. */
    internal fun select(
        enabled: Boolean,
        runtime: SyncRuntime?,
        build: (SyncRuntime, com.boz.reeliov1.data.sync.AccountSession) -> PrivateExportController,
    ): PrivateExportController? {
        if (!enabled) return null
        val admitted = runtime ?: return null
        val session = admitted.session.value ?: return null
        return build(admitted, session)
    }

    /** An admitted production session wins; the emulator remains the explicit test fallback. */
    internal fun activeRuntime(): SyncRuntime? {
        val production = AndroidCloudStartup.runtime()
        val emulator = EmulatorRuntimeLookup.current()
        return listOfNotNull<SyncRuntime>(production, emulator).firstOrNull { it.session.value != null }
    }
}

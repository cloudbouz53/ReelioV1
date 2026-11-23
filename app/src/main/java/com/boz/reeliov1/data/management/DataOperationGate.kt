package com.boz.reeliov1.data.management

import java.util.concurrent.atomic.AtomicBoolean

/** True while the Home screen is running or persisting a processing job. */
object ProcessingActivity {
    @Volatile var active: Boolean = false
}

/**
 * Process-wide single-flight lock for export, import and clear. BUSY is reported only when another
 * such operation, or a processing job, is really running.
 */
class DataOperationGate(private val processingActive: () -> Boolean = { ProcessingActivity.active }) {
    private val held = AtomicBoolean(false)
    val isHeld: Boolean get() = held.get()

    /** Acquires without suspending; the caller must call [release] exactly once on success. */
    fun acquire() {
        if (processingActive() || !held.compareAndSet(false, true)) throw DataManagementException(DataIssue.BUSY)
    }

    fun release() = held.set(false)

    inline fun <T> run(block: () -> T): T {
        acquire()
        try { return block() } finally { release() }
    }

    suspend fun <T> runSuspending(block: suspend () -> T): T {
        acquire()
        try { return block() } finally { release() }
    }

    companion object { val shared = DataOperationGate() }
}

/** Per-operation availability. Defaults come from the build gates; tests supply their own. */
data class ManagementGates(val export: Boolean, val import: Boolean, val reset: Boolean) {
    companion object {
        fun fromBuild() = ManagementGates(
            export = com.boz.reeliov1.data.local.RoomFeatureGates.EXPORT_ENABLED,
            import = com.boz.reeliov1.data.local.RoomFeatureGates.IMPORT_ENABLED,
            reset = com.boz.reeliov1.data.local.RoomFeatureGates.RESET_ENABLED,
        )
    }
}

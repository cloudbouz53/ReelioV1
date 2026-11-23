package com.boz.reeliov1.data.sync

/**
 * Release routing: recovery is unavailable.
 *
 * The release build must not initialize Firebase, open a Room database from here, or expose
 * recovery content. Returning the shared unavailable capability (no imports of
 * debug classes, no SDK calls) is the whole implementation.
 */
internal object RecoveryModeRouting {
    fun capability(): RecoveryCapability = RecoveryCapability.unavailable
}

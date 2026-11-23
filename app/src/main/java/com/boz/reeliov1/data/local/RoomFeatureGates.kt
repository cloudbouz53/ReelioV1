package com.boz.reeliov1.data.local

import com.boz.reeliov1.BuildConfig

/**
 * Permanent kill switches for the data-management capabilities. Each follows its BuildConfig field;
 * there is no runtime or UI toggle.
 */
object RoomFeatureGates {
    const val EXPORT_ENABLED: Boolean = BuildConfig.ROOM_EXPORT_ENABLED
    const val IMPORT_ENABLED: Boolean = BuildConfig.ROOM_IMPORT_ENABLED
    const val RESET_ENABLED: Boolean = BuildConfig.ROOM_RESET_ENABLED
}

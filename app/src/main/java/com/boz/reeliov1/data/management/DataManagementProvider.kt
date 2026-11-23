package com.boz.reeliov1.data.management

import android.app.Application

/** Data management is Room-only: one repository and one private-export coordinator per screen. */
internal object DataManagementProvider {
    fun create(application: Application): DataManagementViewModel = DataManagementViewModel(
        repository = DataManagementModeRouting.create(application),
        privateExport = RoomExportCoordination.create(application),
    )
}

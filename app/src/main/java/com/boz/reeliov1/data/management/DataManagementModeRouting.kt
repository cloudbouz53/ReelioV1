package com.boz.reeliov1.data.management

import android.app.Application
import com.boz.reeliov1.data.local.LibraryRepositoryProvider
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import kotlinx.coroutines.CancellationException

/** Lookup only: data management cannot sign in or configure Firebase. */
internal object DataManagementModeRouting {
    fun create(application: Application): DataManagementRepository {
        return RoomDataManagementRepository(clear = { clearLibrary(application) }, restore = { RoomBackupRestore.run(application, it) }) {
            val runtime = RoomExportCoordination.activeRuntime() ?: AndroidCloudStartup.runtime()
                ?: throw DataManagementException(DataIssue.AUTH)
            val session = runtime.session.value ?: throw DataManagementException(DataIssue.AUTH)
            try {
                runtime.access(session) { Unit }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw DataManagementException(DataIssue.AUTH)
            }
        }
    }

    private suspend fun clearLibrary(application: Application): DataSummary {
        val router = LibraryRepositoryProvider.create(application) as? com.boz.reeliov1.data.local.FirebaseLibraryRouter
            ?: throw DataManagementException(DataIssue.AUTH)
        return when (val result = router.clearLibrary()) {
            is com.boz.reeliov1.data.library.DataResult.Success -> clearSummary(result.value)
            is com.boz.reeliov1.data.library.DataResult.Failure -> throw DataManagementException(
                when (result.reason) {
                    com.boz.reeliov1.data.library.DataFailure.UNAUTHORIZED -> DataIssue.AUTH
                    com.boz.reeliov1.data.library.DataFailure.PERSISTENCE -> DataIssue.FILE
                    else -> DataIssue.UNKNOWN
                })
        }
    }

    /** "partial" with the number still left means the user can clear again; nothing is reported as done that is not. */
    internal fun clearSummary(outcome: com.boz.reeliov1.data.local.FirebaseLibraryRouter.ClearOutcome) = DataSummary(
        status = if (outcome.remaining == 0) "complete" else "partial",
        deletedReels = outcome.deletedReels, failed = outcome.remaining)
}

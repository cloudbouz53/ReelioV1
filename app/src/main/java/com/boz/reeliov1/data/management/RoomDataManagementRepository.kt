package com.boz.reeliov1.data.management

import java.io.File

/**
 * Room data-management repository. Every operation first proves the admitted owner (`authorize`),
 * then refuses with UNAVAILABLE (never BUSY) when its gate is off or no implementation is wired.
 * Export is not here: ROOM export goes through [PrivateExportController] and its guarded publisher.
 * [clear] and [restore] are the only places the library is read or written.
 */
internal class RoomDataManagementRepository(
    private val gates: ManagementGates = ManagementGates.fromBuild(),
    private val clear: suspend () -> DataSummary = { throw DataManagementException(DataIssue.UNAVAILABLE) },
    private val restore: suspend (File) -> DataSummary = { throw DataManagementException(DataIssue.UNAVAILABLE) },
    private val authorize: suspend () -> Unit
) : DataManagementRepository {
    override suspend fun validateAccess() = authorize()

    private suspend fun require(enabled: Boolean) {
        validateAccess()
        if (!enabled) throw DataManagementException(DataIssue.UNAVAILABLE)
    }

    override suspend fun validatePublication() = require(gates.export)

    override suspend fun export(destination: File) {
        require(gates.export)
        throw DataManagementException(DataIssue.UNAVAILABLE) // ROOM export publishes through PrivateExportController
    }

    override suspend fun importBackup(source: File): DataSummary {
        require(gates.import)
        return restore(source)
    }

    override suspend fun reset(): DataSummary {
        require(gates.reset)
        return clear()
    }
}

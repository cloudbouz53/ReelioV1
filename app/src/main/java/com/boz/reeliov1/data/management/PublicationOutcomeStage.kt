package com.boz.reeliov1.data.management

/**
 * Maps a publisher outcome to what the user is told. A readback failure whose partial file was
 * removed is a plain failure; if cleanup did not succeed the output is uncertain and must say so.
 */
internal fun PublicationOutcome.toUiStage(): PrivateExportUiStage = when (this) {
    is PublicationOutcome.Success -> PrivateExportUiStage.VERIFIED_COMPLETION
    is PublicationOutcome.Cancelled -> PrivateExportUiStage.CANCELLED
    is PublicationOutcome.AuthorizationRevoked -> PrivateExportUiStage.AUTHORIZATION_REVOKED
    is PublicationOutcome.ProviderFailure ->
        if (cleanupAttempted && !cleanupSucceeded) PrivateExportUiStage.OUTPUT_UNCERTAIN
        else PrivateExportUiStage.PROVIDER_FAILED
    is PublicationOutcome.ReadbackFailed ->
        if (cleanupSucceeded) PrivateExportUiStage.PROVIDER_FAILED else PrivateExportUiStage.OUTPUT_UNCERTAIN
}

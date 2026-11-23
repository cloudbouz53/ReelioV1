package com.boz.reeliov1.data.staging

/**
 * Pure target-binding contract (I2).
 *
 * A `Binding` is the five non-secret facts that must be *equal* between what this build is configured
 * to talk to (the generated BuildConfig) and what the owner approved for the isolated staging run.
 * [validate] returns a stable refusal code on the first mismatch and `null` on equality. It proves
 * identity, never authorization — the authorization record, grant hash and time window live in
 * [ApprovedRun], and no deployment or network action is implied by this file.
 *
 * Deliberately free of Android and I/O so the equality rule is unit-testable on the JVM, and so the
 * production source set never carries a literal staging endpoint.
 */
object CloudTargetBinding {

    data class Binding(
        val projectId: String,
        val projectNumber: String,
        val firebaseAppId: String,
        val workerOrigin: String,
        val packageName: String,
    )

    /** `null` means the actual runtime binding equals the approved one; otherwise the first mismatch. */
    fun validate(actual: Binding, approved: Binding): String? = when {
        actual.projectId != approved.projectId -> "PROJECT_ID_MISMATCH"
        actual.projectNumber != approved.projectNumber -> "PROJECT_NUMBER_MISMATCH"
        actual.firebaseAppId != approved.firebaseAppId -> "APP_ID_MISMATCH"
        actual.workerOrigin != approved.workerOrigin -> "WORKER_ORIGIN_MISMATCH"
        actual.packageName != approved.packageName -> "PACKAGE_MISMATCH"
        approved.projectId == StagingTargetPolicy.PRODUCTION_PROJECT_ID -> "PRODUCTION_PROJECT"
        else -> null
    }
}
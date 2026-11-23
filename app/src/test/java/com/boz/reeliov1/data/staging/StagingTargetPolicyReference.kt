package com.boz.reeliov1.data.staging

/**
 * Differential reference (prepare-public-release, owner decision A). This is a verbatim snapshot of
 * the ORIGINAL pinned [StagingTargetPolicy.validate] decision chain, before the trusted-identity
 * externalization, with the three hardcoded existing/shared identifiers parameterized as a
 * [StagingDenyList]. It exists only so the differential test can prove the externalized policy makes
 * identical decisions for every corpus input when the deny-list holds the same values the constants
 * used to hold. It is test-only: no production code calls it, and it never hardcodes a real identifier.
 *
 * The original had no fail-closed guard (the constants were always present); equivalence is therefore
 * claimed for a PROVISIONED deny-list. The unprovisioned fail-closed behavior is a safe narrowing
 * tested separately, not part of this reference.
 */
object StagingTargetPolicyReference {

    private val stagingProject = Regex("^reelio-staging(-[a-z0-9-]{1,40})?$")
    private val stagingBucket = Regex("^reelio-staging-[a-z0-9-]{1,55}$")
    private val projectNumber = Regex("^[0-9]{6,20}$")
    private val appId = Regex("^1:[0-9]{6,20}:android:[0-9a-f]{8,64}$")
    private val runId = Regex("^[A-Za-z0-9_-]{8,64}$")
    private val host = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$")
    private val audience = Regex("^[A-Za-z0-9_.:-]{3,128}$")
    private val device = Regex("^[A-Za-z0-9.:_-]{3,64}$")

    private val FORBIDDEN_HOST_SUFFIXES = listOf("googleapis.com", "firebaseio.com", "cloudflarestorage.com")

    private val DESTRUCTIVE_TEARDOWN = setOf(
        "delete-account", "purge", "bucket-delete", "project-delete", "clear-data", "reset", "r2-delete"
    )

    fun validate(
        target: StagingTargetPolicy.Target,
        artifact: StagingTargetPolicy.Artifact,
        denyList: StagingDenyList
    ): String? = when {
        !runId.matches(target.runId) -> "RUN_ID_INVALID"
        target.projectId == StagingTargetPolicy.PRODUCTION_PROJECT_ID -> "PRODUCTION_PROJECT"
        target.projectId.startsWith("demo-") -> "EMULATOR_PROJECT"
        !stagingProject.matches(target.projectId) -> "PROJECT_NOT_STAGING"
        target.projectNumber == denyList.existingProjectNumber -> "EXISTING_PROJECT_NUMBER"
        target.firebaseAppId == denyList.existingFirebaseAppId -> "EXISTING_APP_ID"
        target.workerHost.endsWith(denyList.existingAccountWorkerSuffix) -> "EXISTING_ACCOUNT_HOST"
        !projectNumber.matches(target.projectNumber) -> "PROJECT_NUMBER_INVALID"
        !appId.matches(target.firebaseAppId) -> "FIREBASE_APP_ID_INVALID"
        !target.firebaseAppId.contains(":${target.projectNumber}:") -> "FIREBASE_APP_PROJECT_MISMATCH"
        target.packageName != StagingTargetPolicy.APPROVED_PACKAGE -> "PACKAGE_NOT_ISOLATED"
        target.packageName != artifact.applicationId -> "PACKAGE_ARTIFACT_MISMATCH"
        !artifact.debuggable -> "ARTIFACT_NOT_DEBUG"
        !artifact.stagingIsolated -> "STAGING_ISOLATION_OFF"
        artifact.exportEnabled || artifact.importEnabled || artifact.resetEnabled -> "DESTRUCTIVE_FEATURE_ON"
        artifact.firebaseProjectId != target.projectId -> "ARTIFACT_PROJECT_MISMATCH"
        artifact.firebaseApplicationId != target.firebaseAppId -> "ARTIFACT_FIREBASE_APP_ID_MISMATCH"
        isLocalOrPrivateHost(target.workerHost) -> "EMULATOR_WORKER_HOST"
        !host.matches(target.workerHost) -> "WORKER_HOST_INVALID"
        FORBIDDEN_HOST_SUFFIXES.any { target.workerHost.endsWith(it) } -> "FORBIDDEN_WORKER_HOST"
        !audience.matches(target.workerAudience) -> "WORKER_AUDIENCE_INVALID"
        target.workerAudience != target.projectId -> "WORKER_AUDIENCE_MISMATCH"
        target.bucket == StagingTargetPolicy.PRODUCTION_BUCKET -> "PRODUCTION_BUCKET"
        !stagingBucket.matches(target.bucket) -> "BUCKET_INVALID"
        !device.matches(target.deviceA) || !device.matches(target.deviceB) -> "DEVICE_INVALID"
        target.deviceA == target.deviceB -> "ONE_DEVICE_ALIASING"
        !device.matches(target.deviceAHardware) || !device.matches(target.deviceBHardware) ->
            "DEVICE_HARDWARE_INVALID"
        target.deviceAHardware == target.deviceBHardware -> "ONE_DEVICE_HARDWARE_ALIASING"
        target.teardown.lowercase() in DESTRUCTIVE_TEARDOWN -> "DESTRUCTIVE_TEARDOWN"
        target.teardown != StagingTargetPolicy.RETAIN_ONLY -> "TEARDOWN_NOT_RETAIN"
        !workerUrlMatches(target, artifact) -> "WORKER_URL_MISMATCH"
        else -> null
    }

    private fun isLocalOrPrivateHost(value: String): Boolean {
        val hostName = value.lowercase()
        if (hostName == "localhost" || hostName.endsWith(".localhost")) return true
        val labels = hostName.split('.')
        if (labels.size != 4) return false
        val octets = IntArray(4)
        for (index in 0..3) {
            val label = labels[index]
            if (label.isEmpty() || label.length > 3 || !label.all(Char::isDigit)) return false
            val number = label.toIntOrNull() ?: return false
            if (number !in 0..255) return false
            octets[index] = number
        }
        val a = octets[0]
        val b = octets[1]
        return a == 0 || a == 10 || a == 127 ||
            (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }

    private fun workerUrlMatches(target: StagingTargetPolicy.Target, artifact: StagingTargetPolicy.Artifact): Boolean {
        val url = artifact.workerUrl
        if (!url.startsWith("https://")) return false
        if (url.contains('?') || url.contains('#') || url.contains('@')) return false
        val hostPart = url.removePrefix("https://").substringBefore('/').substringBefore(':')
        return hostPart.equals(target.workerHost, ignoreCase = true)
    }
}

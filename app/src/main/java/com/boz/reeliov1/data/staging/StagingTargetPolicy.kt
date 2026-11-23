package com.boz.reeliov1.data.staging

import kotlinx.serialization.json.*

/**
 * The trusted staging deny-list identities (owner decision A, prepare-public-release). Injected at
 * build time from the gitignored `identity/trusted-identity.json` through BuildConfig, so no
 * account-tied identifier ships in public source. These name the existing/shared environment a new
 * isolated run must never reuse. Blank when unprovisioned, which makes [StagingTargetPolicy.validate]
 * fail closed (refuse every real-cloud target) rather than widening acceptance.
 */
data class StagingDenyList(
    val existingProjectNumber: String,
    val existingFirebaseAppId: String,
    val existingAccountWorkerSuffix: String
) {
    val provisioned: Boolean
        get() = existingProjectNumber.isNotBlank() &&
            existingFirebaseAppId.isNotBlank() &&
            existingAccountWorkerSuffix.isNotBlank()

    companion object {
        val UNPROVISIONED = StagingDenyList("", "", "")
    }
}

/**
 * Fail-closed target policy for the Phase I live staging harness (T5).
 *
 * This object is deliberately pure: it has no Android dependency, no production caller and performs no
 * I/O. The instrumentation harness feeds it the explicit target manifest and the artifact's own build
 * flags; every mismatch is a refusal, never a default. It exists so the "reject production/default/
 * empty target, one-device aliasing and unsafe cleanup" rules can be unit-tested locally without a
 * cloud project or an emulator.
 *
 * It validates *identity and intent*. It does not grant authorization: the runner script additionally
 * requires a recorded authorization file, and no deployment is performed by this code.
 */
object StagingTargetPolicy {

    /** The production project id, if it ever exists, is never a staging target. */
    const val PRODUCTION_PROJECT_ID = "reelio"

    /** The only package allowed to talk to live staging. */
    const val APPROVED_PACKAGE = "com.boz.reeliov1.validation"

    /** Production object storage is never a staging bucket. */
    const val PRODUCTION_BUCKET = "reelio-media"

    /** Default and only accepted teardown: retain everything and let an operator decide later. */
    const val RETAIN_ONLY = "retain"

    // Allow-list, not a deny-list: a staging target must be named as one. This is what stops a
// production project such as `reelio-prod` from passing merely because it shares a prefix.
    private val stagingProject = Regex("^reelio-staging(-[a-z0-9-]{1,40})?$")
    private val stagingBucket = Regex("^reelio-staging-[a-z0-9-]{1,55}$")
    private val projectNumber = Regex("^[0-9]{6,20}$")
    private val appId = Regex("^1:[0-9]{6,20}:android:[0-9a-f]{8,64}$")
    private val runId = Regex("^[A-Za-z0-9_-]{8,64}$")
    private val host = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$")
    private val audience = Regex("^[A-Za-z0-9_.:-]{3,128}$")
    private val bucket = Regex("^[a-z0-9][a-z0-9-]{1,62}$")
    private val device = Regex("^[A-Za-z0-9.:_-]{3,64}$")

    private val FORBIDDEN_HOST_SUFFIXES = listOf("googleapis.com", "firebaseio.com", "cloudflarestorage.com")

    // The existing/shared environment identifiers (project number, app id, Cloudflare account suffix)
    // are no longer hardcoded here: they arrive as the injected [StagingDenyList] (owner decision A),
    // provisioned from the gitignored trusted-identity file at build time. The project id
    // `reelio-staging` and bucket `reelio-staging-media` are still rejected upstream by the build gate;
    // the deny-list keeps the on-device isolation guarantee from being single-point. An unprovisioned
    // deny-list refuses every target (fail closed), so removing the literals never widens acceptance.

    /** Teardown intents that destroy data. The harness refuses all of them. */
    private val DESTRUCTIVE_TEARDOWN = setOf(
        "delete-account", "purge", "bucket-delete", "project-delete", "clear-data", "reset", "r2-delete"
    )

    private val KEYS = setOf(
        "schemaVersion", "runId", "projectId", "projectNumber", "firebaseAppId", "packageName",
        "workerHost", "workerAudience", "bucket", "deviceA", "deviceB",
        "deviceAHardware", "deviceBHardware", "teardown"
    )

    /** The reviewable facts about the artifact that will run the scenarios. */
    data class Artifact(
        val applicationId: String,
        val debuggable: Boolean,
        val stagingIsolated: Boolean,
        val productionActivation: Boolean,
        val exportEnabled: Boolean,
        val importEnabled: Boolean,
        val resetEnabled: Boolean,
        val firebaseProjectId: String,
        val firebaseApplicationId: String,
        val workerUrl: String
    )

    data class Target(
        val runId: String,
        val projectId: String,
        val projectNumber: String,
        val firebaseAppId: String,
        val packageName: String,
        val workerHost: String,
        val workerAudience: String,
        val bucket: String,
        val deviceA: String,
        val deviceB: String,
        val deviceAHardware: String,
        val deviceBHardware: String,
        val teardown: String
    )

    /** `null` means the target is acceptable; otherwise the first violated rule, by stable code. */
    fun validate(target: Target, artifact: Artifact, denyList: StagingDenyList): String? = when {
        // Owner decision A: without a provisioned trusted deny-list, refuse every real-cloud target.
        // This guard is first so a blank suffix can never reach `endsWith("")` (which would match all).
        !denyList.provisioned -> "TRUSTED_IDENTITY_UNAVAILABLE"
        !runId.matches(target.runId) -> "RUN_ID_INVALID"
        target.projectId == PRODUCTION_PROJECT_ID -> "PRODUCTION_PROJECT"
        target.projectId.startsWith("demo-") -> "EMULATOR_PROJECT"
        !stagingProject.matches(target.projectId) -> "PROJECT_NOT_STAGING"
        target.projectNumber == denyList.existingProjectNumber -> "EXISTING_PROJECT_NUMBER"
        target.firebaseAppId == denyList.existingFirebaseAppId -> "EXISTING_APP_ID"
        target.workerHost.endsWith(denyList.existingAccountWorkerSuffix) -> "EXISTING_ACCOUNT_HOST"
        !projectNumber.matches(target.projectNumber) -> "PROJECT_NUMBER_INVALID"
        !appId.matches(target.firebaseAppId) -> "FIREBASE_APP_ID_INVALID"
        !target.firebaseAppId.contains(":${target.projectNumber}:") -> "FIREBASE_APP_PROJECT_MISMATCH"
        target.packageName != APPROVED_PACKAGE -> "PACKAGE_NOT_ISOLATED"
        target.packageName != artifact.applicationId -> "PACKAGE_ARTIFACT_MISMATCH"
        !artifact.debuggable -> "ARTIFACT_NOT_DEBUG"
        !artifact.stagingIsolated -> "STAGING_ISOLATION_OFF"
        // `productionActivation` is no longer a refusal: production Room is the normal path, and an
        // isolated run remains isolated by its `.validation` package, staging Firebase tuple and
        // run lease — not by a global activation constant.
        artifact.exportEnabled || artifact.importEnabled || artifact.resetEnabled -> "DESTRUCTIVE_FEATURE_ON"
        artifact.firebaseProjectId != target.projectId -> "ARTIFACT_PROJECT_MISMATCH"
        artifact.firebaseApplicationId != target.firebaseAppId -> "ARTIFACT_FIREBASE_APP_ID_MISMATCH"
        isLocalOrPrivateHost(target.workerHost) -> "EMULATOR_WORKER_HOST"
        !host.matches(target.workerHost) -> "WORKER_HOST_INVALID"
        FORBIDDEN_HOST_SUFFIXES.any { target.workerHost.endsWith(it) } -> "FORBIDDEN_WORKER_HOST"
        !audience.matches(target.workerAudience) -> "WORKER_AUDIENCE_INVALID"
        // I2: the Worker audience must equal the project id exactly, not merely match a shape. This is
        // the binding the Worker verifies on every ID token; a shape-only check would let a
        // same-account/different-project Worker accept tokens for the wrong audience.
        target.workerAudience != target.projectId -> "WORKER_AUDIENCE_MISMATCH"
        target.bucket == PRODUCTION_BUCKET -> "PRODUCTION_BUCKET"
        !stagingBucket.matches(target.bucket) -> "BUCKET_INVALID"
        !device.matches(target.deviceA) || !device.matches(target.deviceB) -> "DEVICE_INVALID"
        target.deviceA == target.deviceB -> "ONE_DEVICE_ALIASING"
        !device.matches(target.deviceAHardware) || !device.matches(target.deviceBHardware) ->
            "DEVICE_HARDWARE_INVALID"
        target.deviceAHardware == target.deviceBHardware -> "ONE_DEVICE_HARDWARE_ALIASING"
        target.teardown.lowercase() in DESTRUCTIVE_TEARDOWN -> "DESTRUCTIVE_TEARDOWN"
        target.teardown != RETAIN_ONLY -> "TEARDOWN_NOT_RETAIN"
        !workerUrlMatches(target, artifact) -> "WORKER_URL_MISMATCH"
        else -> null
    }

    /**
 * Loopback, unspecified and RFC1918/link-local addresses are never staging targets. An exact-match
 * set is not enough: `127.0.0.2`, `192.168.1.50` and `172.16.0.9` are all loopback/private and would
 * otherwise pass the hostname shape check, sending the user's ID token to a non-staging host.
 */
internal fun isLocalOrPrivateHost(value: String): Boolean {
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

private fun workerUrlMatches(target: Target, artifact: Artifact): Boolean {
        val url = artifact.workerUrl
        if (!url.startsWith("https://")) return false
        if (url.contains('?') || url.contains('#') || url.contains('@')) return false
        val hostPart = url.removePrefix("https://").substringBefore('/').substringBefore(':')
        return hostPart.equals(target.workerHost, ignoreCase = true)
    }

    /**
     * Strict manifest parser. Unknown, duplicate or missing keys are refused; there is no default.
     * A value of the wrong type is refused rather than coerced.
     */
    fun parse(json: String): Result<Target> = runCatching {
        val element = Json.parseToJsonElement(json)
        require(element is JsonObject) { "TARGET_MANIFEST_NOT_AN_OBJECT" }
        require(element.keys == KEYS) { "TARGET_MANIFEST_SHAPE" }
        fun text(key: String): String {
            val primitive = element.getValue(key).jsonPrimitive
            require(primitive.isString) { "TARGET_MANIFEST_TYPE:$key" }
            return primitive.content
        }
        val schema = element.getValue("schemaVersion").jsonPrimitive
        require(!schema.isString && schema.intOrNull == 1) { "TARGET_MANIFEST_SCHEMA" }
        Target(
            runId = text("runId"),
            projectId = text("projectId"),
            projectNumber = text("projectNumber"),
            firebaseAppId = text("firebaseAppId"),
            packageName = text("packageName"),
            workerHost = text("workerHost"),
            workerAudience = text("workerAudience"),
            bucket = text("bucket"),
            deviceA = text("deviceA"),
            deviceB = text("deviceB"),
            deviceAHardware = text("deviceAHardware"),
            deviceBHardware = text("deviceBHardware"),
            teardown = text("teardown")
        )
    }
}
package com.boz.reeliov1.data.staging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T5 fail-closed target policy. These are the local tests that reject a production/default/empty
 * target, one-device aliasing and unsafe cleanup *before* any cloud access is requested. They run on
 * the JVM, so the harness cannot be "verified" only by having been written.
 */
class StagingTargetPolicyTest {

    // Synthetic deny-list identities for the JVM tests. The real existing/shared identifiers live only
    // in the gitignored trusted-identity file and are exercised by the private differential run. These
    // values deliberately collide with no other fixture in this class.
    private val denyList = StagingDenyList(
        existingProjectNumber = "888888888888",
        existingFirebaseAppId = "1:888888888888:android:abcdefabcdefabcd",
        existingAccountWorkerSuffix = "existing.example.workers.dev"
    )

    private fun check(target: StagingTargetPolicy.Target, artifact: StagingTargetPolicy.Artifact): String? =
        StagingTargetPolicy.validate(target, artifact, denyList)

    @Test
    fun anUnprovisionedDenyListRefusesEveryTarget() {
        // Owner decision A: without a provisioned trusted deny-list, even an otherwise-approved target
        // is refused (fail closed). A partially-blank deny-list is also unprovisioned.
        assertEquals("TRUSTED_IDENTITY_UNAVAILABLE", StagingTargetPolicy.validate(target(), artifact(), StagingDenyList.UNPROVISIONED))
        assertEquals("TRUSTED_IDENTITY_UNAVAILABLE", StagingTargetPolicy.validate(target(), artifact(), StagingDenyList("", "1:888888888888:android:abcdefabcdefabcd", "existing.example.workers.dev")))
    }

    private fun target(
        runId: String = "run-2026-11-14-a",
        projectId: String = "reelio-staging",
        projectNumber: String = "123456789012",
        firebaseAppId: String = "1:123456789012:android:0123456789abcdef",
        packageName: String = StagingTargetPolicy.APPROVED_PACKAGE,
        workerHost: String = "reelio-staging.example.workers.dev",
        workerAudience: String = "reelio-staging",
        bucket: String = "reelio-staging-media",
        deviceA: String = "emulator-5554",
        deviceB: String = "emulator-5556",
        deviceAHardware: String = "HARDWARE-A",
        deviceBHardware: String = "HARDWARE-B",
        teardown: String = StagingTargetPolicy.RETAIN_ONLY
    ) = StagingTargetPolicy.Target(
        runId, projectId, projectNumber, firebaseAppId, packageName,
        workerHost, workerAudience, bucket, deviceA, deviceB,
        deviceAHardware, deviceBHardware, teardown
    )

    private fun artifact(
        applicationId: String = StagingTargetPolicy.APPROVED_PACKAGE,
        debuggable: Boolean = true,
        stagingIsolated: Boolean = true,
        productionActivation: Boolean = false,
        exportEnabled: Boolean = false,
        importEnabled: Boolean = false,
        resetEnabled: Boolean = false,
        firebaseProjectId: String = "reelio-staging",
        firebaseApplicationId: String = "1:123456789012:android:0123456789abcdef",
        workerUrl: String = "https://reelio-staging.example.workers.dev/v1"
    ) = StagingTargetPolicy.Artifact(
        applicationId, debuggable, stagingIsolated, productionActivation,
        exportEnabled, importEnabled, resetEnabled, firebaseProjectId, firebaseApplicationId,
        workerUrl
    )

    private fun manifest(
        over: Map<String, String> = emptyMap(),
        drop: String? = null
    ): String {
        val values = linkedMapOf<String, String>(
            "schemaVersion" to "1",
            "runId" to "run-2026-11-14-a",
            "projectId" to "reelio-staging",
            "projectNumber" to "123456789012",
            "firebaseAppId" to "1:123456789012:android:0123456789abcdef",
            "packageName" to StagingTargetPolicy.APPROVED_PACKAGE,
            "workerHost" to "reelio-staging.example.workers.dev",
            "workerAudience" to "reelio-staging",
            "bucket" to "reelio-staging-media",
            "deviceA" to "emulator-5554",
            "deviceB" to "emulator-5556",
            "deviceAHardware" to "HARDWARE-A",
            "deviceBHardware" to "HARDWARE-B",
            "teardown" to StagingTargetPolicy.RETAIN_ONLY
        )
        values.putAll(over)
        if (drop != null) values.remove(drop)
        return values.entries.joinToString(prefix = "{", postfix = "}") { (key, value) ->
            // schemaVersion is the one numeric field; everything else is a string.
            if (key == "schemaVersion") "\"$key\":$value" else "\"$key\":\"$value\""
        }
    }

    @Test
    fun anExplicitApprovedStagingTargetIsAccepted() {
        assertNull(check(target(), artifact()))
    }

    @Test
    fun productionAndEmulatorAndDefaultTargetsAreRefused() {
        assertEquals("PRODUCTION_PROJECT", check(target(projectId = "reelio"), artifact(firebaseProjectId = "reelio")))
        assertEquals("EMULATOR_PROJECT", check(target(projectId = "demo-reelio"), artifact(firebaseProjectId = "demo-reelio")))
        assertEquals("PROJECT_NOT_STAGING", check(target(projectId = "someone-else"), artifact(firebaseProjectId = "someone-else")))
        // A production-looking id is refused by the allow-list, not by a literal deny-list match.
        assertEquals("PROJECT_NOT_STAGING", check(target(projectId = "reelio-prod"), artifact(firebaseProjectId = "reelio-prod")))
        assertEquals("PROJECT_NOT_STAGING", check(target(projectId = "reelio-production"), artifact(firebaseProjectId = "reelio-production")))
        assertEquals("RUN_ID_INVALID", check(target(runId = ""), artifact()))
        assertEquals("PROJECT_NUMBER_INVALID", check(target(projectNumber = ""), artifact()))
        assertEquals("FIREBASE_APP_PROJECT_MISMATCH", check(target(projectNumber = "999999999999"), artifact()))
    }

    @Test
    fun aSameProjectDifferentAndroidAppArtifactIsRefused() {
        // The artifact's Firebase application id must equal the authorized manifest exactly. Two
        // Android apps can live in one project; matching only the project number would let the wrong
        // app id run live staging scenarios.
        val otherAppInSameProject = "1:123456789012:android:fedcba9876543210"
        assertEquals(
            "ARTIFACT_FIREBASE_APP_ID_MISMATCH",
            check(target(), artifact(firebaseApplicationId = otherAppInSameProject))
        )
        // Blank and malformed artifact app ids are refused for the same reason: there is no default.
        assertEquals(
            "ARTIFACT_FIREBASE_APP_ID_MISMATCH",
            check(target(), artifact(firebaseApplicationId = ""))
        )
        assertEquals(
            "ARTIFACT_FIREBASE_APP_ID_MISMATCH",
            check(target(), artifact(firebaseApplicationId = "not-an-app-id"))
        )
        // The exact authorized app id still passes.
        assertNull(check(target(), artifact()))
    }

    @Test
    fun theArtifactMustBeIsolatedRoomDebugWithEveryDestructiveFeatureOff() {
        assertEquals("PACKAGE_NOT_ISOLATED", check(target(packageName = "com.boz.reeliov1"), artifact(applicationId = "com.boz.reeliov1")))
        assertEquals("PACKAGE_ARTIFACT_MISMATCH", check(target(), artifact(applicationId = "com.boz.reeliov1")))
        assertEquals("ARTIFACT_NOT_DEBUG", check(target(), artifact(debuggable = false)))
        assertEquals("STAGING_ISOLATION_OFF", check(target(), artifact(stagingIsolated = false)))
        // Production activation is the normal path; isolation is the validation package + staging
        // tuple + run lease, so this flag alone is not a refusal.
        assertEquals(null, check(target(), artifact(productionActivation = true)))
        assertEquals("DESTRUCTIVE_FEATURE_ON", check(target(), artifact(exportEnabled = true)))
        assertEquals("DESTRUCTIVE_FEATURE_ON", check(target(), artifact(importEnabled = true)))
        assertEquals("DESTRUCTIVE_FEATURE_ON", check(target(), artifact(resetEnabled = true)))
        assertEquals("ARTIFACT_PROJECT_MISMATCH", check(target(), artifact(firebaseProjectId = "reelio-other")))
    }

    @Test
    fun emulatorAndForbiddenWorkerTargetsAreRefused() {
        assertEquals("EMULATOR_WORKER_HOST", check(target(workerHost = "localhost"), artifact(workerUrl = "https://localhost/v1")))
        assertEquals("EMULATOR_WORKER_HOST", check(target(workerHost = "10.0.2.2"), artifact(workerUrl = "https://10.0.2.2/v1")))
        // Loopback aliases, RFC1918, link-local and `.localhost` are refused, not just exact matches.
        for (local in listOf("127.0.0.2", "127.1.1.1", "10.0.0.5", "192.168.1.50", "172.16.0.9", "169.254.1.1", "0.0.0.0", "wifi.localhost")) {
            assertEquals(
                "expected $local to be refused",
                "EMULATOR_WORKER_HOST",
                check(target(workerHost = local), artifact(workerUrl = "https://$local/v1"))
            )
        }
        assertEquals("FORBIDDEN_WORKER_HOST", check(target(workerHost = "storage.googleapis.com"), artifact(workerUrl = "https://storage.googleapis.com/v1")))
        assertEquals("WORKER_URL_MISMATCH", check(target(), artifact(workerUrl = "https://other.example.workers.dev/v1")))
        assertEquals("WORKER_URL_MISMATCH", check(target(), artifact(workerUrl = "http://reelio-staging.example.workers.dev/v1")))
        assertEquals("PRODUCTION_BUCKET", check(target(bucket = StagingTargetPolicy.PRODUCTION_BUCKET), artifact()))
        assertEquals("BUCKET_INVALID", check(target(bucket = "reelio-media-prod"), artifact()))
        assertEquals("WORKER_AUDIENCE_INVALID", check(target(workerAudience = ""), artifact()))
    }

    @Test
    fun theWorkerAudienceMustEqualTheProjectId() {
        // I2: the audience is the Firebase project id the Worker verifies on every ID token. A
        // same-shape/different-project audience must be refused, not merely shape-checked.
        assertEquals("WORKER_AUDIENCE_MISMATCH", check(target(workerAudience = "someone-else"), artifact()))
        assertEquals("WORKER_AUDIENCE_MISMATCH", check(target(projectId = "reelio-staging-pi-01", workerAudience = "reelio-staging"), artifact(firebaseProjectId = "reelio-staging-pi-01")))
        // Equal audience + project still passes.
        assertNull(check(target(), artifact()))
    }

    @Test
    fun theExistingSharedEnvironmentIsRefused() {
        // I1/I3 defense-in-depth: the injected deny-list (synthetic identities here) names the
        // existing/shared environment; a target reusing any of those identities is refused even though
        // it names "staging". The real identifiers live only in the gitignored trusted-identity file.
        assertEquals("EXISTING_PROJECT_NUMBER", check(target(projectNumber = denyList.existingProjectNumber), artifact()))
        assertEquals("EXISTING_APP_ID", check(target(firebaseAppId = denyList.existingFirebaseAppId), artifact()))
        val existingHost = "reelio-r2-staging." + denyList.existingAccountWorkerSuffix
        assertEquals("EXISTING_ACCOUNT_HOST", check(target(workerHost = existingHost), artifact(workerUrl = "https://$existingHost/v1")))
    }

    @Test
    fun hardwareSerialsMustBePresentAndDistinct() {
        // The on-device gate compares the executing device's ro.serialno to these manifest values, so
        // an empty or aliased hardware serial would make that binding meaningless.
        assertEquals("DEVICE_HARDWARE_INVALID", check(target(deviceAHardware = ""), artifact()))
        assertEquals("DEVICE_HARDWARE_INVALID", check(target(deviceBHardware = ""), artifact()))
        assertEquals("DEVICE_HARDWARE_INVALID", check(target(deviceAHardware = "bad serial!"), artifact()))
        assertEquals(
            "ONE_DEVICE_HARDWARE_ALIASING",
            check(target(deviceBHardware = "HARDWARE-A"), artifact())
        )
    }

    @Test
    fun oneDeviceAliasingAndDestructiveTeardownAreRefused() {
        assertEquals("ONE_DEVICE_ALIASING", check(target(deviceB = "emulator-5554"), artifact()))
        assertEquals("DEVICE_INVALID", check(target(deviceA = ""), artifact()))
        assertEquals("DESTRUCTIVE_TEARDOWN", check(target(teardown = "purge"), artifact()))
        assertEquals("DESTRUCTIVE_TEARDOWN", check(target(teardown = "bucket-delete"), artifact()))
        assertEquals("DESTRUCTIVE_TEARDOWN", check(target(teardown = "project-delete"), artifact()))
        assertEquals("TEARDOWN_NOT_RETAIN", check(target(teardown = "best-effort"), artifact()))
    }

    @Test
    fun theManifestParserRejectsMissingUnknownAndMistypedFields() {
        assertTrue(StagingTargetPolicy.parse(manifest()).isSuccess)
        assertTrue(StagingTargetPolicy.parse(manifest(drop = "workerHost")).isFailure)
        assertTrue(StagingTargetPolicy.parse(manifest(over = mapOf("extra" to "x"))).isFailure)
        assertTrue(StagingTargetPolicy.parse(manifest(over = mapOf("schemaVersion" to "2"))).isFailure)
        // A numeric run id is not coerced to text.
        assertTrue(StagingTargetPolicy.parse(manifest(over = mapOf("runId" to "12345678")).replace("\"runId\":\"12345678\"", "\"runId\":12345678")).isFailure)
    }

    @Test
    fun anEmptyManifestNeverBecomesAValidTarget() {
        assertTrue(StagingTargetPolicy.parse("{}").isFailure)
        assertTrue(StagingTargetPolicy.parse("").isFailure)
        assertTrue(StagingTargetPolicy.parse("""{"schemaVersion":1}""").isFailure)
    }
}
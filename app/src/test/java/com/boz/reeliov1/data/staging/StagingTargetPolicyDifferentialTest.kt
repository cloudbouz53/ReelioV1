package com.boz.reeliov1.data.staging

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Differential equivalence proof (prepare-public-release, owner decision A). For every corpus input,
 * the externalized [StagingTargetPolicy.validate] must make the SAME decision as the pinned reference
 * [StagingTargetPolicyReference.validate] when the deny-list holds the values the constants used to
 * hold. This catches any refactor divergence (rule order, suffix semantics, guard placement).
 *
 * Two runs:
 *  - synthetic: always runs, tracked, no real identifier;
 *  - real-identity: runs only when the gitignored trusted-identity file is provisioned on this host,
 *    loads the real deny-list, and records only the count of identical decisions — never a value.
 *
 * Equivalence is claimed for a PROVISIONED deny-list. The unprovisioned fail-closed narrowing is
 * covered by StagingTargetPolicyTest.anUnprovisionedDenyListRefusesEveryTarget.
 */
class StagingTargetPolicyDifferentialTest {

    private data class Case(val name: String, val target: StagingTargetPolicy.Target, val artifact: StagingTargetPolicy.Artifact)

    private val synthetic = StagingDenyList(
        existingProjectNumber = "888888888888",
        existingFirebaseAppId = "1:888888888888:android:abcdefabcdefabcd",
        existingAccountWorkerSuffix = "existing.example.workers.dev"
    )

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
        workerHost, workerAudience, bucket, deviceA, deviceB, deviceAHardware, deviceBHardware, teardown
    )

    private fun artifactFor(
        t: StagingTargetPolicy.Target,
        applicationId: String = t.packageName,
        debuggable: Boolean = true,
        stagingIsolated: Boolean = true,
        exportEnabled: Boolean = false,
        importEnabled: Boolean = false,
        resetEnabled: Boolean = false,
        firebaseProjectId: String = t.projectId,
        firebaseApplicationId: String = t.firebaseAppId,
        workerUrl: String = "https://${t.workerHost}/v1"
    ) = StagingTargetPolicy.Artifact(
        applicationId, debuggable, stagingIsolated, false,
        exportEnabled, importEnabled, resetEnabled, firebaseProjectId, firebaseApplicationId, workerUrl
    )

    private fun corpus(dl: StagingDenyList): List<Case> {
        val cases = ArrayList<Case>()
        fun add(name: String, t: StagingTargetPolicy.Target, a: StagingTargetPolicy.Artifact = artifactFor(t)) {
            cases.add(Case(name, t, a))
        }
        val suffix = dl.existingAccountWorkerSuffix
        add("approved-base", target())
        // deny-list: project number / app id exact matches
        add("existing-project-number", target(projectNumber = dl.existingProjectNumber))
        add("existing-app-id", target(firebaseAppId = dl.existingFirebaseAppId))
        // deny-list: account suffix semantics (ends-with, not equals/contains)
        add("host-ends-with-suffix", target(workerHost = "reelio-r2-staging.$suffix"))
        add("host-is-suffix", target(workerHost = suffix))
        add("host-prefixed-suffix", target(workerHost = "prefix-$suffix"))
        add("host-suffix-not-at-end", target(workerHost = "$suffix.evil.com"))
        add("host-suffix-in-middle", target(workerHost = "$suffix.other.com"))
        add("host-uppercase-suffix", target(workerHost = "REELIO-R2-STAGING.${suffix.uppercase()}"))
        // production / emulator / non-staging projects
        add("production-project", target(projectId = StagingTargetPolicy.PRODUCTION_PROJECT_ID))
        add("emulator-project", target(projectId = "demo-reelio"))
        add("production-looking-project", target(projectId = "reelio-production"))
        add("foreign-project", target(projectId = "someone-else"))
        // field validity
        add("empty-run-id", target(runId = ""))
        add("empty-project-number", target(projectNumber = ""))
        add("app-project-mismatch", target(projectNumber = "999999999999"))
        add("malformed-app-id", target(firebaseAppId = "not-an-app-id"))
        add("non-isolated-package", target(packageName = "com.boz.reeliov1"))
        add("package-artifact-mismatch", target(), artifactFor(target(), applicationId = "com.boz.reeliov1"))
        add("not-debuggable", target(), artifactFor(target(), debuggable = false))
        add("isolation-off", target(), artifactFor(target(), stagingIsolated = false))
        add("export-on", target(), artifactFor(target(), exportEnabled = true))
        add("import-on", target(), artifactFor(target(), importEnabled = true))
        add("reset-on", target(), artifactFor(target(), resetEnabled = true))
        add("artifact-project-mismatch", target(), artifactFor(target(), firebaseProjectId = "reelio-other"))
        add("artifact-app-id-mismatch", target(), artifactFor(target(), firebaseApplicationId = "1:123456789012:android:fedcba9876543210"))
        // worker host classes
        add("localhost", target(workerHost = "localhost"))
        add("emulator-loopback", target(workerHost = "10.0.2.2"))
        add("loopback-alias", target(workerHost = "127.0.0.2"))
        add("rfc1918", target(workerHost = "192.168.1.50"))
        add("link-local", target(workerHost = "169.254.1.1"))
        add("forbidden-googleapis", target(workerHost = "storage.googleapis.com"))
        add("forbidden-firebaseio", target(workerHost = "x.firebaseio.com"))
        add("audience-mismatch", target(workerAudience = "someone-else"))
        add("audience-empty", target(workerAudience = ""))
        // bucket / devices / teardown
        add("production-bucket", target(bucket = StagingTargetPolicy.PRODUCTION_BUCKET))
        add("invalid-bucket", target(bucket = "reelio-media-prod"))
        add("one-device-aliasing", target(deviceB = "emulator-5554"))
        add("empty-device", target(deviceA = ""))
        add("hardware-aliasing", target(deviceBHardware = "HARDWARE-A"))
        add("empty-hardware", target(deviceAHardware = ""))
        add("destructive-teardown", target(teardown = "purge"))
        add("non-retain-teardown", target(teardown = "best-effort"))
        // worker URL binding
        add("url-host-mismatch", target(), artifactFor(target(), workerUrl = "https://other.example.workers.dev/v1"))
        add("url-cleartext", target(), artifactFor(target(), workerUrl = "http://${target().workerHost}/v1"))
        add("url-query", target(), artifactFor(target(), workerUrl = "https://${target().workerHost}/v1?x=1"))
        add("url-fragment", target(), artifactFor(target(), workerUrl = "https://${target().workerHost}/v1#f"))
        add("url-userinfo", target(), artifactFor(target(), workerUrl = "https://user@${target().workerHost}/v1"))
        add("url-host-case-insensitive", target(), artifactFor(target(), workerUrl = "https://${target().workerHost.uppercase()}/v1"))
        return cases
    }

    private fun assertDifferential(dl: StagingDenyList): Int {
        val cases = corpus(dl)
        for (case in cases) {
            val reference = StagingTargetPolicyReference.validate(case.target, case.artifact, dl)
            val externalized = StagingTargetPolicy.validate(case.target, case.artifact, dl)
            assertEquals("decision diverged for corpus case '${case.name}'", reference, externalized)
        }
        return cases.size
    }

    @Test
    fun syntheticCorpusDecisionsAreIdentical() {
        val count = assertDifferential(synthetic)
        // The approved base must still be accepted by the externalized policy.
        assertNull(StagingTargetPolicy.validate(target(), artifactFor(target()), synthetic))
        assertEquals(49, count)
    }

    @Test
    fun realIdentityCorpusDecisionsAreIdenticalWhenProvisioned() {
        val repoRoot = generateSequence(File("").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile }
        val identityFile = repoRoot?.let { File(it, "identity/trusted-identity.json") }
        assumeTrue("trusted-identity file not provisioned on this host", identityFile != null && identityFile.isFile)
        val root = Json.parseToJsonElement(identityFile!!.readText()).jsonObject
        val deny = root["stagingDenyList"]?.jsonObject
        assumeTrue("stagingDenyList missing", deny != null)
        val dl = StagingDenyList(
            existingProjectNumber = deny!!["existingProjectNumber"]?.jsonPrimitive?.content.orEmpty(),
            existingFirebaseAppId = deny["existingFirebaseAppId"]?.jsonPrimitive?.content.orEmpty(),
            existingAccountWorkerSuffix = deny["existingAccountWorkerSuffix"]?.jsonPrimitive?.content.orEmpty()
        )
        assumeTrue("deny-list not provisioned", dl.provisioned)
        val count = assertDifferential(dl)
        // Outcomes only: never print a real identifier value.
        println("real-identity differential: $count corpus decisions identical to the pinned reference")
    }
}

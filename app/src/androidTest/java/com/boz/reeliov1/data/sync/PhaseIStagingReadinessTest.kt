package com.boz.reeliov1.data.sync

import android.os.Build
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.BuildConfig
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import com.boz.reeliov1.data.staging.StagingDenyList
import com.boz.reeliov1.data.staging.StagingTargetPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase I live-staging harness entry point (T5).
 *
 * This test performs **no cloud access**. It validates that the explicitly supplied target manifest
 * and the installed artifact are safe to run against, and it fails closed: a missing manifest, a
 * production/default/emulator target, a non-isolated artifact, an enabled destructive feature or a
 * one-device alias is a failure, never a skip. The runner script additionally rejects an assumption
 * skip so the class can never "pass" by not running.
 *
 * Invocation (the runner does this; never by hand):
 *   adb -s <serial> shell am instrument -w \
 *     -e phaseIStaging true -e phaseIStagingManifestB64 <base64-json> \
 *     -e phaseIRunId <run-id> \
 *     com.boz.reeliov1.validation.test/androidx.test.runner.AndroidJUnitRunner
 *
 * Evidence is collected by the runner; the harness retains it by default and deletes nothing.
 */
@RunWith(AndroidJUnit4::class)
class PhaseIStagingReadinessTest {

    private val arguments = InstrumentationRegistry.getArguments()

    private fun targetOrFail(): StagingTargetPolicy.Target {
        // The wrapper invokes this class with `phaseIStaging=true`; a bare run is not staging evidence
        // and is skipped here so unrelated local instrumentation is unaffected. The wrapper rejects
        // the resulting assumption skip, so this can never be counted as a pass.
        assumeTrue("phaseIStaging=true is required", arguments.getString("phaseIStaging") == "true")
        val encoded = arguments.getString("phaseIStagingManifestB64")
            ?: throw AssertionError("TARGET_MANIFEST_REQUIRED")
        val json = String(Base64.decode(encoded, Base64.NO_WRAP), Charsets.UTF_8)
        return StagingTargetPolicy.parse(json).getOrElse {
            throw AssertionError("TARGET_MANIFEST_INVALID: ${it.message}")
        }
    }

    private fun artifact(): StagingTargetPolicy.Artifact {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return StagingTargetPolicy.Artifact(
            applicationId = context.packageName,
            debuggable = BuildConfig.DEBUG,
            stagingIsolated = BuildConfig.REELIO_STAGING_ISOLATED,
            productionActivation = AndroidCloudStartup.ALLOW_PRODUCTION_ACTIVATION,
            exportEnabled = BuildConfig.ROOM_EXPORT_ENABLED,
            importEnabled = BuildConfig.ROOM_IMPORT_ENABLED,
            resetEnabled = BuildConfig.ROOM_RESET_ENABLED,
            firebaseProjectId = BuildConfig.FIREBASE_PROJECT_ID,
            firebaseApplicationId = BuildConfig.FIREBASE_APPLICATION_ID,
            workerUrl = BuildConfig.REELIO_WORKER_URL
        )
    }

    // Owner decision A: the trusted staging deny-list is injected at build time from the gitignored
    // trusted-identity file. Blank fields (unprovisioned) make the policy fail closed on device.
    private fun denyList(): StagingDenyList = StagingDenyList(
        existingProjectNumber = BuildConfig.REELIO_TRUSTED_EXISTING_PROJECT_NUMBER,
        existingFirebaseAppId = BuildConfig.REELIO_TRUSTED_EXISTING_APP_ID,
        existingAccountWorkerSuffix = BuildConfig.REELIO_TRUSTED_EXISTING_ACCOUNT_SUFFIX
    )

    @Test
    fun theExplicitTargetAndInstalledArtifactAreSafeToRun() {
        val target = targetOrFail()
        assertEquals("the run id on the command line must be the manifest's", arguments.getString("phaseIRunId"), target.runId)
        // Bind this run to a declared role: a device that is not in the manifest cannot contribute
        // "staging" evidence, and two roles cannot be the same adb serial.
        val serial = arguments.getString("phaseIDeviceSerial")
        assertTrue(
            "the executing device must be one of the declared serials: $serial",
            serial == target.deviceA || serial == target.deviceB
        )
        // Bind the executing hardware to the identity captured by `prepare`. The adb serial alone is
        // authored by the runner; the device's own ro.serialno is not. A device swapped behind the
        // same adb serial fails here.
        val hardware = arguments.getString("phaseIDeviceHardwareSerial")
        assertTrue("phaseIDeviceHardwareSerial is required", !hardware.isNullOrBlank())
        val expectedHardware =
            if (serial == target.deviceA) target.deviceAHardware else target.deviceBHardware
        assertEquals(
            "the executing device's ro.serialno must match the prepared manifest",
            expectedHardware,
            hardware
        )
        assertNull(
            "refused staging target: ${StagingTargetPolicy.validate(target, artifact(), denyList())}",
            StagingTargetPolicy.validate(target, artifact(), denyList())
        )
    }

    @Test
    fun theInstalledArtifactCannotReachProductionOrDestructivePaths() {
        val artifact = artifact()
        assertTrue("the harness only runs the isolated validation package", artifact.applicationId.endsWith(".validation"))
        assertTrue("staging activation must be on", artifact.stagingIsolated)
        // Production activation is the normal path; this artifact is isolated by its validation
        // package, staging project tuple and run lease instead.
        assertTrue(
            "export/import/reset must stay off",
            !artifact.exportEnabled && !artifact.importEnabled && !artifact.resetEnabled
        )
        // Recorded, not asserted against a constant: the manifest comparison is the authority, and this
        // makes the run's device identity visible in the log without exposing a credential.
        assertTrue("debuggable artifact expected", artifact.debuggable)
        assertTrue("device identity recorded: ${Build.MODEL}/${Build.DEVICE}", Build.DEVICE.isNotBlank())
    }
}
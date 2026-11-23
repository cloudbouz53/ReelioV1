package com.boz.reeliov1

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * F1 — local validation builds are hermetic.
 *
 * A local T17/validation artifact must not embed live staging Firebase or Worker values inherited
 * from the operator's `~/.gradle/gradle.properties`. The build opt-in
 * `-PreelioHermeticValidation=true` forces those `BuildConfig` fields empty. This test reads the
 * *effective generated configuration*, not the command line, so a build that merely claims to be
 * hermetic but still embeds a cloud endpoint fails.
 *
 * It is only meaningful under the hermetic configuration. The normal unit-test suite leaves it
 * skipped; `firebase/run-*.sh` never treats a skipped check as evidence, and the Gradle
 * `verifyHermeticValidationConfiguration` task is the hard gate.
 */
class HermeticValidationConfigurationTest {

    @Test
    fun aHermeticValidationBuildEmbedsNoCloudEndpoint() {
        assumeTrue(
            "run with -PreelioHermeticValidation=true to verify a hermetic artifact",
            BuildConfig.HERMETIC_VALIDATION
        )
        assertEquals("FIREBASE_PROJECT_ID", "", BuildConfig.FIREBASE_PROJECT_ID)
        assertEquals("FIREBASE_API_KEY", "", BuildConfig.FIREBASE_API_KEY)
        assertEquals("FIREBASE_APPLICATION_ID", "", BuildConfig.FIREBASE_APPLICATION_ID)
        // A local emulator Worker is a valid hermetic configuration (media acceptance builds it).
        // Match the Gradle gate: empty or loopback/emulator-local host, never an inherited cloud host.
        assertTrue(
            "REELIO_WORKER_URL must be empty or local, was ${BuildConfig.REELIO_WORKER_URL}",
            isLocalOrEmptyWorker(BuildConfig.REELIO_WORKER_URL)
        )
    }

    private fun isLocalOrEmptyWorker(url: String): Boolean {
        if (url.isEmpty()) return true
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: return false
        return host == "localhost" || host == "10.0.2.2" || host.startsWith("127.")
    }
}
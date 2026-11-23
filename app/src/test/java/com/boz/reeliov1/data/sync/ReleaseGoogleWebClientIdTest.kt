package com.boz.reeliov1.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Locks the production Google Web client id wiring into the release build script and both release
 * gates, so a signed artifact can never again ship with a blank Google sign-in audience. Owner
 * decision A (prepare-public-release): the approved value itself is externalized to the gitignored
 * trusted-identity anchor, so these tests verify the wiring without hardcoding any account-tied id.
 */
class ReleaseGoogleWebClientIdTest {

    private val repoRoot: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").isFile }
        ?: error("Could not locate the repository root from ${File("").absolutePath}")

    private val buildScript: String = File(repoRoot, "app/build.gradle.kts").readText()

    private val releaseBlock: String by lazy {
        blockAfter("release {", buildScript.indexOf("buildTypes"))
    }

    private val defaultConfigBlock: String by lazy { blockAfter("defaultConfig {", 0) }

    @Test
    fun `production google web client id is loaded from the trusted identity anchor`() {
        // Owner decision A: the approved value lives in the gitignored trusted-identity file, not in
        // source. The build script must derive the production client id from that anchor and fail
        // closed (blank) when it is unprovisioned.
        assertTrue(
            "productionGoogleWebClientId must derive from the provisioned trusted identity",
            buildScript.contains("val productionGoogleWebClientId = trustedIdentity?.production?.googleWebClientId ?: \"\"")
        )
        assertTrue(
            "the trusted identity must be loaded from identity/trusted-identity.json",
            buildScript.contains("rootProject.file(\"identity/trusted-identity.json\")")
        )
        assertTrue(
            "no account-tied production client id literal may remain hardcoded in source",
            !Regex("""val productionGoogleWebClientId\s*=\s*"[0-9]""").containsMatchIn(buildScript)
        )
    }

    @Test
    fun `release build type embeds the computed release client id`() {
        assertTrue(
            "release must set GOOGLE_WEB_CLIENT_ID from releaseGoogleWebClientId",
            Regex(
                """buildConfigField\(\s*"String",\s*"GOOGLE_WEB_CLIENT_ID",\s*buildConfigStringLiteral\(releaseGoogleWebClientId\)\s*\)"""
            ).containsMatchIn(releaseBlock)
        )
    }

    @Test
    fun `production default applies only behind production activation`() {
        val declaration = buildScript.substringAfter("val releaseGoogleWebClientId")
            .substringBefore("\n\n")
        assertTrue(declaration.contains("explicitBuildValue(\"reelioGoogleWebClientId\")"))
        assertTrue(
            "fallback must be gated by reelioProductionActivation",
            declaration.contains("if (reelioProductionActivation) productionGoogleWebClientId else \"\"")
        )
    }

    @Test
    fun `default config keeps the client id explicit-only for debug and hermetic builds`() {
        assertTrue(
            defaultConfigBlock.contains("explicitBuildValue(\"reelioGoogleWebClientId\").orEmpty()")
        )
        assertTrue(!defaultConfigBlock.contains("productionGoogleWebClientId"))
    }

    @Test
    fun `both release gates compare the client id to the approved constant`() {
        val inputs = taskBody("validateProductionReleaseInputs")
        val generated = taskBody("verifyProductionReleaseConfiguration")
        assertTrue(inputs.contains("== productionGoogleWebClientId"))
        assertTrue(inputs.contains("REFUSED: effective Google Web client id is not the production client"))
        assertTrue(generated.contains("stringValue(\"GOOGLE_WEB_CLIENT_ID\") == productionGoogleWebClientId"))
        assertTrue(
            generated.contains("REFUSED: generated release GOOGLE_WEB_CLIENT_ID is not the production client")
        )
    }

    @Test
    fun `version code is three for the in-place upgrade`() {
        val match = Regex("""versionCode\s*=\s*(\d+)""").find(buildScript)
        assertEquals("3", match?.groupValues?.get(1))
    }

    private fun taskBody(name: String): String {
        val start = buildScript.indexOf("tasks.register(\"$name\")")
        assertTrue("task $name must exist", start >= 0)
        return extractBracedBody(buildScript, buildScript.indexOf('{', start))
    }

    private fun blockAfter(marker: String, from: Int): String {
        val start = buildScript.indexOf(marker, from)
        assertTrue("build script must contain $marker", start >= 0)
        return extractBracedBody(buildScript, buildScript.indexOf('{', start))
    }

    private fun extractBracedBody(source: String, openBrace: Int): String {
        var depth = 0
        for (i in openBrace until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(openBrace, i + 1)
            }
        }
        error("unbalanced braces")
    }
}

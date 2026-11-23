package com.boz.reeliov1.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Proof that a production artifact carries only intentional cloud configuration.
 *
 * The release build type now operates the Room/Firebase path, so its Firebase project id, API key,
 * application id and HTTPS Worker origin are sourced through `cloudBuildValue` — which yields blank
 * values for a hermetic build and never a hardcoded staging literal. This test asserts the build script itself because a release APK built once with an embedded
 * staging target is indistinguishable, after the fact, from a correct one.
 */
class ReleaseCloudIsolationTest {

    /** Gradle unit tests run with the module directory as the working directory. */
    private val repoRoot: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").isFile }
        ?: error("Could not locate the repository root from ${File("").absolutePath}")

    private val buildScript: String = File(repoRoot, "app/build.gradle.kts").readText()

    /** The `release { ... }` body, brace-matched so a nested block cannot end the scan early. */
    private val releaseBlock: String by lazy {
        val buildTypes = buildScript.indexOf("buildTypes")
        assertTrue("app/build.gradle.kts must declare buildTypes", buildTypes >= 0)
        val start = buildScript.indexOf("release {", startIndex = buildTypes)
        assertTrue("app/build.gradle.kts must declare a release build type", start >= 0)
        extractBracedBody(buildScript, buildScript.indexOf('{', startIndex = start))
    }

    /** The `debug { ... }` body, located after `buildTypes` so `debugImplementation` cannot match. */
    private val debugBlock: String by lazy {
        val buildTypes = buildScript.indexOf("buildTypes")
        assertTrue("app/build.gradle.kts must declare buildTypes", buildTypes >= 0)
        val start = buildScript.indexOf("debug {", startIndex = buildTypes)
        assertTrue("app/build.gradle.kts must declare a debug build type", start >= 0)
        extractBracedBody(buildScript, buildScript.indexOf('{', startIndex = start))
    }

    /**
     * Release now operates the production Room/Firebase path, so its cloud values are deliberately
     * sourced — but only through [cloudBuildValue], which is blank for a hermetic build.
     */
    @Test
    fun `release worker is configuration-sourced`() {
        assertTrue(
            "release Worker must come from the validated configuration helper",
            releaseBlock.contains("buildConfigStringLiteral(cloudBuildValue(\"reelioWorkerUrl\"))")
        )
    }

    @Test
    fun `release firebase configuration is sourced and blankable for hermetic builds`() {
        listOf(
            "FIREBASE_PROJECT_ID" to "reelioFirebaseProjectId",
            "FIREBASE_API_KEY" to "reelioFirebaseApiKey",
            "FIREBASE_APPLICATION_ID" to "reelioFirebaseApplicationId",
        ).forEach { (field, property) ->
            assertTrue(
                "release $field must come from cloudBuildValue(\"$property\")",
                releaseBlock.contains(
                    "buildConfigField(\"String\", \"$field\",\n                buildConfigStringLiteral(cloudBuildValue(\"$property\")))"
                ) || releaseBlock.contains("cloudBuildValue(\"$property\")")
            )
        }
        assertFalse("release must not hardcode a project id literal",
            releaseBlock.contains("FIREBASE_PROJECT_ID\", \"\\\"reelio"))
    }

    /**
     * Machine state must not bind an artifact to a cloud target.
     *
     * `providers.gradleProperty` also merges `~/.gradle/gradle.properties`. On an operator workstation
     * that file points at staging, so reading it made a bare `assembleDebug` — and, once release began
     * sourcing the same helper, a bare `assembleRelease` — embed `reelio-staging`, its app id and its
     * Worker origin. Only this invocation's explicit intent (`-P`, or `ORG_GRADLE_PROJECT_*` for a
     * harness that must keep the API key out of argv) may decide a cloud value.
     */
    @Test
    fun `cloud configuration never resolves from user-home Gradle properties`() {
        val explicit = functionBody("explicitBuildValue")
        assertTrue(
            "explicitBuildValue must read ORG_GRADLE_PROJECT_* so the staging harness keeps working",
            explicit.contains("ORG_GRADLE_PROJECT_")
        )
        assertFalse(
            "explicitBuildValue must not fall back to providers.gradleProperty (machine state)",
            explicit.contains("providers.gradleProperty")
        )
        assertFalse(
            "cloudBuildValue must not read machine state; it resolves explicit input only",
            functionBody("cloudBuildValue").contains("providers.gradleProperty")
        )
    }

    /**
     * Activation is an authorization, not a consequence of configuration.
     *
     * A release artifact that embeds production Firebase values must still be inert unless the
     * operator asked for activation in this same invocation. A compiled-in `true` made every build
     * with a usable tuple go live on first launch, which is exactly the "activation = build" drift
     * this test refuses.
     */
    @Test
    fun `production activation is an explicit opt-in and never a compiled literal`() {
        assertTrue(
            "production activation must come from explicit input only",
            buildScript.contains("explicitBuildValue(\"REELIO_PRODUCTION_ACTIVATION\")")
        )
        assertFalse(
            "production activation must not read machine state",
            buildScript.contains("providers.gradleProperty(\"reelioProductionActivation\")")
        )
        val startup = File(
            repoRoot,
            "app/src/main/java/com/boz/reeliov1/data/startup/AndroidCloudStartup.kt"
        ).readText()
        assertTrue(
            "ALLOW_PRODUCTION_ACTIVATION must mirror the build flag, not a literal",
            startup.contains(
                "const val ALLOW_PRODUCTION_ACTIVATION: Boolean = " +
                    "com.boz.reeliov1.BuildConfig.REELIO_PRODUCTION_ACTIVATION"
            )
        )
        assertFalse(
            "ALLOW_PRODUCTION_ACTIVATION must not be compiled in as true",
            startup.contains("const val ALLOW_PRODUCTION_ACTIVATION: Boolean = true")
        )
    }

    /** The `.validation` suffix and isolated activation are a cloud binding, not a local preference. */
    @Test
    fun `debug staging opt-in is never taken from user-home Gradle properties`() {
        assertFalse(
            "debug must not read REELIO_ISOLATED_VALIDATION from project-property state",
            debugBlock.contains("providers.gradleProperty(\"REELIO_ISOLATED_VALIDATION\")")
        )
        assertTrue(
            "debug must take the isolated opt-in from explicit input",
            debugBlock.contains("explicitBuildValue(\"REELIO_ISOLATED_VALIDATION\")")
        )
    }

    /** Room is the only storage authority: no build input, property or BuildConfig field selects another. */
    @Test
    fun `the build declares no storage mode and no legacy backend inputs`() {
        listOf("STORAGE_MODE", "REELIO_BACKEND_URL", "REELIO_API_TOKEN", "reelioStorageMode", "releaseStorageMode",
            "backend/tests").forEach { removed ->
            assertFalse("app/build.gradle.kts must not mention $removed", buildScript.contains(removed))
        }
        val generated = Class.forName("com.boz.reeliov1.BuildConfig").declaredFields.map { it.name }.toSet()
        listOf("STORAGE_MODE", "REELIO_BACKEND_URL", "REELIO_API_TOKEN").forEach { removed ->
            assertFalse("the generated BuildConfig must not have $removed", removed in generated)
        }
    }

    @Test
    fun `release declares every room data management gate as an enabled kill switch`() {
        // Enabled for release by the 2026-11-22 approval; the flags stay so one line can switch an operation off.
        listOf("ROOM_EXPORT_ENABLED", "ROOM_IMPORT_ENABLED", "ROOM_RESET_ENABLED").forEach { gate ->
            assertTrue(
                "release must declare $gate",
                releaseBlock.contains("buildConfigField(\"boolean\", \"$gate\", \"true\")")
            )
        }
        assertFalse("the release configuration check must no longer refuse the gates",
            buildScript.contains("REFUSED: generated release enables a data-management gate"))
    }

    /**
     * A blank configuration is only fail-closed because `FirebaseIdentity.initialize` refuses it. Pin the
     * behaviour relied on by the build floor so the two cannot drift apart.
     */
    @Test
    fun `an unusable firebase configuration is rejected before any sdk instance is created`() {
        assertFalse(com.boz.reeliov1.data.auth.FirebaseConfiguration("", "", "").isUsable)
        assertFalse(com.boz.reeliov1.data.auth.FirebaseConfiguration("p", "k", "").isUsable)
        assertFalse(com.boz.reeliov1.data.auth.FirebaseConfiguration("  ", "k", "a").isUsable)
        assertTrue(com.boz.reeliov1.data.auth.FirebaseConfiguration("p", "k", "a").isUsable)
    }

    /** Firebase initialises programmatically; a checked-in descriptor would auto-configure any variant. */
    @Test
    fun `no google services descriptor is checked in`() {
        val stray = generateSequence(repoRoot) { it.parentFile }
            .take(1)
            .flatMap { root ->
                root.walkTopDown()
                    .onEnter { it.name != "build" && it.name != "node_modules" && it.name != ".git" }
            }
            .filter { it.name == "google-services.json" || it.name == "GoogleService-Info.plist" }
            .toList()
        assertEquals("Firebase must stay programmatic; found $stray", emptyList<File>(), stray)
    }

    /** A staging endpoint in shipping source is a leak the release floor cannot undo. */
    @Test
    fun `shipping sources declare no staging endpoint`() {
        val pattern = Regex("""https://[A-Za-z0-9.-]+\.(?:workers\.dev|run\.app|firebaseio\.com|firebaseapp\.com)""")
        val offenders = File(repoRoot, "app/src/main")
            .walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
            .flatMap { file -> executableLines(file).map { (line, number) -> Triple(file, number, line) } }
            .filter { (_, _, line) -> pattern.containsMatchIn(line) }
            .map { (file, number, line) -> "${file.relativeTo(repoRoot)}:$number: ${line.trim()}" }
            .toList()
        assertEquals("Staging endpoint embedded in shipping sources: $offenders", emptyList<String>(), offenders)
    }

    /**
     * Source lines with comment text removed, paired with their 1-based line number.
     *
     * Documentation is allowed to name an example origin; an example that ships as a constant is not
     * allowed. The scanner tracks block-comment state across lines (a KDoc body's continuation lines are
     * not `*`-prefixed) and tracks string literals so that the `//` in `https://` is not mistaken for a
     * comment -- truncating a string would hide exactly the leak this test exists to find.
     */
    private fun executableLines(file: File): List<Pair<String, Int>> {
        var inBlockComment = false
        return file.readLines().mapIndexedNotNull { index, raw ->
            val code = StringBuilder()
            var position = 0
            var inString = false
            var escaped = false
            while (position < raw.length) {
                val char = raw[position]
                if (inBlockComment) {
                    val close = raw.indexOf("*/", position)
                    if (close < 0) {
                        position = raw.length
                    } else {
                        position = close + 2
                        inBlockComment = false
                    }
                    continue
                }
                when {
                    escaped -> { code.append(char); escaped = false; position += 1 }
                    inString && char == '\\' -> { code.append(char); escaped = true; position += 1 }
                    char == '"' -> { inString = !inString; code.append(char); position += 1 }
                    inString -> { code.append(char); position += 1 }
                    char == '/' && raw.startsWith("/*", position) -> { inBlockComment = true; position += 2 }
                    char == '/' && raw.startsWith("//", position) -> position = raw.length
                    else -> { code.append(char); position += 1 }
                }
            }
            val text = code.toString()
            if (text.isBlank()) null else text to (index + 1)
        }
    }

    /** T12: release recovery routing is a constant unavailable capability with no SDK/database path. */
    @Test
    fun `release recovery capability is unavailable without SDK construction`() {
        val release = File(repoRoot, "app/src/release/java/com/boz/reeliov1/data/sync/RecoveryModeRouting.kt").readText()
        assertTrue("release routing must return the shared unavailable capability",
            release.contains("RecoveryCapability.unavailable"))
        // Ignore comments: the explanation names the things the code must not touch.
        val code = release.lines()
            .filterNot { line ->
                val trimmed = line.trimStart()
                trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*") ||
                    trimmed.startsWith("*/")
            }.joinToString("\n")
        assertFalse("release routing must not name Firebase", code.contains("Firebase"))
        assertFalse("release routing must not name the emulator runtime", code.contains("EmulatorSyncRuntime"))
        assertFalse("release routing must not open a database", code.contains("ReelioDatabase"))
    }

    /**
     * Room export/import/clear are enabled in every build type (approved 2026-11-22). Every declared gate
     * must agree, so no variant silently differs from the others.
     */
    @Test
    fun `room import and export gates agree and are enabled in every build type`() {
        val gates = Regex("""ROOM_(IMPORT|EXPORT)_ENABLED", "(true|false)"""")
            .findAll(buildScript).map { it.groupValues[2] }.toList()
        assertTrue("expected at least four declared export/import gates, found $gates", gates.size >= 4)
        assertTrue("every export/import gate must be true, found $gates", gates.all { it == "true" })
    }

    /**
     * A top-level `fun name(...)` declaration, through to the next top-level function.
     *
     * Brace matching cannot scope these helpers: `explicitBuildValue` and `cloudBuildValue` are
     * expression-bodied, so their text would otherwise run into the following block.
     */
    private fun functionBody(name: String): String {
        val declaration = buildScript.indexOf("fun $name(")
        assertTrue("app/build.gradle.kts must declare fun $name", declaration >= 0)
        val next = buildScript.indexOf("\nfun ", startIndex = declaration + 1)
        return buildScript.substring(declaration, if (next < 0) buildScript.length else next)
    }

    private fun extractBracedBody(source: String, openBrace: Int): String {
        assertTrue("expected an opening brace at $openBrace", openBrace >= 0)
        var depth = 0
        var index = openBrace
        var inString = false
        var escaped = false
        while (index < source.length) {
            val char = source[index]
            when {
                escaped -> escaped = false
                char == '\\' && inString -> escaped = true
                char == '"' -> inString = !inString
                inString -> Unit
                char == '{' -> depth += 1
                char == '}' -> {
                    depth -= 1
                    if (depth == 0) return source.substring(openBrace + 1, index)
                }
            }
            index += 1
        }
        error("Unbalanced braces: the release block was never closed")
    }
}

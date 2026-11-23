import java.net.URI
import java.io.File
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

// F1: a local validation build must not inherit live staging cloud values from the operator's
// ~/.gradle/gradle.properties. -PreelioHermeticValidation=true forces the cloud BuildConfig fields
// empty, so the artifact's effective configuration is hermetic even when the machine is configured
// for live staging. The live staging harness deliberately does not set this opt-in.
val hermeticValidation = providers.gradleProperty("reelioHermeticValidation").orNull == "true"

// Command-line -P properties are this invocation's explicit intent; ~/.gradle/gradle.properties is
// machine state that must not leak into a local artifact. A hermetic build therefore keeps only
// values passed with -P (e.g. a local emulator Worker URL) and blanks everything inherited.
val explicitProperties = gradle.startParameter.projectProperties

// The official production identity is a closed contract (plan B). These are public client
// identifiers, not secrets; the packaging gate refuses any artifact that does not carry them.
//
// Owner decision A (prepare-public-release): the trust anchor is externalized to a mandatory,
// gitignored local file `identity/trusted-identity.json` so no account-tied identifier lives in
// public source. The per-build cloud tuple (-P / ORG_GRADLE_PROJECT_*) remains the *actual* input;
// this file is the independent *expected* anchor — never the same caller-controlled input as both.
// Absent => production release and real-cloud staging fail closed. Present but malformed, duplicate,
// incomplete or unreadable => refuse. Integrity rests on the operator's build host (the same trust
// root as the signing keystore); this is the owner-accepted model, not an independently signed policy.
class TrustedIdentityException(message: String) : RuntimeException(message)

// Strict JSON parser that rejects duplicate keys (a plain map parser would silently last-win).
// Member methods so the recursive descent resolves regardless of declaration order.
class StrictJsonParser(private val text: String) {
    private var i = 0
    private fun skipWs() { while (i < text.length && text[i].isWhitespace()) i++ }
    private fun fail(msg: String): Nothing = throw TrustedIdentityException("malformed: $msg at offset $i")
    private fun parseString(): String {
        if (i >= text.length || text[i] != '"') fail("expected string")
        i++
        val sb = StringBuilder()
        while (i < text.length) {
            val c = text[i]
            if (c == '"') { i++; return sb.toString() }
            if (c == '\\') {
                i++
                if (i >= text.length) fail("unterminated escape")
                when (val e = text[i]) {
                    '"', '\\', '/' -> sb.append(e)
                    'b' -> sb.append(8.toChar())
                    'f' -> sb.append(12.toChar())
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (i + 4 >= text.length) fail("bad unicode escape")
                        val hex = text.substring(i + 1, i + 5)
                        val code = hex.toIntOrNull(16) ?: fail("bad unicode escape")
                        sb.append(code.toChar())
                        i += 4
                    }
                    else -> fail("bad escape")
                }
                i++
            } else {
                sb.append(c)
                i++
            }
        }
        fail("unterminated string")
    }
    private fun parseNumber(): Any {
        val start = i
        if (i < text.length && text[i] == '-') i++
        while (i < text.length && text[i].isDigit()) i++
        var isDouble = false
        if (i < text.length && text[i] == '.') { isDouble = true; i++; while (i < text.length && text[i].isDigit()) i++ }
        if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
            isDouble = true; i++
            if (i < text.length && (text[i] == '+' || text[i] == '-')) i++
            while (i < text.length && text[i].isDigit()) i++
        }
        val raw = text.substring(start, i)
        if (raw.isEmpty() || raw == "-") fail("bad number")
        return if (isDouble) raw.toDouble() else raw.toLong()
    }
    private fun parseObject(): Map<String, Any?> {
        i++
        val map = LinkedHashMap<String, Any?>()
        skipWs()
        if (i < text.length && text[i] == '}') { i++; return map }
        while (true) {
            skipWs()
            val key = parseString()
            if (map.containsKey(key)) throw TrustedIdentityException("duplicate key: $key")
            skipWs()
            if (i >= text.length || text[i] != ':') fail("expected ':'")
            i++
            map[key] = parseValue()
            skipWs()
            if (i >= text.length) fail("unterminated object")
            when (text[i]) {
                ',' -> i++
                '}' -> { i++; return map }
                else -> fail("expected ',' or '}'")
            }
        }
    }
    private fun parseArray(): List<Any?> {
        i++
        val list = ArrayList<Any?>()
        skipWs()
        if (i < text.length && text[i] == ']') { i++; return list }
        while (true) {
            list.add(parseValue())
            skipWs()
            if (i >= text.length) fail("unterminated array")
            when (text[i]) {
                ',' -> i++
                ']' -> { i++; return list }
                else -> fail("expected ',' or ']'")
            }
        }
    }
    private fun parseValue(): Any? {
        skipWs()
        if (i >= text.length) fail("unexpected end")
        return when (val c = text[i]) {
            '"' -> parseString()
            '{' -> parseObject()
            '[' -> parseArray()
            't' -> { if (text.startsWith("true", i)) { i += 4; true } else fail("bad literal") }
            'f' -> { if (text.startsWith("false", i)) { i += 5; false } else fail("bad literal") }
            'n' -> { if (text.startsWith("null", i)) { i += 4; null } else fail("bad literal") }
            else -> if (c == '-' || c.isDigit()) parseNumber() else fail("unexpected character")
        }
    }
    fun parse(): Any? {
        val result = parseValue()
        skipWs()
        if (i != text.length) fail("trailing content")
        return result
    }
}

fun parseStrictJson(text: String): Any? = StrictJsonParser(text).parse()

data class ProductionIdentity(
    val projectId: String,
    val firebaseAppId: String,
    val workerUrl: String,
    val googleWebClientId: String
)

data class StagingDenyList(
    val existingProjectNumber: String,
    val existingFirebaseAppId: String,
    val existingAccountWorkerSuffix: String
)

data class TrustedIdentity(val production: ProductionIdentity, val stagingDenyList: StagingDenyList)

sealed class IdentityLoad {
    object Absent : IdentityLoad()
    data class Invalid(val reason: String) : IdentityLoad()
    data class Valid(val identity: TrustedIdentity) : IdentityLoad()
}

// Pure, fixture-testable validation of the identity document (strict shape, types, completeness).
fun parseTrustedIdentity(text: String): IdentityLoad {
    return try {
        val root = parseStrictJson(text) as? Map<*, *>
            ?: return IdentityLoad.Invalid("root is not an object")
        if (root.keys != setOf("schemaVersion", "production", "stagingDenyList")) {
            return IdentityLoad.Invalid("unexpected top-level keys")
        }
        val schema = root["schemaVersion"]
        if (schema !is Long || schema != 1L) return IdentityLoad.Invalid("schemaVersion must be the integer 1")
        fun section(key: String, fields: Set<String>): Map<String, String> {
            val obj = root[key] as? Map<*, *> ?: throw TrustedIdentityException("$key is not an object")
            if (obj.keys != fields) throw TrustedIdentityException("$key has unexpected keys")
            val out = LinkedHashMap<String, String>()
            for (field in fields) {
                val value = obj[field]
                if (value !is String || value.isBlank()) {
                    throw TrustedIdentityException("$key.$field must be a non-blank string")
                }
                out[field] = value
            }
            return out
        }
        val production = section("production", setOf("projectId", "firebaseAppId", "workerUrl", "googleWebClientId"))
        val deny = section("stagingDenyList", setOf("existingProjectNumber", "existingFirebaseAppId", "existingAccountWorkerSuffix"))
        IdentityLoad.Valid(
            TrustedIdentity(
                ProductionIdentity(
                    production.getValue("projectId"),
                    production.getValue("firebaseAppId"),
                    production.getValue("workerUrl"),
                    production.getValue("googleWebClientId")
                ),
                StagingDenyList(
                    deny.getValue("existingProjectNumber"),
                    deny.getValue("existingFirebaseAppId"),
                    deny.getValue("existingAccountWorkerSuffix")
                )
            )
        )
    } catch (failure: TrustedIdentityException) {
        IdentityLoad.Invalid(failure.message ?: "invalid")
    } catch (failure: Exception) {
        IdentityLoad.Invalid("malformed: ${failure.message}")
    }
}

fun loadTrustedIdentity(): IdentityLoad {
    val file = rootProject.file("identity/trusted-identity.json")
    if (!file.exists()) return IdentityLoad.Absent
    val text = try {
        file.readText()
    } catch (failure: Exception) {
        return IdentityLoad.Invalid("unreadable: ${failure.message}")
    }
    return parseTrustedIdentity(text)
}

val trustedIdentityLoad = loadTrustedIdentity()
val trustedIdentity = (trustedIdentityLoad as? IdentityLoad.Valid)?.identity
val trustedIdentityProvisioned = trustedIdentityLoad is IdentityLoad.Valid
val trustedIdentityRefusal = when (trustedIdentityLoad) {
    is IdentityLoad.Absent -> "identity/trusted-identity.json is absent"
    is IdentityLoad.Invalid -> "identity/trusted-identity.json is invalid: ${trustedIdentityLoad.reason}"
    is IdentityLoad.Valid -> ""
}
val productionProjectId = trustedIdentity?.production?.projectId ?: ""
val productionAppId = trustedIdentity?.production?.firebaseAppId ?: ""
val productionWorkerUrl = trustedIdentity?.production?.workerUrl ?: ""
val productionGoogleWebClientId = trustedIdentity?.production?.googleWebClientId ?: ""

// One configuration-time decision per switch, so the generated build and its verification can never
// disagree. Every one of these is explicit -P/ORG_GRADLE_PROJECT_* input: a workstation
// ~/.gradle/gradle.properties must not be able to opt an artifact into activation, isolation or a
// staging target manifest.
val reelioProductionActivation =
    !hermeticValidation && explicitBuildValue("REELIO_PRODUCTION_ACTIVATION") == "true"
val reelioIsolatedValidation = explicitBuildValue("REELIO_ISOLATED_VALIDATION") == "true"
// Resolved once so the generated release BuildConfig and the input gate cannot disagree. An explicit
// input wins (and must still equal the approved id); the production id is the default only when this
// invocation explicitly activates production.
val releaseGoogleWebClientId: String =
    explicitBuildValue("reelioGoogleWebClientId")
        ?: if (reelioProductionActivation) productionGoogleWebClientId else ""
val reelioTargetManifest =
    explicitBuildValue("reelioStagingTargetManifest")?.takeIf { it.isNotBlank() }

// Only this invocation's explicit intent may decide a cloud value: -P on the command line, or
// ORG_GRADLE_PROJECT_* for a harness that must keep the API key out of argv. `providers.gradleProperty`
// is deliberately NOT used for the cloud tuple or the staging switch: it also merges
// ~/.gradle/gradle.properties, and machine state (this workstation points it at staging) must never be
// able to bind a debug or release artifact to a cloud target.
fun explicitBuildValue(property: String): String? =
    explicitProperties[property]
        ?: providers.environmentVariable("ORG_GRADLE_PROJECT_$property").orNull

fun cloudBuildValue(property: String): String =
    if (hermeticValidation) explicitProperties[property].orEmpty()
    else explicitBuildValue(property).orEmpty()

// Official signing inputs come from the environment only. There is deliberately no property-file,
// Gradle-property, default or debug-key fallback: a release that cannot find these must not be
// signed, and an unsigned official package must never be produced.
val releaseKeystorePath =
    providers.environmentVariable("REELIO_RELEASE_KEYSTORE").orNull?.takeIf { it.isNotBlank() }
val releaseKeystorePassword =
    providers.environmentVariable("REELIO_RELEASE_KEYSTORE_PASSWORD").orNull?.takeIf { it.isNotBlank() }
val releaseKeyAlias =
    providers.environmentVariable("REELIO_RELEASE_KEY_ALIAS").orNull?.takeIf { it.isNotBlank() }
val releaseKeyPassword =
    providers.environmentVariable("REELIO_RELEASE_KEY_PASSWORD").orNull?.takeIf { it.isNotBlank() }
val signingInputs = listOf(
    releaseKeystorePath, releaseKeystorePassword, releaseKeyAlias, releaseKeyPassword,
)
val releaseSigningConfigured = signingInputs.all { it != null }
// Any one signing input, even without the other three, is enough to leak a password into the
// configuration cache: the gate captures the values and only checks the cache flags in doLast.
val signingInputPresent = signingInputs.any { it != null }

// Signing objects and passwords must never be serialized into a shared configuration or build
// cache. Refuse the risky combination before Gradle can store anything.
if (signingInputPresent) {
    check(!gradle.startParameter.isConfigurationCacheRequested) {
        "REFUSED: release signing requires --no-configuration-cache"
    }
    check(!gradle.startParameter.isBuildCacheEnabled) {
        "REFUSED: release signing requires --no-build-cache"
    }
}

// Escape a value for interpolation into a generated Java string literal. Values come from -P / env /
// user-home Gradle properties and must never be able to break the literal or inject a statement/static
// initializer into BuildConfig.java. Control characters are rendered as their Java escapes.
fun buildConfigStringLiteral(value: String): String = "\"" + value
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("\n", "\\n")
    .replace("\r", "\\r")
    .replace("\t", "\\t") + "\""

android {
    namespace = "com.boz.reeliov1"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.boz.reeliov1"
        minSdk = 24
        targetSdk = 37
        // versionCode 3: embeds the production Google Web client id (version 2 shipped it blank). The
        // package id, the `reelio-production` signer and the Room schema are unchanged, so this is a
        // normal in-place update.
        versionCode = 3
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Feature gates: kill switches for ROOM data management (approved 2026-11-22).
        buildConfigField("boolean", "ROOM_EXPORT_ENABLED", "true")
        buildConfigField("boolean", "ROOM_IMPORT_ENABLED", "true")
        buildConfigField("boolean", "ROOM_RESET_ENABLED", "true")

        // Production cloud configuration. Blank unless a real Firebase project is supplied with
        // -PreelioFirebaseProjectId/-PreelioFirebaseApiKey/-PreelioFirebaseApplicationId, so an
        // unconfigured build fails closed instead of signing into an unusable account.
        for ((field, property) in listOf(
            "FIREBASE_PROJECT_ID" to "reelioFirebaseProjectId",
            "FIREBASE_API_KEY" to "reelioFirebaseApiKey",
            "FIREBASE_APPLICATION_ID" to "reelioFirebaseApplicationId",
            // Non-secret run lease facts, baked only for an isolated live build so the runtime policy
            // can bind the approved run to this exact artifact. Blank otherwise (and floored in release).
            "REELIO_STAGING_RUN_ID" to "reelioStagingRunId",
            "REELIO_STAGING_TARGET_HASH" to "reelioStagingTargetHash",
        )) {
            buildConfigField("String", field, buildConfigStringLiteral(cloudBuildValue(property)))
        }
        // Google Sign-In (Credential Manager) needs the *Web* OAuth client id of the Firebase project
        // as the ID-token audience. It is a public client identifier, not a secret, and it is an
        // explicit build input only: -PreelioGoogleWebClientId or the matching ORG_GRADLE_PROJECT_*
        // environment variable. Blank when the operator has not provisioned the Google provider yet;
        // the screen then reports that Google sign-in is unavailable instead of failing mid-flow.
        // Production-activated release builds default to `releaseGoogleWebClientId` (see release {}).
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID",
            buildConfigStringLiteral(explicitBuildValue("reelioGoogleWebClientId").orEmpty()))

        // Records the effective opt-in so the JVM test can reject a build that claims to be hermetic
        // but still embeds a cloud endpoint.
        buildConfigField("boolean", "HERMETIC_VALIDATION", hermeticValidation.toString())

        // Cloudflare Worker origin. Blank unless supplied with -PreelioWorkerUrl. The value is always
        // re-validated at runtime (WorkerEndpoint); a release build additionally refuses cleartext.
        buildConfigField("String", "REELIO_WORKER_URL", buildConfigStringLiteral(cloudBuildValue("reelioWorkerUrl")))

        // Isolated staging opt-in. False everywhere except the debug build that was explicitly
        // configured with -PREELIO_ISOLATED_VALIDATION=true, so no artifact can reach a real cloud
        // project by accident. AndroidCloudStartup reads this through BuildConfig, never a runtime flag.
        buildConfigField("boolean", "REELIO_STAGING_ISOLATED", "false")

        // Trusted staging deny-list (owner decision A), injected from the gitignored identity file so
        // the on-device StagingTargetPolicy can refuse the existing/shared environment. Blank when
        // unprovisioned, which makes the on-device policy fail closed (refuse every real-cloud target).
        buildConfigField("String", "REELIO_TRUSTED_EXISTING_PROJECT_NUMBER",
            buildConfigStringLiteral(trustedIdentity?.stagingDenyList?.existingProjectNumber ?: ""))
        buildConfigField("String", "REELIO_TRUSTED_EXISTING_APP_ID",
            buildConfigStringLiteral(trustedIdentity?.stagingDenyList?.existingFirebaseAppId ?: ""))
        buildConfigField("String", "REELIO_TRUSTED_EXISTING_ACCOUNT_SUFFIX",
            buildConfigStringLiteral(trustedIdentity?.stagingDenyList?.existingAccountWorkerSuffix ?: ""))

        // Production activation authorization. A configured cloud tuple is configuration, not
        // authorization: an artifact that carries production Firebase values but not this flag stays
        // inert at the entry gate. False unless this invocation names it explicitly, and never true in
        // a hermetic build.
        val productionActivation = reelioProductionActivation
        buildConfigField("boolean", "REELIO_PRODUCTION_ACTIVATION", productionActivation.toString())
    }

    // A signing configuration exists only when all four approved inputs are present. Creating one
    // with empty credentials would let AGP emit a corrupt or debug-signed "official" artifact.
    signingConfigs {
        if (releaseSigningConfigured) {
            create("productionRelease") {
                storeFile = file(requireNotNull(releaseKeystorePath))
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // minSdk 24: APK Signature Scheme v2 is required for the official deliverable, and
                // v3 must also be present so rotation-capable verifiers can validate the signer.
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    // Only product API configuration belongs in an APK. Never R2 credentials.
    buildTypes {
        debug {
            // A home-file switch must not be able to turn an ordinary debug build into an isolated
            // staging artifact, so the opt-in is explicit input only.
            val isolatedValidation = explicitBuildValue("REELIO_ISOLATED_VALIDATION") == "true"
            if (isolatedValidation) {
                applicationIdSuffix = ".validation"
            }
            // Only the isolated validation build may use the staging run-lease / synthetic-principal
            // restrictions. An ordinary debug build activates the configured production Room path.
            buildConfigField("boolean", "REELIO_STAGING_ISOLATED", isolatedValidation.toString())
            buildConfigField("boolean", "ROOM_EXPORT_ENABLED", "true")
            buildConfigField("boolean", "ROOM_IMPORT_ENABLED", "true")
            buildConfigField("boolean", "ROOM_RESET_ENABLED", "true")
        }
        release {
            // Explicit, not merely inherited: the official release is non-debuggable and stays
            // unminified. R8 relocation/minification caused a startup IllegalAccessError at OkHttp
            // init (`kotlin.text` internals were renamed); re-enabling it is not part of this release.
            isDebuggable = false
            isMinifyEnabled = false
            isShrinkResources = false
            // Attach only the approved production signer, and only when it exists. Without it the
            // packaging gate below fails the build before an unsigned artifact can be produced.
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("productionRelease")
            }
            buildConfigField("boolean", "ROOM_EXPORT_ENABLED", "true")
            buildConfigField("boolean", "ROOM_IMPORT_ENABLED", "true")
            buildConfigField("boolean", "ROOM_RESET_ENABLED", "true")
            // Release keeps a legitimate production configuration. A cleartext Worker is refused at
            // runtime by WorkerEndpoint; the build value itself is no longer blanked, so a release APK
            // can operate the configured Room/Firebase path without a second, staging-only artifact.
            // A hermetic build (cloudBuildValue) still inherits nothing.
            buildConfigField("String", "REELIO_WORKER_URL",
                buildConfigStringLiteral(cloudBuildValue("reelioWorkerUrl")))
            buildConfigField("String", "FIREBASE_PROJECT_ID",
                buildConfigStringLiteral(cloudBuildValue("reelioFirebaseProjectId")))
            buildConfigField("String", "FIREBASE_API_KEY",
                buildConfigStringLiteral(cloudBuildValue("reelioFirebaseApiKey")))
            buildConfigField("String", "FIREBASE_APPLICATION_ID",
                buildConfigStringLiteral(cloudBuildValue("reelioFirebaseApplicationId")))
            // Public Web client id (Google Sign-In audience): explicit input, else the approved production
            // id when production is activated. Both release gates require the approved value.
            buildConfigField("String", "GOOGLE_WEB_CLIENT_ID",
                buildConfigStringLiteral(releaseGoogleWebClientId))
            // No run lease facts in a release artifact.
            buildConfigField("String", "REELIO_STAGING_RUN_ID", "\"\"")
            buildConfigField("String", "REELIO_STAGING_TARGET_HASH", "\"\"")
            // A release never carries staging activation; production activation is governed by
            // AndroidCloudStartup.permitted() against the configured project, not by this flag.
            buildConfigField("boolean", "REELIO_STAGING_ISOLATED", "false")
            // Minification is intentionally disabled for the internal release. The previous
            // `packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")` relocation caused a
            // startup IllegalAccessError at OkHttp init (R8 renamed a kotlin.text internal class), so
            // the release build type runs unminified, matching the exercised debug artifact.
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    sourceSets {
        getByName("main").assets.srcDir("../third_party")
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// F1 hard gate: inspect the generated debug BuildConfig that the APK actually compiles, not the
// Gradle command line. A local validation build that still embeds a cloud endpoint is refused.
val debugBuildConfigFile = layout.buildDirectory.file(
    "generated/source/buildConfig/debug/com/boz/reeliov1/BuildConfig.java"
)
tasks.register("verifyHermeticValidationConfiguration") {
    dependsOn("generateDebugBuildConfig")
    // Capture plain locals so the task action does not hold a Gradle script object (configuration cache).
    val isHermetic = hermeticValidation
    val configFile = debugBuildConfigFile
    doLast {
        check(isHermetic) {
            "REFUSED: run with -PreelioHermeticValidation=true to verify a hermetic artifact"
        }
        val file = configFile.get().asFile
        check(file.isFile) { "REFUSED: generated BuildConfig not found at $file" }
        val text = file.readText()
        fun value(field: String): String =
            Regex("""\b$field\s*=\s*"([^"]*)"""").find(text)?.groupValues?.get(1)
                ?: throw IllegalStateException("REFUSED: $field missing from generated BuildConfig")
        val embedded = listOf(
            "FIREBASE_PROJECT_ID", "FIREBASE_API_KEY", "FIREBASE_APPLICATION_ID"
        ).filter { value(it).isNotEmpty() }
        check(embedded.isEmpty()) {
            "REFUSED: hermetic build embedded Firebase values in BuildConfig: $embedded"
        }
        // A local emulator Worker is allowed; an inherited/live cloud Worker is not. Parse the authority
        // with URI and reject userinfo: `https://127.0.0.1@evil.example.com` has host evil.example.com,
        // and a substring check would wrongly accept it.
        val workerUrl = value("REELIO_WORKER_URL")
        val workerUri = if (workerUrl.isEmpty()) null
            else runCatching { URI(workerUrl) }.getOrNull()
        val workerHost = workerUri?.host.orEmpty()
        val workerIsLocal = workerUrl.isEmpty() ||
            (workerUri != null && workerUri.userInfo == null &&
                (workerHost == "localhost" || workerHost == "10.0.2.2" ||
                    workerHost.startsWith("127.")))
        check(workerIsLocal) {
            "REFUSED: hermetic build embedded a non-local Worker host: " +
                (workerUri?.host ?: "<unparseable>")
        }
        println("hermetic validation configuration verified: no inherited cloud endpoint")
    }
}

// I2 hard gate: the isolated live build's generated configuration must match the owner-approved target
// manifest. `verify_target_contract` in the harness already refused an unresolved/mismatched manifest
// before Gradle ran; this task re-verifies the *generated* BuildConfig against that same manifest so a
// command-line or user-home override cannot sneak a different target into the artifact. Run it with
// -PreelioStagingTargetManifest=<absolute-path>. A hermetic or ordinary debug build without the manifest
// skips it (those builds must not be isolated), while an isolated build without the manifest refuses.
val isolatedTargetManifestPath = reelioTargetManifest
tasks.register("verifyIsolatedStagingConfiguration") {
    dependsOn("generateDebugBuildConfig")
    val configFile = debugBuildConfigFile
    val manifestPath = isolatedTargetManifestPath
    // Explicit input only: a workstation gradle.properties must not mark an ordinary debug build as
    // an isolated live build.
    val isolated = reelioIsolatedValidation
    doLast {
        if (manifestPath == null) {
            check(!isolated) {
                "REFUSED: an isolated validation build requires -PreelioStagingTargetManifest=<absolute-path>"
            }
            println("verifyIsolatedStagingConfiguration: skipped (not an isolated live build)")
            return@doLast
        }
        val file = configFile.get().asFile
        check(file.isFile) { "REFUSED: generated BuildConfig not found at $file" }
        val text = file.readText()
        fun value(field: String): String =
            Regex("""\b$field\s*=\s*"([^"]*)"""").find(text)?.groupValues?.get(1)
                ?: throw IllegalStateException("REFUSED: $field missing from generated BuildConfig")
        val manifestFile = File(manifestPath)
        check(manifestFile.isFile) { "REFUSED: reelioStagingTargetManifest not found: $manifestPath" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(manifestFile.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(value("REELIO_STAGING_TARGET_HASH") == digest) {
            "REFUSED: generated REELIO_STAGING_TARGET_HASH != manifest sha256"
        }
        // Bind the generated cloud tuple to the approved target, not merely to non-blank. This is the
        // check that stops a user-home `-PreelioFirebaseProjectId` override from producing an artifact
        // bound to a different project while the hash still matches the manifest.
        val manifestText = manifestFile.readText()
        fun manifestField(name: String): String =
            Regex(""""$name"\s*:\s*"([^"]*)"""").find(manifestText)?.groupValues?.get(1)
                ?: throw IllegalStateException("REFUSED: $name missing from target manifest")
        check(value("FIREBASE_PROJECT_ID") == manifestField("projectId")) {
            "REFUSED: generated FIREBASE_PROJECT_ID != manifest projectId"
        }
        check(value("FIREBASE_APPLICATION_ID") == manifestField("firebaseAppId")) {
            "REFUSED: generated FIREBASE_APPLICATION_ID != manifest firebaseAppId"
        }
        check(value("REELIO_WORKER_URL") == manifestField("workerHost")) {
            "REFUSED: generated REELIO_WORKER_URL != manifest workerHost"
        }
        check(value("REELIO_STAGING_RUN_ID").isNotEmpty()) { "REFUSED: isolated build has no run id" }
        println("isolated staging configuration verified against target manifest")
    }
}

// Wire the isolated-configuration gate into assembly when a target manifest is supplied, so a manual
// `:app:assembleDebug -PREELIO_ISOLATED_VALIDATION=true -PreelioStagingTargetManifest=…` cannot skip the
// verification by omitting the explicit task. `matching { }` is lazy: the Android variant tasks are
// registered after this script evaluates, so an eager `tasks.named("assembleDebug")` is not yet available.
if (isolatedTargetManifestPath != null) {
    tasks.matching { it.name == "assembleDebug" || it.name == "assembleDebugAndroidTest" }.configureEach {
        dependsOn("verifyIsolatedStagingConfiguration")
    }
}

// ---------------------------------------------------------------------------------------------
// Official production release gates (plan T02).
//
// Two independent checks:
//  - validateProductionReleaseInputs validates the *inputs* (approved signer, effective identity,
//    activation and isolation switches) without depending on generated sources;
//  - verifyProductionReleaseConfiguration reads the *generated release BuildConfig* so a value that
//    was overridden after configuration, or a stale generated file, cannot pass.
//
// Both are wired into the release packaging entry points, not only offered as operator-named tasks,
// so a direct `:app:packageRelease`/`:app:assembleRelease` cannot skip them. Debug, JVM and plain
// config-generation tasks remain runnable without signing credentials.
// ---------------------------------------------------------------------------------------------
val releaseBuildConfigFile = layout.buildDirectory.file(
    "generated/source/buildConfig/release/com/boz/reeliov1/BuildConfig.java"
)
val repoRootPath = rootDir.canonicalPath
val userHomePath = System.getProperty("user.home")
val configurationCacheRequested = gradle.startParameter.isConfigurationCacheRequested
val buildCacheEnabled = gradle.startParameter.isBuildCacheEnabled

tasks.register("validateProductionReleaseInputs") {
    // Captured as plain values so the action holds no Gradle script object.
    val keystore = releaseKeystorePath
    val keystorePassword = releaseKeystorePassword
    val keyAlias = releaseKeyAlias
    val keyPassword = releaseKeyPassword
    val effectiveProject = cloudBuildValue("reelioFirebaseProjectId")
    val effectiveAppId = cloudBuildValue("reelioFirebaseApplicationId")
    val effectiveWorker = cloudBuildValue("reelioWorkerUrl")
    val effectiveApiKey = cloudBuildValue("reelioFirebaseApiKey")
    val effectiveGoogleWebClientId = releaseGoogleWebClientId
    val stagingRunId = cloudBuildValue("reelioStagingRunId")
    val stagingTargetHash = cloudBuildValue("reelioStagingTargetHash")
    val stagingManifest = reelioTargetManifest
    val activation = reelioProductionActivation
    val hermetic = hermeticValidation
    val isolated = reelioIsolatedValidation
    val root = repoRootPath
    val home = userHomePath
    val identityOk = trustedIdentityProvisioned
    val identityWhy = trustedIdentityRefusal
    doLast {
        // Owner decision A: a production release requires the provisioned trusted-identity anchor.
        // Absent/invalid identity fails closed before any comparison could pass on blank expectations.
        check(identityOk) { "REFUSED: trusted identity not provisioned: $identityWhy" }
        // Signing material must never be serialized into a shared configuration/build cache.
        check(!configurationCacheRequested) {
            "REFUSED: release signing requires --no-configuration-cache"
        }
        check(!buildCacheEnabled) {
            "REFUSED: release signing requires --no-build-cache"
        }
        val missing = buildList {
            if (keystore == null) add("REELIO_RELEASE_KEYSTORE")
            if (keystorePassword == null) add("REELIO_RELEASE_KEYSTORE_PASSWORD")
            if (keyAlias == null) add("REELIO_RELEASE_KEY_ALIAS")
            if (keyPassword == null) add("REELIO_RELEASE_KEY_PASSWORD")
        }
        check(missing.isEmpty()) { "REFUSED: missing release signing inputs: ${missing.joinToString()}" }

        // The store must be an existing readable regular file outside the repository, and must not be
        // the Android debug keystore (a copied/renamed debug key is caught by certificate
        // verification in T07).
        val store = try {
            File(requireNotNull(keystore)).canonicalFile
        } catch (failure: Exception) {
            error("REFUSED: REELIO_RELEASE_KEYSTORE is not a usable path")
        }
        check(store.isFile && store.canRead()) {
            "REFUSED: REELIO_RELEASE_KEYSTORE must be an existing readable regular file"
        }
        check(!store.path.startsWith(root + File.separator)) {
            "REFUSED: REELIO_RELEASE_KEYSTORE must live outside the repository"
        }
        val debugKeystore = File(home, ".android/debug.keystore").canonicalPath
        check(store.path != debugKeystore) {
            "REFUSED: the Android debug keystore is not an approved production signer"
        }

        check(effectiveProject == productionProjectId) {
            "REFUSED: effective Firebase project is not the production project"
        }
        check(effectiveAppId == productionAppId) {
            "REFUSED: effective Firebase application id is not the production app"
        }
        check(effectiveWorker == productionWorkerUrl) {
            "REFUSED: effective Worker origin is not the production Worker"
        }
        check(effectiveGoogleWebClientId == productionGoogleWebClientId) {
            "REFUSED: effective Google Web client id is not the production client"
        }
        check(effectiveApiKey.isNotBlank()) { "REFUSED: missing Firebase client configuration" }
        check(activation) { "REFUSED: REELIO_PRODUCTION_ACTIVATION is not explicitly true" }
        check(!hermetic) { "REFUSED: hermetic validation is enabled" }
        check(!isolated) { "REFUSED: isolated validation is enabled" }
        check(stagingRunId.isBlank() && stagingTargetHash.isBlank()) {
            "REFUSED: staging run lease/hash present in a production release"
        }
        check(stagingManifest == null) {
            "REFUSED: a staging target manifest is supplied to a production release"
        }
        println("production release inputs verified: identity, activation, signer presence and isolation gates")
    }
}

tasks.register("verifyProductionReleaseConfiguration") {
    dependsOn("generateReleaseBuildConfig")
    val configFile = releaseBuildConfigFile
    val identityOk = trustedIdentityProvisioned
    val identityWhy = trustedIdentityRefusal
    doLast {
        check(identityOk) { "REFUSED: trusted identity not provisioned: $identityWhy" }
        val file = configFile.get().asFile
        check(file.isFile) { "REFUSED: generated release BuildConfig not found" }
        val text = file.readText()
        fun stringValue(field: String): String =
            Regex("""\b$field\s*=\s*"([^"]*)"""").find(text)?.groupValues?.get(1)
                ?: throw IllegalStateException("REFUSED: $field missing from generated release BuildConfig")
        fun booleanValue(field: String): Boolean =
            when (Regex("""\b$field\s*=\s*(true|false)""").find(text)?.groupValues?.get(1)) {
                "true" -> true
                "false" -> false
                else -> throw IllegalStateException("REFUSED: $field missing from generated release BuildConfig")
            }

        check(stringValue("FIREBASE_PROJECT_ID") == productionProjectId) {
            "REFUSED: generated release FIREBASE_PROJECT_ID is not the production project"
        }
        check(stringValue("FIREBASE_APPLICATION_ID") == productionAppId) {
            "REFUSED: generated release FIREBASE_APPLICATION_ID is not the production app"
        }
        check(stringValue("REELIO_WORKER_URL") == productionWorkerUrl) {
            "REFUSED: generated release REELIO_WORKER_URL is not the production Worker"
        }
        check(stringValue("GOOGLE_WEB_CLIENT_ID") == productionGoogleWebClientId) {
            "REFUSED: generated release GOOGLE_WEB_CLIENT_ID is not the production client"
        }
        check(stringValue("FIREBASE_API_KEY").isNotBlank()) {
            "REFUSED: generated release has no Firebase client configuration"
        }
        check(stringValue("REELIO_STAGING_RUN_ID").isEmpty() &&
            stringValue("REELIO_STAGING_TARGET_HASH").isEmpty()) {
            "REFUSED: generated release carries staging run lease facts"
        }
        check(booleanValue("REELIO_PRODUCTION_ACTIVATION")) {
            "REFUSED: generated release does not explicitly activate production"
        }
        check(!booleanValue("DEBUG")) { "REFUSED: generated release is debuggable" }
        check(!booleanValue("HERMETIC_VALIDATION")) {
            "REFUSED: generated release is a hermetic validation artifact"
        }
        check(!booleanValue("REELIO_STAGING_ISOLATED")) {
            "REFUSED: generated release is an isolated staging artifact"
        }
        println(
            "production release configuration verified: " +
                "$productionProjectId/$productionAppId ROOM activation=true debug=false staging=false"
        )
    }
}

// Owner decision A: fixture self-test of the strict trusted-identity parser. Synthetic identities
// only; no real identifier appears here. Run with ./gradlew :app:verifyTrustedIdentityParsing.
tasks.register("verifyTrustedIdentityParsing") {
    doLast {
        val valid = """
            {"schemaVersion":1,
             "production":{"projectId":"reelio-production","firebaseAppId":"1:123456789012:android:0123456789abcdef","workerUrl":"https://reelio-r2-production.example.workers.dev","googleWebClientId":"123456789012-abc.apps.googleusercontent.com"},
             "stagingDenyList":{"existingProjectNumber":"123456789012","existingFirebaseAppId":"1:123456789012:android:fedcba9876543210","existingAccountWorkerSuffix":"example.workers.dev"}}
        """.trimIndent()
        check(parseTrustedIdentity(valid) is IdentityLoad.Valid) { "a complete valid identity must parse" }
        val dupTop = valid.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1")
        check(parseTrustedIdentity(dupTop) is IdentityLoad.Invalid) { "duplicate top-level key must refuse" }
        val dupNested = valid.replace("\"projectId\":\"reelio-production\"", "\"projectId\":\"reelio-production\",\"projectId\":\"x\"")
        check(parseTrustedIdentity(dupNested) is IdentityLoad.Invalid) { "duplicate nested key must refuse" }
        check(parseTrustedIdentity("{") is IdentityLoad.Invalid) { "malformed JSON must refuse" }
        check(parseTrustedIdentity("$valid trailing") is IdentityLoad.Invalid) { "trailing content must refuse" }
        val incomplete = valid.replace(",\"googleWebClientId\":\"123456789012-abc.apps.googleusercontent.com\"", "")
        check(parseTrustedIdentity(incomplete) is IdentityLoad.Invalid) { "incomplete production section must refuse" }
        val unknown = valid.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"extra\":\"x\"")
        check(parseTrustedIdentity(unknown) is IdentityLoad.Invalid) { "unknown top-level key must refuse" }
        val wrongType = valid.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\"")
        check(parseTrustedIdentity(wrongType) is IdentityLoad.Invalid) { "wrong schemaVersion type must refuse" }
        val blank = valid.replace("\"workerUrl\":\"https://reelio-r2-production.example.workers.dev\"", "\"workerUrl\":\"\"")
        check(parseTrustedIdentity(blank) is IdentityLoad.Invalid) { "blank required value must refuse" }
        check(parseTrustedIdentity("[]") is IdentityLoad.Invalid) { "non-object root must refuse" }
        println("trusted-identity parser verified: valid/duplicate/malformed/incomplete/unknown/wrong-type/blank/root")
    }
}

// Wire the gates into the actual packaging graph. `matching(...).configureEach` is lazy, so the
// Android variant tasks that are registered after this script evaluates are still covered.
tasks.matching { it.name == "validateSigningRelease" }.configureEach {
    dependsOn("validateProductionReleaseInputs")
}
tasks.matching {
    it.name in setOf("packageRelease", "packageReleaseBundle", "signReleaseBundle", "assembleRelease", "bundleRelease")
}.configureEach {
    dependsOn("validateProductionReleaseInputs")
}
tasks.matching {
    it.name in setOf("packageRelease", "packageReleaseBundle", "signReleaseBundle", "assembleRelease", "bundleRelease")
}.configureEach {
    dependsOn("verifyProductionReleaseConfiguration")
}

dependencies {
    constraints {
        implementation("com.google.guava:guava:33.7.2-android") {
            because("Fix GHSA-xxph-c9ww-hj94 in transitive Guava")
        }
    }
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    testImplementation("org.json:json:20250517")
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockwebserver)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.mockwebserver)
    androidTestImplementation(libs.androidx.room.testing)

    // Firebase Auth + Firestore are the production data path: they must be linkable from `main` and ship
    // in release. WorkManager stays debug-scoped until the release sync scheduler is verified.
    implementation(platform("com.google.firebase:firebase-bom:34.7.0"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    // Credential Manager is the current supported Android credential surface. The Google ID-token
    // helper is the only supported way to obtain the token that Firebase exchanges for a principal.
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.googleid)
    debugImplementation("androidx.work:work-runtime-ktx:2.10.5")
    androidTestImplementation("androidx.work:work-testing:2.10.5")

    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

// Plain JVM tests need OkHttp's bundled public-suffix data, not Android context/assets.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module(libs.okhttp.get().module.toString()))
            .using(module(libs.okhttpJvm.get().toString()))
            .because("JVM unit tests do not initialize Android's public-suffix asset loader")
    }
}

// Capture opt-in live properties during configuration for configuration-cache compatibility.
val liveProperties = providers.gradlePropertiesPrefixedBy("live").get()
    .filterKeys { it == "live" || it.startsWith("live.") }
tasks.withType<Test>().configureEach {
    if (liveProperties["live"] != "true") exclude("**/*LiveTest.class")
    systemProperties(liveProperties)
    systemProperty("extraction.liveMetricsDir", layout.buildDirectory.dir("live-metrics").get().asFile.absolutePath)
}

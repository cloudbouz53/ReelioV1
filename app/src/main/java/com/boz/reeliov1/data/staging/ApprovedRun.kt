package com.boz.reeliov1.data.staging

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * The owner-approved, non-secret run lease (I2).
 *
 * Installed into app-private storage by the hardened host runner via stdin before the first launch; it
 * binds this build + device + run + grant to a validity window. It is a *trusted test-harness input*,
 * not protection against a malicious debug-device owner: its purpose is to make "no approval / wrong
 * run / expired window" a refusal at startup rather than a silent cloud connection.
 *
 * All fields are non-secret. UIDs are synthetic test identities; no token, key, credential or grant
 * content appears here.
 */
data class ApprovedRun(
    val schemaVersion: Int,
    val targetHash: String,
    val runId: String,
    val allowedUids: Set<String>,
    val deviceIdentity: String,
    val grantHash: String,
    val notBeforeEpochMs: Long,
    val notAfterEpochMs: Long,
) {
    fun validAt(nowEpochMs: Long): Boolean = nowEpochMs in notBeforeEpochMs..notAfterEpochMs

    fun admitsUid(uid: String): Boolean = uid in allowedUids

    companion object {
        private val KEYS = setOf(
            "schemaVersion", "targetHash", "runId", "allowedUids", "deviceIdentity",
            "grantHash", "notBeforeEpochMs", "notAfterEpochMs",
        )

        /**
         * Strict parser: unknown/missing/mistyped fields, malformed numbers, string-encoded epochs and
         * blank identifiers yield `null`, never a partial lease. A `null` result is exactly the "no
         * approval" state the startup fence refuses.
         */
        fun parse(json: String): ApprovedRun? = runCatching {
            val root = Json.parseToJsonElement(json).jsonObject
            if (root.keys != KEYS) return null

            fun text(name: String): String? {
                val primitive = root.getValue(name).jsonPrimitive
                if (!primitive.isString || primitive.content.isBlank()) return null
                return primitive.content
            }

            val schemaVersionPrimitive = root.getValue("schemaVersion").jsonPrimitive
            if (schemaVersionPrimitive.isString || schemaVersionPrimitive.longOrNull != 1L) return null

            fun epoch(name: String): Long? {
                val primitive = root.getValue(name).jsonPrimitive
                if (primitive.isString) return null
                return primitive.longOrNull
            }

            val before = epoch("notBeforeEpochMs") ?: return null
            val after = epoch("notAfterEpochMs") ?: return null

            val uids = root.getValue("allowedUids").jsonArray
                .mapNotNull { element ->
                    val primitive = element.jsonPrimitive
                    if (!primitive.isString || primitive.content.isBlank()) null else primitive.content
                }
                .toSet()
            if (uids.isEmpty()) return null

            ApprovedRun(
                schemaVersion = 1,
                targetHash = text("targetHash") ?: return null,
                runId = text("runId") ?: return null,
                allowedUids = uids,
                deviceIdentity = text("deviceIdentity") ?: return null,
                grantHash = text("grantHash") ?: return null,
                notBeforeEpochMs = before,
                notAfterEpochMs = after,
            )
        }.getOrNull()
    }
}
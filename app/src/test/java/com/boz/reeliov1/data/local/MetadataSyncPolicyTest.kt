package com.boz.reeliov1.data.local

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MetadataSyncPolicyTest {
    private fun payload(vararg values: Pair<String, String>) = buildJsonObject { values.forEach { (k, v) -> put(k, v) } }
    private val reel = payload("title" to "User label", "originalUrl" to "https://example.invalid/reel", "platform" to "other")
    @Test fun supportedMetadataOnly() {
        MetadataSyncPolicy.validate("reels", "r", reel)
        MetadataSyncPolicy.validate("categories", "c", payload("name" to "Label"))
        MetadataSyncPolicy.validate("notes", "n", payload("reelId" to "r"))
        MetadataSyncPolicy.validate("memberships", "r", buildJsonObject { put("reelId", "r"); put("categoryId", JsonNull) })
        MetadataSyncPolicy.validate("reels", "r", buildJsonObject {}, true)
    }
    @Test fun forbiddenContentRejectedForEveryEntity() {
        val valid = mapOf("reels" to reel, "categories" to payload("name" to "Label"),
            "notes" to payload("reelId" to "r"), "memberships" to payload("reelId" to "r", "categoryId" to "c"))
        for ((kind, base) in valid) for (field in listOf("text", "body", "transcriptJson", "summary", "processingJson", "mediaJson", "accessToken", "signedUrl")) {
            val candidate = JsonObject(base + (field to JsonPrimitive("PRIVATE")))
            assertTrue("$kind/$field", runCatching { MetadataSyncPolicy.validate(kind, "r", candidate) }.isFailure)
        }
    }
    @Test fun credentialsAndQueryUrlsRejected() {
        for (url in listOf("https://example.invalid/r?token=private", "https://user:secret@example.invalid/r", "https://example.invalid/r#private", "http://example.invalid/r", "https://example.invalid/r?")) {
            assertTrue(url, runCatching { MetadataSyncPolicy.validate("reels", "r", JsonObject(reel + ("originalUrl" to JsonPrimitive(url)))) }.isFailure)
        }
    }
    @Test fun utf8BoundsAndTypesAreStrict() {
        MetadataSyncPolicy.validate("categories", "c", payload("name" to "é".repeat(128)))
        assertTrue(runCatching { MetadataSyncPolicy.validate("categories", "c", payload("name" to "é".repeat(129))) }.isFailure)
        assertTrue(runCatching { MetadataSyncPolicy.validate("categories", "c", buildJsonObject { put("name", 1) }) }.isFailure)
        assertTrue(runCatching { MetadataSyncPolicy.validate("aliases", "a", buildJsonObject {}) }.isFailure)
        assertTrue(runCatching { MetadataSyncPolicy.validate("notes", "n", payload("reelId" to "../other")) }.isFailure)
    }
}

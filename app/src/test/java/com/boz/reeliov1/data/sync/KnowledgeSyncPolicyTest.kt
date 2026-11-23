package com.boz.reeliov1.data.sync

import kotlinx.serialization.json.*
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the full knowledge payload.
 *
 * These assert on `IllegalArgumentException` because a validation failure is a *permanent* protocol
 * rejection: the outbox records it as terminal rather than retrying forever. So a test that merely
 * expects "some failure" would be too weak — the budget tests below prove the ceiling is real.
 */
class KnowledgeSyncPolicyTest {

    private val uid = "firebase-uid-abc"
    private val entityId = "reel_1"

    private fun overflow(
        owner: String = uid,
        kind: R2ObjectKey.Kind = R2ObjectKey.Kind.CONTENT,
        mime: String = "text/plain",
        bytes: Long = 1024,
        sha: String = "a".repeat(64)
    ): JsonObject = buildJsonObject {
        put("objectKey", R2ObjectKey.allocate(owner, kind, entityId, mime).value)
        put("mime", mime)
        put("sizeBytes", bytes)
        put("sha256", sha)
    }

    private fun base(): JsonObject = buildJsonObject {
        put("schemaVersion", KnowledgeSyncPolicy.SCHEMA_VERSION)
        put("title", "A reel")
        put("originalUrl", "https://www.instagram.com/reel/abc")
        put("platform", "instagram")
        put("createdAtMs", 1_700_000_000_000L)
    }

    private fun JsonObject.with(key: String, value: JsonElement): JsonObject =
        JsonObject(toMutableMap().also { it[key] = value })

    private fun outcome(payload: JsonObject) =
        runCatching { KnowledgeSyncPolicy.validate(uid, entityId, payload) }

    private fun accepts(payload: JsonObject): Boolean = outcome(payload).isSuccess

    private fun rejects(payload: JsonObject): Boolean = outcome(payload).isFailure

    /** Diagnostic only: the stable rejection code, so a failing assertion names the broken rule. */
    private fun why(payload: JsonObject): String =
        outcome(payload).exceptionOrNull()?.let { it.message ?: it.toString() } ?: "ACCEPTED"

    @Test
    fun minimalRecordIsValid() {
        assertTrue(accepts(base()))
    }

    @Test
    fun completeKnowledgeRecordIsValid() {
        val full = base()
            .with("processing", buildJsonObject {
                put("status", "COMPLETED"); put("version", 3); put("stage", "summary")
                put("models", buildJsonObject { put("en", "llama-3") })
            })
            .with("summary", buildJsonObject { put("ar", "ملخص"); put("en", "A summary") })
            .with("explanation", buildJsonObject { put("en", "Because it matters.") })
            .with("keyPoints", buildJsonArray {
                add(buildJsonObject { put("ar", "نقطة"); put("en", "A point") })
            })
            .with("actionItems", buildJsonArray {
                add(buildJsonObject { put("en", "Do the thing") })
            })
            .with("tags", buildJsonArray { add("productivity"); add("design") })
            .with("media", buildJsonArray {
                add(buildJsonObject {
                    val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, entityId, "video/mp4")
                    put("kind", "video"); put("objectKey", key.value); put("mime", "video/mp4")
                    put("sizeBytes", 10_485_760L); put("sha256", "b".repeat(64))
                })
            })
            .with("transcript", JsonPrimitive("Hello and welcome."))
            .with("notes", buildJsonArray {
                add(buildJsonObject { put("id", "note_1"); put("text", "My note body") })
            })
        assertTrue(why(full), accepts(full))
    }

    @Test
    fun unknownOrMissingFieldsAreRejected() {
        assertTrue(rejects(base().with("transcriptJson", JsonPrimitive("raw room column"))))
        assertTrue(rejects(JsonObject(base().toMutableMap().also { it.remove("title") })))
        assertTrue(rejects(JsonObject(base().toMutableMap().also { it.remove("platform") })))
    }

    @Test
    fun schemaVersionMustBeCurrent() {
        assertTrue(rejects(base().with("schemaVersion", JsonPrimitive(1))))
        assertTrue(rejects(base().with("schemaVersion", JsonPrimitive("2"))))
    }

    @Test
    fun platformAndTimestampsAreClosedSets() {
        assertTrue(rejects(base().with("platform", JsonPrimitive("myspace"))))
        assertTrue(rejects(base().with("createdAtMs", JsonPrimitive(-1))))
        assertTrue(rejects(base().with("createdAtMs", JsonPrimitive("1700000000000"))))
    }

    @Test
    fun signedOrCredentialBearingUrlsAreRejected() {
        // A presigned R2 URL is a bearer capability that expires; it must never become a stored id.
        assertTrue(rejects(base().with("originalUrl",
            JsonPrimitive("https://b.r2.cloudflarestorage.com/u/x/video/a.mp4?X-Amz-Signature=abc"))))
        assertTrue(rejects(base().with("originalUrl", JsonPrimitive("http://example.com/a"))))
        assertTrue(rejects(base().with("originalUrl", JsonPrimitive("https://user:pw@example.com/a"))))
    }

    @Test
    fun oversizedInlineContentMustBecomeAnOverflowReference() {
        val huge = "x".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1)
        assertTrue(rejects(base().with("summary", buildJsonObject { put("en", huge) })))

        // The same content, spilled to R2, is accepted — this is the tier boundary working.
        val spilled = base().with("summary", buildJsonObject { put("en", overflow()) })
        assertTrue(accepts(spilled))
    }

    @Test
    fun inlineContentAtExactlyTheBudgetIsAccepted() {
        val exact = "x".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES)
        assertTrue(accepts(base().with("summary", buildJsonObject { put("en", exact) })))
    }

    @Test
    fun overflowReferencesCannotPointAtAnotherUsersObject() {
        val foreign = overflow(owner = "someone-else")
        assertTrue(rejects(base().with("summary", buildJsonObject { put("en", foreign) })))
        assertTrue(rejects(base().with("transcript", foreign)))
        assertTrue(rejects(base().with("notes", buildJsonArray {
            add(buildJsonObject { put("id", "n1"); put("text", foreign) })
        })))
    }

    @Test
    fun overflowReferencesRequireAnIntegrityChecksumAndBoundedSize() {
        assertTrue(rejects(base().with("summary", buildJsonObject {
            put("en", overflow(sha = "A".repeat(64)))
        })))
        assertTrue(rejects(base().with("summary", buildJsonObject {
            put("en", overflow(bytes = KnowledgeSyncPolicy.MAX_OBJECT_BYTES + 1))
        })))
        assertTrue(rejects(base().with("summary", buildJsonObject {
            put("en", overflow(bytes = -1))
        })))
    }

    @Test
    fun overflowMimeMustMatchTheDeclaredKind() {
        val videoKey = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, entityId, "video/mp4")
        assertTrue(rejects(base().with("transcript", buildJsonObject {
            put("objectKey", videoKey.value); put("mime", "application/pdf")
            put("sizeBytes", 10); put("sha256", "c".repeat(64))
        })))
    }

    @Test
    fun mediaReferencesAreOwnerScopedAndUnique() {
        val foreign = buildJsonObject {
            val key = R2ObjectKey.allocate("someone-else", R2ObjectKey.Kind.IMAGE, "img", "image/png")
            put("kind", "image"); put("objectKey", key.value); put("mime", "image/png")
            put("sizeBytes", 2048); put("sha256", "d".repeat(64))
        }
        assertTrue(rejects(base().with("media", buildJsonArray { add(foreign) })))

        val own = buildJsonObject {
            val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.IMAGE, "img", "image/png")
            put("kind", "image"); put("objectKey", key.value); put("mime", "image/png")
            put("sizeBytes", 2048); put("sha256", "d".repeat(64))
        }
        assertTrue(accepts(base().with("media", buildJsonArray { add(own) })))
        assertTrue(rejects(base().with("media", buildJsonArray { add(own); add(own) })))
    }

    @Test
    fun tagsRejectDuplicatesAndOversizeValues() {
        assertTrue(rejects(base().with("tags", buildJsonArray { add("design"); add("design") })))
        assertTrue(rejects(base().with("tags", buildJsonArray { add("x".repeat(65)) })))
        assertTrue(rejects(base().with("tags", buildJsonArray { add("") })))
        assertTrue(rejects(base().with("tags", buildJsonArray {
            repeat(KnowledgeSyncPolicy.MAX_TAGS + 1) { add("t$it") }
        })))
    }

    @Test
    fun collectionSizesAreBounded() {
        assertTrue(rejects(base().with("keyPoints", buildJsonArray {
            repeat(KnowledgeSyncPolicy.MAX_KEY_POINTS + 1) {
                add(buildJsonObject { put("en", "p$it") })
            }
        })))
        assertTrue(rejects(base().with("notes", buildJsonArray {
            repeat(KnowledgeSyncPolicy.MAX_NOTES + 1) {
                add(buildJsonObject { put("id", "n$it"); put("text", "t") })
            }
        })))
    }

    @Test
    fun noteIdsAreStableUniqueIdentifiers() {
        assertTrue(rejects(base().with("notes", buildJsonArray {
            add(buildJsonObject { put("id", "../x"); put("text", "t") })
        })))
        assertTrue(rejects(base().with("notes", buildJsonArray {
            add(buildJsonObject { put("id", "n1"); put("text", "t") })
            add(buildJsonObject { put("id", "n1"); put("text", "u") })
        })))
    }

    @Test
    fun wholePayloadBudgetIsEnforced() {
        // Many individually-legal values that together exceed the document budget must be refused,
        // otherwise a record could pass every field check and still overflow the Firestore limit.
        val chunk = "y".repeat(KnowledgeSyncPolicy.INLINE_TEXT_BYTES)
        val fat = base()
            .with("summary", JsonObject(mapOf("ar" to JsonPrimitive(chunk), "en" to JsonPrimitive(chunk))))
            .with("explanation", JsonObject(mapOf("ar" to JsonPrimitive(chunk), "en" to JsonPrimitive(chunk))))
            .with("transcript", JsonObject(mapOf("ar" to JsonPrimitive(chunk), "en" to JsonPrimitive(chunk))))
        assertTrue(rejects(fat))
    }

    @Test
    fun transcriptOverflowIsTheSanctionedPathForLongTranscripts() {
        // A real transcript runs to hundreds of KiB; the only legal encoding is an R2 reference.
        val longTranscript = base().with("transcript", overflow(
            kind = R2ObjectKey.Kind.TRANSCRIPT, mime = "application/json", bytes = 900_000
        ))
        assertTrue(why(longTranscript), accepts(longTranscript))
        assertTrue(rejects(base().with("transcript", JsonPrimitive("x".repeat(
            KnowledgeSyncPolicy.INLINE_TEXT_BYTES + 1
        )))))
    }

    @Test
    fun tombstoneCarriesNoPayload() {
        assertTrue(runCatching { KnowledgeSyncPolicy.validate(uid, entityId, buildJsonObject {}, deleted = true) }.isSuccess)
        assertTrue(runCatching {
            KnowledgeSyncPolicy.validate(uid, entityId, base(), deleted = true)
        }.isFailure)
        assertTrue(KnowledgeSyncPolicy.isTombstone(buildJsonObject {}))
        assertFalse(KnowledgeSyncPolicy.isTombstone(base()))
    }

    @Test
    fun entityIdMustBeAProtocolIdentifier() {
        listOf("../x", "", "a/b", "x".repeat(129)).forEach { bad ->
            assertTrue(bad, runCatching {
                KnowledgeSyncPolicy.validate(uid, bad, base())
            }.isFailure)
        }
    }

    @Test
    fun processingStatusAndVersionAreBounded() {
        assertTrue(rejects(base().with("processing", buildJsonObject {
            put("status", "DONE"); put("version", 1)
        })))
        assertTrue(rejects(base().with("processing", buildJsonObject {
            put("status", "COMPLETED"); put("version", 0)
        })))
    }

    // ---- related links (schema 4)

    private fun linksBlock(items: kotlinx.serialization.json.JsonArray = kotlinx.serialization.json.JsonArray(emptyList()), detection: String = "DONE") =
        buildJsonObject { put("detection", detection); put("items", items) }

    private fun linkItem(url: String = "https://widget.dev", id: String = "l1") = buildJsonObject {
        put("id", id); put("url", url); put("kind", "WEBSITE"); put("origin", "USER"); put("createdAtMs", 1L)
    }

    private fun v4(links: JsonElement? = linksBlock()) = JsonObject(
        base().toMutableMap().also { it["schemaVersion"] = JsonPrimitive(KnowledgeSyncPolicy.LINKS_SCHEMA_VERSION); if (links != null) it["links"] = links }
    )

    @Test fun linksSchemaWithAnEmptyOrFilledListIsValid() {
        assertTrue(why(v4()), accepts(v4()))
        assertTrue(accepts(v4(linksBlock(kotlinx.serialization.json.buildJsonArray { add(linkItem()) }))))
    }

    @Test fun linksFieldIsRejectedBelowTheLinksSchema() {
        assertTrue(rejects(base().with("links", linksBlock())))
    }

    @Test fun linksSchemaWithoutLinksIsRejected() {
        assertTrue(rejects(v4(links = null)))
    }

    /** Element contents are validated leniently on read (bad elements dropped), so one bad link never rejects a reel. */
    @Test fun linksStructureIsCheckedButElementContentsAreLeftToTheReader() {
        assertTrue(accepts(v4(linksBlock(kotlinx.serialization.json.buildJsonArray { add(linkItem("javascript:alert(1)")) }))))
        assertTrue(rejects(v4(JsonObject(linksBlock().toMutableMap().also { it["extra"] = JsonPrimitive(1) }))))
        assertTrue(rejects(v4(JsonObject(linksBlock().toMutableMap().also { it["items"] = JsonPrimitive("x") }))))
        assertTrue(rejects(v4(linksBlock(kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("x")) }))))
        assertTrue(rejects(v4(linksBlock(kotlinx.serialization.json.buildJsonArray { repeat(21) { add(linkItem("https://s$it.dev", "i$it")) } }))))
        assertTrue(rejects(v4(linksBlock(detection = "MAYBE"))))
    }

    @Test fun aVersionAboveTheLinksSchemaIsStillRejected() {
        assertTrue(rejects(JsonObject(v4().toMutableMap().also { it["schemaVersion"] = JsonPrimitive(KnowledgeSyncPolicy.MAX_SCHEMA_VERSION + 1) })))
    }
}

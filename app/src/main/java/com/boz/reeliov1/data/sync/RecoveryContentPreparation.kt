package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryActionStates
import com.boz.reeliov1.data.local.RecoveryReviewStatuses
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.SyncWirePolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * T05 — verified content and media preparation for a reserved recovery action.
 *
 * Everything here runs *outside* the clone transaction: it copies and hashes bytes, may read a
 * shared cloud object, and can be repeated after process death with the same reserved IDs. The
 * action is the pin: a blocked preparation retains its identity and reason, and the target channel
 * directory it created is protected from cleanup until the copy is acknowledged.
 */
class RecoveryContentPreparation(
    private val db: ReelioDatabase,
    private val store: FirebaseSyncStore,
    /** Null in release-like environments where local channel storage is unavailable. */
    private val channels: MediaChannels?,
    /** Null when no Worker is configured: a remote-only reference then cannot be declared recovered. */
    private val transfer: R2Transfer?,
    private val now: () -> Long = System::currentTimeMillis,
    private val access: RecoveryOwnerAccess = object : RecoveryOwnerAccess {
        override suspend fun <T> access(block: suspend () -> T): T = store.guardedUnfenced(block)
    }
) {
    sealed interface PreparationResult {
        data class Prepared(val content: PreparedRecoveryContent) : PreparationResult
        data class Blocked(val code: String) : PreparationResult
    }

    data class PreparedMedia(
        val slot: String,
        val kind: String,
        val sha256: String,
        val mime: String,
        val sizeBytes: Long,
        /** LOCAL_COPY (bytes copied into the target channel) or SHARED_CLOUD (verified owner reference). */
        val provenance: String,
        val objectKey: String?
    )

    data class PreparedRecoveryContent(
        val actionId: String,
        val reviewId: String,
        val sourceReelId: String,
        val targetReelId: String,
        val noteIdMapJson: String,
        val media: List<PreparedMedia>,
        val manifestJson: String
    )

    private data class Input(
        val reviewId: String,
        val sourceReelId: String,
        val targetReelId: String,
        val noteIdMapJson: String,
        val content: JsonObject,
        val shapeBlock: String?
    )

    suspend fun prepare(reviewId: String, actionId: String): PreparationResult {
        val input = access.access {
            val dao = db.recoveryDao()
            val review = dao.review(uid(), reviewId) ?: return@access null
            val action = dao.action(uid(), actionId) ?: return@access null
            if (action.reviewId != reviewId || review.status != RecoveryReviewStatuses.OPEN) return@access null
            if (action.state !in setOf(RecoveryActionStates.PREPARED, RecoveryActionStates.BLOCKED)) return@access null
            val content = RecoveryReviewCodec.decode(review)
            Input(
                reviewId = reviewId,
                sourceReelId = action.sourceReelId,
                targetReelId = action.targetReelId,
                noteIdMapJson = action.noteIdMapJson,
                content = content,
                shapeBlock = validateShape(content, action.targetReelId, action.noteIdMapJson)
            )
        } ?: return blocked(actionId, "STALE_ACTION")

        input.shapeBlock?.let { return blocked(actionId, it) }

        val prepared = mutableListOf<PreparedMedia>()
        val mediaJson = (input.content["reel"] as? JsonObject)?.get("mediaJson")?.let {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
        }
        for (slot in MediaSlot.entries) {
            when (val outcome = prepareSlot(input.sourceReelId, input.targetReelId, slot, mediaJson)) {
                is SlotOutcome.Done -> prepared += outcome.media
                is SlotOutcome.Blocked -> return blocked(actionId, outcome.code)
            }
        }

        val manifest = buildJsonObject {
            put("version", 1)
            put("actionId", actionId)
            put("reviewId", input.reviewId)
            put("sourceReelId", input.sourceReelId)
            put("targetReelId", input.targetReelId)
            put("preparedAtMs", now())
            put("media", buildJsonArray {
                prepared.forEach { media ->
                    add(buildJsonObject {
                        put("slot", media.slot); put("kind", media.kind); put("sha256", media.sha256)
                        put("mime", media.mime); put("sizeBytes", media.sizeBytes)
                        put("provenance", media.provenance); put("objectKey", media.objectKey)
                    })
                }
            })
        }.toString()
        val persisted = access.access {
            db.recoveryDao().updatePreparation(
                uid(), actionId, listOf(RecoveryActionStates.PREPARED, RecoveryActionStates.BLOCKED),
                RecoveryActionStates.PREPARED, null, manifest, now()
            ) == 1
        }
        if (!persisted) return PreparationResult.Blocked("STALE_ACTION")
        return PreparationResult.Prepared(
            PreparedRecoveryContent(actionId, input.reviewId, input.sourceReelId, input.targetReelId, input.noteIdMapJson, prepared, manifest)
        )
    }

    // ------------------------------------------------------------------ media

    private sealed interface SlotOutcome {
        data class Done(val media: PreparedMedia) : SlotOutcome
        data class Blocked(val code: String) : SlotOutcome
    }

    private suspend fun prepareSlot(sourceReelId: String, targetReelId: String, slot: MediaSlot, mediaJson: String?): SlotOutcome {
        val scope = R2ObjectKey.ownerScopeOf(uid())
        val channel = channels
        val local = channel?.read(scope, sourceReelId, slot)
        if (local != null) {
            val length = local.file.length()
            if (length <= 0L) return SlotOutcome.Blocked("CONTENT_NOT_ON_DEVICE")
            if (length > slot.maxBytes) return SlotOutcome.Blocked("CONTENT_NOT_ON_DEVICE")
            val digest = sha256OfFile(local.file) ?: return SlotOutcome.Blocked("CONTENT_NOT_ON_DEVICE")
            val adopted = channel.adopt(uid(), targetReelId, listOf(slot to local))
            if (adopted is MediaAdoption.Failed) return SlotOutcome.Blocked(adopted.code)
            val stored = adopted as MediaAdoption.Stored
            // A Stored result with skipped slots is not full success (T05).
            if (stored.skipped.isNotEmpty() || stored.slots != 1) return SlotOutcome.Blocked("PARTIAL_MEDIA_COPY")
            val target = channel.read(scope, targetReelId, slot) ?: return SlotOutcome.Blocked("CONTENT_NOT_ON_DEVICE")
            if (target.file.length() != length || sha256OfFile(target.file) != digest || target.mime != local.mime) {
                return SlotOutcome.Blocked("CONTENT_DIGEST_MISMATCH")
            }
            return SlotOutcome.Done(PreparedMedia(slot.wire, slot.kind.wire, digest, local.mime, length, "LOCAL_COPY", null))
        }
        // No local channel bytes. A slot with no persisted reference is simply absent; a persisted
        // owned reference may be shared after a verified read, and offline/unverifiable it must
        // block rather than claim recovery.
        val reference = persistedReference(mediaJson, slot) ?: return SlotOutcome.Done(
            PreparedMedia(slot.wire, slot.kind.wire, "", "", 0L, "ABSENT", null)
        )
        val owned = runCatching { R2ObjectKey.parseOwned(uid(), reference.key) }.getOrNull()
            ?: return SlotOutcome.Blocked("CROSS_OWNER_OBJECT_REFERENCE")
        val transport = transfer ?: return SlotOutcome.Blocked("CONTENT_NOT_ON_DEVICE")
        val fetched = transport.get(owned, reference.sha256)
        return when (fetched) {
            is R2Transfer.Result.Retrieved -> {
                val digest = sha256HexOf(fetched.bytes)
                if (reference.sha256 != null && digest != reference.sha256.lowercase()) {
                    SlotOutcome.Blocked("CONTENT_DIGEST_MISMATCH")
                } else if (reference.size > 0L && fetched.bytes.size.toLong() != reference.size) {
                    SlotOutcome.Blocked("CONTENT_DIGEST_MISMATCH")
                } else if (!reference.mime.isNullOrBlank() && reference.mime != fetched.mime) {
                    SlotOutcome.Blocked("CONTENT_DIGEST_MISMATCH")
                } else {
                    SlotOutcome.Done(PreparedMedia(slot.wire, slot.kind.wire, digest, fetched.mime, fetched.bytes.size.toLong(), "SHARED_CLOUD", owned.value))
                }
            }
            R2Transfer.Result.AuthRequired -> SlotOutcome.Blocked("AUTH_REQUIRED")
            R2Transfer.Result.Gone -> SlotOutcome.Blocked("OBJECT_GONE")
            is R2Transfer.Result.Corrupt -> SlotOutcome.Blocked("CONTENT_DIGEST_MISMATCH")
            is R2Transfer.Result.Refused -> SlotOutcome.Blocked(fetched.code)
            is R2Transfer.Result.Retryable -> SlotOutcome.Blocked("CONTENT_NOT_ON_DEVICE")
            is R2Transfer.Result.Stored -> SlotOutcome.Blocked("CONTENT_NOT_ON_DEVICE")
        }
    }

    private data class MediaReference(val key: String, val mime: String?, val size: Long, val sha256: String?)

    /** The Room `mediaJson` shape: `{slot: {state:PERSISTED, persistent:{object_key,...}}}`. */
    private fun persistedReference(mediaJson: String?, slot: MediaSlot): MediaReference? {
        if (mediaJson.isNullOrBlank()) return null
        val root = runCatching { JSONObject(mediaJson) }.getOrNull() ?: return null
        val entry = root.optJSONObject(slot.wire) ?: return null
        // Writers use the canonical lowercase `"persisted"` (MediaWire/RoomKnowledgeMapper/ReelDto).
        // Accept the legacy uppercase spelling for historical rows, but never invent a reference for
        // any other state.
        if (entry.optString("state").lowercase() != "persisted") return null
        val persistent = entry.optJSONObject("persistent") ?: return null
        val key = persistent.optString("object_key").takeIf { it.isNotBlank() } ?: return null
        val sha = persistent.optString("sha256").takeIf { it.isNotBlank() && it != "null" }
        return MediaReference(
            key = key,
            mime = persistent.optString("mime_type").takeIf { it.isNotBlank() },
            size = persistent.optLong("size_bytes", 0L),
            sha256 = sha
        )
    }

    // ------------------------------------------------------------------ shape

    /**
     * Rebuilds the exact rows the clone would insert and runs the production mapper over them. This
     * is the *source-to-target completeness* check the plan requires: a new target has no base, so
     * `KnowledgeContentCompleteness`'s base-null fast path cannot prove that cloning retained all
     * reviewed content.
     */
    private suspend fun validateShape(content: JsonObject, targetReelId: String, noteIdMapJson: String): String? {
        val reelJson = content["reel"] as? JsonObject ?: return "ORPHAN_SOURCE_MISSING"
        val reel = reelJson.toReel(targetReelId) ?: return "MALFORMED_SNAPSHOT"
        val map = runCatching { Json.parseToJsonElement(noteIdMapJson).jsonObject }.getOrNull()
            ?: return "MALFORMED_ACTION"
        val entries = (map["notes"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: return "MALFORMED_ACTION"
        val roomNotes = (content["notes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val deviceNotes = (content["deviceNotes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        fun body(source: String, id: String, text: String, deleted: Boolean): NoteEntity? {
            val entry = entries.firstOrNull {
                it["namespace"]?.jsonPrimitive?.content == source && it["sourceId"]?.jsonPrimitive?.content == id
            } ?: return null
            val targetId = entry["targetId"]?.jsonPrimitive?.content ?: return null
            return NoteEntity(targetId, targetReelId, reel.userId, text, 0L, 0L, if (deleted) 0L else null, SyncStates.PENDING, 0, 1)
        }
        val notes = buildList {
            roomNotes.forEach { note ->
                val id = note["id"]?.jsonPrimitive?.content ?: return@forEach
                val text = (note["text"] as? JsonPrimitive)?.content ?: ""
                body("room", id, text, note["deletedAtMs"] != null && note["deletedAtMs"] != JsonNull)?.let(::add)
            }
            val roomTargets = roomNotes.mapNotNull { note ->
                val id = note["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                entries.firstOrNull { it["namespace"]?.jsonPrimitive?.content == "room" && it["sourceId"]?.jsonPrimitive?.content == id }
                    ?.get("targetId")?.jsonPrimitive?.content
            }.toSet()
            deviceNotes.forEach { note ->
                val id = note["id"]?.jsonPrimitive?.content ?: return@forEach
                val entry = entries.firstOrNull { it["namespace"]?.jsonPrimitive?.content == "device" && it["sourceId"]?.jsonPrimitive?.content == id } ?: return@forEach
                val targetId = entry["targetId"]?.jsonPrimitive?.content ?: return@forEach
                // A shared device body maps to the Room target; it is the same note, not a second one.
                if (targetId in roomTargets) return@forEach
                add(NoteEntity(targetId, targetReelId, reel.userId, (note["text"] as? JsonPrimitive)?.content ?: "", 0L, 0L, null, SyncStates.PENDING, 0, 1))
            }
        }
        val liveNotes = notes.count { it.deletedAtMs == null }
        if (liveNotes > KnowledgeSyncPolicy.MAX_NOTES) return "TOO_MANY_NOTES"
        val catalog = db.firebaseSyncDao().objects(uid()).associateBy { it.sha256 }
        val objects = RoomKnowledgeMapper.ObjectCatalog { digest ->
            catalog[digest]?.let { row ->
                runCatching { R2ObjectKey.parse(row.objectKey) }.getOrNull()?.let { key ->
                    RoomKnowledgeMapper.StoredObject(key, row.mime, row.sizeBytes, row.sha256)
                }
            }
        }
        return when (val outbound = RoomKnowledgeMapper.toPayload(reel, notes, objects)) {
            is RoomKnowledgeMapper.Outbound.Rejected -> outbound.code
            is RoomKnowledgeMapper.Outbound.Ready -> {
                val size = outbound.payload.toString().toByteArray(Charsets.UTF_8).size
                if (size > SyncWirePolicy.payloadCap(SyncWirePolicy.KNOWLEDGE)) "PAYLOAD_TOO_LARGE" else null
            }
            // Overflow/objects await the normal upload path; the bytes themselves are local rows.
            is RoomKnowledgeMapper.Outbound.NeedsObjects -> null
        }
    }

    private fun JsonObject.toReel(targetId: String): ReelEntity? = runCatching {
        ReelEntity(
            id = targetId,
            userId = getValue("userId").jsonPrimitive.content,
            platform = getValue("platform").jsonPrimitive.content,
            platformContentId = getValue("platformContentId").jsonPrimitive.content,
            canonicalIdentity = (this["canonicalIdentity"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
            contentType = getValue("contentType").jsonPrimitive.content,
            originalUrl = getValue("originalUrl").jsonPrimitive.content,
            canonicalUrl = (this["canonicalUrl"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
            metadataJson = getValue("metadataJson").jsonPrimitive.content,
            mediaJson = getValue("mediaJson").jsonPrimitive.content,
            transcriptJson = getValue("transcriptJson").jsonPrimitive.content,
            processingJson = getValue("processingJson").jsonPrimitive.content,
            schemaVersion = getValue("schemaVersion").jsonPrimitive.int,
            revision = 1L,
            createdAtMs = getValue("createdAtMs").jsonPrimitive.long,
            updatedAtMs = getValue("updatedAtMs").jsonPrimitive.long,
            deletedAtMs = null,
            syncState = SyncStates.PENDING,
            remoteVersion = 0,
            baseRemoteVersion = 0
        )
    }.getOrNull()

    // ------------------------------------------------------------------ helpers

    private suspend fun blocked(actionId: String, code: String): PreparationResult.Blocked {
        access.access {
            db.recoveryDao().updatePreparation(
                uid(), actionId, listOf(RecoveryActionStates.PREPARED, RecoveryActionStates.BLOCKED),
                RecoveryActionStates.BLOCKED, code, null, now()
            )
        }
        return PreparationResult.Blocked(code)
    }

    private fun uid(): String = store.uid

    private fun sha256OfFile(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()
}

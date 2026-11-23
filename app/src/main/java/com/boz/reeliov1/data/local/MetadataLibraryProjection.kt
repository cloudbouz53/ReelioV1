package com.boz.reeliov1.data.local

import kotlinx.serialization.json.*

/** Presence of device-local data, not a promise that a referenced media file is readable. */
sealed interface DeviceContent<out T> {
    data object UnavailableOnThisDevice : DeviceContent<Nothing>
    data class StoredLocally<T>(val value: T) : DeviceContent<T>
}

/** Never converted into a complete Reel: metadata synchronization is not content restoration. */
data class MetadataLibraryRecord(
    val kind: String,
    val id: String,
    val revision: Long,
    val payload: JsonObject,
    val pendingReason: String?,
    val local: LocalReelContent? = null,
    val noteBody: DeviceContent<String> = DeviceContent.UnavailableOnThisDevice
)

data class LocalReelContent(
    val transcript: DeviceContent<JsonElement>,
    /** Entire local metadata retained, including local AI output; never a wire payload. */
    val metadata: DeviceContent<JsonElement>,
    val processing: DeviceContent<JsonElement>,
    /** Local media metadata only. No URL resolver or download is performed by this projection. */
    val media: DeviceContent<JsonElement>,
    val aliases: List<ReelAliasEntity>
)

/**
 * Pure, non-mutating account projection. Remote bases and durable local overlays are separate from
 * local-only content; absent content is never replaced by placeholder transcripts, bodies or media.
 * The caller must supply rows from one consistent Room transaction and fence the session on return.
 * Local-only rows do not become remote metadata records (in particular, imports are not backfilled).
 */
object MetadataLibraryProjection {
    fun project(
        uid: String,
        bases: List<FirebaseBase>,
        drafts: List<FirebaseDraft>,
        reels: List<ReelEntity> = emptyList(),
        notes: List<NoteEntity> = emptyList(),
        aliases: List<ReelAliasEntity> = emptyList()
    ): List<MetadataLibraryRecord> {
        require(uid.isNotBlank())
        val localReels = reels.filter { it.userId == uid && it.deletedAtMs == null }.associateBy { it.id }
        val localNotes = notes.filter { it.userId == uid && it.deletedAtMs == null }.associateBy { it.id }
        val localAliases = aliases.filter { it.userId == uid }.groupBy { it.reelId }
        val baseByKey = bases.filter { it.uid == uid }.associateBy { it.kind to it.id }
        val draftByKey = drafts.filter { it.uid == uid }.associateBy { it.kind to it.id }
        return (baseByKey.keys + draftByKey.keys).sortedWith(compareBy({ it.first }, { it.second })).mapNotNull { key ->
            val base = baseByKey[key]
            val draft = draftByKey[key]
            // A confirmed terminal tombstone on the base, or an explicit deleted draft, dominates.
            // Dirty review drafts are retained in persistence/review, but never projected as live.
            if (base?.deleted == true || draft?.deleted == true) return@mapNotNull null
            val payload = Json.parseToJsonElement(draft?.payload ?: base!!.payload).jsonObject
            MetadataSyncPolicy.validate(key.first, key.second, payload, false)
            val reel = if (key.first == "reels") localReels[key.second] else null
            val local = if (key.first == "reels") LocalReelContent(
                stored(reel?.transcriptJson), stored(reel?.metadataJson),
                stored(reel?.processingJson), stored(reel?.mediaJson),
                if (reel == null) emptyList() else localAliases[key.second].orEmpty()
            ) else null
            val note = if (key.first == "notes") localNotes[key.second]?.takeIf {
                it.reelId == payload.getValue("reelId").jsonPrimitive.content
            } else null
            MetadataLibraryRecord(key.first, key.second, base?.revision ?: 0, payload, draft?.reason, local,
                note?.let { DeviceContent.StoredLocally(it.text) } ?: DeviceContent.UnavailableOnThisDevice)
        }
    }

    private fun stored(raw: String?): DeviceContent<JsonElement> {
        if (raw == null) return DeviceContent.UnavailableOnThisDevice
        val value = Json.parseToJsonElement(raw)
        if (value == JsonNull) return DeviceContent.UnavailableOnThisDevice
        require(value is JsonObject) { "MALFORMED_LOCAL_CONTENT" }
        return DeviceContent.StoredLocally(value)
    }
}

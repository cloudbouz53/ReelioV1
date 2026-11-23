package com.boz.reeliov1.data.local

import com.boz.reeliov1.data.library.Category
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelDto
import com.boz.reeliov1.data.library.ReelNote
import com.boz.reeliov1.data.library.RelatedLinksCodec
import com.boz.reeliov1.data.local.importer.LegacyMapper
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/**
 * Room rows <-> product models. Reads go through [ReelDto] so a stored row is validated exactly like a server reply.
 * Imported rows keep their original ISO strings in `metadataJson._legacy` (Stage 3) and are returned verbatim while unmodified.
 */
internal object RoomReelMapper {
    fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    fun toCategory(c: CategoryEntity) = Category(c.id, c.name, iso(c.createdAtMs), iso(c.updatedAtMs))
    fun toNote(n: NoteEntity) = ReelNote(n.id, n.text, iso(n.createdAtMs), iso(n.updatedAtMs))

    /**
     * [light] = list/search projection: the transcript body is replaced by a stub (lists never show it), avoiding the
     * parse of the largest column for every reel. Details use the full mapping.
     */
    fun toReel(e: ReelEntity, notes: List<NoteEntity>, light: Boolean = false): Reel {
        val meta = JSONObject(e.metadataJson)
        val legacy = meta.optJSONObject("_legacy")
        meta.remove("_legacy")
        val unmodifiedImport = e.syncState == SyncStates.IMPORTED && legacy != null
        val aliases = legacy?.optJSONArray("aliases") ?: JSONArray()
        val nullContentId = legacy?.optBoolean("platform_content_id_null") == true
        val transcript: Any = when {
            e.transcriptJson == "null" -> JSONObject.NULL
            light -> JSONObject().put("text", "-").put("segments", JSONArray())
            else -> JSONObject(e.transcriptJson)
        }
        val json = JSONObject()
            .put("id", e.id).put("schema_version", e.schemaVersion)
            .put("identity", JSONObject().put("platform", e.platform.uppercase())
                .put("platform_content_id", if (nullContentId) JSONObject.NULL else e.platformContentId)
                .put("canonical_identity", e.canonicalIdentity ?: JSONObject.NULL)
                .put("content_type", e.contentType.lowercase())
                .put("original_url", e.originalUrl).put("canonical_url", e.canonicalUrl ?: e.originalUrl)
                .put("aliases", aliases))
            .put("metadata", meta).put("media", JSONObject(e.mediaJson)).put("transcript", transcript)
            .put("processing", JSONObject(e.processingJson))
            .put("revision", e.revision)
            .put("created_at", legacy?.optString("created_at")?.takeIf { it.isNotEmpty() } ?: iso(e.createdAtMs))
            .put("updated_at", if (unmodifiedImport) legacy!!.optString("updated_at", iso(e.updatedAtMs)) else iso(e.updatedAtMs))
            .put("notes", JSONArray(notes.map { n ->
                JSONObject().put("id", n.id).put("text", n.text)
                    .put("created_at", iso(n.createdAtMs)).put("updated_at", iso(n.updatedAtMs))
            }))
        val decoded = RelatedLinksCodec.decode(e.linksJson)
        return ReelDto(json).toModel().copy(links = decoded.links, linksErrorCode = decoded.errorCode)
    }

    /** New reel -> row. Reuses the importer's column mapping so both writers produce identical shapes. */
    fun toEntity(userId: String, r: Reel, nowMs: Long): ReelEntity {
        val stamp = iso(nowMs)
        return LegacyMapper.reel(userId, r.copy(createdAt = r.createdAt ?: stamp, updatedAt = r.updatedAt ?: stamp))
    }

    /** Applies the editable parts of [r] to [old] (identity columns are immutable, like the backend's `immutable_identity`). */
    fun apply(old: ReelEntity, r: Reel): ReelEntity {
        val fresh = LegacyMapper.reel(old.userId, r.copy(createdAt = iso(old.createdAtMs), updatedAt = iso(old.updatedAtMs)))
        val keep = JSONObject(fresh.metadataJson)
        val created = JSONObject(old.metadataJson).optJSONObject("_legacy")?.optString("created_at")?.takeIf { it.isNotEmpty() }
        keep.getJSONObject("_legacy").put("created_at", created ?: iso(old.createdAtMs))
        return old.copy(metadataJson = keep.toString(), mediaJson = fresh.mediaJson, transcriptJson = fresh.transcriptJson,
            processingJson = fresh.processingJson, schemaVersion = r.schemaVersion, contentType = fresh.contentType)
    }
}

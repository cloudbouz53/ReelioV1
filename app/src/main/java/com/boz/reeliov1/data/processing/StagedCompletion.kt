package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.library.ReelDto
import org.json.JSONArray
import org.json.JSONObject

/** Complete device result only. Backend IDs/replies cannot supply content or R2 ownership. */
internal fun CompletedReel.localCandidate(): String {
    require(url == JSONObject(identityJson).getString("original_url"))
    require(!completedAt.isBefore(startedAt) && transcript.text.isNotBlank())
    val identity = JSONObject(identityJson)
    val canonical = identity.optString("canonical_identity").takeIf { !identity.isNull("canonical_identity") && it.isNotBlank() }
        ?: "${identity.getString("platform")}:${identity.optString("platform_content_id").takeIf { !identity.isNull("platform_content_id") && it.isNotBlank() } ?: identity.getString("canonical_url")}"
    identity.put("canonical_identity", canonical)
    if (!identity.has("aliases")) identity.put("aliases", JSONArray())
    if (!identity.has("content_type")) identity.put("content_type", "video")
    val json = JSONObject().put("id", requestId).put("schema_version", 1).put("revision", 1)
        .put("identity", identity).put("metadata", JSONObject(metadataJson))
        .put("media", JSONObject()) // Explicitly unavailable; never invent backend/R2 references.
        .put("transcript", transcript.toJson())
        .put("processing", resultJson().apply { remove("transcript"); remove("links"); put("status", "completed"); put("version", 1) })
        .put("created_at", startedAt.toString()).put("updated_at", completedAt.toString()).put("notes", JSONArray())
    val validated = ReelDto(json).toModel()
    return ReelDto.fromModel(validated).put("revision", 1)
        .put("created_at", startedAt.toString()).put("updated_at", completedAt.toString()).toString()
}

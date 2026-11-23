package com.boz.reeliov1.data.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Fails closed when remote references or note membership are not locally representable. */
internal object KnowledgeContentCompleteness {
    fun isComplete(snapshot: KnowledgeSnapshot, payload: JsonObject): Boolean {
        val base = snapshot.base ?: return true
        val remote = try { Json.parseToJsonElement(base.payload) as? JsonObject ?: return false }
        catch (_: IllegalArgumentException) { return false }
        val remoteNotes = when (val notes = remote["notes"]) {
            null -> emptyList()
            is JsonArray -> notes.toList()
            else -> return false
        }
        val localNotes = payload["notes"] as? JsonArray ?: JsonArray(emptyList())
        val snapshotNotes = snapshot.notes.associateBy { it.id }
        for (value in remoteNotes) {
            val note = value as? JsonObject ?: return false
            val id = (note["id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return false
            val captured = snapshotNotes[id] ?: return false
            val mapped = localNotes.mapNotNull { it as? JsonObject }.firstOrNull {
                (it["id"] as? JsonPrimitive)?.contentOrNull == id
            }
            if (captured.deletedAtMs != null) {
                if (containsReference(note["text"])) return false
            } else if (!retainsReferences(note["text"], mapped?.get("text"))) return false
        }
        return remote.all { (key, value) -> key == "notes" || retainsReferences(value, payload[key]) }
    }

    private fun retainsReferences(remote: JsonElement?, local: JsonElement?): Boolean = when (remote) {
        is JsonObject -> if ("objectKey" in remote || "sha256" in remote) sameContent(remote, local)
            else remote.all { (key, value) -> retainsReferences(value, (local as? JsonObject)?.get(key)) }
        is JsonArray -> remote.indices.all { index -> retainsReferences(remote[index], (local as? JsonArray)?.getOrNull(index)) }
        else -> true
    }

    private fun sameContent(remote: JsonObject, local: JsonElement?): Boolean {
        val digest = (remote["sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return false
        if (!Regex("[0-9a-f]{64}").matches(digest)) return false
        if (local is JsonPrimitive && local.isString) return sha256HexOf(local.content.toByteArray(Charsets.UTF_8)) == digest
        if (local !is JsonObject) return false
        return listOf("objectKey", "sha256", "mime", "sizeBytes").all { remote[it] != null && remote[it] == local[it] }
    }

    private fun containsReference(value: JsonElement?): Boolean = when (value) {
        is JsonObject -> "objectKey" in value || "sha256" in value || value.values.any(::containsReference)
        is JsonArray -> value.any(::containsReference)
        else -> false
    }
}

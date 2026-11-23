package com.boz.reeliov1.data.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal object KnowledgeReferenceOwnership {
    fun isOwned(value: JsonElement, uid: String): Boolean = when (value) {
        is JsonObject -> {
            val reference = value["objectKey"]
            val own = if (reference == null) true else {
                val key = (reference as? JsonPrimitive)?.takeIf { it.isString }?.content
                key != null && runCatching { R2ObjectKey.parse(key).sameOwnerAs(uid) }.getOrDefault(false)
            }
            own && value.values.all { isOwned(it, uid) }
        }
        is JsonArray -> value.all { isOwned(it, uid) }
        else -> true
    }
}

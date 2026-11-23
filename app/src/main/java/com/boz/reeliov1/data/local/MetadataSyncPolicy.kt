package com.boz.reeliov1.data.local

import kotlinx.serialization.json.*
import java.net.URI

/** Explicit metadata wire boundary; never serialize a Room entity or private JSON column. */
object MetadataSyncPolicy {
    private val id = Regex("[A-Za-z0-9_-]{1,128}")

    fun validate(kind: String, entityId: String, payload: JsonObject, deleted: Boolean = false) {
        require(id.matches(entityId))
        require(kind in FirebaseSyncStore.KINDS)
        if (deleted) { require(payload.isEmpty()); return }
        fun text(key: String, bytes: Int): String {
            val value = payload.getValue(key).jsonPrimitive
            require(value.isString && value.content.isNotEmpty() && value.content.toByteArray(Charsets.UTF_8).size <= bytes)
            return value.content
        }
        fun reference(key: String) { require(id.matches(text(key, 128))) }
        when (kind) {
            "categories" -> {
                require(payload.keys == setOf("name")); text("name", 256)
            }
            "reels" -> {
                require(payload.keys == setOf("title", "originalUrl", "platform"))
                text("title", 1024)
                require(text("platform", 16) in setOf("instagram", "facebook", "tiktok", "youtube", "other"))
                val url = URI(text("originalUrl", 2048))
                require(url.scheme == "https" && !url.host.isNullOrEmpty() && url.rawUserInfo == null && url.rawFragment == null)
                // Fail closed on credential-bearing/signed query URLs. Product adapters
                // must supply a canonical public URL, not strip arbitrary private URLs.
                require(url.rawQuery == null)
            }
            "notes" -> {
                require(payload.keys == setOf("reelId")); reference("reelId")
            }
            "memberships" -> {
                require(payload.keys == setOf("reelId", "categoryId")); reference("reelId")
                require(payload.getValue("reelId").jsonPrimitive.content == entityId)
                if (payload.getValue("categoryId") != JsonNull) reference("categoryId")
            }
        }
    }
}

package com.boz.platformdetector.extraction.facebook.post

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal interface FacebookPostStrategy {
    val id: String
    fun offer(root: JsonElement): FacebookPostCandidate?
}

/** Semantic paths exclude feed recommendations, comments, and profile photos. */
internal class StoryNodeStrategy(private val target: FacebookPostTarget) : FacebookPostStrategy {
    override val id = "facebook-post-story"
    var idMismatch = false
        private set

    override fun offer(root: JsonElement): FacebookPostCandidate? {
        var result: FacebookPostCandidate? = null
        walk(root) { path, node ->
            if (path.lastOrNull() != "node_v2" || "data" !in path || node.text("__typename") != "Story") return@walk
            val postId = node.text("post_id")
            val requested = (target as? FacebookPostTarget.Story)?.storyId
            if (requested != null && postId != requested) { idMismatch = true; return@walk }
            val photos = mutableListOf<FbPhoto>()
            var videoId: String? = null
            fun attachment(value: JsonElement, depth: Int = 0) {
                if (depth > 80) return
                when (value) {
                    is JsonArray -> value.forEach { attachment(it, depth + 1) }
                    is JsonObject -> {
                        val media = value.path("styles", "attachment", "media") as? JsonObject
                        when (media?.text("__typename")) {
                            "Photo" -> media.photo("photo_image")?.let(photos::add)
                            "Video" -> videoId = videoId ?: media.text("id")?.takeIf { it.matches(Regex("[0-9]{1,30}")) }
                        }
                        // Only attachment structure is followed; never arbitrary nested story data.
                        for (key in listOf("all_subattachments", "nodes", "attachments", "styles", "attachment")) {
                            value[key]?.let { attachment(it, depth + 1) }
                        }
                    }
                    else -> Unit
                }
            }
            node["attachments"]?.let { attachment(it) }
            node.path("comet_sections", "content", "story", "attachments")?.let { attachment(it) }
            val unique = photos.distinctBy { it.id }
            if (target is FacebookPostTarget.Photo && unique.none { it.id == target.fbid }) return@walk
            val candidate = FacebookPostCandidate(postId, null,
                node.path("comet_sections", "content", "story", "message", "text").string()
                    ?: node.path("comet_sections", "message", "story", "message", "text").string()
                    ?: node.path("message", "text").string(),
                ((node["actors"] as? JsonArray)?.firstOrNull() as? JsonObject)?.text("name"),
                node.text("creation_time")?.toLongOrNull(), unique, videoId,
                (node["is_text_only_story"] as? JsonPrimitive)?.booleanOrNull)
            val prior = result
            if (prior == null) { if (candidate.viable) result = candidate }
            else if (prior.sameIdentity(candidate)) result = prior.merge(candidate)
        }
        return result
    }
}

internal class PhotoRouteStrategy(private val target: FacebookPostTarget) : FacebookPostStrategy {
    override val id = "facebook-post-photo"
    override fun offer(root: JsonElement): FacebookPostCandidate? {
        if (target !is FacebookPostTarget.Photo) return null
        var result: FacebookPostCandidate? = null
        walk(root) { path, node ->
            if (path.lastOrNull() != "currMedia" || "data" !in path || node.text("__typename") != "Photo" || node.text("id") != target.fbid) return@walk
            val photo = node.photo("image") ?: return@walk
            result = FacebookPostCandidate(node.path("container_story", "post_id").string()
                ?: node.path("creation_story", "post_id").string(), target.fbid,
                node.path("creation_story", "message", "text").string() ?: node.path("container_story", "message", "text").string(),
                node.path("owner", "name").string(), node.text("created_time")?.toLongOrNull(), listOf(photo), null, false)
        }
        return result
    }
}

private fun walk(root: JsonElement, visit: (List<String>, JsonObject) -> Unit) {
    val path = mutableListOf<String>()
    fun descend(value: JsonElement, depth: Int) {
        if (depth > 80) return
        when (value) {
            is JsonObject -> {
                visit(path, value)
                value.forEach { (key, child) -> path.add(key); descend(child, depth + 1); path.removeAt(path.lastIndex) }
            }
            is JsonArray -> value.forEach { descend(it, depth + 1) }
            else -> Unit
        }
    }
    descend(root, 0)
}
private fun JsonObject.photo(key: String): FbPhoto? {
    val image = get(key) as? JsonObject ?: return null
    val uri = image.text("uri")?.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() } ?: return null
    return FbPhoto(text("id") ?: return null, uri, image.text("width")?.toIntOrNull()?.takeIf { it > 0 },
        image.text("height")?.toIntOrNull()?.takeIf { it > 0 })
}
private fun JsonObject.text(key: String): String? = get(key).string()
private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonObject.path(vararg keys: String): JsonElement? {
    var result: JsonElement = this
    keys.forEach { result = (result as? JsonObject)?.get(it) ?: return null }
    return result
}

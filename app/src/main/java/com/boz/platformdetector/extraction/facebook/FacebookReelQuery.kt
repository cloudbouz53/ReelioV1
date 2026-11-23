package com.boz.platformdetector.extraction.facebook

import com.boz.platformdetector.extraction.HeaderProfiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.Request

/** The logged-out reel shell supplies its own query and anonymous request token. */
internal object FacebookReelQuery {
    fun request(html: String, id: String, page: HttpUrl): Request? {
        var token: String? = null
        var query: JsonObject? = null
        var remaining = 150_000
        fun visit(value: JsonElement, depth: Int) {
            if (depth > 80 || remaining-- <= 0) return
            when (value) {
                is JsonObject -> {
                    val variables = value["variables"] as? JsonObject
                    if ((variables?.get("root_video_id") as? JsonPrimitive)?.content == id &&
                        (value["queryID"] as? JsonPrimitive)?.content?.matches(Regex("[0-9]{1,30}")) == true) query = value
                    value.values.forEach { visit(it, depth + 1) }
                }
                is JsonArray -> {
                    if ((value.firstOrNull() as? JsonPrimitive)?.content == "LSD") {
                        token = ((value.getOrNull(2) as? JsonObject)?.get("token") as? JsonPrimitive)?.content
                            ?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) }
                    }
                    value.forEach { visit(it, depth + 1) }
                }
                else -> Unit
            }
        }
        Regex("<script\\b([^>]*)>(.*?)</script\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(html).take(1500).forEach { script ->
                val attributes = script.groupValues[1]
                val content = script.groupValues[2].trim()
                if (("data-sjs" in attributes || "application/json" in attributes) &&
                    content.length <= 3 * 1024 * 1024 &&
                    ("\"LSD\"" in content || "\"root_video_id\"" in content) && FacebookPayload.safeJsonDepth(content)) {
                    val root = try { Json.parseToJsonElement(content) } catch (_: IllegalArgumentException) { null }
                    root?.let { visit(it, 0) }
                }
            }
        val selected = query ?: return null
        val lsd = token ?: return null
        val form = FormBody.Builder().add("av", "0").add("__a", "1").add("lsd", lsd)
            .add("doc_id", (selected.getValue("queryID") as JsonPrimitive).content)
            .add("variables", selected.getValue("variables").toString()).build()
        return HeaderProfiles.document(FacebookExtractor.USER_AGENT)
            .applyTo(Request.Builder().url("https://www.facebook.com/api/graphql/"))
            .header("X-FB-LSD", lsd).header("Origin", "https://www.facebook.com")
            .header("Referer", page.toString()).post(form).build()
    }
}

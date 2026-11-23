package com.boz.reeliov1.data.library

import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** JSON form of [RelatedLinks] stored in `reel.linksJson`. Reads are lenient and never throw. */
object RelatedLinksCodec {
    const val MALFORMED = "LINKS_MALFORMED"
    const val ITEM_INVALID = "LINKS_ITEM_INVALID"

    data class Decoded(val links: RelatedLinks, val errorCode: String? = null)

    fun encode(links: RelatedLinks): String = JSONObject()
        .put("detection", links.detection.name)
        .put("items", JSONArray(links.items.map { item ->
            JSONObject().put("id", item.id).put("url", item.url).put("kind", item.kind.name)
                .put("origin", item.origin.name).put("createdAtMs", item.createdAtMs)
        }))
        .toString()

    /** Malformed JSON reads as empty and not analyzed; invalid items are dropped and reported. */
    fun decode(json: String): Decoded {
        val root = try { JSONObject(json) } catch (_: JSONException) { return Decoded(RelatedLinks(), MALFORMED) }
        val detectionName = root.opt("detection")
        val rawItems = root.opt("items")
        if (detectionName !is String || rawItems !is JSONArray) return Decoded(RelatedLinks(), MALFORMED)
        val detection = enumOrNull<LinkDetection>(detectionName) ?: LinkDetection.NOT_RUN
        var links = RelatedLinks(detection)
        var dropped = false
        for (index in 0 until rawItems.length()) {
            val item = (rawItems.opt(index) as? JSONObject)?.let(::decodeItem)
            val outcome = item?.let(links::add)
            if (outcome is AddLinkOutcome.Added) links = outcome.links else dropped = true
        }
        return Decoded(links, if (dropped) ITEM_INVALID else null)
    }

    private fun decodeItem(o: JSONObject): RelatedLink? {
        val id = (o.opt("id") as? String)?.takeIf(String::isNotBlank) ?: return null
        val url = o.opt("url") as? String ?: return null
        val origin = (o.opt("origin") as? String)?.let { enumOrNull<LinkOrigin>(it) } ?: return null
        val createdAt = (o.opt("createdAtMs") as? Number)?.toLong() ?: return null
        val kind = (o.opt("kind") as? String)?.let { enumOrNull<LinkKind>(it) } ?: LinkKind.OTHER
        return RelatedLink(id, url, kind, origin, createdAt)
    }

    private inline fun <reified E : Enum<E>> enumOrNull(name: String): E? =
        enumValues<E>().firstOrNull { it.name == name.uppercase(Locale.ROOT) }
}

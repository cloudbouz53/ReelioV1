package com.boz.reeliov1.data.management

import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.library.LinkKind
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.RelatedLink
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
import com.boz.reeliov1.data.library.LinkDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The snapshot projection pins the exact Room schema it can serialize. That pin used to be a bare
 * literal, so it went stale silently when the database moved to v6 and every export failed with
 * `SNAPSHOT_SCHEMA_UNSUPPORTED` — a failure only the isolated validation build ever exercised.
 *
 * This test makes the coupling a build-time fact instead of a comment.
 */
class PortableRoomProjectionSchemaTest {

    @Test
    fun `the projection expects the schema the database actually declares`() {
        assertEquals(
            "PortableRoomProjection.EXPECTED_SCHEMA_VERSION must be bumped with ReelioDatabase.VERSION",
            ReelioDatabase.VERSION,
            PortableRoomProjection.EXPECTED_SCHEMA_VERSION
        )
    }

    @Test
    fun `reel links project detection and items in order`() {
        val stored = RelatedLinks(LinkDetection.DONE, listOf(
            RelatedLink("a", "https://github.com/x/y", LinkKind.GITHUB, LinkOrigin.DETECTED, 10L),
            RelatedLink("b", "https://example.com/docs", LinkKind.WEBSITE, LinkOrigin.USER, 20L),
        ))

        val projected = PortableRoomProjection.projectLinks(RelatedLinksCodec.encode(stored))

        assertEquals("DONE", projected.getString("detection"))
        val items = projected.getJSONArray("items")
        assertEquals(listOf("a", "b"), (0 until items.length()).map { items.getJSONObject(it).getString("id") })
        assertEquals("USER", items.getJSONObject(1).getString("origin"))
        assertEquals(20L, items.getJSONObject(1).getLong("createdAtMs"))
        assertEquals(stored, RelatedLinksCodec.decode(projected.toString()).links)
    }

    @Test
    fun `corrupt stored links project as not analyzed and empty`() {
        val projected = PortableRoomProjection.projectLinks("not json")

        assertEquals("NOT_RUN", projected.getString("detection"))
        assertEquals(0, projected.getJSONArray("items").length())
    }

    @Test
    fun `reel row projection drops the raw linksJson key`() {
        val row = org.json.JSONObject().put("id", "r").put("linksJson", RelatedLinksCodec.encode(RelatedLinks(LinkDetection.DONE)))

        PortableRoomProjection.replaceLinksJson(row)

        assertFalse(row.has("linksJson"))
        assertEquals("DONE", row.getJSONObject("links").getString("detection"))
    }
}

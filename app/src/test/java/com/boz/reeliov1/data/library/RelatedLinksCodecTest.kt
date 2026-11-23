package com.boz.reeliov1.data.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelatedLinksCodecTest {
    private val link = RelatedLink("id1", "https://widget.dev", LinkKind.DOCS, LinkOrigin.DETECTED, 42L)

    @Test fun notRunConstantDecodesToEmptyNotRun() {
        val decoded = RelatedLinksCodec.decode(RelatedLinksStorage.NOT_RUN_JSON)
        assertEquals(RelatedLinks(), decoded.links)
        assertNull(decoded.errorCode)
    }

    @Test fun roundTripsDetectionAndItems() {
        val original = RelatedLinks(LinkDetection.DONE, listOf(link, link.copy(id = "id2", url = "https://b.dev", origin = LinkOrigin.USER)))
        val decoded = RelatedLinksCodec.decode(RelatedLinksCodec.encode(original))
        assertEquals(original, decoded.links)
        assertNull(decoded.errorCode)
    }

    @Test fun encodingNotRunMatchesTheStoredDefault() {
        assertEquals(RelatedLinksStorage.NOT_RUN_JSON, RelatedLinksCodec.encode(RelatedLinks()))
    }

    @Test fun malformedJsonReadsAsEmptyNotRunWithErrorCode() {
        listOf("", "not json", "[]", "{\"detection\":5}").forEach {
            val decoded = RelatedLinksCodec.decode(it)
            assertEquals(it, RelatedLinks(), decoded.links)
            assertEquals(it, RelatedLinksCodec.MALFORMED, decoded.errorCode)
        }
    }

    @Test fun invalidItemsAreDroppedAndReportedWhileValidOnesSurvive() {
        val json = """{"detection":"DONE","items":[
            {"id":"ok","url":"https://widget.dev","kind":"WEBSITE","origin":"USER","createdAtMs":1},
            {"id":"bad","url":"javascript:alert(1)","kind":"WEBSITE","origin":"USER","createdAtMs":1},
            {"id":"noUrl","kind":"WEBSITE","origin":"USER","createdAtMs":1},
            "junk"]}"""
        val decoded = RelatedLinksCodec.decode(json)
        assertEquals(listOf("ok"), decoded.links.items.map { it.id })
        assertEquals(LinkDetection.DONE, decoded.links.detection)
        assertEquals(RelatedLinksCodec.ITEM_INVALID, decoded.errorCode)
    }

    @Test fun unknownKindFallsBackToOther() {
        val json = """{"detection":"DONE","items":[{"id":"a","url":"https://widget.dev","kind":"PODCAST","origin":"USER","createdAtMs":1}]}"""
        assertEquals(LinkKind.OTHER, RelatedLinksCodec.decode(json).links.items.single().kind)
    }

    @Test fun unknownDetectionReadsAsNotRun() {
        val json = """{"detection":"MAYBE","items":[]}"""
        assertEquals(LinkDetection.NOT_RUN, RelatedLinksCodec.decode(json).links.detection)
    }

    @Test fun readsAtMostTwentyItems() {
        val items = (1..25).joinToString(",") { """{"id":"i$it","url":"https://s$it.dev","kind":"WEBSITE","origin":"USER","createdAtMs":1}""" }
        val decoded = RelatedLinksCodec.decode("""{"detection":"DONE","items":[$items]}""")
        assertEquals(RelatedLinks.MAX_ITEMS, decoded.links.items.size)
        assertEquals(RelatedLinksCodec.ITEM_INVALID, decoded.errorCode)
    }

    @Test fun duplicateItemsAreDropped() {
        val json = """{"detection":"DONE","items":[
            {"id":"a","url":"https://widget.dev","kind":"WEBSITE","origin":"USER","createdAtMs":1},
            {"id":"b","url":"https://Widget.dev/","kind":"WEBSITE","origin":"USER","createdAtMs":2}]}"""
        assertEquals(listOf("a"), RelatedLinksCodec.decode(json).links.items.map { it.id })
    }
}

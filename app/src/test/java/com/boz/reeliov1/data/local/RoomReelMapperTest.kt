package com.boz.reeliov1.data.local

import com.boz.reeliov1.data.library.LinkDetection
import com.boz.reeliov1.data.library.LinkKind
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.RelatedLink
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
import com.boz.reeliov1.data.local.importer.LegacyFixtures
import com.boz.reeliov1.data.local.importer.LegacyMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoomReelMapperTest {
    private val aliasesReel = LegacyFixtures.reel(2, aliases = listOf("https://example.com/alias/2"))

    @Test fun importedReelRoundTripsExactlyIncludingOriginalIsoStringsAndAliases() {
        val back = RoomReelMapper.toReel(LegacyMapper.reel("u", aliasesReel), emptyList())
        assertEquals(aliasesReel, back)
        assertEquals("2026-10-26T12:30:00.123456Z", back.updatedAt) // sub-second precision survives
    }

    @Test fun nullPlatformContentIdStaysNull() {
        val r = aliasesReel.copy(identity = aliasesReel.identity.copy(platformContentId = null))
        assertNull(RoomReelMapper.toReel(LegacyMapper.reel("u", r), emptyList()).identity.platformContentId)
    }

    @Test fun lightProjectionKeepsListFieldsAndNeverFailsOnMissingTranscript() {
        val e = LegacyMapper.reel("u", aliasesReel)
        assertEquals(aliasesReel, RoomReelMapper.toReel(e, emptyList(), light = true))
    }

    @Test fun modifiedRowUsesRowTimestampsNotStaleLegacyOnes() {
        val e = LegacyMapper.reel("u", aliasesReel).copy(syncState = SyncStates.PENDING, updatedAtMs = 1_700_000_000_000)
        val back = RoomReelMapper.toReel(e, emptyList())
        assertEquals("2023-11-14T22:13:20Z", back.updatedAt)
        assertEquals(aliasesReel.createdAt, back.createdAt)
    }

    @Test fun newReelWithoutTimestampsGetsIsoStamp() {
        val r: Reel = aliasesReel.copy(createdAt = null, updatedAt = null)
        val back = RoomReelMapper.toReel(RoomReelMapper.toEntity("u", r, 1_700_000_000_000), emptyList())
        assertEquals("2023-11-14T22:13:20Z", back.createdAt)
    }

    @Test fun linksColumnIsMappedToTheDomainReel() {
        val links = RelatedLinks(
            LinkDetection.DONE,
            listOf(RelatedLink("l1", "https://widget.dev", LinkKind.WEBSITE, LinkOrigin.DETECTED, 5L))
        )
        val entity = LegacyMapper.reel("u", aliasesReel).copy(linksJson = RelatedLinksCodec.encode(links))
        val back = RoomReelMapper.toReel(entity, emptyList())
        assertEquals(links, back.links)
        assertNull(back.linksErrorCode)
    }

    @Test fun malformedLinksColumnReadsAsEmptyNotRunAndReportsAnErrorCode() {
        val entity = LegacyMapper.reel("u", aliasesReel).copy(linksJson = "{broken")
        val back = RoomReelMapper.toReel(entity, emptyList())
        assertEquals(RelatedLinks(), back.links)
        assertEquals(RelatedLinksCodec.MALFORMED, back.linksErrorCode)
    }

    @Test fun lightProjectionAlsoCarriesLinks() {
        val links = RelatedLinks(LinkDetection.DONE, emptyList())
        val entity = LegacyMapper.reel("u", aliasesReel).copy(linksJson = RelatedLinksCodec.encode(links))
        assertEquals(links, RoomReelMapper.toReel(entity, emptyList(), light = true).links)
    }
}

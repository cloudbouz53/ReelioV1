package com.boz.reeliov1.data.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RelatedLinksTest {
    private fun link(id: String, url: String, origin: LinkOrigin = LinkOrigin.USER) =
        RelatedLink(id, url, LinkKind.WEBSITE, origin, createdAtMs = 1L)

    private fun added(outcome: AddLinkOutcome): RelatedLinks = (outcome as AddLinkOutcome.Added).links

    @Test fun startsNotRunAndEmpty() {
        val links = RelatedLinks()
        assertEquals(LinkDetection.NOT_RUN, links.detection)
        assertTrue(links.items.isEmpty())
    }

    @Test fun addsLinksAtTheEndInOrder() {
        val result = added(added(RelatedLinks().add(link("a", "https://a.dev"))).add(link("b", "https://b.dev")))
        assertEquals(listOf("a", "b"), result.items.map { it.id })
    }

    @Test fun rejectsDuplicateAfterNormalization() {
        val base = added(RelatedLinks().add(link("a", "https://widget.dev")))
        assertEquals(AddLinkOutcome.Rejected(LinkFailure.DUPLICATE), base.add(link("b", "https://Widget.dev/")))
    }

    @Test fun rejectsInvalidUrlAsInvalid() {
        assertEquals(
            AddLinkOutcome.Rejected(LinkFailure.INVALID),
            RelatedLinks().add(link("a", "javascript:alert(1)"))
        )
    }

    @Test fun refusesTheTwentyFirstLink() {
        var links = RelatedLinks()
        repeat(RelatedLinks.MAX_ITEMS) { links = added(links.add(link("id$it", "https://site$it.dev"))) }
        assertEquals(RelatedLinks.MAX_ITEMS, links.items.size)
        assertEquals(AddLinkOutcome.Rejected(LinkFailure.LIMIT_REACHED), links.add(link("x", "https://extra.dev")))
    }

    @Test fun removeDropsOnlyThatLinkAndKeepsDetectionStatus() {
        val base = added(
            added(RelatedLinks(detection = LinkDetection.DONE).add(link("a", "https://a.dev", LinkOrigin.DETECTED)))
                .add(link("b", "https://b.dev"))
        )
        val after = base.remove("a")
        assertEquals(listOf("b"), after.items.map { it.id })
        assertEquals(LinkDetection.DONE, after.detection)
    }

    @Test fun removingAnUnknownIdChangesNothing() {
        val base = added(RelatedLinks().add(link("a", "https://a.dev")))
        assertEquals(base, base.remove("zzz"))
    }

    @Test fun addDoesNotMutateTheOriginal() {
        val base = RelatedLinks()
        base.add(link("a", "https://a.dev"))
        assertTrue(base.items.isEmpty())
    }
}

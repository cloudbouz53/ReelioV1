package com.boz.reeliov1.data.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkGroundingTest {
    private fun ground(
        candidates: List<LinkCandidate> = emptyList(),
        transcript: String = "",
        description: String? = null
    ) = LinkGrounding.ground(candidates, transcript, description)

    private fun urls(result: List<DetectedLink>) = result.map { it.url }

    @Test fun extractsLiteralUrlFromDescription() {
        val result = ground(description = "Code: github.com/acme/widget thanks")
        assertEquals(listOf("https://github.com/acme/widget"), urls(result))
        assertEquals(LinkKind.GITHUB, result.single().kind)
    }

    @Test fun extractsHttpUrlsAndStripsTrailingPunctuation() {
        val result = ground(description = "See https://widget.dev/docs, and (https://other.io/x).")
        assertEquals(listOf("https://widget.dev/docs", "https://other.io/x"), urls(result))
    }

    @Test fun ignoresFileNamesAndEmailsInDescription() {
        assertTrue(ground(description = "read readme.md and index.html or mail me@widget.dev").isEmpty())
    }

    @Test fun keepsCandidateGroundedBySpokenEnglish() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://widget.dev", "WEBSITE")),
            transcript = "go to widget dot dev for details"
        )
        assertEquals(listOf("https://widget.dev"), urls(result))
    }

    @Test fun keepsCandidateGroundedBySpokenArabic() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://widget.dev", null)),
            transcript = "زوروا موقع widget دوت dev"
        )
        assertEquals(listOf("https://widget.dev"), urls(result))
    }

    @Test fun groundsGithubRepoFromSpokenSlashes() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://github.com/acme/widget", "GITHUB")),
            transcript = "github dot com slash acme slash widget"
        )
        assertEquals(listOf("https://github.com/acme/widget"), urls(result))
    }

    @Test fun githubRequiresOwnerAndRepoInSource() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://github.com/acme/widget", "GITHUB")),
            transcript = "I found it on github.com, search for widget"
        )
        assertTrue(result.isEmpty())
    }

    @Test fun githubCandidateWithoutRepoPathIsDropped() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://github.com", "GITHUB")),
            transcript = "check github.com"
        )
        assertTrue(result.isEmpty())
    }

    @Test fun dropsUngroundedCandidate() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://widget.dev", "WEBSITE")),
            transcript = "this project called Widget is great"
        )
        assertTrue(result.isEmpty())
    }

    @Test fun hostMustMatchOnBoundaries() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://widget.dev", null)),
            transcript = "visit mywidget.dev or widget.developer"
        )
        assertTrue(result.isEmpty())
    }

    @Test fun wwwPrefixInSourceStillGrounds() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://widget.dev", null)),
            transcript = "go to www.widget.dev"
        )
        assertEquals(listOf("https://widget.dev"), urls(result))
    }

    @Test fun dropsCandidatesWithUnsafeOrInvalidUrls() {
        val result = ground(
            candidates = listOf(
                LinkCandidate("javascript:alert(1)", null),
                LinkCandidate("not a url", null),
                LinkCandidate("https://widget.dev", null)
            ),
            transcript = "javascript:alert(1) widget.dev"
        )
        assertEquals(listOf("https://widget.dev"), urls(result))
    }

    @Test fun deduplicatesAcrossDescriptionAndCandidates() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://widget.dev/", null)),
            transcript = "widget.dev",
            description = "https://Widget.dev"
        )
        assertEquals(1, result.size)
    }

    @Test fun capsDetectedLinksAtFive() {
        val description = (1..8).joinToString(" ") { "https://site$it.dev" }
        assertEquals(RelatedLinks.MAX_DETECTED, ground(description = description).size)
        assertEquals(5, RelatedLinks.MAX_DETECTED)
    }

    @Test fun assignsKinds() {
        val result = ground(
            candidates = listOf(
                LinkCandidate("https://gitlab.com/acme/widget", null),
                LinkCandidate("https://docs.widget.dev", null),
                LinkCandidate("https://widget.dev/docs/start", "OTHER"),
                LinkCandidate("https://other.io", "OTHER"),
                LinkCandidate("https://plain.io", null)
            ),
            transcript = "gitlab.com/acme/widget docs.widget.dev widget.dev/docs/start other.io plain.io"
        )
        assertEquals(
            listOf(LinkKind.GITHUB, LinkKind.DOCS, LinkKind.DOCS, LinkKind.OTHER, LinkKind.WEBSITE),
            result.map { it.kind }
        )
    }

    @Test fun modelGithubKindOnNonGithubHostFallsBackToWebsite() {
        val result = ground(
            candidates = listOf(LinkCandidate("https://widget.dev", "GITHUB")),
            transcript = "widget.dev"
        )
        assertEquals(LinkKind.WEBSITE, result.single().kind)
    }
}

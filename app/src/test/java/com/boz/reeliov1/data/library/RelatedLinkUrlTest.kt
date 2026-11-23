package com.boz.reeliov1.data.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RelatedLinkUrlTest {
    @Test fun acceptsHttpAndHttps() {
        assertEquals("https://widget.dev/docs", RelatedLinkUrl.parse("https://widget.dev/docs")?.value)
        assertEquals("http://widget.dev", RelatedLinkUrl.parse("http://widget.dev")?.value)
    }

    @Test fun trimsSurroundingWhitespace() {
        assertEquals("https://widget.dev", RelatedLinkUrl.parse("  https://widget.dev \n")?.value)
    }

    @Test fun rejectsUnsafeSchemes() {
        listOf(
            "javascript:alert(1)", "intent://scan/#Intent;scheme=zxing;end", "file:///etc/passwd",
            "content://media/external/1", "ftp://widget.dev", "mailto:a@b.com", "data:text/html,hi",
            "JAVASCRIPT:alert(1)"
        ).forEach { assertNull(it, RelatedLinkUrl.parse(it)) }
    }

    @Test fun addsHttpsWhenSchemeIsMissing() {
        assertEquals("https://widget.dev", RelatedLinkUrl.parse("widget.dev")?.value)
        assertEquals("https://widget.dev:8080/x", RelatedLinkUrl.parse("widget.dev:8080/x")?.value)
    }

    @Test fun rejectsTextThatIsNotAUrl() {
        listOf("", "   ", "hello", "hello world", "https://", "https:// widget.dev", "https://a b.dev")
            .forEach { assertNull(it, RelatedLinkUrl.parse(it)) }
    }

    @Test fun rejectsUrlsOverTheLengthLimit() {
        val atLimit = "https://widget.dev/" + "a".repeat(2048 - "https://widget.dev/".length)
        assertNotNull(RelatedLinkUrl.parse(atLimit))
        assertNull(RelatedLinkUrl.parse(atLimit + "a"))
    }

    @Test fun exposesTheHostWithoutLeadingWww() {
        assertEquals("widget.dev", RelatedLinkUrl.parse("https://www.Widget.dev/x")?.host)
    }

    @Test fun normalizesForDuplicateDetection() {
        val expected = RelatedLinkUrl.parse("https://widget.dev")?.normalized
        assertEquals("https://widget.dev", expected)
        assertEquals(expected, RelatedLinkUrl.parse("https://Widget.dev/")?.normalized)
        assertEquals(expected, RelatedLinkUrl.parse("HTTPS://WIDGET.DEV#top")?.normalized)
        assertEquals("https://widget.dev/docs", RelatedLinkUrl.parse("https://widget.dev/docs/")?.normalized)
    }

    @Test fun keepsPathCaseAndQueryWhenNormalizing() {
        assertEquals(
            "https://github.com/Acme/Widget?tab=readme",
            RelatedLinkUrl.parse("https://GitHub.com/Acme/Widget/?tab=readme#x")?.normalized
        )
    }
}

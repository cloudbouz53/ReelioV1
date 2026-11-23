package com.boz.platformdetector.extraction

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OkHttpJvmTest {
    @Test fun domainCookiesUsePublicSuffixDataOnTheJvm() {
        val http = ExtractionHttpClient()
        for ((platform, domain) in listOf(Platform.FACEBOOK to "facebook.com", Platform.TIKTOK to "tiktok.com")) {
            val url = "https://www.$domain/".toHttpUrl()
            val cookie = Cookie.parse(url, "a=b; Domain=.$domain; Path=/")
            assertNotNull("Domain cookie must parse on the plain JVM", cookie)
            assertFalse(cookie!!.hostOnly)
            val session = http.session(platform)
            session.addCookie(url, cookie)
            assertEquals(listOf(cookie), session.cookiesFor("https://m.$domain/".toHttpUrl()))
            assertEquals(emptyList<Cookie>(), session.cookiesFor("https://example.com/".toHttpUrl()))
            assertNull(Cookie.parse(url, "a=b; Domain=.com; Path=/"))
        }
    }
}

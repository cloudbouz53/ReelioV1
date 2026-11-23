package com.boz.reeliov1.data.library

import org.junit.Assert.*
import org.junit.Test
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class SavedTimestampTest {
    private val value = "2026-10-29T14:49:20.988666Z"
    @Test fun separatesLocalizedDateAndTime() {
        val utc = TimeZone.getTimeZone("UTC")
        val date = Date(1793285360988L)
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("ar"))) {
            val expectedDate = DateFormat.getDateInstance(DateFormat.MEDIUM, locale)
                .apply { timeZone = utc }.format(date)
            val expectedTime = DateFormat.getTimeInstance(DateFormat.SHORT, locale)
                .apply { timeZone = utc }.format(date)
            assertEquals("$expectedDate · $expectedTime", formatSavedTimestamp(value, locale, utc))
        }
    }
    @Test fun localizedAndConverted() {
        val utc = TimeZone.getTimeZone("UTC")
        val english = formatSavedTimestamp(value, Locale.ENGLISH, utc)
        val arabic = formatSavedTimestamp(value, Locale.forLanguageTag("ar"), utc)
        assertTrue(english.contains("2026"))
        assertFalse(english.contains("T14:"))
        assertNotEquals(english, arabic)
        assertEquals(english, formatSavedTimestamp("2026-10-29T16:49:20.988+02:00", Locale.ENGLISH, utc))
        assertNotEquals(english, formatSavedTimestamp(value, Locale.ENGLISH, TimeZone.getTimeZone("GMT+02:00")))
        assertEquals("—", formatSavedTimestamp("invalid", Locale.ENGLISH, utc))
    }
}

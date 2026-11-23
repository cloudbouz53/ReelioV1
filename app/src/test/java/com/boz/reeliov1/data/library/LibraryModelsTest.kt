package com.boz.reeliov1.data.library

import java.util.Calendar
import java.util.Locale
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class LibraryModelsTest {
    private val original = Locale.getDefault()
    @After fun restore() { Locale.setDefault(original) }

    @Test fun compactTitlesSelectLanguageAndKeepFallback() {
        val item = ReelItem("00000000-0000-4000-8000-000000000001", "Fallback title", "Creator", "YouTube", 1000,
            "2026-10-28T00:00:00Z", null, null, false, titleAr = "عنوان عربي", titleEn = "English title")
        assertEquals("عنوان عربي", item.displayTitle(com.boz.reeliov1.data.AppLanguage.ARABIC))
        assertEquals("English title", item.displayTitle(com.boz.reeliov1.data.AppLanguage.ENGLISH))
        val untitled = item.copy(titleAr = null, titleEn = null)
        assertEquals("Fallback title", untitled.displayTitle(com.boz.reeliov1.data.AppLanguage.ARABIC))
    }

    @Test fun olderDatesUseReferenceUsMonthFormatInEveryLocale() {
        val older = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -40) }
        val expected = java.text.SimpleDateFormat("MMM d", Locale.US).format(older.time)
        for (locale in listOf(Locale.forLanguageTag("ar"), Locale.FRANCE, Locale.US)) {
            Locale.setDefault(locale)
            assertEquals(expected, libraryDate(older.timeInMillis))
        }
        val fixed = Calendar.getInstance().apply { set(2025, Calendar.MARCH, 7, 12, 0) }
        Locale.setDefault(Locale.forLanguageTag("ar"))
        assertEquals("Mar 7", libraryDate(fixed.timeInMillis))
    }

    @Test fun todayYesterdayAndNewAreUnchanged() {
        Locale.setDefault(Locale.forLanguageTag("ar"))
        val now = Calendar.getInstance()
        assertEquals("Today", libraryDate(now.timeInMillis))
        now.add(Calendar.DAY_OF_YEAR, -1)
        assertEquals("Yesterday", libraryDate(now.timeInMillis))
        assertEquals("New", LibraryCategory("id", "Ideas", 0).recent)
    }

    @Test fun reelItemDurationFormatting() {
        val baseItem = ReelItem(
            id = "test-1",
            title = "Test",
            creator = "Creator",
            platform = "instagram",
            durationMs = null,
            createdAt = "2026-10-28T00:00:00Z",
            categoryId = null
        )
        assertEquals("", baseItem.duration)
        assertEquals("", baseItem.copy(durationMs = 0L).duration)
        assertEquals("", baseItem.copy(durationMs = -100L).duration)
        assertEquals("00:21", baseItem.copy(durationMs = 21000L).duration)
        assertEquals("01:02", baseItem.copy(durationMs = 62739L).duration)
        assertEquals("01:01:05", baseItem.copy(durationMs = 3665000L).duration)

        assertEquals("", ReelMetadata(durationMs = null).duration)
        assertEquals("", ReelMetadata(durationMs = 0L).duration)
        assertEquals("00:21", ReelMetadata(durationMs = 21000L).duration)
        assertEquals("01:02", ReelMetadata(durationMs = 62739L).duration)
    }
}

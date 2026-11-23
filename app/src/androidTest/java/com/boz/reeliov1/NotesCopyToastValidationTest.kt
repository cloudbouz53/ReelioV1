package com.boz.reeliov1

import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.library.ReelNote
import com.boz.reeliov1.ui.components.ReelNotesSection
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** In-memory validation of Copy Note (no backend). Repeats the tap so a host can screenshot the Toast. */
class NotesCopyToastValidationTest {
    @get:Rule val compose = createComposeRule()
    @Test fun english() = run("en", "Copied to clipboard")
    @Test fun arabic() = run("ar", "تم النسخ إلى الحافظة")

    private fun run(tag: String, expected: String) {
        val text = if (tag == "ar") "ملاحظة تجريبية للنسخ" else "Sample note for copy test"
        compose.setContent {
            ReelioTheme(language = if (tag == "ar") com.boz.reeliov1.data.AppLanguage.ARABIC else com.boz.reeliov1.data.AppLanguage.ENGLISH) {
                ReelNotesSection(listOf(ReelNote("n1", text, "", "")), false, null, { _, _, d -> d(true) }, { _, d -> d(true) }, {})
            }
        }
        repeat(8) {
            compose.onNodeWithTag("note_copy").performClick()
            if (it == 0) {
                val cm = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                var got: String? = null
                InstrumentationRegistry.getInstrumentation().runOnMainSync { got = cm.primaryClip?.getItemAt(0)?.text?.toString() }
                assertEquals(text, got)
            }
            Thread.sleep(1000)
        }
    }
}

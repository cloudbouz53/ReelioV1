package com.boz.reeliov1.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.boz.reeliov1.R

/** Localizes Reelio-owned relative-date labels without changing saved Reel content. */
@Composable
fun localizedReelioDate(value: String, timestamp: Long? = null): String = when (value) {
    "Today" -> stringResource(R.string.date_today)
    "Yesterday" -> stringResource(R.string.date_yesterday)
    "New" -> stringResource(R.string.date_new)
    else -> if (timestamp == null) value else java.text.DateFormat.getDateInstance(
        java.text.DateFormat.MEDIUM, androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    ).format(java.util.Date(timestamp))
}

@Composable
fun localizedSavedTimestamp(value: String): String {
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val formatted = com.boz.reeliov1.data.library.formatSavedTimestamp(value, locale)
    val bidi = androidx.core.text.BidiFormatter.getInstance(locale)
    // Keep each localized segment intact when numeric dates meet RTL time markers.
    return bidi.unicodeWrap(formatted.split(" · ").joinToString(" · ") { bidi.unicodeWrap(it) })
}

package com.boz.reeliov1.data.library

import java.text.DateFormat
import java.text.SimpleDateFormat
import java.text.ParsePosition
import java.util.Locale
import java.util.TimeZone

fun formatSavedTimestamp(value: String, locale: Locale, zone: TimeZone = TimeZone.getDefault()): String {
    // Normalize fractional seconds to milliseconds before parsing; preserve the offset.
    val normalized = value.replace(Regex("(\\.\\d{3})\\d+"), "$1")
        .replace(Regex("\\.(\\d{1,2})(?=Z|[+-])")) { "." + it.groupValues[1].padEnd(3, '0') }
    val pattern = if (normalized.contains('.')) "yyyy-MM-dd'T'HH:mm:ss.SSSXXX" else "yyyy-MM-dd'T'HH:mm:ssXXX"
    val parser = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
    val position = ParsePosition(0)
    val date = parser.parse(normalized, position)
    if (date == null || position.index != normalized.length) return "—"
    val localizedDate = DateFormat.getDateInstance(DateFormat.MEDIUM, locale)
        .apply { timeZone = zone }.format(date)
    val localizedTime = DateFormat.getTimeInstance(DateFormat.SHORT, locale)
        .apply { timeZone = zone }.format(date)
    return "$localizedDate · $localizedTime"
}

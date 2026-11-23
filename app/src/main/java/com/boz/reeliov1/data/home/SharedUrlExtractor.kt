package com.boz.reeliov1.data.home

/** Extracts the first supported-platform video URL from shared text (EXTRA_TEXT); never returns arbitrary text. */
object SharedUrlExtractor {
    private val candidate = Regex("""(?i)(?:https?://)[^\s<>"']+""")
    private val trailing = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '\u2026')

    fun extract(text: String?): String? {
        if (text.isNullOrBlank()) return null
        for (m in candidate.findAll(text)) {
            val url = m.value.trimEnd(*trailing)
            if (SourceValidator.validate(url) is SourceValidation.Valid) return url
        }
        return null
    }
}

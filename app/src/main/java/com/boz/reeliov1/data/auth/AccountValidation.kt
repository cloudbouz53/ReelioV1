package com.boz.reeliov1.data.auth

/**
 * Field-level checks, phrased as stable codes rather than sentences.
 *
 * The UI maps a code to a string in the user's language; a code is also what the tests assert, so a copy
 * edit can never silently change which rule fired.
 */
object AccountValidation {

    /** Long enough to be real, short enough that a provider echo cannot blow up a log or a payload. */
    const val MIN_PASSWORD = 8
    const val MAX_PASSWORD = 128
    private const val MAX_EMAIL = 254

    /** Trimmed and lower-cased: Firebase treats addresses case-insensitively, so the app must too. */
    fun normalizeEmail(raw: String?): String = raw?.trim()?.lowercase().orEmpty()

    /** @return a reason code, or null when the field is usable. */
    fun emailError(raw: String?): String? {
        val email = raw?.trim().orEmpty()
        if (email.isEmpty()) return "EMAIL_REQUIRED"
        if (email.length > MAX_EMAIL) return "EMAIL_INVALID"
        if (email.any { it.isWhitespace() }) return "EMAIL_INVALID"
        val parts = email.split('@')
        // Exactly one separator, non-empty local part, and a domain with at least one dot that neither
        // starts nor ends the domain and contains no empty label.
        if (parts.size != 2) return "EMAIL_INVALID"
        val (local, domain) = parts
        if (local.isEmpty() || domain.isEmpty()) return "EMAIL_INVALID"
        if (!domain.contains('.')) return "EMAIL_INVALID"
        if (domain.startsWith('.') || domain.endsWith('.')) return "EMAIL_INVALID"
        if (domain.split('.').any { it.isEmpty() }) return "EMAIL_INVALID"
        if (domain.any { it.isWhitespace() } || local.any { it.isWhitespace() }) return "EMAIL_INVALID"
        return null
    }

    fun passwordError(raw: String?): String? {
        val password = raw.orEmpty()
        if (password.isEmpty()) return "PASSWORD_REQUIRED"
        if (password.length < MIN_PASSWORD) return "PASSWORD_TOO_SHORT"
        if (password.length > MAX_PASSWORD) return "PASSWORD_TOO_LONG"
        return null
    }

    /** A reset carries no password, so only the address is validated. */
    fun resetError(raw: String?): String? = emailError(raw)
}

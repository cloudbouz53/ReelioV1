package com.boz.reeliov1.data.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Client-side validation exists to stop an obviously wrong value reaching the identity provider, and to
 * tell the user which field is wrong in their own language. It is never a security control: the
 * authoritative policy lives in Firebase, and nothing here decides ownership.
 */
class AccountValidationTest {

    @Test
    fun `blank email is required, not invalid`() {
        assertEquals("EMAIL_REQUIRED", AccountValidation.emailError("   "))
        assertEquals("EMAIL_REQUIRED", AccountValidation.emailError(null))
    }

    @Test
    fun `malformed emails are rejected before a network call`() {
        for (bad in listOf("nope", "a@b", "@b.com", "a b@c.com", "a@@b.com", "a@b..com", "a@.com")) {
            assertEquals("EMAIL_INVALID for $bad", "EMAIL_INVALID", AccountValidation.emailError(bad))
        }
    }

    @Test
    fun `an ordinary email passes, trimmed`() {
        assertNull(AccountValidation.emailError("  person@example.com "))
        assertEquals("person@example.com", AccountValidation.normalizeEmail("  person@EXAMPLE.com "))
    }

    @Test
    fun `passwords must be long enough and not blank`() {
        assertEquals("PASSWORD_REQUIRED", AccountValidation.passwordError(""))
        assertEquals("PASSWORD_TOO_SHORT", AccountValidation.passwordError("short"))
        assertEquals("PASSWORD_TOO_LONG", AccountValidation.passwordError("x".repeat(129)))
        assertNull(AccountValidation.passwordError("correct horse battery"))
    }

    @Test
    fun `a reset only needs a valid email, never a password`() {
        assertEquals("EMAIL_REQUIRED", AccountValidation.resetError(""))
        assertEquals("EMAIL_INVALID", AccountValidation.resetError("nope"))
        assertNull(AccountValidation.resetError("person@example.com"))
    }
}

/**
 * Local data can only be attached to an account once, so the decision to attach it is made explicitly and
 * recorded. These tests pin the two situations where the app must ask rather than assume.
 */
class AuthConsentTest {

    @Test
    fun `an empty device can sign in freely`() {
        assertEquals(
            AuthConsent.Decision.Proceed,
            AuthConsent.decide(localRecords = 0, signedInUid = null, targetUid = null)
        )
    }

    @Test
    fun `existing local data with no account requires consent before attaching it`() {
        assertEquals(
            AuthConsent.Decision.ConsentRequired(AuthConsent.Reason.LOCAL_DATA_WITHOUT_ACCOUNT),
            AuthConsent.decide(localRecords = 12, signedInUid = null, targetUid = null)
        )
    }

    @Test
    fun `switching accounts with local data requires consent`() {
        assertEquals(
            AuthConsent.Decision.ConsentRequired(AuthConsent.Reason.ACCOUNT_SWITCH_WITH_LOCAL_DATA),
            AuthConsent.decide(localRecords = 3, signedInUid = "uid-a", targetUid = "uid-b")
        )
    }

    @Test
    fun `re-signing into the same account is not a switch`() {
        assertEquals(
            AuthConsent.Decision.Proceed,
            AuthConsent.decide(localRecords = 3, signedInUid = "uid-a", targetUid = "uid-a")
        )
    }

    @Test
    fun `consent is remembered per account and never leaks across owners`() {
        val store = AuthConsent.MemoryStore()
        assertEquals(false, AuthConsent.hasConsent(store, "uid-a"))
        AuthConsent.record(store, "uid-a")
        assertEquals(true, AuthConsent.hasConsent(store, "uid-a"))
        assertEquals("a second account must ask again", false, AuthConsent.hasConsent(store, "uid-b"))
    }
}

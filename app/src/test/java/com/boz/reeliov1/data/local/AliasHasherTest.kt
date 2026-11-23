package com.boz.reeliov1.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AliasHasherTest {
    // Values computed with backend/reelio/store.py alias_key: sha256 hex of 'url:'+url / 'identity:'+identity.
    @Test fun matchesBackendAliasKeyForUrl() {
        assertEquals(sha("url:https://example.com/a"), AliasHasher.hash(AliasKinds.CANONICAL_URL, "https://example.com/a"))
        assertEquals(sha("url:https://example.com/a"), AliasHasher.hash(AliasKinds.KNOWN_ALIAS, "https://example.com/a"))
    }
    @Test fun matchesBackendAliasKeyForIdentity() {
        assertEquals(sha("identity:youtube:abc"), AliasHasher.hash(AliasKinds.PLATFORM_ID, "youtube:abc"))
    }
    @Test fun urlAndIdentityNamespacesDiffer() {
        assertNotEquals(AliasHasher.hash(AliasKinds.CANONICAL_URL, "x"), AliasHasher.hash(AliasKinds.PLATFORM_ID, "x"))
    }
    @Test fun blankValuesAreRejected() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { AliasHasher.hash(AliasKinds.CANONICAL_URL, " ") }
    }
    private fun sha(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}

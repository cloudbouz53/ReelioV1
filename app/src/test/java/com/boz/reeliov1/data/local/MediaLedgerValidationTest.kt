package com.boz.reeliov1.data.local

import org.junit.Test
import org.junit.Assert.assertThrows

class MediaLedgerValidationTest {
    private val entry = MediaLedgerEntry("m", "owner", "r", "video", "opaque_1", "a".repeat(64), 1, "PENDING", 1, 1)

    @Test fun acceptsValidPending() { MediaLedgerValidation.requirePending("owner", entry) }

    @Test fun acceptsInstallerStorageIdentity() {
        val ownerHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest("owner".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val key = "$ownerHash/12345678-1234-1234-1234-123456789abc"
        MediaLedgerValidation.requirePending("owner", entry.copy(relativeStorageKey = key))
    }

    @Test fun rejectsInstallerIdentitySubstitutionAndMalformedPaths() {
        val valid = MediaStorageKey.fromAllocation("owner", "12345678-1234-1234-1234-123456789abc").value
        val foreign = MediaStorageKey.fromAllocation("other", "12345678-1234-1234-1234-123456789abc").value
        for (key in listOf(foreign, "/$valid", "../$valid", "$valid/..", valid.uppercase(), valid.replace('/', '\\'))) {
            assertThrows(IllegalArgumentException::class.java) { MediaLedgerValidation.requirePending("owner", entry.copy(relativeStorageKey = key)) }
        }
    }

    @Test fun rejectsWrongOwnerAndNonPending() {
        assertThrows(IllegalArgumentException::class.java) { MediaLedgerValidation.requirePending("other", entry) }
        assertThrows(IllegalArgumentException::class.java) { MediaLedgerValidation.requirePending("owner", entry.copy(installationState = "INSTALLED")) }
    }

    @Test fun rejectsPathsAndInvalidIntegrityMetadata() {
        for (key in listOf("/absolute", "../escape", "x/y", "")) {
            assertThrows(IllegalArgumentException::class.java) { MediaLedgerValidation.requirePending("owner", entry.copy(relativeStorageKey = key)) }
        }
        assertThrows(IllegalArgumentException::class.java) { MediaLedgerValidation.requirePending("owner", entry.copy(sha256 = "bad")) }
        assertThrows(IllegalArgumentException::class.java) { MediaLedgerValidation.requirePending("owner", entry.copy(byteLength = -1)) }
    }
}

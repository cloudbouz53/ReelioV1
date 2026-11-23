package com.boz.reeliov1.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MediaStorageKeyTest {
    private val id = "12345678-1234-1234-1234-123456789abc"

    @Test fun allocationRoundTripsForItsOwner() {
        val key = MediaStorageKey.fromAllocation("owner", id).value
        assertEquals(key, MediaStorageKey.parse("owner", key).value)
    }

    @Test fun rejectsForeignOwnersAndMalformedKeys() {
        val key = MediaStorageKey.fromAllocation("owner", id).value
        assertThrows(IllegalArgumentException::class.java) { MediaStorageKey.parse("other", key) }
        for (invalid in listOf("/$key", "../$key", "$key/..", key.uppercase(), key.replace('/', '\\'))) {
            assertThrows(IllegalArgumentException::class.java) { MediaStorageKey.parse("owner", invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { MediaStorageKey.fromAllocation("owner", "../$id") }
        assertThrows(IllegalArgumentException::class.java) { MediaStorageKey.fromAllocation(" ", id) }
    }
}

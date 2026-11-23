package com.boz.reeliov1.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class R2ObjectKeyTest {

    private val uid = "firebase-uid-abc"
    private val other = "firebase-uid-xyz"

    @Test
    fun allocatedKeyIsCanonicalAndOwnerScoped() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, "reel_1", "video/mp4")
        assertEquals("u/${R2ObjectKey.ownerScopeOf(uid)}/video/reel_1.mp4", key.value)
        assertTrue(key.sameOwnerAs(uid))
        assertFalse(key.sameOwnerAs(other))
        assertEquals(R2ObjectKey.Kind.VIDEO, key.kind)
        assertEquals("reel_1", key.objectId)
    }

    @Test
    fun ownerScopeIsDeterministicButDoesNotDiscloseTheUid() {
        assertEquals(R2ObjectKey.ownerScopeOf(uid), R2ObjectKey.ownerScopeOf(uid))
        val scope = R2ObjectKey.ownerScopeOf(uid)
        assertEquals(32, scope.length)
        assertFalse(scope.contains(uid))
        assertTrue(scope.all { it in "0123456789abcdef" })
    }

    @Test
    fun extensionComesFromTheMimeTypeNotTheCaller() {
        assertEquals("u/${R2ObjectKey.ownerScopeOf(uid)}/image/a.jpg",
            R2ObjectKey.allocate(uid, R2ObjectKey.Kind.IMAGE, "a", "image/jpeg").value)
        assertEquals("u/${R2ObjectKey.ownerScopeOf(uid)}/pdf/a.pdf",
            R2ObjectKey.allocate(uid, R2ObjectKey.Kind.PDF, "a", "application/pdf").value)
    }

    @Test
    fun rejectsMimeOutsideTheKindAllowList() {
        assertThrows(IllegalArgumentException::class.java) {
            R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, "a", "application/pdf")
        }
        assertThrows(IllegalArgumentException::class.java) {
            R2ObjectKey.allocate(uid, R2ObjectKey.Kind.IMAGE, "a", "application/x-msdownload")
        }
    }

    @Test
    fun rejectsObjectIdsThatCouldBreakOutOfTheirPrefix() {
        listOf("../escape", "a/b", "", "x".repeat(65), "with space", "dot.dot").forEach { bad ->
            assertThrows(bad, IllegalArgumentException::class.java) {
                R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, bad, "video/mp4")
            }
        }
    }

    @Test
    fun parseRejectsNonCanonicalKeys() {
        val scope = R2ObjectKey.ownerScopeOf(uid)
        listOf(
            "", "/u/$scope/video/a.mp4", "u/$scope/video/a.mp4/x",
            "u/$scope/video/../a.mp4", "u/$scope/secret/a.mp4",
            "u/${scope.uppercase()}/video/a.mp4", "u/$scope//a.mp4",
            "https://bucket.r2.dev/u/$scope/video/a.mp4?X-Amz-Signature=deadbeef",
            "bucket/$scope/video/a.mp4", "u/$scope/video/a.exe"
        ).forEach { bad ->
            assertThrows("accepted: $bad", IllegalArgumentException::class.java) { R2ObjectKey.parse(bad) }
        }
    }

    @Test
    fun parseOwnedRejectsAnotherUsersKey() {
        val foreign = R2ObjectKey.allocate(other, R2ObjectKey.Kind.VIDEO, "reel_1", "video/mp4")
        assertThrows(IllegalArgumentException::class.java) { R2ObjectKey.parseOwned(uid, foreign.value) }
        assertEquals(foreign, R2ObjectKey.parseOwned(other, foreign.value))
    }

    @Test
    fun parseRoundTripsAnAllocatedKey() {
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.TRANSCRIPT, "reel_9", "application/json")
        assertEquals(key, R2ObjectKey.parse(key.value))
        assertEquals(key.value, key.withoutExtension() + ".json")
    }

    @Test
    fun rejectsUnexpandedOrBlankOwner() {
        assertThrows(IllegalArgumentException::class.java) { R2ObjectKey.ownerScopeOf("") }
        assertThrows(IllegalArgumentException::class.java) { R2ObjectKey.ownerScopeOf("   ") }
    }
}

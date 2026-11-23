package com.boz.reeliov1.data.local

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The dispatcher exists because an unknown kind used to fall through `MetadataSyncPolicy`'s `when`
 * with no match and therefore pass unvalidated. These tests pin the routing down so that adding a
 * kind to [FirebaseSyncStore.KINDS] cannot reintroduce that hole.
 */
class SyncWirePolicyTest {

    private val uid = "firebase-uid-abc"

    private fun metadata() = buildJsonObject {
        put("title", "A reel")
        put("originalUrl", "https://www.instagram.com/reel/abc")
        put("platform", "instagram")
    }

    private fun knowledge() = buildJsonObject {
        put("schemaVersion", 2)
        put("title", "A reel")
        put("originalUrl", "https://www.instagram.com/reel/abc")
        put("platform", "instagram")
        put("createdAtMs", 1_700_000_000_000L)
    }

    @Test
    fun knowledgeKindIsAdmittedToTheProtocol() {
        assertTrue(SyncWirePolicy.KNOWLEDGE in FirebaseSyncStore.KINDS)
    }

    @Test
    fun eachTierUsesItsOwnPolicy() {
        // The knowledge payload is not a legal metadata payload and vice versa: the two tiers must
        // never be silently interchangeable, or a metadata write could overwrite a full record.
        assertTrue(runCatching {
            SyncWirePolicy.validate(uid, SyncWirePolicy.KNOWLEDGE, "reel_1", metadata())
        }.isFailure)
        assertTrue(runCatching {
            SyncWirePolicy.validate(uid, SyncWirePolicy.REELS, "reel_1", knowledge())
        }.isFailure)

        assertTrue(runCatching {
            SyncWirePolicy.validate(uid, SyncWirePolicy.KNOWLEDGE, "reel_1", knowledge())
        }.isSuccess)
        assertTrue(runCatching {
            SyncWirePolicy.validate(uid, SyncWirePolicy.REELS, "reel_1", metadata())
        }.isSuccess)
    }

    @Test
    fun payloadCapsFollowTheTier() {
        assertEquals(16_384, SyncWirePolicy.payloadCap(SyncWirePolicy.REELS))
        assertEquals(32_768, SyncWirePolicy.payloadCap(SyncWirePolicy.KNOWLEDGE))
        assertEquals(16_384, SyncWirePolicy.payloadCap("categories"))
    }

    @Test
    fun tombstonesAreEmptyForBothTiers() {
        listOf(SyncWirePolicy.REELS, SyncWirePolicy.KNOWLEDGE).forEach { kind ->
            assertTrue(kind, runCatching {
                SyncWirePolicy.validate(uid, kind, "reel_1", buildJsonObject {}, deleted = true)
            }.isSuccess)
            assertTrue(kind, runCatching {
                SyncWirePolicy.validate(uid, kind, "reel_1", knowledge(), deleted = true)
            }.isFailure)
        }
    }
}

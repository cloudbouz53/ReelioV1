package com.boz.reeliov1.data.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cloud-settlement legs for the P0 data-loss scenarios (gate plan Task 7).
 *
 * Each case drives the real [FirestoreSyncTransport] against the demo Firestore emulator and asserts
 * the server-side oracle directly: every accepted document lands at exactly base+1, tombstones are
 * terminal, and nothing references a deleted parent.
 */
@RunWith(AndroidJUnit4::class)
class CloudSettlementInstrumentationTest {
    private val f = Stage5TransportFixture

    private suspend fun FirestoreSyncTransport.create(id: String, kind: String, entityId: String, payload: kotlinx.serialization.json.JsonObject) =
        f.receipt(push(f.envelope(id, kind, entityId, "CREATE", 0, payload)))

    @Test fun x03_movedOutReelSurvivesSourceContentsDeletion() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val a = "xca$id"; val b = "xcb$id"; val r1 = "xr1$id"; val r2 = "xr2$id"
            transport.create("c1$id", "categories", a, buildJsonObject { put("name", "Source A") })
            transport.create("c2$id", "categories", b, buildJsonObject { put("name", "Destination B") })
            transport.create("r1$id", "reels", r1, f.reelPayload(r1))
            transport.create("r2$id", "reels", r2, f.reelPayload(r2))
            transport.create("m1$id", "memberships", r1, f.membershipPayload(r1, a))
            transport.create("m2$id", "memberships", r2, f.membershipPayload(r2, a))
            // R1 moves out of the source category first.
            f.receipt(transport.push(f.envelope("m1u$id", "memberships", r1, "UPDATE", 1, f.membershipPayload(r1, b))))
            // Contents delete of A: detach the remaining member, then delete the identity.
            f.receipt(transport.push(f.envelope("m2u$id", "memberships", r2, "UPDATE", 1, f.membershipPayload(r2, null))))
            assertEquals("ACCEPTED",
                f.status(f.receipt(transport.push(f.deleteEnvelope("dca$id", "categories", a, 1)))))

            val moved = f.doc(s.uid, "memberships", r1)
            assertEquals("the moved Reel keeps its destination assignment", b, moved.getString("payload.categoryId"))
            assertFalse(moved.getBoolean("deleted") == true)
            val reel = f.doc(s.uid, "reels", r1)
            assertFalse("a moved-out Reel is never deleted with its old category", reel.getBoolean("deleted") == true)
            assertEquals(1L, reel.getLong("revision"))
            assertTrue(f.doc(s.uid, "categories", a).getBoolean("deleted") == true)
        }
    }

    @Test fun r14_reelDeleteAndSourceContentsDeleteInEitherOrderPreserveUnrelatedReels() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val a = "rca$id"; val r1 = "rr1$id"; val r2 = "rr2$id"
            transport.create("ca$id", "categories", a, buildJsonObject { put("name", "Contents A") })
            transport.create("rr1c$id", "reels", r1, f.reelPayload(r1))
            transport.create("rr2c$id", "reels", r2, f.reelPayload(r2))
            transport.create("rm1$id", "memberships", r1, f.membershipPayload(r1, a))
            transport.create("rm2$id", "memberships", r2, f.membershipPayload(r2, a))

            // Order 1: the Reel is deleted before the category.
            f.receipt(transport.push(f.deleteEnvelope("rm1d$id", "memberships", r1, 1)))
            f.receipt(transport.push(f.deleteEnvelope("rr1d$id", "reels", r1, 1)))
            f.receipt(transport.push(f.envelope("rm2u$id", "memberships", r2, "UPDATE", 1, f.membershipPayload(r2, null))))
            f.receipt(transport.push(f.deleteEnvelope("dca1$id", "categories", a, 1)))

            // Order 2 (independent identities): the category goes first, then its former reel.
            val a2 = "rca2$id"; val r3 = "rr3$id"; val r4 = "rr4$id"
            transport.create("ca2$id", "categories", a2, buildJsonObject { put("name", "Contents A2") })
            transport.create("rr3c$id", "reels", r3, f.reelPayload(r3))
            transport.create("rr4c$id", "reels", r4, f.reelPayload(r4))
            transport.create("rm3$id", "memberships", r3, f.membershipPayload(r3, a2))
            transport.create("rm4$id", "memberships", r4, f.membershipPayload(r4, a2))
            f.receipt(transport.push(f.envelope("rm4u$id", "memberships", r4, "UPDATE", 1, f.membershipPayload(r4, null))))
            f.receipt(transport.push(f.envelope("rm3u$id", "memberships", r3, "UPDATE", 1, f.membershipPayload(r3, null))))
            f.receipt(transport.push(f.deleteEnvelope("dca2$id", "categories", a2, 1)))
            f.receipt(transport.push(f.deleteEnvelope("rr3d$id", "reels", r3, 1)))

            // Unrelated Reels keep their original revision in both orders.
            listOf(r2 to a, r4 to a2).forEach { (reelId, _) ->
                val doc = f.doc(s.uid, "reels", reelId)
                assertFalse("unrelated Reel $reelId must stay live", doc.getBoolean("deleted") == true)
                assertEquals(1L, doc.getLong("revision"))
            }
        }
    }

    @Test fun x04_movesAroundAContentsDeleteKeepExactlyOneLiveAssignment() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val a = "uca$id"; val b = "ucb$id"; val r1 = "ur1$id"; val r2 = "ur2$id"
            transport.create("uca$id", "categories", a, buildJsonObject { put("name", "A") })
            transport.create("ucb$id", "categories", b, buildJsonObject { put("name", "B") })
            transport.create("ur1$id", "reels", r1, f.reelPayload(r1))
            transport.create("ur2$id", "reels", r2, f.reelPayload(r2))
            transport.create("um1$id", "memberships", r1, f.membershipPayload(r1, a))
            transport.create("um2$id", "memberships", r2, f.membershipPayload(r2, a))

            // A pending move out, then the source contents delete.
            f.receipt(transport.push(f.envelope("um1u$id", "memberships", r1, "UPDATE", 1, f.membershipPayload(r1, b))))
            f.receipt(transport.push(f.envelope("um2u$id", "memberships", r2, "UPDATE", 1, f.membershipPayload(r2, null))))
            f.receipt(transport.push(f.deleteEnvelope("ucad$id", "categories", a, 1)))
            assertEquals(b, f.doc(s.uid, "memberships", r1).getString("payload.categoryId"))

            // A move INTO the category, then its contents delete: the assignment terminates with it.
            val a2 = "uca2$id"; val r3 = "ur3$id"
            transport.create("uca2c$id", "categories", a2, buildJsonObject { put("name", "A2") })
            transport.create("ur3c$id", "reels", r3, f.reelPayload(r3))
            transport.create("um3$id", "memberships", r3, f.membershipPayload(r3, null))
            f.receipt(transport.push(f.envelope("um3u$id", "memberships", r3, "UPDATE", 1, f.membershipPayload(r3, a2))))
            f.receipt(transport.push(f.deleteEnvelope("um3d$id", "memberships", r3, 2)))
            f.receipt(transport.push(f.deleteEnvelope("ur3d$id", "reels", r3, 1)))
            f.receipt(transport.push(f.deleteEnvelope("uca2d$id", "categories", a2, 1)))
            assertTrue(f.doc(s.uid, "memberships", r3).getBoolean("deleted") == true)
            // A later move cannot resurrect the terminated assignment.
            val late = f.receipt(transport.push(f.envelope("um3late$id", "memberships", r3, "UPDATE", 2, f.membershipPayload(r3, null))))
            assertEquals("CONFLICT", f.status(late))
            assertTrue(f.doc(s.uid, "memberships", r3).getBoolean("deleted") == true)
        }
    }

    @Test fun c08_categoryDeleteWithALiveReferenceWritesNoReceiptAndKeepsTheBase() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val a = "cca$id"; val r1 = "ccr1$id"
            transport.create("cca$id", "categories", a, buildJsonObject { put("name", "Referenced") })
            transport.create("ccr1$id", "reels", r1, f.reelPayload(r1))
            transport.create("ccm1$id", "memberships", r1, f.membershipPayload(r1, a))
            val deletion = f.deleteEnvelope("ccd$id", "categories", a, 1)
            assertEquals(PushOutcome.Refused("REFERENCES_PENDING"), transport.push(deletion))
            assertFalse("a waiting delete must not leave a receipt", f.receiptExists(s.uid, "ccd$id"))
            val category = f.doc(s.uid, "categories", a)
            assertFalse(category.getBoolean("deleted") == true)
            assertEquals("the base stays at its pre-delete revision", 1L, category.getLong("revision"))
            // Delivering the detach releases it, and the exact same immutable request settles.
            f.receipt(transport.push(f.deleteEnvelope("ccm1d$id", "memberships", r1, 1)))
            val accepted = f.receipt(transport.push(deletion))
            assertEquals("ACCEPTED", f.status(accepted))
            assertEquals(2L, f.resultRevision(accepted))
        }
    }

    @Test fun c15_identityStageFailureLeavesNoPartialCloudSettlement() = runBlocking {
        f.emulatorFixture { transport, s ->
            val id = f.suffix()
            val a = "lca$id"; val r1 = "lcr1$id"; val r2 = "lcr2$id"; val r3 = "lcr3$id"
            transport.create("lca$id", "categories", a, buildJsonObject { put("name", "Atomic") })
            transport.create("lcr1$id", "reels", r1, f.reelPayload(r1))
            transport.create("lcr2$id", "reels", r2, f.reelPayload(r2))
            transport.create("lcr3$id", "reels", r3, f.reelPayload(r3))
            transport.create("lcm1$id", "memberships", r1, f.membershipPayload(r1, a))
            transport.create("lcm2$id", "memberships", r2, f.membershipPayload(r2, a))
            transport.create("lcm3$id", "memberships", r3, f.membershipPayload(r3, a))

            // Reel stage: R1 is tombstoned first.
            f.receipt(transport.push(f.deleteEnvelope("lcm1d$id", "memberships", r1, 1)))
            f.receipt(transport.push(f.deleteEnvelope("lcr1d$id", "reels", r1, 1)))
            // Identity stage: R3 is still a live reference, so the category delete is a wait, not a write.
            assertEquals(PushOutcome.Refused("REFERENCES_PENDING"),
                transport.push(f.deleteEnvelope("lcad$id", "categories", a, 1)))
            assertFalse(f.receiptExists(s.uid, "lcad$id"))
            val category = f.doc(s.uid, "categories", a)
            assertFalse(category.getBoolean("deleted") == true)
            assertEquals(1L, category.getLong("revision"))
            // The sibling and the blocking reference are exactly as they were.
            assertFalse(f.doc(s.uid, "reels", r2).getBoolean("deleted") == true)
            assertEquals(1L, f.doc(s.uid, "reels", r2).getLong("revision"))
            assertFalse(f.doc(s.uid, "memberships", r3).getBoolean("deleted") == true)
        }
    }
}
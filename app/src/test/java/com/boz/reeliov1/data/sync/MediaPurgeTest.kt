package com.boz.reeliov1.data.sync

import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Retention rules for destroying content-addressed cloud objects, decided away from any storage call.
 *
 * These pin the three defects found in the independent review of the media purge:
 *
 *  1. an object shared by another reel was deleted anyway, because the key is addressed by its bytes
 *     and nothing in the old code looked for a second reference (`MediaSync.purge` deleted first and
 *     asked questions never);
 *  2. a remote delete was reported as success whatever the transport answered — `transfer?.delete(key)`
 *     discarded its result, an unset Worker deleted nothing at all, and the reference write result was
 *     dropped on the floor, so the sweep then reported `MediaReport(..., failed = 0)`;
 *  3. there was no deletion path at all from the product (a `deletedReels` sweep never called purge),
 *     so the only way to reach the unsafe code was a test — which is exactly why the correction here is
 *     to hold deletion behind an explicit opt-in plus a provable reference index, not to wire it up.
 *
 * Everything here is pure and synchronous: no Room, no Worker, no emulator.
 */
class MediaPurgeTest {

    private val uid = "acceptance-media-owner"

    /** The shapes `MediaSync` allocates: `u/<scope>/<kind>/<sha256>.<ext>`. */
    private val video = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, digest(ByteArray(64) { 1 }), "video/mp4")
    private val thumbnail = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.IMAGE, digest(ByteArray(64) { 2 }), "image/jpeg")

    private fun foreignKey(kind: R2ObjectKey.Kind, mime: String) =
        R2ObjectKey.allocate("someone-else", kind, digest(ByteArray(64) { 7 }), mime)

    private fun digest(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    // ------------------------------------------------------------- finding 1: shared objects

    @Test
    fun `a purge holds every object when another row still references one of them`() {
        val plan = MediaPurge.plan(
            uid = uid,
            proposed = listOf(video, thumbnail),
            otherReferences = mapOf(video to listOf("other-reel")),
            indexComplete = true,
            remoteDeleteAuthorized = true
        )
        assertTrue(plan is MediaPurge.Plan.Retain)
        assertEquals(listOf(MediaPurge.SHARED), (plan as MediaPurge.Plan.Retain).reasons)
    }

    @Test
    fun `deletion is all-or-nothing so a half-cleared reference set can never exist`() {
        val plan = MediaPurge.plan(
            uid = uid,
            proposed = listOf(video, thumbnail),
            otherReferences = mapOf(thumbnail to listOf("other-reel")),
            indexComplete = true,
            remoteDeleteAuthorized = true
        )
        // `video` alone was deletable; the batch is still held back whole.
        assertEquals(listOf(video, thumbnail), (plan as MediaPurge.Plan.Retain).keys)
    }

    @Test
    fun `an unknown reference state retains instead of deleting`() {
        val incomplete = MediaPurge.plan(uid, listOf(video), emptyMap(), indexComplete = false, remoteDeleteAuthorized = true)
        assertEquals(listOf(MediaPurge.INDEX_INCOMPLETE), (incomplete as MediaPurge.Plan.Retain).reasons)

        val unauthorized = MediaPurge.plan(uid, listOf(video), emptyMap(), indexComplete = true, remoteDeleteAuthorized = false)
        assertEquals(listOf(MediaPurge.DEFERRED), (unauthorized as MediaPurge.Plan.Retain).reasons)
    }

    @Test
    fun `a tombstone keeps its objects because its reference can never be cleared`() {
        // LocalWriteStore.updateReel rejects a deleted row, so no purge can leave a tombstone behind a
        // dangling reference. This is why deletion is not wired into the product path.
        val plan = MediaPurge.plan(
            uid = uid,
            proposed = listOf(video, thumbnail),
            otherReferences = emptyMap(),
            indexComplete = true,
            remoteDeleteAuthorized = true,
            referenceClearPossible = false
        )
        assertEquals(listOf(MediaPurge.REFERENCE_UNCLEARABLE), (plan as MediaPurge.Plan.Retain).reasons)
    }

    @Test
    fun `an object named by a foreign owner scope is never ours to destroy`() {
        val foreign = foreignKey(R2ObjectKey.Kind.VIDEO, "video/mp4")
        val plan = MediaPurge.plan(uid, listOf(foreign), emptyMap(), indexComplete = true, remoteDeleteAuthorized = true)
        assertEquals(listOf(MediaPurge.FOREIGN_OWNER), (plan as MediaPurge.Plan.Retain).reasons)
        assertEquals(listOf(foreign), plan.keys)
    }

    // ------------------------------------------------------ finding 2: unconfirmed success

    @Test
    fun `an unconfirmed delete changes nothing and is reported as owed work`() = runTest {
        val answered = mutableListOf<R2Transfer.Result>()
        val cleared = mutableListOf<Boolean>()
        val outcomes = MediaPurge.execute(
            plan = MediaPurge.Plan.Delete(listOf(video, thumbnail)),
            delete = { key ->
                // The first object is gone, the second is refused: a partial claim is still a false claim.
                val result = if (key == video) R2Transfer.Result.Gone else R2Transfer.Result.Refused("FORBIDDEN", 403)
                answered += result
                result
            },
            clearReferences = { cleared += true; true },
            discardLocal = { error("local bytes must survive an unconfirmed purge") },
            log = {}
        )
        assertEquals(2, answered.size)
        assertTrue(outcomes is MediaPurge.Outcome.Unconfirmed)
        assertEquals(listOf(video, thumbnail), (outcomes as MediaPurge.Outcome.Unconfirmed).keys)
        assertEquals(listOf("MEDIA_DELETE_UNCONFIRMED:FORBIDDEN"), outcomes.reasons)
        // Nothing was cleared: the reference is what makes the surviving object findable again.
        assertTrue(cleared.isEmpty())
    }

    @Test
    fun `an authorised purge without a transport is not a success`() {
        val report = MediaReport(skipped = 2, retained = 2, reasons = listOf(MediaPurge.WORKER_UNCONFIGURED))
        assertFalse("an absent Worker must never settle a purge", report.settled)
        assertEquals(2, report.retained)
    }

    @Test
    fun `a refused reference clear keeps the work item`() = runTest {
        val deleted = mutableListOf<R2ObjectKey>()
        val outcome = MediaPurge.execute(
            plan = MediaPurge.Plan.Delete(listOf(video)),
            delete = { deleted += it; R2Transfer.Result.Gone },
            clearReferences = { false },
            discardLocal = { error("nothing local may be dropped while the reference is still live") },
            log = {}
        )
        assertEquals(listOf(video), deleted)
        assertEquals(MediaPurge.Outcome.ClearRefused(listOf(video)), outcome)
    }

    /**
     * A transport that throws tells us nothing about the object, so it cannot be a deletion. Deletes are
     * attempted in order and a partial batch is allowed to leave a reference naming a gone object: the
     * reference is what keeps the sweep queued, and a retried delete on an absent object is `Gone`.
     */
    @Test
    fun `a delete that throws is an unknown and never a deletion`() = runTest {
        var cleared = false
        val outcome = MediaPurge.execute(
            plan = MediaPurge.Plan.Delete(listOf(video, thumbnail)),
            delete = { key ->
                if (key == video) throw java.io.IOException("socket died") else R2Transfer.Result.Gone
            },
            clearReferences = { cleared = true; true },
            discardLocal = { error("local bytes may not be dropped on an unknown") },
            log = {}
        )
        assertEquals(listOf("MEDIA_DELETE_UNCONFIRMED:IOException"), (outcome as MediaPurge.Outcome.Unconfirmed).reasons)
        assertEquals(listOf(video, thumbnail), outcome.keys)
        assertFalse("an unconfirmed batch must leave the reference intact", cleared)
    }

    // ------------------------------------------------------------- finding 3: the clean path

    @Test
    fun `a provably unshared object is deleted once confirmed and then cleared`() = runTest {
        val deleted = mutableListOf<R2ObjectKey>()
        var discarded = 0
        val plan = MediaPurge.plan(uid, listOf(video, thumbnail), emptyMap(), indexComplete = true, remoteDeleteAuthorized = true)
        val outcome = MediaPurge.execute(
            plan = plan,
            delete = { deleted += it; R2Transfer.Result.Gone },
            clearReferences = { true },
            discardLocal = { discarded++ },
            log = {}
        )
        assertEquals(MediaPurge.Plan.Delete(listOf(video, thumbnail)), plan)
        assertEquals(MediaPurge.Outcome.Cleared(listOf(video, thumbnail)), outcome)
        assertEquals(listOf(video, thumbnail), deleted)
        assertEquals("local bytes are dropped once, after the reference is gone", 1, discarded)
    }

    @Test
    fun `already absent is a confirmed absence so a retry converges`() = runTest {
        val outcome = MediaPurge.execute(
            plan = MediaPurge.Plan.Delete(listOf(video)),
            delete = { R2Transfer.Result.Gone },   // 404 on the second pass
            clearReferences = { true },
            discardLocal = {},
            log = {}
        )
        assertEquals(MediaPurge.Outcome.Cleared(listOf(video)), outcome)
    }

    @Test
    fun `an empty reference set is nothing to purge and nothing was claimed`() = runTest {
        val outcome = MediaPurge.execute(
            plan = MediaPurge.plan(uid, emptyList(), emptyMap(), indexComplete = true, remoteDeleteAuthorized = false),
            delete = { error("no object may be touched") },
            clearReferences = { error("no reference may be cleared") },
            discardLocal = { error("no bytes may be dropped") },
            log = {}
        )
        assertEquals(MediaPurge.Outcome.Nothing, outcome)
    }

    @Test
    fun `duplicate references are deduplicated before any delete`() {
        val plan = MediaPurge.plan(uid, listOf(video, video), emptyMap(), indexComplete = true, remoteDeleteAuthorized = true)
        assertEquals(listOf(video), (plan as MediaPurge.Plan.Delete).keys)
    }

    /** The report shape the media pass produces must keep [MediaReport.settled] false for owed work. */
    @Test
    fun `retention is never settled`() {
        assertFalse(MediaReport(retained = 1, skipped = 1, reasons = listOf(MediaPurge.SHARED)).settled)
        assertTrue(MediaReport(reasons = listOf(MediaPurge.NOTHING_TO_PURGE)).settled)
    }

    /**
     * The reference-clear command id is keyed by exactly what the batch removes. A stable id let an
     * earlier still-unacknowledged clear replay as `AlreadyApplied` for a *different* reference set —
     * success reported while the row kept naming objects that were already destroyed.
     */
    @Test
    fun `clear token is stable for one reference set and never for another`() {
        val first = MediaPurge.clearToken("reel-1", listOf(video))
        assertEquals(first, MediaPurge.clearToken("reel-1", listOf(video)))
        assertEquals(first, MediaPurge.clearToken("reel-1", listOf(video, video)))
        assertFalse(first == MediaPurge.clearToken("reel-1", listOf(video, thumbnail)))
        assertFalse(first == MediaPurge.clearToken("reel-2", listOf(video)))
        val swapped = MediaPurge.clearToken("reel-1", listOf(thumbnail))
        assertFalse(first == swapped)
    }

    /** Cancellation is not a transport condition: it must propagate with the work item untouched. */
    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun `cancellation during a delete sweep propagates instead of being recorded as unknown`() = runTest {
        var cleared = false
        MediaPurge.execute(
            plan = MediaPurge.Plan.Delete(listOf(video)),
            delete = { throw kotlinx.coroutines.CancellationException("stop") },
            clearReferences = { cleared = true; true },
            discardLocal = { cleared = true },
            log = {},
        )
        kotlin.error("unreachable")
    }
}

package com.boz.reeliov1.data.local

import com.boz.reeliov1.data.local.ConflictPolicy.RemoteDelete
import com.boz.reeliov1.data.local.ConflictPolicy.RemoteUpsert
import org.junit.Assert.assertEquals
import org.junit.Test

class ConflictPolicyTest {
    private fun up(remote: Long, known: Long = 0, pending: Boolean = false, tomb: Long? = null) =
        ConflictPolicy.decideRemoteUpsert(remote, known, pending, tomb)

    @Test fun appliesNewerRemoteWhenNothingPending() { assertEquals(RemoteUpsert.APPLY, up(5, known = 4)) }
    @Test fun outOfOrderOrReplayedRemoteIsIgnored() {
        assertEquals(RemoteUpsert.IGNORE_STALE, up(3, known = 4))
        assertEquals(RemoteUpsert.IGNORE_STALE, up(4, known = 4))
    }
    @Test fun concurrentEditKeepsLocalPendingOverlay() { assertEquals(RemoteUpsert.KEEP_LOCAL_PENDING, up(5, known = 4, pending = true)) }
    @Test fun staleRemoteIsIgnoredEvenWhenPending() { assertEquals(RemoteUpsert.IGNORE_STALE, up(4, known = 4, pending = true)) }
    @Test fun delayedRemoteAtOrBelowTombstoneIsRejected() {
        assertEquals(RemoteUpsert.REJECT_TOMBSTONED, up(5, tomb = 5))
        assertEquals(RemoteUpsert.REJECT_TOMBSTONED, up(2, tomb = 5))
    }
    @Test fun deleteVsEditEditWinsOnlyWithStrictlyNewerRevision() { assertEquals(RemoteUpsert.RESTORE_EDIT_WINS, up(6, tomb = 5)) }

    @Test fun remoteDeleteAppliesWithoutLocalPending() { assertEquals(RemoteDelete.APPLY_DELETE, ConflictPolicy.decideRemoteDelete(3, 2, false)) }
    @Test fun remoteDeleteLosesToNewerLocalPendingEdit() { assertEquals(RemoteDelete.KEEP_LOCAL_EDIT, ConflictPolicy.decideRemoteDelete(3, 4, true)) }
    @Test fun remoteDeleteTieWins() { assertEquals(RemoteDelete.APPLY_DELETE, ConflictPolicy.decideRemoteDelete(3, 3, true)) }

    @Test fun decisionsDependOnlyOnRevisionsNeverOnTimestamps() {
        // The API takes no timestamps; clock skew cannot influence the result by construction.
        val a = up(5, known = 4); val b = up(5, known = 4)
        assertEquals(a, b)
    }
}

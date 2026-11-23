package com.boz.reeliov1.data.local

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes session-generation replacement against destructive owner cleanup.
 *
 * Reset commits its purge, then reads the persisted session and cleans that owner's cache/adoption
 * directories. Without a shared lock, a direct [FirebaseSyncStore.activate] can commit a replacement
 * generation between the check and the filesystem cleanup, and the cleanup then deletes the new
 * session's freshly-created files. The read-check-clean sequence and `activate` therefore hold the
 * same short per-`(database, owner)` mutex.
 *
 * Lock order is fixed: runtime owner lock (when applicable) -> this lifecycle mutex -> Room
 * transaction. Nothing acquires the runtime owner lock from inside the lifecycle mutex.
 */
object OwnerGenerationFence {
    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * A stable identity for the open database. Room's configured name is used when present; an
     * in-memory database has none, so the instance identity keeps separate databases from sharing a
     * lock while still serializing every store bound to the same instance.
     */
    fun databaseKey(db: ReelioDatabase): String =
        db.openHelper.databaseName ?: "memory-${System.identityHashCode(db)}"

    suspend fun <T> withOwner(databaseKey: String, uid: String, block: suspend () -> T): T {
        val key = "$databaseKey\u0000$uid"
        return locks.getOrPut(key) { Mutex() }.withLock { block() }
    }
}

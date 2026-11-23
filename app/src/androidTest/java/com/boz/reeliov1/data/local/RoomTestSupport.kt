package com.boz.reeliov1.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.After

const val U1 = "user-1"
const val U2 = "user-2"

fun reel(id: String, created: Long = 1_000, canonical: String? = "yt:$id", url: String = "https://example.com/$id") = ReelEntity(
    id = id, userId = U1, platform = "youtube", platformContentId = id, canonicalIdentity = canonical, contentType = "VIDEO",
    originalUrl = url, canonicalUrl = url, metadataJson = "{}", mediaJson = "{}", transcriptJson = "{}", processingJson = "{}",
    schemaVersion = 1, revision = 0, createdAtMs = created, updatedAtMs = created, deletedAtMs = null,
    syncState = SyncStates.SYNCED, remoteVersion = 0, baseRemoteVersion = 0
)

fun note(id: String, reelId: String) = NoteEntity(id, reelId, U1, "text-$id", 1, 1, null, SyncStates.SYNCED, 0)

abstract class RoomTestBase {
    protected val context: Context = ApplicationProvider.getApplicationContext()
    private val opened = mutableListOf<ReelioDatabase>()
    protected var clock = 10_000L
    protected fun memoryDb() = Room.inMemoryDatabaseBuilder(context, ReelioDatabase::class.java).build().also(opened::add)
    protected fun fileDb(name: String) = Room.databaseBuilder(context, ReelioDatabase::class.java, name).build().also(opened::add)
    protected fun store(db: ReelioDatabase, cap: Int = LocalWriteStore.PENDING_QUEUE_CAP) = LocalWriteStore(db, now = { clock++ }, queueCap = cap)

    @After fun closeAll() { opened.forEach { if (it.isOpen) it.close() }; context.deleteDatabase("stage2-restart.db") }
}

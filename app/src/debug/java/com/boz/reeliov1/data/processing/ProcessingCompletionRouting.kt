package com.boz.reeliov1.data.processing

import android.content.Context
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import com.boz.reeliov1.data.sync.EmulatorSyncRuntime
import com.boz.reeliov1.data.sync.MediaChannels
import com.boz.reeliov1.data.sync.SyncRuntime
import java.io.File

/**
 * Debug routing. Room is the only mode; the emulator runtime remains an explicit test fallback.
 * No initialization, sign-in, endpoint discovery or production fallback lives here.
 */
internal object ProcessingCompletionRouting {
    fun store(context: Context) = CompletedReelStore(File(context.noBackupFilesDir, "stage6-completed"))

    fun bridge(context: Context): CompletionHandoff =
        RoomCompletionHandoff(::activeSyncRuntime)

    /**
     * The durable directory that the cloud media tier uploads from.
     */
    fun mediaChannels(context: Context): MediaChannels =
        MediaChannels(File(context.noBackupFilesDir, "cloud-media"))

    fun completionSink(context: Context): CompletionSink =
        RoomCompletionSink(RoomCompletionHandoff(::activeSyncRuntime))

    /** The cloud continuation after a local commit: media, then knowledge, then the outbox drain. */
    fun completionContinuation(context: Context): CompletionContinuation =
        CloudCompletionContinuation(::activeSyncRuntime)

    /** Pre-paid duplicate detection over the aliases a completed commit writes. */
    fun duplicateIndex(context: Context): DuplicateIndex =
        RoomDuplicateIndex(::activeSyncRuntime)
}

/**
 * The admitted session comes from *whichever* runtime holds one, never from a guessed identity.
 *
 * Preferring the runtime that *has* a session is the only rule that is correct in both orders
 * (production installed but not yet admitted vs. emulator session already fenced), and it cannot
 * leak across owners because a session is never shared between the two.
 */
internal fun activeSyncRuntime(): SyncRuntime? {
    val production = AndroidCloudStartup.runtime()
    val emulator = EmulatorSyncRuntime.current()
    return listOf(production, emulator)
        .filterNotNull()
        .firstOrNull { it.session.value != null }
        ?: production
        ?: emulator
}
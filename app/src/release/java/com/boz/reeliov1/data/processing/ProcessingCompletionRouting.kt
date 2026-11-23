package com.boz.reeliov1.data.processing

import android.content.Context
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import com.boz.reeliov1.data.sync.MediaChannels
import com.boz.reeliov1.data.sync.SyncRuntime
import java.io.File

/**
 * Release completion routing. Room owns the completion ledger and the media bytes; there is no
 * loopback runtime.
 *
 * An admitted session is required for every operation (the adapters report UNAUTHORIZED otherwise).
 * The entry gate is what explains a missing configuration; this object never invents one.
 */
internal object ProcessingCompletionRouting {
    private fun productionRuntime(): SyncRuntime? = AndroidCloudStartup.runtime()

    fun store(context: Context) = CompletedReelStore(File(context.noBackupFilesDir, "stage6-completed"))

    fun bridge(context: Context): CompletionHandoff =
        RoomCompletionHandoff(::productionRuntime)

    fun mediaChannels(context: Context): MediaChannels =
        MediaChannels(File(context.noBackupFilesDir, "cloud-media"))

    fun completionSink(context: Context): CompletionSink =
        RoomCompletionSink(RoomCompletionHandoff(::productionRuntime))

    fun completionContinuation(context: Context): CompletionContinuation =
        CloudCompletionContinuation(::productionRuntime)

    fun duplicateIndex(context: Context): DuplicateIndex =
        RoomDuplicateIndex(::productionRuntime)
}
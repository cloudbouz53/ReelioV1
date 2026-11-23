package com.boz.reeliov1.data.management

import android.util.Log
import java.security.MessageDigest

/**
 * Diagnostics for import. Lines carry reason or step codes and opaque ids only, never URLs, titles,
 * transcripts, note text or credentials (spec "Import outcomes are diagnosable without exposing content").
 */
internal fun interface ImportLogSink { fun line(text: String) }

internal class ImportLog(private val sink: ImportLogSink) {
    fun reelNotImported(reason: ImportReason, archiveId: String) = sink.line("reason=${reason.name} item=${opaque(archiveId)}")
    fun stopped(step: String) = sink.line("step=$step")

    companion object {
        const val TAG = "ReelioImport"
        val None = ImportLog { }
        fun android() = ImportLog { Log.i(TAG, it) }
        private val opaqueId = Regex("[0-9a-f-]{8,64}")

        /** Archive ids are UUIDs; anything else is replaced by a short digest so the line stays opaque. */
        internal fun opaque(id: String): String = if (opaqueId.matches(id)) id else
            MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
    }
}

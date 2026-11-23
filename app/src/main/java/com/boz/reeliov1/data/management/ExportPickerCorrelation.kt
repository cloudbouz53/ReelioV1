package com.boz.reeliov1.data.management

/**
 * Immutable correlation evidence for one explicitly confirmed picker launch.
 * NOT live authority: a coordinator must retain the original authenticator, reverify the
 * private archive, and perform the returned transition through the journal's fenced CAS.
 * Never restore this object as authority from SavedState, a URI, or a serialized job.
 * No URI, File, stream, writer, retry or publication API is intentionally exposed here.
 */
internal class ExportPickerCorrelation private constructor(
    val identity: ExportJobIdentity,
    val commitment: ExportArchiveCommitment,
    val ticket: ExportPickerTicket,
    val revision: Long
) {
    /** Pure validation only. Journal CAS, not this value, consumes the result durably. */
    fun receive(record: ExportJobRecord, original: ExportSessionEvidence): ExportPublicationCheckpoint {
        requireOutstanding(record, original)
        return record.checkpoint.receive(ticket, original)
    }

    /** A null result does not prove that the provider never created a document. */
    fun cancel(record: ExportJobRecord, original: ExportSessionEvidence): ExportPublicationCheckpoint {
        requireOutstanding(record, original)
        return record.checkpoint.failed()
    }

    private fun requireOutstanding(record: ExportJobRecord, original: ExportSessionEvidence) {
        check(record.history.none { it.recovered }) { "EXPORT_RECOVERED_NO_AUTHORITY" }
        val checkpoint = record.checkpoint
        checkpoint.requirePickerResult(ticket, original)
        check(checkpoint.identity == identity && checkpoint.commitment == commitment &&
            checkpoint.revision == revision) { "STALE_EXPORT_PICKER_CORRELATION" }
    }

    companion object {
        /** Only after confirmation has been durably committed, BEFORE launching the picker. */
        fun capture(outstanding: ExportJobRecord, original: ExportSessionEvidence): ExportPickerCorrelation {
            check(outstanding.history.none { it.recovered }) { "EXPORT_RECOVERED_NO_AUTHORITY" }
            val checkpoint = outstanding.checkpoint
            checkpoint.requireSession(original)
            val ticket = checkpoint.pickerTicket()
            return ExportPickerCorrelation(checkpoint.identity, checkNotNull(checkpoint.commitment), ticket, checkpoint.revision)
        }
    }
}

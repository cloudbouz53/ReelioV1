package com.boz.reeliov1.data.management

import java.io.*
import java.security.MessageDigest
import java.util.UUID

internal enum class ExportExternalEffect { NONE, DESTINATION_MAY_EXIST, OUTPUT_UNCERTAIN, VERIFIED_OUTPUT }
internal data class ExportJobEvent(val checkpoint: ExportPublicationCheckpoint, val at: Long, val recovered: Boolean)

/** Evidence only. No deserialized value is a live authentication capability. */
internal data class ExportJobRecord private constructor(val history: List<ExportJobEvent>) {
    val checkpoint get() = history.last().checkpoint
    val createdAt get() = history.first().at
    val updatedAt get() = history.last().at
    val externalEffect: ExportExternalEffect get() = when (checkpoint.state) {
        ExportPublicationState.CAPTURED, ExportPublicationState.SNAPSHOTTING, ExportPublicationState.BUILDING,
        ExportPublicationState.VERIFYING, ExportPublicationState.VERIFIED_PRIVATE, ExportPublicationState.ABORTED_PRIVATE -> ExportExternalEffect.NONE
        ExportPublicationState.PICKER_OUTSTANDING, ExportPublicationState.DESTINATION_RECEIVED,
        ExportPublicationState.DESTINATION_MAY_EXIST -> ExportExternalEffect.DESTINATION_MAY_EXIST
        ExportPublicationState.VERIFIED_COMPLETION, ExportPublicationState.COMPLETED_BUT_SESSION_INVALIDATED -> ExportExternalEffect.VERIFIED_OUTPUT
        else -> ExportExternalEffect.OUTPUT_UNCERTAIN
    }

    fun advance(revision: Long, current: ExportSessionEvidence, at: Long,
                change: (ExportPublicationCheckpoint) -> ExportPublicationCheckpoint): ExportJobRecord {
        check(history.none { it.recovered }) { "EXPORT_RECOVERED_NO_AUTHORITY" }
        checkpoint.requireSession(current)
        check(checkpoint.revision == revision) { "STALE_EXPORT_REVISION" }
        val next = change(checkpoint)
        check(validNext(checkpoint, next)) { "INVALID_EXPORT_TRANSITION" }
        return append(next, at, false)
    }

    /** Even completed records lose authority. No publication work is scheduled here. */
    fun recover(at: Long): ExportJobRecord {
        if (history.any { it.recovered }) return this
        val next = checkpoint.invalidated().let {
            if (it == checkpoint) it.copy(revision = Math.addExact(it.revision, 1)) else it
        }
        return append(next, at, true)
    }

    private fun append(next: ExportPublicationCheckpoint, at: Long, recovered: Boolean): ExportJobRecord {
        check(at >= updatedAt && history.size < 64) { "INVALID_EXPORT_HISTORY" }
        return ExportJobRecord(history + ExportJobEvent(next, at, recovered))
    }

    fun encode(): ByteArray {
        val payload = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(1); out.writeInt(history.size)
                history.forEach { event ->
                    val c = event.checkpoint; val i = c.identity; val o = i.owner
                    listOf(i.jobId, o.uid, o.sessionId, o.generation, o.processId, i.snapshotId, i.privateArchiveId, i.kind).forEach(out::writeUTF)
                    out.writeInt(i.version); out.writeUTF(c.state.name); out.writeLong(c.revision)
                    out.writeBoolean(c.commitment != null)
                    c.commitment?.let { out.writeLong(it.length); out.writeUTF(it.sha256); out.writeUTF(it.ownerEvidenceId) }
                    out.writeBoolean(c.attemptId != null); c.attemptId?.let(out::writeUTF)
                    out.writeLong(event.at); out.writeBoolean(event.recovered)
                }
            }
        }.toByteArray()
        return payload + MessageDigest.getInstance("SHA-256").digest(payload)
    }

    companion object {
        fun create(owner: ExportSessionEvidence, at: Long): ExportJobRecord {
            require(at >= 0)
            val identity = ExportJobIdentity(UUID.randomUUID().toString(), owner, UUID.randomUUID().toString(), UUID.randomUUID().toString())
            return ExportJobRecord(listOf(ExportJobEvent(ExportPublicationCheckpoint(identity), at, false)))
        }

        fun decode(bytes: ByteArray): ExportJobRecord {
            require(bytes.size in 40..1_048_576) { "INVALID_EXPORT_JOURNAL" }
            val payload = bytes.copyOf(bytes.size - 32)
            check(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload), bytes.takeLast(32).toByteArray())) { "CORRUPT_EXPORT_JOURNAL" }
            val input = DataInputStream(payload.inputStream())
            check(input.readInt() == 1)
            val count = input.readInt(); check(count in 1..64)
            val events = (1..count).map {
                val id = input.readUTF()
                val owner = ExportSessionEvidence(input.readUTF(), input.readUTF(), input.readUTF(), input.readUTF())
                val identity = ExportJobIdentity(id, owner, input.readUTF(), input.readUTF(), input.readUTF(), input.readInt())
                val state = ExportPublicationState.valueOf(input.readUTF()); val revision = input.readLong()
                val commitment = if (input.readBoolean()) ExportArchiveCommitment(input.readLong(), input.readUTF(), input.readUTF()) else null
                val attempt = if (input.readBoolean()) input.readUTF() else null
                ExportJobEvent(ExportPublicationCheckpoint(identity, state, commitment, attempt, revision), input.readLong(), input.readBoolean())
            }
            check(input.available() == 0)
            val first = events.first()
            check(first.at >= 0 && !first.recovered && first.checkpoint == ExportPublicationCheckpoint(first.checkpoint.identity))
            var result = ExportJobRecord(listOf(first))
            for (event in events.drop(1)) {
                val expected = if (event.recovered) result.recover(event.at) else
                    result.advance(result.checkpoint.revision, result.checkpoint.identity.owner, event.at) { event.checkpoint }
                check(expected.history.last() == event && expected.history.size == result.history.size + 1)
                result = expected
            }
            return result
        }

        private fun validNext(old: ExportPublicationCheckpoint, next: ExportPublicationCheckpoint): Boolean {
            if (next.identity != old.identity || next.revision != Math.addExact(old.revision, 1)) return false
            val owner = old.identity.owner
            val candidate = runCatching {
                when (next.state) {
                    ExportPublicationState.SNAPSHOTTING, ExportPublicationState.BUILDING, ExportPublicationState.VERIFYING -> old.advancePrivate(next.state, owner)
                    ExportPublicationState.VERIFIED_PRIVATE -> old.verified(checkNotNull(next.commitment), owner)
                    ExportPublicationState.PICKER_OUTSTANDING -> old.confirm(owner).copy(attemptId = next.attemptId)
                    ExportPublicationState.DESTINATION_RECEIVED -> old.receive(ExportPickerTicket(old.identity.jobId, checkNotNull(next.attemptId)), owner)
                    ExportPublicationState.OPENING_DESTINATION, ExportPublicationState.COPYING, ExportPublicationState.CLOSING, ExportPublicationState.READBACK -> old.advanceExternal(next.state, owner)
                    ExportPublicationState.VERIFIED_COMPLETION -> old.completeReadback(checkNotNull(next.commitment).length, next.commitment.sha256, owner)
                    ExportPublicationState.COMPLETED_BUT_SESSION_INVALIDATED -> old.invalidated()
                    else -> old.failed()
                }
            }.getOrNull()
            return candidate == next
        }
    }
}

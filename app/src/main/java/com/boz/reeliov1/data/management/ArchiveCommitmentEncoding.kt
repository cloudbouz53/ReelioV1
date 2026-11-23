package com.boz.reeliov1.data.management

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets

/** Unambiguous domain-separated local authentication input. Never includes credentials. */
internal object ArchiveCommitmentEncoding {
    fun encode(identity: ExportJobIdentity, commitment: ExportArchiveCommitment): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun field(value: String) {
                val utf8 = value.toByteArray(StandardCharsets.UTF_8)
                require(utf8.size in 1..4096)
                out.writeInt(utf8.size)
                out.write(utf8)
            }
            field("reelio.stage7c.owner-archive-commitment.v1")
            field(identity.kind)
            out.writeInt(identity.version)
            field(identity.owner.uid)
            field(identity.jobId)
            field(identity.snapshotId)
            field(identity.privateArchiveId)
            out.writeLong(commitment.length)
            field(commitment.sha256)
            field(commitment.ownerEvidenceId)
        }
        return bytes.toByteArray()
    }
}

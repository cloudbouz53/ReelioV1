package com.boz.reeliov1.data.local

import java.security.MessageDigest

object MutationIds {
    /** Deterministic id: retrying the same logical command yields the same id (queue UNIQUE index dedups). */
    fun derive(userId: String, commandId: String, entityType: String, entityId: String, op: String): String {
        // Length-prefixed fields so '|' inside a component cannot create collisions.
        val canonical = listOf(userId, commandId, entityType, entityId, op).joinToString("") { "${it.length}:$it" }
        return sha256Hex(canonical)
    }
}

object AliasHasher {
    /** Same scheme as backend `alias_key`: sha256('url:'+url) / sha256('identity:'+canonicalIdentity). */
    fun hash(kind: String, value: String): String {
        require(value.isNotBlank()) { "alias value must not be blank" }
        val prefix = if (kind == AliasKinds.PLATFORM_ID) "identity:" else "url:"
        return sha256Hex(prefix + value)
    }
}

/**
 * Pure, revision-based conflict rules. No timestamps are accepted, so client clock skew cannot affect outcomes.
 * Revisions form one counter per entity: a local edit gets `max(local, remote) + 1`.
 * Delete-vs-edit (D2, provisional): edit wins only with a strictly newer revision; ties favour delete (no resurrection).
 */
object ConflictPolicy {
    enum class RemoteUpsert { APPLY, IGNORE_STALE, KEEP_LOCAL_PENDING, REJECT_TOMBSTONED, RESTORE_EDIT_WINS }
    enum class RemoteDelete { APPLY_DELETE, KEEP_LOCAL_EDIT }

    fun decideRemoteUpsert(remoteRevision: Long, knownRemoteVersion: Long, hasPendingLocal: Boolean, tombstoneRevision: Long?): RemoteUpsert = when {
        tombstoneRevision != null ->
            if (remoteRevision > tombstoneRevision) RemoteUpsert.RESTORE_EDIT_WINS else RemoteUpsert.REJECT_TOMBSTONED
        remoteRevision <= knownRemoteVersion -> RemoteUpsert.IGNORE_STALE
        hasPendingLocal -> RemoteUpsert.KEEP_LOCAL_PENDING
        else -> RemoteUpsert.APPLY
    }

    fun decideRemoteDelete(remoteDeleteRevision: Long, localRevision: Long, hasPendingLocal: Boolean): RemoteDelete =
        if (hasPendingLocal && localRevision > remoteDeleteRevision) RemoteDelete.KEEP_LOCAL_EDIT else RemoteDelete.APPLY_DELETE
}

internal fun sha256Hex(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

package com.boz.reeliov1.data.local

import com.boz.reeliov1.data.sync.KnowledgeSyncPolicy
import kotlinx.serialization.json.JsonObject

/**
 * Routes a wire payload to the policy that owns its shape.
 *
 * There are two tiers by design, not for convenience:
 *
 *  - **Metadata tier** ([MetadataSyncPolicy]) — the small projection that the library list reads.
 *    One document per reel per row keeps list queries cheap, and the payload is small enough that a
 *    full-library pull stays a bounded number of bytes.
 *  - **Knowledge tier** ([KnowledgeSyncPolicy]) — the complete record: AI summary, explanation, key
 *    points, action items, tags, processing preferences, note bodies and R2 media/transcript
 *    references. It lives in its own collection so opening the library never pays for it, and it is
 *    only fetched when a record is actually opened.
 *
 * Putting the dispatch in one place means a new kind cannot be added to [FirebaseSyncStore.KINDS]
 * and silently skip validation, which is what happened when the metadata policy was the only check
 * and an unknown kind fell through an exhaustive `when` with no `else`.
 */
object SyncWirePolicy {

    /** Full knowledge record, one document per reel. */
    const val KNOWLEDGE = "knowledge"

    /** The library projection written to the `reels` collection. */
    const val REELS = "reels"

    /**
     * Validates [payload] for [kind]. [uid] enables the owner-scope proof on R2 references; pass it
     * whenever the caller legitimately knows the principal (the durable store always does).
     */
    fun validate(uid: String?, kind: String, entityId: String, payload: JsonObject, deleted: Boolean = false) {
        if (kind == KNOWLEDGE) {
            KnowledgeSyncPolicy.validate(uid, entityId, payload, deleted)
        } else {
            MetadataSyncPolicy.validate(kind, entityId, payload, deleted)
        }
    }

    /** Per-kind byte ceiling for one stored payload, mirroring the policy that validates it. */
    fun payloadCap(kind: String): Int =
        if (kind == KNOWLEDGE) KnowledgeSyncPolicy.MAX_PAYLOAD_BYTES else METADATA_PAYLOAD_CAP

    /** The metadata tier is intentionally tiny; the previous hard-coded cap, now named and shared. */
    const val METADATA_PAYLOAD_CAP = 16_384
}

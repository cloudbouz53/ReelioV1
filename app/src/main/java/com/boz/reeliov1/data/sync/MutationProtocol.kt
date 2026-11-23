package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.MetadataSyncPolicy
import kotlinx.serialization.json.*

/**
 * Transport-independent enforcement of the durable write protocol.
 *
 * This is the client-side home of the rules that previously lived only in the emulator's
 * trusted acceptance service (`firebase/service/acceptance.mjs`). Moving them here removes the
 * server from the data path while keeping identical semantics:
 *
 *  - the operation envelope is validated exactly (no extra or missing keys),
 *  - CREATE requires [baseRevision] 0, UPDATE/DELETE require a positive one,
 *  - writes are compare-and-set on the document revision,
 *  - references never cross a UID boundary and are resolved before any write,
 *  - a category cannot be deleted while a live membership still references it,
 *  - the receipt is the durable, replayable evidence of the decision,
 *  - a reused operation id with a different request is a protocol violation, never a retry.
 *
 * Firestore Security Rules enforce the same invariants server-side; this object is what the
 * client uses to build a decision inside its own transaction. Both layers must agree, so this
 * code is pure and fully unit tested.
 */
object MutationProtocol {
    const val SCHEMA_VERSION = 1
    val COLLECTIONS: List<String> = FirebaseSyncStore.KINDS
    const val FIELD_COUNT = 6

    /**
     * T2: the reviewed knowledge write protocol. A top-level entity marker (not a payload field, so an
     * old whole-document writer cannot forge completeness by copying it from a document it just read)
     * that only this transport emits for knowledge writes and tombstones. Rules require it server-side,
     * which is what excludes an unknown historical binary the schema-3 payload gate cannot identify.
     * This is historical-binary exclusion, not attestation against a malicious owner forging the field.
     */
    const val WRITE_PROTOCOL = 2L

    /** The one collection whose documents carry [WRITE_PROTOCOL]. Metadata entities stay unchanged. */
    const val KNOWLEDGE = "knowledge"
    private val ID = Regex("[A-Za-z0-9_-]{1,128}")
    private val KINDS = setOf("CREATE", "UPDATE", "DELETE")
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

    /** A parsed, still-unvalidated operation envelope. [raw] is the exact wire element. */
    class Mutation internal constructor(
        val operationId: String,
        val entityType: String,
        val entityId: String,
        val kind: String,
        val baseRevision: Long,
        val payload: JsonObject,
        /** Verbatim envelope element; the receipt must echo this byte-for-byte in meaning. */
        val raw: JsonElement
    )

    /** A stored document, in the only shape the protocol accepts. */
    data class Entity(
        val id: String,
        val uid: String,
        val revision: Long,
        val deleted: Boolean,
        val payload: JsonObject,
        /**
         * T2 historical-writer exclusion marker. Present only on knowledge documents written by this
         * transport; absent on metadata documents and on knowledge documents stored before the marker
         * existed (legacy documents stay readable).
         */
        val writeProtocol: Long? = null
    ) {
        fun toJson(): JsonObject = buildJsonObject {
            put("id", id); put("uid", uid); put("schemaVersion", SCHEMA_VERSION)
            put("revision", revision); put("deleted", deleted); put("payload", payload)
            // Knowledge-only: metadata documents keep their exact six-field shape.
            writeProtocol?.let { put("writeProtocol", it) }
        }
    }

    /**
     * Parent documents a mutation depends on. Resolved by the transport before any write.
     *
     * [knowledge] is the canonical whole-record document for a reel whose production record lives in
     * the `knowledge` collection rather than a `reels` metadata document. It is resolved for
     * memberships only: a canonical reel may never have a `reels` document at all, and the membership
     * must still reference a live owner record.
     */
    data class References(
        val reel: Entity? = null,
        val category: Entity? = null,
        val liveMembershipExists: Boolean = false,
        val knowledge: Entity? = null
    )

    sealed interface Decision {
        /** The document was written and the receipt is durable evidence of it. */
        data class Accepted(val entity: Entity, val receipt: JsonObject) : Decision
        /** The compare-and-set lost. [current] is the server's document, possibly null. */
        data class Conflict(val current: Entity?, val receipt: JsonObject) : Decision
        /** The operation id already carries a different request. Never retried. */
        data class OperationIdReused(val receipt: JsonObject) : Decision
        /** The envelope is not a legal mutation. [code] names the violated rule. */
        data class Invalid(val code: String) : Decision
    }

    /** Parses and validates an envelope. Returns [Decision.Invalid] instead of throwing. */
    fun parse(envelope: String): Result<Mutation> = runCatching {
        val element = Json.parseToJsonElement(envelope)
        require(element is JsonObject) { "INVALID_MUTATION" }
        require(element.keys == setOf("operationId", "schemaVersion", "entityType", "entityId", "kind", "baseRevision", "payload")) {
            "INVALID_MUTATION"
        }
        fun text(key: String): String = element.getValue(key).jsonPrimitive.let {
            require(it.isString) { "INVALID_MUTATION" }
            it.content
        }
        fun number(key: String): Long = element.getValue(key).jsonPrimitive.let {
            require(!it.isString) { "INVALID_MUTATION" }
            it.longOrNull ?: error("INVALID_MUTATION")
        }
        val payloadElement = element.getValue("payload")
        require(payloadElement is JsonObject) { "INVALID_MUTATION" }
        require(number("schemaVersion") == SCHEMA_VERSION.toLong()) { "INVALID_MUTATION" }
        val mutation = Mutation(
            operationId = text("operationId"),
            entityType = text("entityType"),
            entityId = text("entityId"),
            kind = text("kind"),
            baseRevision = number("baseRevision"),
            payload = payloadElement,
            raw = element
        )
        validate(mutation)
        mutation
    }

    private fun validate(mutation: Mutation) {
        require(ID.matches(mutation.operationId)) { "INVALID_MUTATION" }
        require(ID.matches(mutation.entityId)) { "INVALID_MUTATION" }
        require(mutation.entityType in COLLECTIONS) { "INVALID_MUTATION" }
        require(mutation.kind in KINDS) { "INVALID_MUTATION" }
        require(mutation.baseRevision >= 0 && mutation.baseRevision < MAX_SAFE_INTEGER) { "INVALID_MUTATION" }
        require(if (mutation.kind == "CREATE") mutation.baseRevision == 0L else mutation.baseRevision > 0L) { "INVALID_MUTATION" }
        if (mutation.kind == "DELETE") {
            require(mutation.payload.isEmpty()) { "INVALID_MUTATION" }
            return
        }
        // Shares the exact wire validation the metadata sender already applies. This is the single
        // authority for membership identity: a membership document is keyed by its reel, matching the
        // application model (one category per reel).
        // NOTE: firebase/service/acceptance.mjs enforces the same rule. Its helper is named
        // `reject` but behaves as `require`, so `reject(entityId === payload.reelId)` accepts only
        // the canonical keying. That service is emulator-only and is not part of the production path.
        MetadataSyncPolicy.validate(mutation.entityType, mutation.entityId, mutation.payload)
    }

    /**
     * A live parent for a child document.
     *
     * The metadata `reels` document, when present, is authoritative: a tombstoned metadata reel is
     * never overridden by a still-live knowledge document. Only when no metadata document exists may
     * the canonical `knowledge/{reelId}` record act as the parent — and only for memberships, which
     * are the child kind whose canonical record lives outside the metadata projection.
     */
    private fun liveReelParent(entityType: String, reelId: String, references: References): Boolean {
        val metadata = references.reel
        if (metadata != null) return !metadata.deleted && metadata.id == reelId
        if (entityType != "memberships") return false
        val knowledge = references.knowledge
        return knowledge != null && !knowledge.deleted && knowledge.id == reelId
    }

    /**
     * The compare-and-set decision. [current] is the stored document (null when absent) and
     * [references] are the parents, already resolved by the caller in the same transaction.
     */
    fun decide(mutation: Mutation, current: Entity?, uid: String, references: References): Decision {
        var eligible = if (mutation.kind == "CREATE") {
            current == null
        } else {
            current != null && !current.deleted && current.revision == mutation.baseRevision
        }

        if (mutation.kind != "DELETE" && mutation.entityType in setOf("notes", "memberships")) {
            val reelId = mutation.payload.getValue("reelId").jsonPrimitive.content
            // Notes keep the metadata parent contract. A membership may reference either the metadata
            // projection or the canonical knowledge record, because canonical production reels are
            // published whole under `knowledge/{reelId}` and may never have a `reels` document.
            eligible = eligible && liveReelParent(mutation.entityType, reelId, references)
            if (current != null) {
                val currentReel = current.payload["reelId"]?.jsonPrimitive?.contentOrNull
                if (currentReel != reelId) eligible = false
            }
            if (mutation.entityType == "memberships") {
                val category = mutation.payload["categoryId"]
                if (category != null && category != JsonNull) {
                    val categoryId = category.jsonPrimitive.contentOrNull
                    eligible = eligible && references.category != null &&
                        !references.category.deleted && references.category.id == categoryId
                }
            }
        }

        // Do not implicitly detach memberships without durable user intent for that multi-entity operation.
        if (mutation.kind == "DELETE" && mutation.entityType == "categories") {
            eligible = eligible && !references.liveMembershipExists
        }

        val result: Entity? = if (eligible) {
            Entity(
                id = mutation.entityId,
                uid = uid,
                revision = mutation.baseRevision + 1,
                deleted = mutation.kind == "DELETE",
                payload = if (mutation.kind == "DELETE") buildJsonObject { } else mutation.payload,
                // Every knowledge live write carries the marker, tombstones included. A carried-over
                // `current` is returned untouched, so a legacy document is never rewritten in place.
                writeProtocol = if (mutation.entityType == KNOWLEDGE) WRITE_PROTOCOL else null
            )
        } else current

        val receipt = receipt(mutation, status = if (eligible) "ACCEPTED" else "CONFLICT", result = result)
        return if (eligible) Decision.Accepted(requireNotNull(result), receipt) else Decision.Conflict(current, receipt)
    }

    /**
     * The receipt a reused operation id must be replayed with, or null when it is genuinely free.
     * [storedRequest] is the request recorded on the existing receipt.
     */
    fun replay(storedRequest: JsonElement?, mutation: Mutation): Decision? {
        if (storedRequest == null) return null
        if (storedRequest != mutation.raw) return Decision.OperationIdReused(receipt(mutation, "CONFLICT", null, reuse = true))
        return null
    }

    /** Builds the durable receipt. Exactly four keys are permitted. */
    fun receipt(mutation: Mutation, status: String, result: Entity?, reuse: Boolean = false): JsonObject = buildJsonObject {
        put("schemaVersion", SCHEMA_VERSION)
        put("request", mutation.raw)
        put("status", status)
        put("result", if (reuse) JsonNull else result?.toJson() ?: JsonNull)
    }

    /** Strict receipt decoder used when an operation id is replayed. Exactly four keys are permitted. */
    fun decodeReceipt(receipt: JsonObject): JsonObject {
        require(receipt.keys == setOf("schemaVersion", "request", "status", "result")) { "MALFORMED_RECEIPT" }
        val schema = receipt.getValue("schemaVersion").jsonPrimitive
        require(!schema.isString && schema.int == SCHEMA_VERSION) { "MALFORMED_RECEIPT" }
        val status = receipt.getValue("status").jsonPrimitive
        require(status.isString && (status.content == "ACCEPTED" || status.content == "CONFLICT")) { "MALFORMED_RECEIPT" }
        return receipt
    }

    /** Strict document decoder. Extra or missing fields are a protocol error, not a default. */
    fun decode(uid: String, data: JsonObject, entityType: String? = null): Entity {
        val baseKeys = setOf("id", "uid", "schemaVersion", "revision", "deleted", "payload")
        val markedKeys = baseKeys + "writeProtocol"
        val writeProtocol = when {
            // A document stored before T2 carries no marker and stays readable, including for the
            // tombstone of that legacy document.
            data.keys == baseKeys -> null
            data.keys == markedKeys -> {
                val marker = data.getValue("writeProtocol").jsonPrimitive
                // The marker is a closed allow-list: a future value is not best-effort interpreted.
                require(!marker.isString && marker.longOrNull == WRITE_PROTOCOL) { "MALFORMED_DOCUMENT" }
                WRITE_PROTOCOL
            }
            else -> throw IllegalArgumentException("MALFORMED_DOCUMENT")
        }
        // Knowledge-only shape validation: a metadata document may never grow the marker.
        if (entityType != null && entityType != KNOWLEDGE) require(writeProtocol == null) { "MALFORMED_DOCUMENT" }
        val schema = data.getValue("schemaVersion").jsonPrimitive
        val revision = data.getValue("revision").jsonPrimitive
        val deleted = data.getValue("deleted").jsonPrimitive
        require(!schema.isString && !revision.isString && !deleted.isString) { "MALFORMED_DOCUMENT" }
        require(schema.int == SCHEMA_VERSION) { "MALFORMED_DOCUMENT" }
        require(data.getValue("uid").jsonPrimitive.content == uid) { "MALFORMED_DOCUMENT" }
        require(deleted.booleanOrNull != null) { "MALFORMED_DOCUMENT" }
        val id = data.getValue("id").jsonPrimitive.content
        val payload = data.getValue("payload")
        require(payload is JsonObject) { "MALFORMED_DOCUMENT" }
        require(ID.matches(id)) { "MALFORMED_DOCUMENT" }
        val value = revision.long
        require(value in 1..MAX_SAFE_INTEGER) { "MALFORMED_DOCUMENT" }
        return Entity(
            id = id, uid = uid, revision = value,
            deleted = requireNotNull(deleted.booleanOrNull), payload = payload, writeProtocol = writeProtocol
        )
    }
}

package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.FirebaseDraft
import com.boz.reeliov1.data.local.FirebaseLocalNote
import com.boz.reeliov1.data.local.FirebaseOperation
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.MediaLedgerEntry
import com.boz.reeliov1.data.local.MembershipEntity
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryActionEntity
import com.boz.reeliov1.data.local.RecoveryActionStates
import com.boz.reeliov1.data.local.RecoveryCodecs
import com.boz.reeliov1.data.local.RecoveryConflictEntity
import com.boz.reeliov1.data.local.RecoveryReviewEntity
import com.boz.reeliov1.data.local.RecoveryReviewStatuses
import com.boz.reeliov1.data.local.ReelAliasEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncWirePolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * The owner's access boundary. Production binds this to the selected admitted runtime's
 * `SyncRuntime.access`; tests bind it to a direct transaction. Long IO (media/file work) must run
 * outside this callback — it may open a Room transaction.
 */
interface RecoveryOwnerAccess {
    suspend fun <T> access(block: suspend () -> T): T
}

class RecoveryRefused(val code: String) : IllegalStateException(code)

data class RecoveryCursor(val reelId: String)

data class RecoveryListItem(
    val reelId: String,
    val title: String?,
    val status: String,
    val reasons: List<String>,
    val liveNotes: Int,
    val deletedNotes: Int,
    val deviceNotes: Int,
    val sourcePresent: Boolean,
    val pendingSync: Boolean
)

data class RecoveryPage(val items: List<RecoveryListItem>, val nextCursor: RecoveryCursor?, val total: Int)

data class RecoveryNotePreview(
    val id: String,
    val text: String,
    val deleted: Boolean,
    /** ROOM, DEVICE (no Room counterpart) or DEVICE_DIVERGENT (same id, different live body). */
    val origin: String
)

data class RecoveryReview(
    val reviewId: String,
    val sourceReelId: String,
    val status: String,
    val reasons: List<String>,
    /** SHA-256 over the frozen decoded review bytes; the caller passes this to [saveAsNew]. */
    val digest: String,
    val sourceToken: String,
    val availabilityJson: String,
    val title: String?,
    val notes: List<RecoveryNotePreview>,
    val createdAtMs: Long
)

enum class ReviewValidity { VALID, SOURCE_CHANGED, UNKNOWN_REVIEW }

enum class RecoveryAliasPolicy { REQUIRE_AVAILABLE, SEPARATE_COPY_KEEP_ALIASES }

data class RecoveryAction(
    val actionId: String,
    val reviewId: String,
    val sourceReelId: String,
    val targetReelId: String,
    val state: String,
    val errorCode: String?
)

data class RecoveryReservation(
    val actionId: String,
    val reviewId: String,
    val sourceReelId: String,
    val targetReelId: String,
    val noteIdMapJson: String,
    val aliasPolicy: String,
    val state: String
)

sealed interface ReservationResult {
    data class Reserved(val reservation: RecoveryReservation) : ReservationResult
    data class Blocked(val code: String) : ReservationResult
    data class NeedsReview(val code: String) : ReservationResult
}

/** Decodes a frozen review blob; both codecs are readable and the digest is verified. */
internal object RecoveryReviewCodec {
    const val MAX_DECODED_BYTES = 16 * 1024 * 1024

    /** Decodes either representation and enforces the decoded-size bound and the digest. */
    fun decodeBytes(review: RecoveryReviewEntity): ByteArray {
        val bytes = when (review.codec) {
            RecoveryCodecs.PLAIN -> review.contentBlob
            RecoveryCodecs.GZIP -> java.util.zip.GZIPInputStream(review.contentBlob.inputStream()).use { it.readBytes() }
            else -> throw RecoveryRefused("UNKNOWN_REVIEW_CODEC")
        }
        if (bytes.size > MAX_DECODED_BYTES) throw RecoveryRefused("REVIEW_TOO_LARGE")
        if (review.decodedBytes != bytes.size.toLong()) throw RecoveryRefused("REVIEW_SIZE_MISMATCH")
        if (sha256HexOf(bytes) != review.decodedDigest) throw RecoveryRefused("REVIEW_DIGEST_MISMATCH")
        return bytes
    }

    fun decode(review: RecoveryReviewEntity): JsonObject {
        val bytes = decodeBytes(review)
        return runCatching { Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject }
            .getOrElse { throw RecoveryRefused("REVIEW_CORRUPT") }
    }
}

sealed interface RecoveryResult {
    data class Saved(val actionId: String, val targetReelId: String, val awaitingSync: Boolean) : RecoveryResult
    /** The exact rejected operation was restored to the normal claim/replay path (same identity). */
    data class Retried(val operationId: String) : RecoveryResult
    data class Blocked(val code: String) : RecoveryResult
    data class NeedsReview(val code: String) : RecoveryResult
}

/**
 * M5 recovery discovery and immutable review capture.
 *
 * The service answers one question: *what durable evidence exists for this owner, and what exactly
 * would be copied?* It never selects records through the ordinary library query (which hides
 * confirmed tombstones), never accepts an owner from the UI, and never treats the mutable conflict
 * pointer as retained content. A review is a frozen JSON document plus its digest; the live rows are
 * read only to detect that they changed.
 */
class KnowledgeConflictRecovery(
    private val db: ReelioDatabase,
    private val store: FirebaseSyncStore,
    private val access: RecoveryOwnerAccess = object : RecoveryOwnerAccess {
        override suspend fun <T> access(block: suspend () -> T): T = store.guardedUnfenced(block)
    }
) {
    private val uid: String get() = store.uid

    suspend fun list(after: RecoveryCursor?, limit: Int = DEFAULT_PAGE): RecoveryPage = access.access {
        require(limit in 1..MAX_PAGE) { "INVALID_PAGE_LIMIT" }
        val dao = db.recoveryDao()
        val ids = dao.candidateReelIdsPage(uid, after?.reelId, limit + 1)
        val pageIds = ids.take(limit)
        RecoveryPage(
            items = pageIds.map { item(it) },
            nextCursor = if (ids.size > limit) pageIds.lastOrNull()?.let(::RecoveryCursor) else null,
            total = dao.candidateCount(uid)
        )
    }

    private suspend fun item(reelId: String): RecoveryListItem {
        val library = db.libraryDao()
        val sync = db.firebaseSyncDao()
        val recovery = db.recoveryDao()
        val reel = library.reel(uid, reelId)
        val notes = if (reel == null) emptyList() else library.notesIncludingDeleted(uid, reelId)
        val deviceNotes = sync.localNotesForReel(uid, reelId)
        val conflicts = recovery.conflictsForReel(uid, reelId)
        val operations = sync.operations(uid).filter { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == reelId }
        val draft = sync.draft(uid, SyncWirePolicy.KNOWLEDGE, reelId)
        val reasons = buildList {
            conflicts.mapTo(this) { it.reason }
            if (operations.any { it.state == "REJECTED" }) add("TERMINAL_OPERATION_AWAITING_REVIEW")
            if (operations.any { it.state == "CONFLICT" }) add("REMOTE_CONFLICT")
            if (draft != null) add("HELD_DRAFT")
            if (reel == null) add("ORPHAN_SOURCE_MISSING")
            if (deviceNoteAgainstDeletedRoomNote(notes, deviceNotes)) add("NOTE_DELETION_OVERLAY_CONFLICT")
        }.distinct()
        val status = if ("ORPHAN_SOURCE_MISSING" in reasons || "NOTE_DELETION_OVERLAY_CONFLICT" in reasons) {
            RecoveryReviewStatuses.BLOCKED
        } else RecoveryReviewStatuses.OPEN
        return RecoveryListItem(
            reelId = reelId,
            title = reel?.title(),
            status = status,
            reasons = reasons,
            liveNotes = notes.count { it.deletedAtMs == null },
            deletedNotes = notes.count { it.deletedAtMs != null },
            deviceNotes = deviceNotes.size,
            sourcePresent = reel != null,
            pendingSync = reel?.syncState in setOf("PENDING", "CONFLICT", "FAILED")
        )
    }

    /**
     * Captures a new immutable review. Every call produces a new review id: the previous review's
     * bytes remain the record of what the user actually saw, even after the source changes.
     */
    /**
     * T12: the review used by the product flow. An action that still owns this source is durable
     * evidence of the review the user already opened; returning its frozen review is what lets a
     * recreated screen reuse the same action identity instead of allocating a new review/action.
     */
    suspend fun reviewForCopy(reelId: String): RecoveryReview {
        val reusable = access.access {
            db.recoveryDao().actionsForSource(uid, reelId, 100)
                .asReversed()
                .firstOrNull { it.state in setOf(
                    // BLOCKED is deliberately excluded: changing the alias policy or retrying after
                    // a fix requires a fresh review/action, and reusing a blocked action's review
                    // would make that parameter change impossible.
                    RecoveryActionStates.PREPARED,
                    RecoveryActionStates.LOCAL_COMMITTED,
                    RecoveryActionStates.ACKED
                ) }
                ?.let { db.recoveryDao().review(uid, it.reviewId) }
                ?.takeIf { it.status != RecoveryReviewStatuses.RESOLVED }
        }
        return reusable?.let(::reviewDto) ?: review(reelId)
    }

    /** Reconstructs the visible review from the frozen blob; mutable source rows are not read. */
    private fun reviewDto(entity: RecoveryReviewEntity): RecoveryReview {
        val content = RecoveryReviewCodec.decode(entity)
        val notes = (content["notes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { note ->
            val id = note["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val text = note["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val deleted = note["deletedAtMs"]?.let { it !is JsonNull } == true
            RecoveryNotePreview(id, text, deleted, "ROOM")
        }
        return RecoveryReview(
            reviewId = entity.reviewId,
            sourceReelId = entity.sourceReelId,
            status = entity.status,
            reasons = emptyList(),
            digest = entity.decodedDigest,
            sourceToken = entity.sourceToken,
            availabilityJson = entity.availabilityJson,
            title = null,
            notes = notes,
            createdAtMs = entity.createdAtMs
        )
    }

    suspend fun review(reelId: String): RecoveryReview = access.access {
        val captured = capture(reelId)
        val reviewId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val bytes = captured.content.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_DECODED_REVIEW_BYTES) throw RecoveryRefused("REVIEW_TOO_LARGE")
        val digest = sha256HexOf(bytes)
        db.recoveryDao().insertReview(
            RecoveryReviewEntity(
                userId = uid,
                reviewId = reviewId,
                sourceReelId = reelId,
                status = captured.status,
                conflictKeysJson = captured.conflictKeys.toString(),
                // The token is the digest of the canonical capture: recomputing it from live rows
                // detects any change to content, membership, aliases, generations or base.
                sourceToken = digest,
                contentBlob = bytes,
                codec = RecoveryCodecs.PLAIN,
                decodedDigest = digest,
                decodedBytes = bytes.size.toLong(),
                availabilityJson = captured.availability.toString(),
                createdAtMs = now,
                updatedAtMs = now
            )
        )
        RecoveryReview(
            reviewId = reviewId,
            sourceReelId = reelId,
            status = captured.status,
            reasons = captured.reasons,
            digest = digest,
            sourceToken = digest,
            availabilityJson = captured.availability.toString(),
            title = captured.title,
            notes = captured.preview,
            createdAtMs = now
        )
    }

    /**
     * Re-reads the live source and compares it with the frozen token. VALID means Save-as-New may
     * proceed against exactly the reviewed bytes; SOURCE_CHANGED requires a fresh review.
     */
    suspend fun validate(reviewId: String): ReviewValidity = access.access {
        val stored = db.recoveryDao().review(uid, reviewId) ?: return@access ReviewValidity.UNKNOWN_REVIEW
        if (stored.codec != RecoveryCodecs.PLAIN && stored.codec != RecoveryCodecs.GZIP) return@access ReviewValidity.UNKNOWN_REVIEW
        val current = capture(stored.sourceReelId)
        if (sha256HexOf(current.content.toString().toByteArray(Charsets.UTF_8)) == stored.sourceToken) {
            ReviewValidity.VALID
        } else ReviewValidity.SOURCE_CHANGED
    }

    suspend fun action(actionId: String): RecoveryAction? = access.access {
        db.recoveryDao().action(uid, actionId)?.toDto()
    }

    /** The durable action for one reviewed source, used by a recreated screen (T12). */
    suspend fun actionForReview(reviewId: String): RecoveryAction? = access.access {
        db.recoveryDao().actionForReview(uid, reviewId)?.toDto()
    }

    /**
     * Durably reserves the single copy identity for one reviewed source before any filesystem work.
     *
     * `(userId, reviewId)` is unique, so two taps — even with different action ids — converge on the
     * same reservation. The target reel id and every note id are allocated here and persisted; a
     * process death after this point reuses them instead of allocating a second copy.
     */
    suspend fun reserve(reviewId: String, actionId: String, aliasPolicy: RecoveryAliasPolicy): ReservationResult = access.access {
        val dao = db.recoveryDao()
        val review = dao.review(uid, reviewId) ?: return@access ReservationResult.NeedsReview("UNKNOWN_REVIEW")
        if (review.status == RecoveryReviewStatuses.BLOCKED) return@access ReservationResult.Blocked("REVIEW_BLOCKED")
        dao.actionForReview(uid, reviewId)?.let { return@access ReservationResult.Reserved(it.toReservation()) }
        val content = RecoveryReviewCodec.decode(review)
        val targetReelId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val entity = RecoveryActionEntity(
            userId = uid,
            actionId = actionId,
            reviewId = reviewId,
            sourceReelId = review.sourceReelId,
            targetReelId = targetReelId,
            noteIdMapJson = allocateNoteIds(content).toString(),
            aliasPolicy = aliasPolicy.name,
            preparationManifestJson = null,
            state = RecoveryActionStates.PREPARED,
            errorCode = null,
            createdAtMs = now,
            updatedAtMs = now
        )
        try {
            dao.insertAction(entity)
        } catch (conflict: android.database.sqlite.SQLiteConstraintException) {
            // A concurrent tap won the unique (userId, reviewId) race: converge on its reservation.
            dao.actionForReview(uid, reviewId)?.let { return@access ReservationResult.Reserved(it.toReservation()) }
            throw conflict
        }
        ReservationResult.Reserved(entity.toReservation())
    }

    /**
     * Atomically commits the reviewed copy under the reserved target identity.
     *
     * The pre-flight pass answers replay and parameter questions without a mutable token; the final
     * transaction re-reads the complete source token, allocates nothing new, and either writes every
     * cloned row or none. A storage failure rolls the clone back and leaves the PREPARED action (and
     * its pinned files) available for a retry with the same identity.
     */
    suspend fun saveAsNew(
        reviewId: String,
        expectedDigest: String,
        actionId: String,
        aliasPolicy: RecoveryAliasPolicy
    ): RecoveryResult {
        val replay = access.access {
            val stored = db.recoveryDao().review(uid, reviewId) ?: return@access RecoveryResult.NeedsReview("UNKNOWN_REVIEW")
            if (stored.decodedDigest != expectedDigest) return@access RecoveryResult.NeedsReview("REVIEW_DIGEST_MISMATCH")
            if (stored.status == RecoveryReviewStatuses.BLOCKED) return@access RecoveryResult.Blocked("REVIEW_BLOCKED")
            val action = db.recoveryDao().action(uid, actionId)
                ?: db.recoveryDao().actionForReview(uid, reviewId)
                ?: return@access RecoveryResult.NeedsReview("UNKNOWN_ACTION")
            if (action.reviewId != reviewId) return@access RecoveryResult.NeedsReview("ACTION_REVIEW_MISMATCH")
            if (action.aliasPolicy != aliasPolicy.name) return@access RecoveryResult.NeedsReview("ACTION_POLICY_MISMATCH")
            if (action.state == RecoveryActionStates.LOCAL_COMMITTED || action.state == RecoveryActionStates.ACKED) {
                return@access RecoveryResult.Saved(action.actionId, action.targetReelId, awaitingSync = action.state != RecoveryActionStates.ACKED)
            }
            if (action.preparationManifestJson == null) return@access RecoveryResult.NeedsReview("PREPARATION_REQUIRED")
            null
        }
        if (replay != null) return replay

        return store.guardedUnfenced {
            val dao = db.recoveryDao()
            val library = db.libraryDao()
            val stored = dao.review(uid, reviewId) ?: return@guardedUnfenced RecoveryResult.NeedsReview("UNKNOWN_REVIEW")
            if (stored.decodedDigest != expectedDigest) return@guardedUnfenced RecoveryResult.NeedsReview("REVIEW_DIGEST_MISMATCH")
            val action = dao.action(uid, actionId) ?: dao.actionForReview(uid, reviewId)
            ?: return@guardedUnfenced RecoveryResult.NeedsReview("UNKNOWN_ACTION")
            if (action.reviewId != reviewId || action.aliasPolicy != aliasPolicy.name) {
                return@guardedUnfenced RecoveryResult.NeedsReview("ACTION_MISMATCH")
            }
            // Replay of a committed action is answered before the mutable-source token is required:
            // the copy already exists, and requiring today's source to still match would strand a
            // successfully saved copy after the user starts editing it.
            if (action.state == RecoveryActionStates.LOCAL_COMMITTED || action.state == RecoveryActionStates.ACKED) {
                return@guardedUnfenced RecoveryResult.Saved(action.actionId, action.targetReelId, awaitingSync = action.state != RecoveryActionStates.ACKED)
            }
            if (action.state !in setOf(RecoveryActionStates.PREPARED, RecoveryActionStates.BLOCKED)) {
                return@guardedUnfenced RecoveryResult.NeedsReview("ACTION_NOT_READY")
            }
            if (action.preparationManifestJson == null) return@guardedUnfenced RecoveryResult.NeedsReview("PREPARATION_REQUIRED")

            val currentToken = sha256HexOf(capture(action.sourceReelId).content.toString().toByteArray(Charsets.UTF_8))
            if (currentToken != stored.sourceToken) return@guardedUnfenced RecoveryResult.NeedsReview("SOURCE_CHANGED")
            // Owner-scoped EXISTS, not a bounded page: a committed action must stop every later
            // copy of this source even after many blocked attempts (review finding).
            if (dao.hasCommittedActionForSource(uid, action.sourceReelId, action.actionId)) {
                return@guardedUnfenced RecoveryResult.NeedsReview("ALREADY_RECOVERED")
            }

            val content = RecoveryReviewCodec.decode(stored)
            val reelJson = content["reel"] as? JsonObject ?: return@guardedUnfenced RecoveryResult.Blocked("ORPHAN_SOURCE_MISSING")
            val targetId = action.targetReelId

            // Alias decision first: a default policy refuses an occupied link before any row changes.
            // Candidates are the frozen alias rows plus the literal platform identity derived from
            // the reviewed URL — the same identity duplicate repair can later re-index.
            val aliasEntries = (content["aliases"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            val derivedIdentity = runCatching {
                com.boz.reeliov1.data.processing.VideoIdentity.of(reelJson.getValue("originalUrl").jsonPrimitive.content)?.platformId
            }.getOrNull()
            val platform = reelJson.getValue("platform").jsonPrimitive.content.uppercase()
            val derivedHash = derivedIdentity
                ?.takeIf { it.substringBefore(':').uppercase() == platform }
                ?.let { com.boz.reeliov1.data.local.AliasHasher.hash(com.boz.reeliov1.data.local.AliasKinds.PLATFORM_ID, it) }
            val hashes = (aliasEntries.mapNotNull { it["aliasHash"]?.jsonPrimitive?.content } +
                listOfNotNull(derivedHash)).distinct()
            val aliasRows = hashes.chunked(500).flatMap { library.aliasesByHash(uid, it) }
            val occupied = aliasRows.filter { it.reelId != action.sourceReelId }
            if (aliasPolicy == RecoveryAliasPolicy.REQUIRE_AVAILABLE && occupied.isNotEmpty()) {
                return@guardedUnfenced RecoveryResult.Blocked("ALIAS_OCCUPIED")
            }
            // The source keeps its own links: an alias it already owns cannot be transferred to the
            // copy. That is an exclusion with provenance, not a failure — the unique (owner, hash)
            // index would otherwise ignore the copy's insert and report Saved with no record of the
            // omitted link.
            val selfClaimed = aliasRows.filter { it.reelId == action.sourceReelId }.map { it.aliasHash }.toSet()
            val excluded = when (aliasPolicy) {
                RecoveryAliasPolicy.SEPARATE_COPY_KEEP_ALIASES -> occupied.map { it.aliasHash }.toSet() + selfClaimed
                RecoveryAliasPolicy.REQUIRE_AVAILABLE -> selfClaimed
            }

            val now = System.currentTimeMillis()
            val sourceCreatedAt = reelJson["createdAtMs"]?.jsonPrimitive?.long ?: now
            val sourceUpdatedAt = reelJson["updatedAtMs"]?.jsonPrimitive?.long ?: now
            library.insertReel(ReelEntity(
                id = targetId,
                userId = uid,
                platform = reelJson.getValue("platform").jsonPrimitive.content,
                platformContentId = reelJson.getValue("platformContentId").jsonPrimitive.content,
                canonicalIdentity = (reelJson["canonicalIdentity"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
                contentType = reelJson.getValue("contentType").jsonPrimitive.content,
                originalUrl = reelJson.getValue("originalUrl").jsonPrimitive.content,
                canonicalUrl = (reelJson["canonicalUrl"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
                metadataJson = reelJson.getValue("metadataJson").jsonPrimitive.content,
                mediaJson = reelJson.getValue("mediaJson").jsonPrimitive.content,
                transcriptJson = reelJson.getValue("transcriptJson").jsonPrimitive.content,
                processingJson = reelJson.getValue("processingJson").jsonPrimitive.content,
                schemaVersion = reelJson.getValue("schemaVersion").jsonPrimitive.int,
                revision = 1,
                createdAtMs = sourceCreatedAt,
                updatedAtMs = sourceUpdatedAt,
                deletedAtMs = null,
                syncState = "PENDING",
                remoteVersion = 0,
                baseRemoteVersion = 0
            ))
            library.advanceRecoveryGeneration(uid, "REEL", targetId)

            clonedNotes(content, action, targetId, now).forEach { note ->
                library.insertNote(note)
                library.advanceRecoveryGeneration(uid, "NOTE", note.id)
            }

            // A same-owner, live category is preserved locally without pretending it has a remote
            // parent; LOCAL_ONLY is the existing "no cloud backfill" tier. Anything else is omitted
            // visibly rather than silently replaced.
            val membershipJson = content["membership"] as? JsonObject
            val categoryId = (membershipJson?.get("categoryId") as? JsonPrimitive)?.takeIf { it.isString }?.content
            val category = categoryId?.let { library.category(uid, it) }
            val categoryOmitted = categoryId != null && (category == null || category.deletedAtMs != null || category.userId != uid)
            if (categoryId != null && !categoryOmitted) {
                library.upsertMembership(MembershipEntity(targetId, uid, categoryId, now, null, "LOCAL_ONLY"))
            }

            aliasEntries.forEach { alias ->
                val hash = alias["aliasHash"]?.jsonPrimitive?.content ?: return@forEach
                if (hash in excluded) return@forEach
                val kind = (alias["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@forEach
                val createdAt = (alias["createdAtMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.long ?: now
                // INSERT OR IGNORE returns -1 when another owner already holds the hash: never steal it.
                library.insertAlias(ReelAliasEntity(uid, hash, targetId, kind, createdAt))
            }
            if (derivedHash != null && derivedHash !in excluded) {
                library.insertAlias(
                    ReelAliasEntity(uid, derivedHash, targetId, com.boz.reeliov1.data.local.AliasKinds.PLATFORM_ID, now)
                )
            }
            // Verify the claim instead of trusting the insert: `INSERT OR IGNORE` answers -1 for an
            // occupied hash without raising. Every hash the committed target does not own is part
            // of the durable exclusion provenance, whatever the policy or the cause.
            val applied = library.aliasesByHash(uid, hashes)
                .filter { it.reelId == targetId }
                .map { it.aliasHash }
                .toSet()
            val aliasExcluded = (excluded + hashes.filter { it !in applied }).toSet()

            // T07: retire only exact reviewed terminal evidence. A CONFLICT operation whose bytes
            // still match the review is resolved; a draft is cleared only at its exact reviewed
            // version and only when its content is represented. READY/RETRY/CLAIMED/AUTH_REQUIRED
            // work and ambiguous REJECTED history are never touched here.
            retireReviewedHistory(content, action)
            dao.markConflictsCopyPending(uid, action.sourceReelId)

            // The action commit is the archival decision: source bytes, tombstones, drafts and
            // receipts stay untouched and no original generation becomes acknowledged.
            val merged = buildJsonObject {
                dao.action(uid, action.actionId)?.preparationManifestJson?.let { manifest ->
                    (runCatching { Json.parseToJsonElement(manifest).jsonObject }.getOrNull() ?: buildJsonObject { }) .forEach { (key, value) -> put(key, value) }
                }
                put("aliasExcluded", buildJsonArray { aliasExcluded.sorted().forEach { add(JsonPrimitive(it)) } })
                put("categoryOmitted", categoryOmitted)
            }.toString()
            val committed = dao.updatePreparation(
                uid, action.actionId,
                listOf(RecoveryActionStates.PREPARED, RecoveryActionStates.BLOCKED),
                RecoveryActionStates.LOCAL_COMMITTED, null, merged, now
            ) == 1
            check(committed) { "ACTION_STATE_CHANGED" }
            dao.transitionReview(uid, reviewId, listOf(RecoveryReviewStatuses.OPEN), RecoveryReviewStatuses.COPY_PENDING_SYNC, now)
            RecoveryResult.Saved(action.actionId, targetId, awaitingSync = true)
        }
    }

    /**
     * Explicit reviewed replay for a REJECTED operation created by an older, over-broad error policy.
     *
     * Only the exact retained row may be restored: the operation id, envelope and manifest are
     * immutable, a stale review is refused, and a confirmed integrity violation is never retried.
     * The normal claim/replay path then obtains either the original server receipt or a real result.
     */
    suspend fun retryReviewedOperation(
        operationId: String,
        reviewedEnvelopeDigest: String,
        reviewedError: String?
    ): RecoveryResult = access.access {
        val operation = db.firebaseSyncDao().operation(uid, operationId)
            ?: return@access RecoveryResult.NeedsReview("UNKNOWN_OPERATION")
        if (operation.state != "REJECTED") return@access RecoveryResult.NeedsReview("NOT_REJECTED")
        if (sha256HexOf(operation.envelope.toByteArray(Charsets.UTF_8)) != reviewedEnvelopeDigest ||
            operation.error != reviewedError
        ) {
            return@access RecoveryResult.NeedsReview("STALE_REVIEW")
        }
        val request = runCatching { Json.parseToJsonElement(operation.envelope).jsonObject }.getOrNull()
            ?: return@access RecoveryResult.Blocked("MALFORMED_REQUEST")
        if (request["operationId"]?.jsonPrimitive?.content != operationId) {
            return@access RecoveryResult.Blocked("MALFORMED_REQUEST")
        }
        if (operation.error in CONFIRMED_INTEGRITY_CODES) return@access RecoveryResult.Blocked("CONFIRMED_INTEGRITY_FAILURE")
        if (db.firebaseSyncDao().retryReviewed(uid, operationId) != 1) {
            return@access RecoveryResult.NeedsReview("STALE_REVIEW")
        }
        RecoveryResult.Retried(operationId)
    }

    private suspend fun retireReviewedHistory(content: JsonObject, action: RecoveryActionEntity) {
        val sync = db.firebaseSyncDao()
        val availability = content["availability"] as? JsonObject
        val draftRequiresReview =
            (availability?.get("draftContentRequiresReview") as? JsonPrimitive)?.content == "true"
        val reviewedDraft = content["draft"] as? JsonObject
        if (reviewedDraft != null && !draftRequiresReview) {
            val version = (reviewedDraft["version"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.long
            if (version != null) sync.clearDraft(uid, SyncWirePolicy.KNOWLEDGE, action.sourceReelId, version)
        }
        // CONFLICT only: a REJECTED row may represent an accepted server write from the old
        // catch-all policy and must go through retryReviewedOperation instead.
        (content["operations"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.forEach { reviewed ->
            if ((reviewed["state"] as? JsonPrimitive)?.content != "CONFLICT") return@forEach
            val operationId = (reviewed["operationId"] as? JsonPrimitive)?.content ?: return@forEach
            val current = sync.operation(uid, operationId) ?: return@forEach
            if (current.state != "CONFLICT") return@forEach
            val envelopeDigest = (reviewed["envelopeDigest"] as? JsonPrimitive)?.content
            val receiptDigest = (reviewed["receiptDigest"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
            val currentReceiptDigest = current.receipt?.let { sha256HexOf(it.toByteArray(Charsets.UTF_8)) }
            if (envelopeDigest == sha256HexOf(current.envelope.toByteArray(Charsets.UTF_8)) && receiptDigest == currentReceiptDigest) {
                sync.update(current.copy(state = "RESOLVED"))
            }
        }
    }

    /**
     * One fresh target note per retained body. Deleted Room notes keep their body, deletion time and
     * a fresh id; a device body equal to its Room body shares the Room mapping; a divergent device
     * body becomes its own note. Timestamps and parent identity are preserved, never the source PK.
     */
    private fun clonedNotes(content: JsonObject, action: RecoveryActionEntity, targetId: String, now: Long): List<NoteEntity> {
        val map = runCatching { Json.parseToJsonElement(action.noteIdMapJson).jsonObject }.getOrNull()
            ?: return emptyList()
        val entries = (map["notes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val roomNotes = (content["notes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associateBy {
            it["id"]?.jsonPrimitive?.content ?: ""
        }
        val deviceNotes = (content["deviceNotes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associateBy {
            it["id"]?.jsonPrimitive?.content ?: ""
        }
        val byTarget = LinkedHashMap<String, NoteEntity>()
        entries.forEach { entry ->
            val namespace = entry["namespace"]?.jsonPrimitive?.content ?: return@forEach
            val sourceId = entry["sourceId"]?.jsonPrimitive?.content ?: return@forEach
            val targetNoteId = entry["targetId"]?.jsonPrimitive?.content ?: return@forEach
            if (targetNoteId in byTarget) return@forEach
            when (namespace) {
                "room" -> {
                    val note = roomNotes[sourceId] ?: return@forEach
                    // JsonNull is a JsonPrimitive in kotlinx.serialization; it is not a deletion time.
                    val deletedAt = (note["deletedAtMs"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.long
                    byTarget[targetNoteId] = NoteEntity(
                        id = targetNoteId, reelId = targetId, userId = uid,
                        text = (note["text"] as? JsonPrimitive)?.content ?: "",
                        createdAtMs = (note["createdAtMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.long ?: now,
                        updatedAtMs = (note["updatedAtMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.long ?: now,
                        deletedAtMs = deletedAt, syncState = "PENDING", remoteVersion = 0, revision = 1
                    )
                }
                "device" -> {
                    val note = deviceNotes[sourceId] ?: return@forEach
                    byTarget[targetNoteId] = NoteEntity(
                        id = targetNoteId, reelId = targetId, userId = uid,
                        text = (note["text"] as? JsonPrimitive)?.content ?: "",
                        createdAtMs = parseInstantMillis((note["createdAt"] as? JsonPrimitive)?.content, now),
                        updatedAtMs = parseInstantMillis((note["updatedAt"] as? JsonPrimitive)?.content, now),
                        deletedAtMs = null, syncState = "PENDING", remoteVersion = 0, revision = 1
                    )
                }
            }
        }
        return byTarget.values.toList()
    }

    private fun parseInstantMillis(value: String?, fallback: Long): Long =
        value?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: fallback

    // ------------------------------------------------------------------ capture

    private data class Captured(
        val content: JsonObject,
        val availability: JsonObject,
        val conflictKeys: JsonArray,
        val reasons: List<String>,
        val status: String,
        val title: String?,
        val preview: List<RecoveryNotePreview>
    )

    private suspend fun capture(reelId: String): Captured {
        val library = db.libraryDao()
        val sync = db.firebaseSyncDao()
        val recovery = db.recoveryDao()
        val reel = library.reel(uid, reelId)
        val notes = if (reel == null) emptyList() else library.notesIncludingDeleted(uid, reelId).sortedBy { it.id }
        val deviceNotes = sync.localNotesForReel(uid, reelId).sortedBy { it.id }
        val conflicts = recovery.conflictsForReel(uid, reelId)
        val operations = sync.operations(uid)
            .filter { it.kind == SyncWirePolicy.KNOWLEDGE && it.id == reelId }
            .sortedBy { it.operationId }
        val draft = sync.draft(uid, SyncWirePolicy.KNOWLEDGE, reelId)
        val base = sync.base(uid, SyncWirePolicy.KNOWLEDGE, reelId)
        val knowledgeRevision = recovery.knowledgeRevision(uid, reelId) ?: 0L
        val membership = if (reel == null) null else library.membership(uid, reelId)
        val category = membership?.categoryId?.let { library.category(uid, it) }
        val aliases = if (reel == null) emptyList() else library.aliasesOf(uid, reelId, MAX_ALIASES)
        val ledger = recovery.mediaLedgerForReel(uid, reelId)
        val tombstone = library.tombstone(uid, "REEL", reelId)
        val components = buildList {
            if (reel != null) library.recoveryComponent(uid, "REEL", reelId)?.let { add(it) }
            (notes.map { it.id } + deviceNotes.map { it.id }).distinct().forEach { noteId ->
                library.recoveryComponent(uid, "NOTE", noteId)?.let { add(it) }
            }
        }
        val manifests = operations.mapNotNull { op -> library.recoveryManifest(uid, op.operationId) }

        val overlayOnDeleted = deviceNoteAgainstDeletedRoomNote(notes, deviceNotes)
        val draftRequiresReview = draftRequiresReview(draft, notes, deviceNotes)
        val unknownHistory = operations.any { op ->
            val manifest = manifests.firstOrNull { it.operationId == op.operationId }
            manifest == null || manifest.mappingState != "KNOWN"
        }
        val reasons = buildList {
            conflicts.mapTo(this) { it.reason }
            if (operations.any { it.state == "REJECTED" }) add("TERMINAL_OPERATION_AWAITING_REVIEW")
            if (operations.any { it.state == "CONFLICT" }) add("REMOTE_CONFLICT")
            if (draft != null) add("HELD_DRAFT")
            if (draftRequiresReview) add("DRAFT_CONTENT_REQUIRES_REVIEW")
            if (unknownHistory) add("UNKNOWN_HISTORY")
            if (reel == null) add("ORPHAN_SOURCE_MISSING")
            if (overlayOnDeleted) add("NOTE_DELETION_OVERLAY_CONFLICT")
        }.distinct()
        val status = if ("ORPHAN_SOURCE_MISSING" in reasons || "NOTE_DELETION_OVERLAY_CONFLICT" in reasons) {
            RecoveryReviewStatuses.BLOCKED
        } else RecoveryReviewStatuses.OPEN

        val availability = buildJsonObject {
            put("sourcePresent", reel != null)
            put("sourceDeleted", reel?.deletedAtMs != null)
            put("liveNotes", notes.count { it.deletedAtMs == null })
            put("deletedNotes", notes.count { it.deletedAtMs != null })
            put("deviceNotes", deviceNotes.size)
            put("deletedNoteOverlayConflict", overlayOnDeleted)
            put("orphanSource", reel == null)
            put("heldDraft", draft != null)
            put("draftContentRequiresReview", draftRequiresReview)
            put("unknownHistory", unknownHistory)
            put("terminalRejected", operations.any { it.state == "REJECTED" })
            put("remoteBaseRevision", base?.revision ?: 0L)
            put("knowledgeRevision", knowledgeRevision)
            put("mediaLedgerEntries", ledger.size)
            val ledgerManifest = buildJsonArray {
                ledger.forEach { entry ->
                    add(buildJsonObject {
                        put("mediaId", entry.mediaId)
                        put("mediaKind", entry.mediaKind)
                        put("relativeStorageKey", entry.relativeStorageKey)
                        put("sha256", entry.sha256)
                        put("byteLength", entry.byteLength)
                        put("installationState", entry.installationState)
                    })
                }
            }
            put("mediaLedger", ledgerManifest)
            put("complete", true)
        }

        val content = buildJsonObject {
            put("reviewVersion", 1)
            put("sourceReelId", reelId)
            put("reel", reel?.toReviewJson() ?: JsonNull)
            put("notes", buildJsonArray { notes.forEach { add(it.toReviewJson()) } })
            put("deviceNotes", buildJsonArray { deviceNotes.forEach { add(it.toReviewJson()) } })
            put("tombstone", tombstone?.let { t ->
                buildJsonObject {
                    put("userId", t.userId); put("entityType", t.entityType); put("entityId", t.entityId)
                    put("revision", t.revision); put("deletedAtMs", t.deletedAtMs)
                }
            } ?: JsonNull)
            put("membership", membership?.let { m ->
                buildJsonObject {
                    put("reelId", m.reelId); put("userId", m.userId); put("categoryId", m.categoryId)
                    put("updatedAtMs", m.updatedAtMs); put("deletedAtMs", m.deletedAtMs); put("syncState", m.syncState)
                }
            } ?: JsonNull)
            put("category", category?.let { c ->
                buildJsonObject {
                    put("id", c.id); put("userId", c.userId); put("name", c.name)
                    put("createdAtMs", c.createdAtMs); put("updatedAtMs", c.updatedAtMs)
                    put("deletedAtMs", c.deletedAtMs); put("syncState", c.syncState)
                    put("remoteVersion", c.remoteVersion); put("revision", c.revision)
                }
            } ?: JsonNull)
            put("aliases", buildJsonArray {
                aliases.forEach { alias ->
                    add(buildJsonObject {
                        put("aliasHash", alias.aliasHash); put("reelId", alias.reelId)
                        put("kind", alias.kind); put("createdAtMs", alias.createdAtMs)
                    })
                }
            })
            put("recoveryComponents", buildJsonArray {
                components.forEach { component ->
                    add(buildJsonObject {
                        put("componentType", component.componentType); put("componentId", component.componentId)
                        put("localGeneration", component.localGeneration); put("ackedGeneration", component.ackedGeneration)
                    })
                }
            })
            put("conflicts", buildJsonArray { conflicts.forEach { add(it.toReviewJson()) } })
            put("draft", draft?.toReviewJson() ?: JsonNull)
            put("operations", buildJsonArray { operations.forEach { add(it.toReviewJson()) } })
            put("manifests", buildJsonArray {
                manifests.forEach { manifest ->
                    add(buildJsonObject {
                        put("operationId", manifest.operationId); put("mappingState", manifest.mappingState)
                        put("reelId", manifest.reelId); put("capturedReelGeneration", manifest.capturedReelGeneration)
                        put("payloadDigest", manifest.payloadDigest)
                    })
                }
            })
            put("base", base?.let { b ->
                buildJsonObject {
                    put("revision", b.revision); put("deleted", b.deleted)
                    put("payloadDigest", sha256HexOf(b.payload.toByteArray(Charsets.UTF_8)))
                    put("payload", Json.parseToJsonElement(b.payload))
                }
            } ?: JsonNull)
            put("knowledgeRevision", knowledgeRevision)
            put("availability", availability)
        }

        val preview = buildList {
            notes.forEach { note ->
                add(RecoveryNotePreview(note.id, note.text, note.deletedAtMs != null, "ROOM"))
            }
            deviceNotes.forEach { note ->
                val room = notes.firstOrNull { it.id == note.id }
                val origin = when {
                    room == null -> "DEVICE"
                    room.text != note.text -> "DEVICE_DIVERGENT"
                    else -> "SHARED"
                }
                add(RecoveryNotePreview(note.id, note.text, deleted = room?.deletedAtMs != null, origin = origin))
            }
        }
        return Captured(
            content = content,
            availability = availability,
            conflictKeys = buildJsonArray {
                conflicts.forEach {
                    add(buildJsonObject {
                        put("remoteRevision", it.remoteRevision); put("remoteDeleted", it.remoteDeleted)
                        put("reason", it.reason); put("status", it.status)
                    })
                }
            },
            reasons = reasons,
            status = status,
            title = reel?.title(),
            preview = preview
        )
    }

    /**
     * A live device body whose Room counterpart was deleted is ambiguous: neither reviving it nor
     * dropping it is safe, so the review is blocked while both bodies are retained.
     */
    private fun deviceNoteAgainstDeletedRoomNote(notes: List<NoteEntity>, deviceNotes: List<FirebaseLocalNote>): Boolean {
        val deleted = notes.filter { it.deletedAtMs != null }.associateBy { it.id }
        return deviceNotes.any { it.id in deleted }
    }

    /**
     * A held draft is only a header to clear when every note body it carries is still represented
     * by the local source. Any extra or divergent body — or a body whose bytes are not readable
     * offline — requires explicit review before retirement.
     */
    private fun draftRequiresReview(
        draft: FirebaseDraft?,
        notes: List<NoteEntity>,
        deviceNotes: List<FirebaseLocalNote>
    ): Boolean {
        if (draft == null) return false
        val payload = runCatching { Json.parseToJsonElement(draft.payload).jsonObject }.getOrNull() ?: return true
        val localTexts = buildMap {
            notes.forEach { put(it.id, it.text) }
            deviceNotes.forEach { put(it.id, it.text) }
        }
        val wireNotes = payload["notes"] as? JsonArray ?: return false
        return wireNotes.any { element ->
            val note = element as? JsonObject ?: return@any true
            val id = (note["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@any true
            val local = localTexts[id] ?: return@any true
            val inline = (note["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            // A missing inline body lives in an R2 object; the local body is the only offline copy,
            // so it is represented. A different inline body is content the review must show.
            inline != null && inline != local
        }
    }

    private fun ReelEntity.title(): String? =
        runCatching { org.json.JSONObject(metadataJson).optString("title").takeIf { it.isNotBlank() } }.getOrNull()

    private fun ReelEntity.toReviewJson(): JsonObject = buildJsonObject {
        put("id", id); put("userId", userId); put("platform", platform)
        put("platformContentId", platformContentId); put("canonicalIdentity", canonicalIdentity)
        put("contentType", contentType); put("originalUrl", originalUrl); put("canonicalUrl", canonicalUrl)
        put("metadataJson", metadataJson); put("mediaJson", mediaJson)
        put("transcriptJson", transcriptJson); put("processingJson", processingJson)
        put("schemaVersion", schemaVersion); put("revision", revision)
        put("createdAtMs", createdAtMs); put("updatedAtMs", updatedAtMs); put("deletedAtMs", deletedAtMs)
        put("syncState", syncState); put("remoteVersion", remoteVersion); put("baseRemoteVersion", baseRemoteVersion)
    }

    private fun NoteEntity.toReviewJson(): JsonObject = buildJsonObject {
        put("id", id); put("reelId", reelId); put("userId", userId); put("text", text)
        put("createdAtMs", createdAtMs); put("updatedAtMs", updatedAtMs); put("deletedAtMs", deletedAtMs)
        put("syncState", syncState); put("remoteVersion", remoteVersion); put("revision", revision)
    }

    private fun FirebaseLocalNote.toReviewJson(): JsonObject = buildJsonObject {
        put("id", id); put("reelId", reelId); put("text", text)
        put("createdAt", createdAt); put("updatedAt", updatedAt)
    }

    private fun RecoveryConflictEntity.toReviewJson(): JsonObject = buildJsonObject {
        put("remoteRevision", remoteRevision); put("remoteDeleted", remoteDeleted)
        put("reason", reason); put("status", status)
        put("remoteEvidence", remoteEvidence); put("localSnapshot", localSnapshot)
    }

    private fun FirebaseDraft.toReviewJson(): JsonObject = buildJsonObject {
        put("version", version); put("deleted", deleted); put("payload", Json.parseToJsonElement(payload))
        put("basis", basis); put("reason", reason)
    }

    private fun FirebaseOperation.toReviewJson(): JsonObject = buildJsonObject {
        put("operationId", operationId); put("state", state); put("draftVersion", draftVersion)
        put("envelopeDigest", sha256HexOf(envelope.toByteArray(Charsets.UTF_8)))
        put("receiptDigest", receipt?.let { sha256HexOf(it.toByteArray(Charsets.UTF_8)) })
        put("error", error); put("attempt", attempt)
    }

    private fun RecoveryActionEntity.toDto() = RecoveryAction(
        actionId = actionId, reviewId = reviewId, sourceReelId = sourceReelId,
        targetReelId = targetReelId, state = state, errorCode = errorCode
    )

    private fun RecoveryActionEntity.toReservation() = RecoveryReservation(
        actionId = actionId, reviewId = reviewId, sourceReelId = sourceReelId,
        targetReelId = targetReelId, noteIdMapJson = noteIdMapJson,
        aliasPolicy = aliasPolicy, state = state
    )

    /**
     * One target note id per retained body. A device body equal to its Room body shares the Room
     * mapping; a divergent device body gets its own new note. Deleted Room notes are retained with
     * fresh ids and keep their deletion flag (the clone stage inserts the tombstone).
     */
    private fun allocateNoteIds(content: JsonObject): JsonObject {
        val roomNotes = (content["notes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val deviceNotes = (content["deviceNotes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        fun text(note: JsonObject) = (note["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val roomById = roomNotes.associateBy { it["id"]?.jsonPrimitive?.content ?: "" }
        val roomTargets = roomNotes.associate { note ->
            val id = note["id"]?.jsonPrimitive?.content ?: ""
            id to UUID.randomUUID().toString()
        }
        return buildJsonObject {
            put("version", 1)
            put("notes", buildJsonArray {
                roomNotes.forEach { note ->
                    val id = note["id"]?.jsonPrimitive?.content ?: return@forEach
                    add(buildJsonObject {
                        put("namespace", "room"); put("sourceId", id)
                        put("targetId", roomTargets.getValue(id))
                        put("deleted", note["deletedAtMs"] != null && note["deletedAtMs"] != JsonNull)
                    })
                }
                deviceNotes.forEach { note ->
                    val id = note["id"]?.jsonPrimitive?.content ?: return@forEach
                    val room = roomById[id]
                    val shared = room != null && text(room) == text(note)
                    add(buildJsonObject {
                        put("namespace", "device"); put("sourceId", id)
                        put("targetId", if (shared) roomTargets.getValue(id) else UUID.randomUUID().toString())
                        put("deleted", false)
                    })
                }
            })
        }
    }

    private companion object {
        /**
         * Messages produced only by explicit immutable-evidence checks. They are safe to treat as
         * confirmed: replaying them would just reproduce the same violation.
         */
        val CONFIRMED_INTEGRITY_CODES = setOf(
            "INVALID_ENVELOPE", "OPERATION_ID_REUSED", "NO_RECEIPT", "RECEIPT_MISMATCH",
            "MALFORMED_RECEIPT", "RECEIPT_REQUEST_MISMATCH", "RECEIPT_ENTITY_MISMATCH",
            "RECEIPT_REVISION_MISMATCH", "RECEIPT_DELETION_MISMATCH", "RECEIPT_PAYLOAD_MISMATCH",
            "MANIFEST_MISMATCH", "MALFORMED_MANIFEST", "MALFORMED_DOCUMENT",
            "RESURRECTION", "REVISION_DIVERGENCE"
        )
        const val DEFAULT_PAGE = 50
        const val MAX_PAGE = 200
        const val MAX_ALIASES = 500
        /** Decoded review ceiling. Oversize evidence is refused, never truncated (T04). */
        const val MAX_DECODED_REVIEW_BYTES = 16 * 1024 * 1024
    }
}

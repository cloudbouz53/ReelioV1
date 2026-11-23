package com.boz.reeliov1.data.local

import com.boz.reeliov1.data.library.AddLinkOutcome
import com.boz.reeliov1.data.library.LinkDetection
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.RelatedLink
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
import com.boz.reeliov1.data.library.RelatedLinksStorage
import com.boz.reeliov1.data.library.ReelDto
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.validId
import com.boz.reeliov1.data.library.validHttps
import com.boz.reeliov1.data.processing.CompletionOwner
import java.security.MessageDigest
import java.time.Instant
import org.json.JSONObject

/**
 * Local completion ledger, independent of the metadata outbox. Every command checks the persisted
 * session inside the transaction. The debug adapter additionally holds the runtime identity mutex.
 */
internal class RoomCompletionStore(private val db: ReelioDatabase, private val uid: String, private val generation: String) {
    private val fence = FirebaseSyncStore(db, uid, generation)
    private val dao = db.completionDao()

    suspend fun begin(requestId: String, url: String): CompletionOwner = fence.guarded {
        requestId.validId(); url.validHttps()
        val prior = dao.find(uid, requestId)
        if (prior != null) {
            check(prior.url == url) { "ATTEMPT_ID_REUSED" }
            prior.owner()
        } else {
            CompletionRow(uid, requestId, generation, url, "OWNER_BOUND", null, null, null)
                .also { dao.insert(it) }.owner()
        }
    }

    suspend fun authorize(owner: CompletionOwner) = fence.guarded { owned(owner); Unit }

    suspend fun stage(owner: CompletionOwner, candidateJson: String) = fence.guarded {
        val prior = owned(owner)
        if (prior.candidateHash != null) {
            // An existing attempt's candidate is frozen: validate the persisted evidence, never compare it
            // with freshly derived bytes. A serialization upgrade (tags/title) must not fail an attempt
            // that was already staged under the older shape.
            val frozen = requireNotNull(prior.candidateJson)
            check(hash(frozen) == prior.candidateHash) { "CANDIDATE_CHANGED" }
            validateCandidate(owner, frozen)
            return@guarded
        }
        validateCandidate(owner, candidateJson)
        check(prior.state == "OWNER_BOUND")
        check(dao.update(prior.copy(state = "STAGED", candidateJson = candidateJson, candidateHash = hash(candidateJson))) == 1)
    }

    /** Required-content and ownership checks shared by the first stage and every frozen-candidate replay. */
    private fun validateCandidate(owner: CompletionOwner, candidateJson: String) {
        val reel = ReelDto(JSONObject(candidateJson)).toModel()
        require(reel.id == owner.requestId && reel.identity.originalUrl == owner.url)
        require(reel.processing.status == ProcessingStatus.COMPLETED && !reel.transcript?.text.isNullOrBlank())
        val start = Instant.parse(requireNotNull(reel.processing.startedAt))
        val end = Instant.parse(requireNotNull(reel.processing.completedAt))
        require(end >= start)
        // Locally staged provenance cannot confer backend/R2 ownership. No remote media references.
        require(reel.media.video == null && reel.media.thumbnail == null && reel.notes.isEmpty())
    }

    /**
     * Commits the local completion under the admitted owner.
     *
     * The row is written `PENDING`: a completion made under an admitted account is account-synced
     * content, so it is explicitly opted into the knowledge pump. The general `IMPORTED` /
     * `LOCAL_ONLY` privacy exclusions still apply to rows those paths own.
     *
     * [labels] optionally repairs optional local-only fields (tags, per-language titles) that are absent
     * from a candidate frozen before those fields were serialized. It only fills missing values and
     * never rewrites the frozen candidate or its hash.
     */
    suspend fun commit(
        owner: CompletionOwner,
        backendReelId: String,
        labels: com.boz.reeliov1.data.processing.BilingualResult? = null,
        afterContentWrite: suspend () -> Unit = {}
    ): com.boz.reeliov1.data.library.Reel = fence.guarded {
        backendReelId.validId()
        val prior = owned(owner)
        val lib = db.libraryDao()
        val remote = db.firebaseSyncDao()
        check(lib.tombstone(uid, EntityTypes.REEL, owner.requestId) == null &&
            remote.base(uid, "reels", owner.requestId)?.deleted != true &&
            remote.draft(uid, "reels", owner.requestId)?.deleted != true) { "TOMBSTONED" }
        if (prior.state == "COMMITTED") {
            check(prior.backendReelId == backendReelId) { "ACKNOWLEDGEMENT_CHANGED" }
            val current = lib.reel(uid, owner.requestId)?.takeIf { it.deletedAtMs == null } ?: error("LOCAL_CONTENT_UNAVAILABLE")
            val repaired = labels?.let { repairLabels(current, it) } ?: current
            return@guarded RoomReelMapper.toReel(repaired, emptyList())
        }
        check(prior.state == "STAGED") { "COMPLETE_RESULT_REQUIRED" }
        val candidate = requireNotNull(prior.candidateJson)
        check(hash(candidate) == prior.candidateHash) { "CANDIDATE_CHANGED" }
        val reel = ReelDto(JSONObject(candidate)).toModel()
        check(lib.reel(uid, owner.requestId) == null && remote.base(uid, "reels", owner.requestId) == null &&
            remote.draft(uid, "reels", owner.requestId) == null) { "EXISTING_CONTENT_REQUIRES_REVIEW" }
        val aliases = (listOf(AliasKinds.CANONICAL_URL to reel.identity.originalUrl,
            AliasKinds.CANONICAL_URL to reel.identity.canonicalUrl) + reel.identity.aliases.map { AliasKinds.KNOWN_ALIAS to it } +
            listOf(AliasKinds.PLATFORM_ID to requireNotNull(reel.identity.canonicalIdentity))).distinctBy { AliasHasher.hash(it.first, it.second) }
        check(aliases.size <= 500) { "ALIAS_SCOPE_EXCEEDED" }
        check(lib.aliasesByHash(uid, aliases.map { AliasHasher.hash(it.first, it.second) }).isEmpty()) { "ALIAS_CONFLICT" }
        val stamp = Instant.parse(requireNotNull(reel.updatedAt)).toEpochMilli()
        val entity = RoomReelMapper.toEntity(uid, reel, stamp)
            .copy(syncState = SyncStates.PENDING, remoteVersion = 0, baseRemoteVersion = 0, linksJson = detectedLinksJson(owner, labels, stamp))
        lib.insertReel(entity)
        aliases.forEach { (kind, value) ->
            check(lib.insertAlias(ReelAliasEntity(uid, AliasHasher.hash(kind, value), reel.id, kind, stamp)) != -1L) { "ALIAS_CONFLICT" }
        }
        afterContentWrite() // fault-injection boundary; any failure rolls back content, aliases AND evidence.
        // Fill optional local-only labels the frozen candidate may predate. Missing values only; the
        // candidate bytes and their hash are untouched.
        val stored = labels?.let { repairLabels(entity, it) } ?: entity
        check(dao.update(prior.copy(state = "COMMITTED", backendReelId = backendReelId)) == 1)
        RoomReelMapper.toReel(stored, emptyList())
    }

    /**
     * Links found during generation, stored with the result in the same transaction. A result without a
     * detection record (`links == null`) stays "not analyzed". Ids are derived from the request so a retry
     * of the same completion produces the same rows.
     */
    private fun detectedLinksJson(
        owner: CompletionOwner,
        labels: com.boz.reeliov1.data.processing.BilingualResult?,
        stampMs: Long
    ): String {
        val detected = labels?.links ?: return RelatedLinksStorage.NOT_RUN_JSON
        var links = RelatedLinks(LinkDetection.DONE)
        detected.forEachIndexed { index, link ->
            val id = java.util.UUID.nameUUIDFromBytes("${owner.requestId}|$index|${link.url}".toByteArray(Charsets.UTF_8)).toString()
            val outcome = links.add(RelatedLink(id, link.url, link.kind, LinkOrigin.DETECTED, stampMs))
            if (outcome is AddLinkOutcome.Added) links = outcome.links
        }
        return RelatedLinksCodec.encode(links)
    }

    private suspend fun repairLabels(row: ReelEntity, labels: com.boz.reeliov1.data.processing.BilingualResult): ReelEntity {
        val json = runCatching { JSONObject(row.processingJson) }.getOrNull()
            ?: return row
        var changed = false
        listOf("ar" to labels.ar, "en" to labels.en).forEach { (language, label) ->
            val block = json.optJSONObject(language) ?: return@forEach
            val tags = block.optJSONArray("tags")
            if ((tags == null || tags.length() == 0) && label.tags.isNotEmpty()) {
                block.put("tags", org.json.JSONArray(label.tags)); changed = true
            }
            val title = block.optString("title")
            if ((block.isNull("title") || title.isBlank()) && label.title != null) {
                block.put("title", label.title); changed = true
            }
        }
        if (!changed) return row
        val repaired = row.copy(processingJson = json.toString())
        db.libraryDao().updateReel(repaired)
        return repaired
    }

    suspend fun completed(owner: CompletionOwner): com.boz.reeliov1.data.library.Reel? = fence.guarded {
        val row = owned(owner)
        if (row.state != "COMMITTED") null else {
            val lib = db.libraryDao()
            check(lib.tombstone(uid, EntityTypes.REEL, owner.requestId) == null &&
                db.firebaseSyncDao().base(uid, "reels", owner.requestId)?.deleted != true &&
                db.firebaseSyncDao().draft(uid, "reels", owner.requestId)?.deleted != true) { "TOMBSTONED" }
            RoomReelMapper.toReel(lib.reel(uid, owner.requestId)?.takeIf { it.deletedAtMs == null }
                ?: error("LOCAL_CONTENT_UNAVAILABLE"), emptyList())
        }
    }

    private suspend fun owned(owner: CompletionOwner): CompletionRow {
        check(owner.uid == uid) { "COMPLETION_OWNER_MISMATCH" }
        val row = dao.find(uid, owner.requestId) ?: error("COMPLETION_OWNER_MISSING")
        check(row.owner() == owner) { "COMPLETION_OWNER_MISMATCH" }
        return row
    }
    private fun CompletionRow.owner() = CompletionOwner(uid, originGeneration, requestId, url)
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

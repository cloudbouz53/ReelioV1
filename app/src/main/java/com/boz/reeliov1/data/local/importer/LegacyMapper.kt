package com.boz.reeliov1.data.local.importer

import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelDto
import com.boz.reeliov1.data.library.parseLibraryTime
import com.boz.reeliov1.data.local.AliasInput
import com.boz.reeliov1.data.local.AliasKinds
import com.boz.reeliov1.data.local.AliasHasher
import com.boz.reeliov1.data.local.CategoryEntity
import com.boz.reeliov1.data.local.MembershipEntity
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.sha256Hex
import java.util.TreeMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * Deterministic legacy → Room mapping. IDs are preserved verbatim. Imported rows carry `SyncStates.IMPORTED` and
 * `remoteVersion = 0`: the legacy (Redis) revision is NOT presented as a Firestore/server version (D2).
 * `metadataJson` = legacy metadata object plus a `_legacy` object holding the original ISO timestamps, the legacy
 * revision and whether `platform_content_id` was null, so nothing is lost to ms-parsing or null→"" coercion.
 */
internal object LegacyMapper {
    fun category(userId: String, c: com.boz.reeliov1.data.library.Category) = CategoryEntity(
        c.id, userId, c.name, parseLibraryTime(c.createdAt), parseLibraryTime(c.updatedAt), null, SyncStates.IMPORTED, 0, 1)

    fun reel(userId: String, r: Reel): ReelEntity {
        val dto = ReelDto.fromModel(r)
        val meta = JSONObject(dto.getJSONObject("metadata").toString()).put("_legacy", JSONObject()
            .put("created_at", r.createdAt).put("updated_at", r.updatedAt).put("revision", r.revision)
            .put("platform_content_id_null", r.identity.platformContentId == null)
            .put("aliases", JSONArray(r.identity.aliases)))
        return ReelEntity(
            id = r.id, userId = userId, platform = r.identity.platform.name, platformContentId = r.identity.platformContentId.orEmpty(),
            canonicalIdentity = r.identity.canonicalIdentity, contentType = r.identity.contentType.name,
            originalUrl = r.identity.originalUrl, canonicalUrl = r.identity.canonicalUrl,
            metadataJson = meta.toString(), mediaJson = dto.getJSONObject("media").toString(),
            transcriptJson = dto.opt("transcript")?.takeIf { it != JSONObject.NULL }?.toString() ?: "null",
            processingJson = dto.getJSONObject("processing").toString(), schemaVersion = r.schemaVersion,
            revision = r.revision.toLong(), createdAtMs = parseLibraryTime(requireNotNull(r.createdAt)),
            updatedAtMs = parseLibraryTime(requireNotNull(r.updatedAt)), deletedAtMs = null,
            syncState = SyncStates.IMPORTED, remoteVersion = 0, baseRemoteVersion = 0)
    }

    fun notes(userId: String, r: Reel) = r.notes.map {
        NoteEntity(it.id, r.id, userId, it.text, parseLibraryTime(it.createdAt), parseLibraryTime(it.updatedAt), null, SyncStates.IMPORTED, 0, 1)
    }

    fun membership(userId: String, reel: Reel, categoryId: String) = MembershipEntity(
        reel.id, userId, categoryId, parseLibraryTime(requireNotNull(reel.updatedAt)), null, SyncStates.IMPORTED)

    /** Distinct by hash, most specific kind first. */
    fun aliases(r: Reel): List<AliasInput> {
        val all = buildList {
            r.identity.canonicalIdentity?.takeIf { it.isNotBlank() }?.let { add(AliasInput(AliasKinds.PLATFORM_ID, it)) }
            add(AliasInput(AliasKinds.CANONICAL_URL, r.identity.canonicalUrl))
            add(AliasInput(AliasKinds.KNOWN_ALIAS, r.identity.originalUrl))
            r.identity.aliases.forEach { add(AliasInput(AliasKinds.KNOWN_ALIAS, it)) }
        }
        return all.distinctBy { AliasHasher.hash(it.kind, it.value) }
    }
}

/** Canonical (sorted) JSON in the legacy snapshot format, used for the pre-import backup and for the source fingerprint. */
internal object CanonicalSnapshot {
    fun toJson(s: LocalLibrarySnapshot): String {
        val categories = s.categories.sortedBy { it.id }.map {
            JSONObject().put("id", it.id).put("name", it.name).put("created_at", it.createdAt).put("updated_at", it.updatedAt)
        }
        val reels = s.reels.sortedBy { it.id }.map {
            ReelDto.fromModel(it).put("revision", it.revision).put("created_at", it.createdAt).put("updated_at", it.updatedAt)
        }
        return JSONObject().put("schema_version", 1).put("categories", JSONArray(categories)).put("reels", JSONArray(reels))
            .put("memberships", JSONObject(TreeMap(s.memberships))).toString()
    }
    fun fingerprint(s: LocalLibrarySnapshot): String = sha256Hex(toJson(s))
    fun membershipChecksum(pairs: Collection<Pair<String, String>>): String =
        sha256Hex(pairs.sortedBy { it.first }.joinToString("\n") { "${it.first}>${it.second}" })
}

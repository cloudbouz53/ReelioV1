package com.boz.reeliov1.data.management

import android.database.Cursor
import com.boz.reeliov1.data.library.RelatedLinksCodec
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.MetadataSyncPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Called only inside the original runtime's guarded Room transaction. No filesystem I/O. */
internal object PortableRoomProjection {
    const val MAX_JSON = 8 * 1024 * 1024

    /**
     * The Room schema this projection was written against. Bump it together with `@Database(version=)`.
     *
     * It used to be the literal `5`, which silently went stale the moment the database reached v6 —
     * every export in the isolated validation build failed with SNAPSHOT_SCHEMA_UNSUPPORTED. Every pin
     * since has to be argued, not copied, because the pin is the only thing that catches a schema
     * change this code cannot see: the row shapes are hand-written column lists, so a renamed or
     * retyped column would export a silently wrong snapshot instead of failing closed.
     *
     * v6 only *added* `firebase_object`, a derived cache rebuilt from the knowledge documents. v7 adds
     * `recovery_component`, `recovery_manifest` and `recovery_conflict` — and `MIGRATION_6_7` is exactly
     * three `CREATE TABLE`s: no projected table loses, gains or retypes a column. That makes the row
     * shapes below still correct, so the pin moves to 7.
     *
     * v8 (Phase I T01) adds `recovery_review`, `recovery_action` and `knowledge_remote_state` — again a
     * pure `CREATE TABLE` migration with no change to any projected row shape. The new tables hold the
     * user's frozen review bytes and the reserved copy identity; they are not serialized, and
     * [PortableRecoveryCoverage] now counts their rows so the document cannot claim
     * `NO_RECOVERY_STATE` while such evidence exists. The pin therefore moves to 8.
     *
     * The new tables are not projected, and that is now said out loud instead of being an absence:
     * see [PortableRecoveryCoverage], which is emitted into the portable document. This projection is a
     * bounded, sanitized, owner-scoped **debug export** — not a database backup and not a recovery
     * format. `roomSchema: 4` is the portable *document* format and is deliberately independent of this
     * pin; the import path ([IsolatedRoomImportCoordinator]) validates that number, not this one.
     */
    const val EXPECTED_SCHEMA_VERSION = 9

    private const val MAX_ROWS = 2000

    /** Re-encodes through the codec so a corrupt stored row exports as NOT_RUN and empty instead of failing the export. */
    internal fun projectLinks(linksJson: String): JSONObject =
        JSONObject(RelatedLinksCodec.encode(RelatedLinksCodec.decode(linksJson).links))

    /** Replaces the raw `linksJson` column of a reel row with the structured `links` object. */
    internal fun replaceLinksJson(row: JSONObject) {
        row.put("links", projectLinks(row.getString("linksJson")))
        row.remove("linksJson")
    }
    data class Read(val portable: String, val completion: String) {
        val fingerprint: String get() = digest((portable + "\u0000" + completion).toByteArray(Charsets.UTF_8))
    }

    fun read(db: ReelioDatabase, uid: String): Read {
        check(db.inTransaction()) { "SNAPSHOT_TRANSACTION_REQUIRED" }
        val sql = db.openHelper.readableDatabase
        check(sql.version == EXPECTED_SCHEMA_VERSION) { "SNAPSHOT_SCHEMA_UNSUPPORTED" }
        var bytes = 0L
        var rows = 0
        fun table(name: String, owner: String, fields: String, order: String): JSONArray {
            val result = JSONArray()
            sql.query("SELECT $fields FROM $name WHERE $owner=? ORDER BY $order LIMIT ${MAX_ROWS + 1}", arrayOf(uid)).use { c ->
                while (c.moveToNext()) {
                    check(result.length() < MAX_ROWS && ++rows <= 10000) { "SNAPSHOT_ROW_LIMIT" }
                    val row = JSONObject()
                    c.columnNames.forEachIndexed { i, key ->
                        val value: Any = when (c.getType(i)) {
                            Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                            Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                            Cursor.FIELD_TYPE_STRING -> c.getString(i)
                            else -> error("SNAPSHOT_COLUMN_TYPE")
                        }
                        if (value is String) bytes += value.toByteArray(Charsets.UTF_8).size
                        check(bytes <= MAX_JSON) { "SNAPSHOT_JSON_LIMIT" }
                        row.put(key, value)
                    }
                    result.put(row)
                }
            }
            return result
        }
        fun select(raw: JSONObject, fields: List<String>): JSONObject = JSONObject().also { out ->
            fields.forEach { if (raw.has(it)) out.put(it, raw.get(it)) }
        }
        /** Owned-row count, for coverage the projection reports but does not serialize. */
        fun count(name: String, owner: String, extra: String = ""): Int =
            sql.query("SELECT COUNT(*) FROM $name WHERE $owner=? $extra", arrayOf(uid)).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        val reels = table("reel", "userId", "id,platform,platformContentId,canonicalIdentity,contentType,originalUrl,canonicalUrl,metadataJson,transcriptJson,processingJson,linksJson,schemaVersion,revision,createdAtMs,updatedAtMs,deletedAtMs", "id")
        for (i in 0 until reels.length()) {
            val r = reels.getJSONObject(i)
            val meta = JSONObject(r.getString("metadataJson"))
            r.put("metadata", select(meta, listOf("title", "description", "creator", "creator_id", "duration_ms", "published_at")))
            meta.optJSONObject("_legacy")?.let {
                r.put("legacyContext", select(it, listOf("created_at", "updated_at", "revision", "platform_content_id_null", "aliases")))
                if (it.optBoolean("platform_content_id_null")) r.put("platformContentId", JSONObject.NULL)
            }
            val transcript = r.getString("transcriptJson")
            r.put("transcript", if (transcript == "null") JSONObject.NULL else select(JSONObject(transcript), listOf("text", "language", "provider", "provider_model", "started_at", "completed_at", "segments")))
            val processing = JSONObject(r.getString("processingJson"))
            val output = select(processing, listOf("status", "version", "started_at", "completed_at", "groq_model"))
            for (language in listOf("ar", "en")) processing.optJSONObject(language)?.let {
                output.put(language, select(it, listOf("title", "explanation", "summary", "key_points", "tags")))
            }
            r.put("content", output)
            replaceLinksJson(r)
            listOf("metadataJson", "transcriptJson", "processingJson").forEach(r::remove)
            // mediaJson contains source/signed URL and R2 references, NOT local paths.
            r.put("media", JSONObject().put("video", "MISSING_LOCAL").put("thumbnail", "MISSING_LOCAL"))
        }
        val categories = table("category", "userId", "id,name,revision,createdAtMs,updatedAtMs,deletedAtMs", "id")
        val notes = table("note", "userId", "id,reelId,text,revision,createdAtMs,updatedAtMs,deletedAtMs", "id")
        val memberships = table("membership", "userId", "reelId,categoryId,updatedAtMs,deletedAtMs", "reelId")
        val aliases = table("reel_alias", "userId", "aliasHash,reelId,kind,createdAtMs", "aliasHash")
        val tombstones = table("tombstone", "userId", "entityType,entityId,revision,deletedAtMs", "entityType,entityId")
        // Only protective conflict headers; detail can contain operational payloads/credentials.
        val conflicts = table("conflict", "userId", "id,kind,entityType,entityId,otherEntityId,createdAtMs,resolvedAtMs", "id")
        val localNotes = table("firebase_local_note", "uid", "id,reelId,text,createdAt,updatedAt", "id")
        val bases = table("firebase_base", "uid", "kind,id,revision,deleted,payload", "kind,id")
        val drafts = table("firebase_draft", "uid", "kind,id,version,deleted,payload", "kind,id")
        val metadata = linkedMapOf<String, JSONObject>()
        val remoteDeletionContext = JSONArray()
        for (set in listOf(bases, drafts)) for (i in 0 until set.length()) {
            val r = set.getJSONObject(i)
            val deleted = r.getLong("deleted") != 0L
            if (deleted) remoteDeletionContext.put(select(r, listOf("kind", "id", "revision", "version", "deleted")))
            val payload = if (deleted) "{}" else r.getString("payload")
            MetadataSyncPolicy.validate(r.getString("kind"), r.getString("id"), Json.parseToJsonElement(payload).jsonObject, deleted)
            r.put("payload", JSONObject(payload))
            val key = r.getString("kind") + ":" + r.getString("id")
            r.put("source", if (set === bases) "BASE" else "DRAFT")
            r.put("baseRevision", if (set === bases) r.getLong("revision") else metadata[key]?.optLong("revision", 0) ?: 0)
            metadata[key] = r
        }
        fun ids(array: JSONArray, field: String) = (0 until array.length()).map { array.getJSONObject(it).getString(field) }.toSet()
        val localReelIds = ids(reels, "id")
        val noteBodies = listOf(notes, localNotes).flatMap { array ->
            (0 until array.length()).map { array.getJSONObject(it).let { row -> row.getString("id") to row.getString("reelId") } }
        }.toSet()
        val reelIds = localReelIds + metadata.values.filter { it.getString("kind") == "reels" }.map { it.getString("id") }
        val categoryIds = ids(categories, "id") + metadata.values.filter { it.getString("kind") == "categories" }.map { it.getString("id") }
        for (r in metadata.values) {
            if (r.getLong("deleted") != 0L) continue
            val payload = r.getJSONObject("payload")
            if (payload.has("reelId")) check(payload.getString("reelId") in reelIds) { "SNAPSHOT_BROKEN_REEL_REFERENCE" }
            if (payload.has("categoryId") && !payload.isNull("categoryId")) check(payload.getString("categoryId") in categoryIds) { "SNAPSHOT_BROKEN_CATEGORY_REFERENCE" }
            if (r.getString("kind") == "reels") r.put("localContent", if (r.getString("id") in localReelIds) "STORED_LOCAL" else "MISSING_LOCAL")
            if (r.getString("kind") == "notes") r.put("localBody", if ((r.getString("id") to payload.getString("reelId")) in noteBodies) "STORED_LOCAL" else "MISSING_LOCAL")
        }
        for (set in listOf(notes, memberships, aliases, localNotes)) for (i in 0 until set.length()) {
            val r = set.getJSONObject(i)
            check(r.getString("reelId") in reelIds) { "SNAPSHOT_BROKEN_REEL_REFERENCE" }
            if (r.has("categoryId") && !r.isNull("categoryId")) check(r.getString("categoryId") in categoryIds) { "SNAPSHOT_BROKEN_CATEGORY_REFERENCE" }
        }
        val portable = JSONObject().put("schema", 1).put("roomSchema", 4)
            .put("reels", reels).put("categories", categories).put("notes", notes)
            .put("memberships", memberships).put("aliases", aliases).put("tombstones", tombstones)
            .put("conflicts", conflicts).put("localNotes", localNotes).put("metadata", JSONArray(metadata.values.toList()))
            .put("remoteDeletionContext", remoteDeletionContext)
            // Recovery state exists on this device and is deliberately not serialized here. Saying so is
            // what keeps `conflicts` (old protective headers) from being read as Issue A recovery records.
            .put(
                "recoveryCoverage", PortableRecoveryCoverage.of(
                    components = count("recovery_component", "userId"),
                    manifests = count("recovery_manifest", "userId"),
                    // Only *unresolved* recovery conflicts are counted: `status` is 'OPEN' for the rows the
                    // recovery path writes and 'RESOLVED' once one has been acted on, and a resolved row
                    // must not make this device's documents unrestoreable forever. Any other status counts:
                    // the safe direction is to refuse a restore, never to guess that it is finished.
                    conflicts = count("recovery_conflict", "userId", "AND status <> 'RESOLVED'"),
                    reviews = count("recovery_review", "userId"),
                    actions = count("recovery_action", "userId")
                ).toJson()
            )
            .toString()
        check(portable.toByteArray(Charsets.UTF_8).size <= MAX_JSON) { "SNAPSHOT_JSON_LIMIT" }
        // Internal evidence only, never included in the portable projection or staging manifest.
        val completion = table("completion_handoff", "uid", "requestId,originGeneration,url,state,candidateHash,candidateJson,backendReelId", "requestId")
        for (i in 0 until completion.length()) {
            val row = completion.getJSONObject(i)
            check(row.getString("state") in setOf("OWNER_BOUND", "STAGED", "COMMITTED")) { "SNAPSHOT_COMPLETION_CORRUPT" }
            if (!row.isNull("candidateJson")) {
                check(digest(row.getString("candidateJson").toByteArray(Charsets.UTF_8)) == row.getString("candidateHash")) { "SNAPSHOT_COMPLETION_CORRUPT" }
            } else check(row.isNull("candidateHash") && row.getString("state") == "OWNER_BOUND") { "SNAPSHOT_COMPLETION_CORRUPT" }
            row.remove("candidateJson")
        }
        return Read(portable, completion.toString())
    }

    fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

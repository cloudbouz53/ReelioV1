package com.boz.reeliov1.data.processing

import com.boz.reeliov1.data.library.DetectedLink
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.library.LinkKind
import java.io.File
import java.io.IOException
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** A Reel the device finished processing (transcript + both languages validated) that may not be synced yet. */
internal data class CompletedReel(
    val requestId: String,
    val url: String,
    val identityJson: String,
    val metadataJson: String,
    val transcript: LocalTranscript,
    val result: BilingualResult,
    val startedAt: Instant,
    val completedAt: Instant,
    val video: File,
    val videoMime: String,
    val thumbnailSourceUrl: String?,
    val thumbnail: File? = null,
    val thumbnailMime: String? = null,
) {
    /**
     * Full local serialization: durable staging and `StagedCompletion.localCandidate()` must carry the
     * same tags and optional language title the generator returned, or a restart silently discards them.
     */
    fun resultJson(): JSONObject = JSONObject()
        .put("transcript", transcript.toJson())
        .put("ar", result.ar.toJson())
        .put("en", result.en.toJson())
        // The persisted contract keeps its historical field name; it holds the generation model id.
        .put("groq_model", result.model)
        .put("started_at", startedAt.toString())
        .put("completed_at", completedAt.toString())
        .apply { result.links?.let { put("links", it.toJson()) } }

}

private fun List<DetectedLink>.toJson() = JSONArray(map { JSONObject().put("url", it.url).put("kind", it.kind.name) })

private fun JSONArray.toDetectedLinks(): List<DetectedLink> = (0 until length()).mapNotNull { index ->
    val item = optJSONObject(index) ?: return@mapNotNull null
    val url = item.optString("url").takeIf(String::isNotBlank) ?: return@mapNotNull null
    val kind = runCatching { LinkKind.valueOf(item.optString("kind")) }.getOrDefault(LinkKind.OTHER)
    DetectedLink(url, kind)
}

private fun LanguageResult.toJson() = JSONObject()
    .put("explanation", explanation).put("summary", summary).put("key_points", JSONArray(keyPoints))
    .put("tags", JSONArray(tags))
    .apply { if (title != null) put("title", title) else put("title", JSONObject.NULL) }

private fun JSONObject.toLanguageResult() = LanguageResult(
    explanation = getString("explanation"),
    summary = getString("summary"),
    keyPoints = getJSONArray("key_points").let { points -> (0 until points.length()).map(points::getString) },
    tags = optJSONArray("tags")?.let { tags -> (0 until tags.length()).map(tags::getString) }.orEmpty(),
    title = optString("title").takeIf { !isNull("title") && it.isNotBlank() },
)

/**
 * Keeps each completed result in app-private files (not cache) until its caller confirms durable persistence
 * (the owner-fenced Room commit),
 * so a failed sync, a cancelled sync or an app restart never reruns extraction, download, transcription or generation.
 * Each entry is written to a temp directory and renamed into place, so a crash leaves either a whole
 * entry or none.
 */
internal class CompletedReelStore(private val root: File) {

    /** Shared across repository instances; reference-counted so completed attempts do not leak locks. */
    suspend fun <T> withAttempt(requestId: String, block: suspend () -> T): T {
        val key = root.absolutePath + ":" + requestId
        val slot = synchronized(attemptLocks) { attemptLocks.getOrPut(key) { AttemptLock() }.also { it.users++ } }
        try {
            slot.mutex.lock()
            try { return block() } finally { slot.mutex.unlock() }
        } finally {
            synchronized(attemptLocks) { if (--slot.users == 0) attemptLocks.remove(key) }
        }
    }

    /** Immutable binding created before acquisition. Missing/corrupt evidence is never inferred from a staged reel. */
    fun bindOwner(owner: CompletionOwner) = synchronized(ownerLock) {
        require(java.util.UUID.fromString(owner.requestId).toString() == owner.requestId)
        require(owner.uid.isNotBlank() && owner.generation.isNotBlank())
        val directory = File(root, ".owners").apply { check(mkdirs() || isDirectory) }
        val file = File(directory, owner.requestId)
        if (file.exists()) {
            check(readOwner(owner.requestId) == owner) { "COMPLETION_OWNER_MISMATCH" }
        } else {
            // A staged result without a binding is historical/unowned, never automatically claimed.
            check(!dir(owner.requestId).exists()) { "COMPLETION_OWNER_MISSING" }
            val temp = File(directory, ".${owner.requestId}.tmp")
            check(!temp.exists()) { "COMPLETION_OWNER_UNCERTAIN" }
            java.io.FileOutputStream(temp).use { output ->
                output.write(JSONObject().put("uid", owner.uid).put("generation", owner.generation)
                    .put("requestId", owner.requestId).put("url", owner.url).toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            check(temp.renameTo(file)) { "COMPLETION_OWNER_STORAGE" }
        }
    }

    fun readOwner(requestId: String): CompletionOwner? = try {
        require(java.util.UUID.fromString(requestId).toString() == requestId)
        val json = JSONObject(File(File(root, ".owners"), requestId).readText())
        CompletionOwner(json.getString("uid"), json.getString("generation"), json.getString("requestId"), json.getString("url"))
            .also { require(it.requestId == requestId && it.uid.isNotBlank() && it.generation.isNotBlank()) }
    } catch (_: Exception) { null }

    fun save(
        requestId: String, url: String, media: AcquiredMedia, transcript: LocalTranscript,
        result: BilingualResult, startedAt: Instant,
    ): CompletedReel {
        val ownerFile = File(File(root, ".owners"), requestId)
        val roomOwned = ownerFile.exists()
        val staging = File(root, ".$requestId.tmp")
        if (roomOwned) {
            check(readOwner(requestId)?.url == url) { "COMPLETION_OWNER_MISMATCH" }
            // Preserve completed/corrupt/uncertain staging instead of replacing its evidence.
            check(!staging.exists() && !dir(requestId).exists()) { "COMPLETION_STAGING_EXISTS" }
        } else staging.deleteRecursively()
        if (!staging.mkdirs()) throw IOException("STORAGE_FAILED")
        val ext = if (media.videoMime == "video/webm") "webm" else "mp4"
        val video = File(staging, "video.$ext")
        if (!media.video.renameTo(video)) media.video.copyTo(video, overwrite = true)
        val thumbnail = media.thumbnail?.let { source ->
            File(staging, "thumbnail").also { target ->
                if (!source.renameTo(target)) source.copyTo(target, overwrite = true)
            }
        }
        val entry = CompletedReel(
            requestId, url, media.identityJson, JSONObject(media.metadataJson).put("title", result.title).toString(), transcript, result, startedAt, Instant.now(),
            video, media.videoMime, media.thumbnailSourceUrl,
            thumbnail, media.thumbnailMime,
        )
        val manifest = JSONObject()
            .put("request_id", requestId).put("url", url)
            .put("identity", JSONObject(entry.identityJson)).put("metadata", JSONObject(entry.metadataJson))
            .put("result", entry.resultJson()).put("video", video.name).put("video_mime", entry.videoMime)
            .put("thumbnail_source_url", entry.thumbnailSourceUrl ?: JSONObject.NULL)
            .put("thumbnail_mime", entry.thumbnailMime ?: JSONObject.NULL)
            .toString()
        if (roomOwned) {
            // Flush content before publishing its manifest; no power-loss/corruption guarantee is implied.
            listOfNotNull(video, thumbnail).forEach { file -> java.io.FileOutputStream(file, true).use { it.fd.sync() } }
            java.io.FileOutputStream(File(staging, MANIFEST)).use { output ->
                output.write(manifest.toByteArray(Charsets.UTF_8)); output.fd.sync()
            }
        } else File(staging, MANIFEST).writeText(manifest)
        val final = dir(requestId).apply { if (!roomOwned) deleteRecursively() }
        if (!staging.renameTo(final)) throw IOException("STORAGE_FAILED")
        return entry.copy(video = File(final, video.name), thumbnail = thumbnail?.let { File(final, it.name) })
    }

    fun find(requestId: String, url: String? = null): CompletedReel? =
        load(dir(requestId))?.takeIf { url == null || it.url == url }

    fun pending(): List<CompletedReel> =
        root.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }.orEmpty().mapNotNull(::load)

    fun hasStagingEvidence(requestId: String) = dir(requestId).exists() || File(root, ".$requestId.tmp").exists()

    fun remove(requestId: String) { dir(requestId).deleteRecursively() }

    private fun dir(requestId: String) = File(root, requestId)

    private fun load(directory: File): CompletedReel? = try {
        val json = JSONObject(File(directory, MANIFEST).readText())
        val result = json.getJSONObject("result")
        val video = File(directory, json.getString("video")).takeIf { it.isFile && it.length() > 0 }
        video?.let {
            CompletedReel(
                requestId = json.getString("request_id"),
                url = json.getString("url"),
                identityJson = json.getJSONObject("identity").toString(),
                metadataJson = json.getJSONObject("metadata").toString(),
                transcript = LocalTranscript.fromJson(result.getJSONObject("transcript")),
                result = BilingualResult(
                    result.getJSONObject("ar").toLanguageResult(),
                    result.getJSONObject("en").toLanguageResult(),
                    result.getString("groq_model"),
                    json.getJSONObject("metadata").optString("title"),
                    links = result.optJSONArray("links")?.toDetectedLinks(),
                ),
                startedAt = Instant.parse(result.getString("started_at")),
                completedAt = Instant.parse(result.getString("completed_at")),
                video = it,
                videoMime = json.getString("video_mime"),
                thumbnailSourceUrl = json.optString("thumbnail_source_url").takeIf { u -> !json.isNull("thumbnail_source_url") && u.isNotBlank() },
                thumbnail = File(directory, "thumbnail").takeIf { file -> file.isFile && file.length() > 0 },
                thumbnailMime = json.optString("thumbnail_mime").takeIf { !json.isNull("thumbnail_mime") && it.isNotBlank() },
            )
        }
    } catch (_: Exception) {
        null
    }

    private companion object {
        class AttemptLock(val mutex: kotlinx.coroutines.sync.Mutex = kotlinx.coroutines.sync.Mutex(), var users: Int = 0)
        val attemptLocks = mutableMapOf<String, AttemptLock>()
        val ownerLock = Any()
        const val MANIFEST = "completed.json"
    }
}

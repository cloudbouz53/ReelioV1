package com.boz.reeliov1.data.management

import android.content.Context
import android.util.AtomicFile
import com.boz.reeliov1.data.processing.CompletedReel
import com.boz.reeliov1.data.processing.LocalTranscript
import com.boz.reeliov1.data.processing.BilingualResult
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.processing.CompletionOwner
import com.boz.reeliov1.data.processing.localCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Evidence, not a publisher capability. Reopen with inspect before using any staged bytes. */
internal data class PrivateRoomSnapshot(val identity: ExportJobIdentity, val directory: File, val manifestSha256: String)

/** No singleton/global session lookup, remote calls, ZIP, URI or Firebase writes. */
internal object PrivateRoomSnapshotCapture {
    private const val MAX_FILE = 256L * 1024 * 1024
    /** Below the importer's 256 MB archive cap, so every archive this build writes can be restored by it. */
    private const val MAX_TOTAL = 240L * 1024 * 1024
    private const val MAX_FILES = 256

    suspend fun capture(context: Context, auth: OwnerArchiveAuthenticator, journal: ExportJobJournal,
                        jobId: String, revision: Long,
                        media: com.boz.reeliov1.data.sync.CloudMediaFetcher?,
                        exportLog: ExportLog,
                        onMediaNotIncluded: (Int) -> Unit,
                        onPhase: suspend (String) -> Unit): PrivateRoomSnapshot = withContext(Dispatchers.IO) {
        val started = journal.transition(jobId, revision) {
            it.advancePrivate(ExportPublicationState.SNAPSHOTTING, auth.evidence)
        }
        val identity = started.checkpoint.identity
        val directory = directory(context, identity)
        // An existing directory is uncertain crash evidence, never an invitation to reuse/overwrite.
        val coroutine = currentCoroutineContext()
        fun fence() { coroutine.ensureActive(); runBlocking { auth.authorize() } }
        var created = false
        try {
            check(!directory.exists() && directory.mkdirs()) { "SNAPSHOT_STAGING_EXISTS" }
            created = true
            write(directory, "phase", "PROJECTING".toByteArray())
            val projection = auth.projectSnapshot()
            onPhase("PROJECTED")
            coroutine.ensureActive()
            val portable = JSONObject(projection.portable)
            val entries = JSONArray()
            var total = 0L
            val sources = mutableListOf<Triple<File, File, SnapshotFileCapture.Evidence>>() // root, file, evidence
            val missing = mutableListOf<Pair<File, String>>()
            fun verifyMissing() { missing.forEach { (file, canonical) -> check(!file.exists() && file.canonicalPath == canonical) { "SNAPSHOT_SOURCE_CHANGED" } } }
            val proofs = mutableListOf<Pair<File, SnapshotFileCapture.Evidence>>()
            /**
             * Media of a settled reel lives in the durable media channel, not in completion staging (staging is
             * removed once the bytes are adopted). Same bounds, same source-change verification.
             */
            fun captureChannelMedia(id: String, reel: JSONObject) {
                val channelRoot = File(context.noBackupFilesDir.canonicalFile, "cloud-media")
                val dir = File(File(channelRoot, com.boz.reeliov1.data.sync.R2ObjectKey.ownerScopeOf(auth.evidence.uid)), id)
                if (!dir.isDirectory) return
                val manifest = runCatching { JSONObject(File(dir, "media.json").readText()) }.getOrDefault(JSONObject())
                for (kind in listOf("video", "thumbnail")) {
                    val source = File(dir, "$kind.bin")
                    check(entries.length() < MAX_FILES) { "SNAPSHOT_FILE_COUNT_LIMIT" }
                    fence()
                    val name = "content-${entries.length()}"
                    val evidence = SnapshotFileCapture.copy(channelRoot, source, File(directory, name), minOf(MAX_FILE, MAX_TOTAL - total), ::fence)
                        ?: continue
                    check(evidence.bytes > 0) { "SNAPSHOT_EMPTY_CONTENT" }
                    total += evidence.bytes
                    sources += Triple(channelRoot, source, evidence)
                    entries.put(JSONObject().put("name", name).put("reelId", id).put("kind", kind)
                        .put("bytes", evidence.bytes).put("sha256", evidence.sha256)
                        .put("mime", manifest.optJSONObject(kind)?.optString("mime")?.takeIf { it.isNotBlank() } ?: JSONObject.NULL))
                    reel.getJSONObject("media").put(kind, "LOCAL:$name")
                }
            }
            var proofBytes = 0L
            val completedRoot = File(context.noBackupFilesDir.canonicalFile, "stage6-completed")
            val completions = JSONArray(projection.completion)
            val reels = portable.getJSONArray("reels")
            val reelById = (0 until reels.length()).associate { reels.getJSONObject(it).getString("id") to reels.getJSONObject(it) }
            write(directory, "phase", "COPYING".toByteArray())
            for (i in 0 until completions.length()) {
                fence()
                val row = completions.getJSONObject(i)
                if (row.getString("state") != "COMMITTED") continue
                val id = row.getString("requestId")
                check(java.util.UUID.fromString(id).toString() == id) { "SNAPSHOT_COMPLETION_ID" }
                val reel = reelById[id] ?: continue
                if (!reel.isNull("deletedAtMs")) continue
                val sourceDirectory = File(completedRoot, id)
                // Completion cleanup may legitimately have removed the entire result. Explicit missing media.
                if (!sourceDirectory.exists()) {
                    missing += sourceDirectory to sourceDirectory.canonicalPath
                    captureChannelMedia(id, reel)
                    continue
                }
                val owner = File(File(completedRoot, ".owners"), id)
                val manifest = File(sourceDirectory, "completed.json")
                val ownerBytes = bounded(owner, 16384, completedRoot)
                val expected = CompletionOwner(auth.evidence.uid, row.getString("originGeneration"), id, row.getString("url"))
                val ownerJson = JSONObject(ownerBytes.toString(Charsets.UTF_8))
                check(CompletionOwner(ownerJson.getString("uid"), ownerJson.getString("generation"), ownerJson.getString("requestId"), ownerJson.getString("url")) == expected) { "SNAPSHOT_COMPLETION_OWNER" }
                // Check the marker against the owner-fenced ledger before reading a content manifest.
                val manifestBytes = bounded(manifest, PortableRoomProjection.MAX_JSON, completedRoot)
                proofBytes += ownerBytes.size + manifestBytes.size
                check(proofBytes <= PortableRoomProjection.MAX_JSON * 2L) { "SNAPSHOT_PROOF_LIMIT" }
                val sourceManifest = JSONObject(manifestBytes.toString(Charsets.UTF_8))
                check(sourceManifest.getString("video") in listOf("video.mp4", "video.webm")) { "SNAPSHOT_SOURCE_ALLOWLIST" }
                check(sourceManifest.getString("request_id") == id && sourceManifest.getString("url") == expected.url) { "SNAPSHOT_COMPLETION_CHANGED" }
                val candidate = completedCandidate(sourceDirectory, sourceManifest)
                check(candidate.video.isFile) { "SNAPSHOT_COMPLETION_UNREADABLE" }
                check(PortableRoomProjection.digest(candidate.localCandidate().toByteArray(Charsets.UTF_8)) == row.getString("candidateHash")) { "SNAPSHOT_COMPLETION_CHANGED" }
                for ((kind, source) in listOf("video" to candidate.video, "thumbnail" to File(sourceDirectory, "thumbnail"))) {
                    check(entries.length() < MAX_FILES) { "SNAPSHOT_FILE_COUNT_LIMIT" }
                    fence()
                    val name = "content-${entries.length()}"
                    val evidence = SnapshotFileCapture.copy(completedRoot, source, File(directory, name), minOf(MAX_FILE, MAX_TOTAL - total), ::fence)
                    if (evidence != null) {
                        check(evidence.bytes > 0) { "SNAPSHOT_EMPTY_CONTENT" }
                        total += evidence.bytes
                        sources += Triple(completedRoot, source, evidence)
                        onPhase("FILE_COPIED")
                        entries.put(JSONObject().put("name", name).put("reelId", id).put("kind", kind)
                            .put("bytes", evidence.bytes).put("sha256", evidence.sha256)
                            .put("mime", (if (kind == "video") candidate.videoMime else candidate.thumbnailMime) ?: JSONObject.NULL))
                        reel.getJSONObject("media").put(kind, "LOCAL:$name")
                    } else missing += source to source.canonicalPath
                }
                proofs += owner to SnapshotFileCapture.Evidence(ownerBytes.size.toLong(), PortableRoomProjection.digest(ownerBytes))
                proofs += manifest to SnapshotFileCapture.Evidence(manifestBytes.size.toLong(), PortableRoomProjection.digest(manifestBytes))
                check(ownerBytes.contentEquals(bounded(owner, 16384, completedRoot)) &&
                    manifestBytes.contentEquals(bounded(manifest, PortableRoomProjection.MAX_JSON, completedRoot))) { "SNAPSHOT_COMPLETION_CHANGED" }
            }
            // Media the device no longer holds (uploaded, then forgotten by MediaSync) is fetched back from the
            // account's own cloud copy, digest-verified, and written as ordinary LOCAL entries (design D7).
            val cloud = CloudMediaSnapshot.capture(reelById.values, media, directory, entries, total, MAX_FILE, MAX_TOTAL, MAX_FILES, exportLog, ::fence)
            total = cloud.totalBytes
            onMediaNotIncluded(cloud.reelsWithoutVideo)
            // Optimistic validation: all projected Room and completion evidence must still match.
            // Other changes to included owner rows abort too. Never hold Room across file copying.
            onPhase("VALIDATING")
            verifyMissing()
            sources.forEach { (root, file, evidence) -> SnapshotFileCapture.verify(root, file, evidence, ::fence) }
            proofs.forEach { (file, evidence) -> SnapshotFileCapture.verify(completedRoot, file, evidence, ::fence) }
            check(auth.projectSnapshot().fingerprint == projection.fingerprint) { "SNAPSHOT_ROOM_CHANGED" }
            fence()
            val data = portable.toString().toByteArray(Charsets.UTF_8)
            check(data.size <= PortableRoomProjection.MAX_JSON)
            write(directory, "data.json", data)
            val manifest = JSONObject().put("format", "reelio-private-room-snapshot").put("version", 1)
                .put("jobId", identity.jobId).put("snapshotId", identity.snapshotId).put("uid", identity.owner.uid)
                .put("generation", identity.owner.generation).put("processId", identity.owner.processId)
                .put("sessionId", identity.owner.sessionId).put("dataBytes", data.size)
                .put("dataSha256", PortableRoomProjection.digest(data)).put("entries", entries)
                .toString().toByteArray(Charsets.UTF_8)
            check(manifest.size <= 128 * 1024) { "SNAPSHOT_MANIFEST_LIMIT" }
            write(directory, "manifest.json", manifest)
            val tag = auth.snapshotTag(identity, manifest)
            val digest = PortableRoomProjection.digest(manifest)
            val checkpoint = JSONObject().put("snapshotId", identity.snapshotId).put("sha256", digest).put("tag", tag).toString()
            write(directory, "phase", "STAGED".toByteArray())
            // Reopen independently before the journal commit. A successful snapshot is NOT a verified ZIP.
            verify(context, auth, identity, checkpoint)
            verifyMissing()
            check(auth.projectSnapshot().fingerprint == projection.fingerprint) { "SNAPSHOT_ROOM_CHANGED" }
            sources.forEach { (root, file, evidence) -> SnapshotFileCapture.verify(root, file, evidence, ::fence) }
            proofs.forEach { (file, evidence) -> SnapshotFileCapture.verify(completedRoot, file, evidence, ::fence) }
            // Flush directory entries before committing their durable journal reference.
            var sync: File? = directory
            while (sync != null && sync != context.noBackupFilesDir.canonicalFile.parentFile) {
                val fd = android.system.Os.open(sync.path, android.system.OsConstants.O_RDONLY, 0)
                try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
                sync = sync.parentFile
            }
            journal.sealSnapshot(jobId, started.checkpoint.revision, checkpoint)
            PrivateRoomSnapshot(identity, directory, digest)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                // Only generated allowlisted direct children; never recursively follow a staging link.
                if (created && directory.canonicalPath == directory.absolutePath) directory.listFiles()?.forEach { file ->
                    if (file.name in setOf("phase", "phase.bak", "phase.new", "data.json", "manifest.json") || file.name.matches(Regex("content-[0-9]+"))) file.delete()
                }
                if (created && directory.isDirectory && directory.canonicalPath == directory.absolutePath) runCatching { write(directory, "phase", "ABORTED_PRIVATE".toByteArray()) }
                runCatching {
                    val current = journal.read(jobId)
                    if (current.checkpoint.state == ExportPublicationState.SNAPSHOTTING)
                        journal.transition(jobId, current.checkpoint.revision) { it.failed() }
                }
            }
            throw failure
        }
    }

    suspend fun inspect(context: Context, auth: OwnerArchiveAuthenticator, journal: ExportJobJournal, jobId: String): PrivateRoomSnapshot = withContext(Dispatchers.IO) {
        val record = journal.read(jobId)
        val checkpoint = journal.snapshotEvidence(jobId)
        verify(context, auth, record.checkpoint.identity, checkpoint)
        // Revalidate revision/state after the independent filesystem read.
        check(journal.read(jobId) == record) { "SNAPSHOT_JOB_CHANGED" }
        PrivateRoomSnapshot(record.checkpoint.identity, directory(context, record.checkpoint.identity), JSONObject(checkpoint).getString("sha256"))
    }

    private suspend fun verify(context: Context, auth: OwnerArchiveAuthenticator, identity: ExportJobIdentity, checkpoint: String) {
        val directory = directory(context, identity)
        val evidence = JSONObject(checkpoint)
        check(evidence.getString("snapshotId") == identity.snapshotId)
        val manifestBytes = bounded(File(directory, "manifest.json"), 128 * 1024, directory)
        check(PortableRoomProjection.digest(manifestBytes) == evidence.getString("sha256")) { "SNAPSHOT_MANIFEST_CORRUPT" }
        val tag = evidence.getString("tag")
        check(tag.matches(Regex("[0-9a-f]{64}")) && java.security.MessageDigest.isEqual(
            auth.snapshotTag(identity, manifestBytes).toByteArray(Charsets.US_ASCII), tag.toByteArray(Charsets.US_ASCII))) { "SNAPSHOT_AUTHENTICATION_FAILED" }
        val manifest = JSONObject(manifestBytes.toString(Charsets.UTF_8))
        check(manifest.getString("jobId") == identity.jobId && manifest.getString("snapshotId") == identity.snapshotId &&
            manifest.getString("uid") == identity.owner.uid && manifest.getString("generation") == identity.owner.generation &&
            manifest.getString("processId") == identity.owner.processId && manifest.getString("sessionId") == identity.owner.sessionId &&
            manifest.getString("format") == "reelio-private-room-snapshot" && manifest.getInt("version") == 1)
        val data = bounded(File(directory, "data.json"), PortableRoomProjection.MAX_JSON, directory)
        check(data.size == manifest.getInt("dataBytes") && PortableRoomProjection.digest(data) == manifest.getString("dataSha256")) { "SNAPSHOT_DATA_CORRUPT" }
        val entries = manifest.getJSONArray("entries")
        check(entries.length() <= MAX_FILES)
        var total = 0L
        val allowed = mutableSetOf("data.json", "manifest.json", "phase")
        val coroutine = currentCoroutineContext()
        for (i in 0 until entries.length()) {
            val e = entries.getJSONObject(i)
            val name = e.getString("name")
            check(name == "content-$i" && allowed.add(name))
            val file = File(directory, name)
            check(file.canonicalFile.parentFile == directory.canonicalFile && file.absolutePath == file.canonicalPath && file.isFile)
            val expectedSize = e.getLong("bytes")
            check(expectedSize in 1..MAX_FILE && total <= MAX_TOTAL - expectedSize)
            total += expectedSize
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var read = 0L
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    coroutine.ensureActive(); auth.authorize()
                    val count = input.read(buffer)
                    if (count < 0) break
                    read += count; check(read <= expectedSize)
                    digest.update(buffer, 0, count)
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            check(read == expectedSize && hash == e.getString("sha256")) { "SNAPSHOT_CONTENT_CORRUPT" }
        }
        check(directory.list()?.toSet() == allowed) { "SNAPSHOT_UNEXPECTED_ARTIFACT" }
        check(bounded(File(directory, "phase"), 32, directory).toString(Charsets.UTF_8) == "STAGED") { "SNAPSHOT_INCOMPLETE" }
        auth.authorize()
    }

    /** Parse only already-bounded bytes. Never call the legacy store's unbounded file loader. */
    private fun completedCandidate(directory: File, json: JSONObject): CompletedReel {
        fun language(value: JSONObject): LanguageResult {
            fun strings(key: String): List<String> = value.optJSONArray(key)?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty()
            return LanguageResult(value.getString("explanation"), value.getString("summary"), strings("key_points"), strings("tags"),
                if (value.isNull("title")) null else value.optString("title").takeIf { it.isNotBlank() })
        }
        val result = json.getJSONObject("result")
        return CompletedReel(json.getString("request_id"), json.getString("url"), json.getJSONObject("identity").toString(),
            json.getJSONObject("metadata").toString(), LocalTranscript.fromJson(result.getJSONObject("transcript")),
            BilingualResult(language(result.getJSONObject("ar")), language(result.getJSONObject("en")), result.getString("groq_model"), json.getJSONObject("metadata").optString("title")),
            java.time.Instant.parse(result.getString("started_at")), java.time.Instant.parse(result.getString("completed_at")),
            File(directory, json.getString("video")), json.getString("video_mime"), null,
            File(directory, "thumbnail").takeIf { it.exists() }, if (json.isNull("thumbnail_mime")) null else json.getString("thumbnail_mime"))
    }

    private fun directory(context: Context, identity: ExportJobIdentity): File {
        val account = PortableRoomProjection.digest("demo-reelio-stage5:${identity.owner.uid}".toByteArray(Charsets.UTF_8))
        val parent = File(context.noBackupFilesDir.canonicalFile, "stage7c-snapshots/$account")
        val directory = File(parent, identity.snapshotId)
        check(directory.canonicalPath == directory.absolutePath) { "SNAPSHOT_STORAGE_LINK" }
        return directory
    }

    private fun write(directory: File, name: String, bytes: ByteArray) {
        val atomic = AtomicFile(File(directory, name))
        val output = atomic.startWrite()
        try { output.write(bytes); output.fd.sync(); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
    }

    private fun bounded(file: File, limit: Int, root: File): ByteArray {
        check(file.isFile && file.canonicalPath == file.absolutePath && file.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "SNAPSHOT_SOURCE_UNAVAILABLE" }
        check(file.length() <= limit)
        return file.inputStream().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(output.size() <= limit - count) { "SNAPSHOT_CONTENT_LIMIT" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }
}

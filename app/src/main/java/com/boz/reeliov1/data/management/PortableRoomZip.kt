package com.boz.reeliov1.data.management

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Private preparation only. No destination handle, transferable publication capability or resume. */
internal object PortableRoomZip {
    suspend fun prepare(context: Context, auth: OwnerArchiveAuthenticator, journal: ExportJobJournal,
                        jobId: String, revision: Long, phase: suspend (String) -> Unit): ExportJobRecord = withContext(Dispatchers.IO) {
        val original = journal.read(jobId)
        check(original.checkpoint.revision == revision && original.checkpoint.state == ExportPublicationState.BUILDING)
        val snapshot = PrivateRoomSnapshotCapture.inspect(context, auth, journal, jobId)
        val identity = snapshot.identity
        val coroutine = currentCoroutineContext()
        fun fence() { coroutine.ensureActive(); runBlocking { auth.authorize() } }
        val parent = File(context.noBackupFilesDir.canonicalFile, "stage7c-archives")
        check(parent.isDirectory || parent.mkdir())
        check(parent.absolutePath == parent.canonicalPath)
        val directory = File(parent, identity.privateArchiveId)
        check(!directory.exists() && directory.mkdir()) { "ARCHIVE_STAGING_EXISTS" }
        try {
            val privateManifestBytes = read(File(snapshot.directory, "manifest.json"), 128 * 1024)
            check(PortableRoomProjection.digest(privateManifestBytes) == snapshot.manifestSha256)
            val privateManifest = JSONObject(privateManifestBytes.toString(Charsets.UTF_8))
            val data = read(File(snapshot.directory, "data.json"), PortableRoomProjection.MAX_JSON)
            check(data.size.toLong() == privateManifest.getLong("dataBytes") &&
                PortableRoomProjection.digest(data) == privateManifest.getString("dataSha256"))
            val sourceEntries = privateManifest.getJSONArray("entries")
            validateRelationships(JSONObject(data.toString(Charsets.UTF_8)), sourceEntries)
            val declared = JSONArray().put(JSONObject().put("name", "data.json").put("bytes", data.size)
                .put("sha256", PortableRoomProjection.digest(data)))
            val payload = mutableListOf(PortableZipBytes.Entry("data.json", File(snapshot.directory, "data.json"), data.size.toLong(), PortableRoomProjection.digest(data)))
            for (i in 0 until sourceEntries.length()) {
                val e = sourceEntries.getJSONObject(i)
                val name = e.getString("name")
                check(name == "content-$i")
                declared.put(e)
                payload += PortableZipBytes.Entry(name, File(snapshot.directory, name), e.getLong("bytes"), e.getString("sha256"))
            }
            val manifest = JSONObject().put("format", identity.kind).put("version", 1).put("projectionSchema", 1)
                .put("roomSchema", 4).put("ownerUid", identity.owner.uid).put("jobId", identity.jobId)
                .put("snapshotId", identity.snapshotId).put("archiveId", identity.privateArchiveId)
                .put("snapshotManifestSha256", snapshot.manifestSha256).put("entries", declared)
                .toString().toByteArray(Charsets.UTF_8)
            check(manifest.size <= 128 * 1024)
            val manifestFile = File(directory, "manifest.json")
            check(manifestFile.createNewFile())
            manifestFile.outputStream().use { it.write(manifest); it.fd.sync() }
            val expected = listOf(PortableZipBytes.Entry("manifest.json", manifestFile, manifest.size.toLong(), PortableRoomProjection.digest(manifest))) + payload
            val archive = File(directory, "archive.zip")
            phase("BUILDING_ZIP")
            val digest = PortableZipBytes.build(archive, expected) {
                fence(); runBlocking { phase("BUILDING_CHUNK") }; fence()
            }
            phase("ZIP_CLOSED")
            // Reauthenticate snapshot, contents and unchanged job revision before verification starts.
            check(PrivateRoomSnapshotCapture.inspect(context, auth, journal, jobId) == snapshot)
            val verifying = journal.transition(jobId, revision) { it.advancePrivate(ExportPublicationState.VERIFYING, auth.evidence) }
            phase("VERIFYING_ZIP")
            PortableZipBytes.verify(archive, expected, digest) {
                fence(); runBlocking { phase("VERIFYING_CHUNK") }; fence()
            }
            val commitment = ExportArchiveCommitment(digest.length, digest.sha256, auth.bindingId)
            val tag = auth.authenticate(identity, commitment)
            check(auth.verifyOwnerCommitment(identity, commitment, tag)) { "ARCHIVE_AUTHENTICATION_FAILED" }
            phase("VERIFIED_BYTES")
            // Observers cannot change the verified source behind the final commit.
            PortableZipBytes.verify(archive, expected, digest, ::fence)
            fence()
            for (dir in listOf(directory, parent, context.noBackupFilesDir.canonicalFile)) {
                val fd = android.system.Os.open(dir.path, android.system.OsConstants.O_RDONLY, 0)
                try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
            }
            journal.sealArchive(jobId, verifying.checkpoint.revision, commitment, tag, manifest.size.toLong(), PortableRoomProjection.digest(manifest))
        } catch (failure: Throwable) {
            // Preserve all artifacts on cancellation/crash/error; no broad recursive cleanup.
            withContext(NonCancellable) {
                runCatching {
                    val current = journal.read(jobId)
                    if (current.checkpoint.state in setOf(ExportPublicationState.BUILDING, ExportPublicationState.VERIFYING))
                        journal.transition(jobId, current.checkpoint.revision) { it.failed() }
                }
            }
            throw failure
        }
    }

    private fun read(file: File, max: Int): ByteArray {
        check(file.isFile && file.length() <= max && file.absolutePath == file.canonicalPath)
        return file.inputStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer); if (n < 0) break
                check(out.size() <= max - n); out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
    }

    /** All input here is already bounded and authenticated private snapshot JSON, not ZIP JSON.
     * Exact expected manifest/data hashes make independent verification reject any JSON mutation,
     * including duplicate keys, unsupported schema, malformed UTF-8 and unknown fields, before parse.
     */
    private fun validateRelationships(data: JSONObject, content: JSONArray) {
        check(data.getInt("schema") == 1 && data.getInt("roomSchema") == 4)
        fun rows(key: String): List<JSONObject> = data.getJSONArray(key).let { a ->
            check(a.length() <= 2000); (0 until a.length()).map(a::getJSONObject)
        }
        fun ids(rows: List<JSONObject>, key: String): Set<String> = rows.map { it.getString(key) }.also { check(it.distinct().size == it.size) }.toSet()
        val reels = rows("reels"); val metadata = rows("metadata")
        val reelIds = ids(reels, "id") + metadata.filter { it.getString("kind") == "reels" }.map { it.getString("id") }
        val categoryIds = ids(rows("categories"), "id") + metadata.filter { it.getString("kind") == "categories" }.map { it.getString("id") }
        for (key in listOf("notes", "localNotes", "memberships", "aliases")) for (row in rows(key)) {
            check(row.getString("reelId") in reelIds)
            if (row.has("categoryId") && !row.isNull("categoryId")) check(row.getString("categoryId") in categoryIds)
        }
        val declarations = mutableMapOf<String, Pair<String, String>>()
        for (i in 0 until content.length()) {
            val row = content.getJSONObject(i)
            check(row.getString("name") == "content-$i" && row.getString("kind") in setOf("video", "thumbnail"))
            check(declarations.put(row.getString("name"), row.getString("reelId") to row.getString("kind")) == null)
        }
        val used = mutableSetOf<String>()
        for (reel in reels) for (kind in listOf("video", "thumbnail")) {
            val availability = reel.getJSONObject("media").getString(kind)
            if (availability == "MISSING_LOCAL") continue
            check(availability.startsWith("LOCAL:"))
            val name = availability.removePrefix("LOCAL:")
            check(declarations[name] == (reel.getString("id") to kind) && used.add(name))
        }
        check(used == declarations.keys)
    }
}

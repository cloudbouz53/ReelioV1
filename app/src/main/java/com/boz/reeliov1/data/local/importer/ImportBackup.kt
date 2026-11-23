package com.boz.reeliov1.data.local.importer

import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.local.sha256Hex
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Pre-import backup of the legacy content about to be imported, stored OUTSIDE the legacy snapshot location:
 * `<root>/<fingerprint16>/{legacy-source.json, manifest.json}`. `manifest.json` is written last (its presence = complete)
 * and carries the SHA-256 of the data file. [create] re-reads and re-parses the written file and compares counts and the
 * canonical fingerprint before returning, so "backup exists" always means "backup verified".
 * Backups are never deleted by the importer. Restore = [read] (returns the verified snapshot; feeding it to the importer
 * is a deliberate, separate action).
 */
class ImportBackup(private val root: File, private val io: CoroutineDispatcher = Dispatchers.IO) {

    sealed interface Result { data class Ok(val dir: File) : Result; data class Failed(val code: String) : Result }

    suspend fun create(source: String, snapshot: LocalLibrarySnapshot, roomLiveReelsBefore: Int, nowMs: Long): Result = withContext(io) {
        try {
            val fp = CanonicalSnapshot.fingerprint(snapshot)
            val dir = File(root, fp.take(16))
            if (verify(dir, fp, snapshot)) return@withContext Result.Ok(dir) // idempotent reuse of an already verified backup
            if (!dir.isDirectory && !dir.mkdirs()) return@withContext Result.Failed("BACKUP_DIR")
            File(dir, MANIFEST).delete()
            val bytes = CanonicalSnapshot.toJson(snapshot).toByteArray(Charsets.UTF_8)
            writeAtomic(File(dir, DATA), bytes)
            val manifest = JSONObject().put("format", "reelio-preimport-backup").put("version", 1).put("source", source)
                .put("fingerprint", fp).put("sha256", sha256Hex(bytes.toString(Charsets.UTF_8))).put("bytes", bytes.size)
                .put("categories", snapshot.categories.size).put("reels", snapshot.reels.size)
                .put("notes", snapshot.reels.sumOf { it.notes.size }).put("memberships", snapshot.memberships.size)
                .put("room_live_reels_before", roomLiveReelsBefore).put("created_at_ms", nowMs)
            writeAtomic(File(dir, MANIFEST), manifest.toString().toByteArray(Charsets.UTF_8))
            if (verify(dir, fp, snapshot)) Result.Ok(dir) else Result.Failed("BACKUP_VERIFY")
        } catch (e: java.io.IOException) { Result.Failed("BACKUP_IO") } catch (e: Exception) { Result.Failed("BACKUP_${e.javaClass.simpleName}") }
    }

    /** Reads and fully verifies a backup directory; null if missing, incomplete, tampered or unparsable. */
    suspend fun read(dir: File): LocalLibrarySnapshot? = withContext(io) { readVerified(dir)?.first }

    private fun readVerified(dir: File): Pair<LocalLibrarySnapshot, JSONObject>? = try {
        val m = File(dir, MANIFEST); val d = File(dir, DATA)
        if (!m.isFile || !d.isFile) null else {
            val manifest = JSONObject(m.readText(Charsets.UTF_8)); val bytes = d.readBytes()
            if (manifest.getString("sha256") != sha256Hex(bytes.toString(Charsets.UTF_8))) null else {
                val parsed = LegacyParser.parseData(JSONObject(bytes.toString(Charsets.UTF_8)))
                if (parsed.issues.isNotEmpty()) null else parsed.snapshot to manifest
            }
        }
    } catch (_: Exception) { null }

    private fun verify(dir: File, fingerprint: String, expected: LocalLibrarySnapshot): Boolean {
        val (restored, manifest) = readVerified(dir) ?: return false
        return manifest.getString("fingerprint") == fingerprint && CanonicalSnapshot.fingerprint(restored) == fingerprint &&
            restored.categories.size == expected.categories.size && restored.reels.size == expected.reels.size &&
            restored.memberships == expected.memberships
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.path + ".tmp")
        try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            if (!tmp.renameTo(target)) throw java.io.IOException("RENAME")
        } finally { tmp.delete() }
    }

    private companion object { const val DATA = "legacy-source.json"; const val MANIFEST = "manifest.json" }
}

package com.boz.reeliov1.data.management

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/** Internal filesystem phase only. Not a snapshot, owner authority, checkpoint or publisher.
 * Caller must supply an already owner-authorized private root and a fresh private staging file.
 * No URL resolution or remote fallback. Missing files are explicit; mutation fails closed.
 */
internal object SnapshotFileCapture {
    data class Evidence(val bytes: Long, val sha256: String)

    fun copy(sourceRoot: File, source: File, destination: File, maxBytes: Long,
             authorize: () -> Unit): Evidence? {
        require(maxBytes > 0)
        authorize()
        val root = sourceRoot.canonicalFile
        val canonical = source.canonicalFile
        check(canonical.path.startsWith(root.path + File.separator)) { "SNAPSHOT_SOURCE_SCOPE" }
        // Canonicalize the root independently: Android/macOS may alias an ancestor of it.
        val prefix = sourceRoot.absolutePath + File.separator
        check(source.absolutePath.startsWith(prefix)) { "SNAPSHOT_SOURCE_SCOPE" }
        val relative = source.absolutePath.removePrefix(prefix)
        check(relative.split(File.separatorChar).none { it == ".." || it == "." } &&
            File(root, relative).absolutePath == canonical.path) { "SNAPSHOT_SOURCE_LINK" }
        check(!destination.exists()) { "SNAPSHOT_DESTINATION_EXISTS" }
        if (!source.exists()) return null
        check(source.isFile) { "SNAPSHOT_SOURCE_TYPE" }
        val size = source.length()
        val modified = source.lastModified()
        check(size <= maxBytes) { "SNAPSHOT_CONTENT_LIMIT" }
        check(destination.createNewFile()) { "SNAPSHOT_DESTINATION_EXISTS" }
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            FileInputStream(source).use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        authorize()
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(total <= maxBytes - count) { "SNAPSHOT_CONTENT_LIMIT" }
                        total += count
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            val hash = digest.digest()
            authorize()
            check(source.canonicalFile == canonical && source.isFile && source.length() == size &&
                source.lastModified() == modified && total == size) { "SNAPSHOT_SOURCE_CHANGED" }
            // Second bounded read detects same-length edits even when timestamps are restored.
            check(MessageDigest.isEqual(hash, hash(source, maxBytes, authorize))) { "SNAPSHOT_SOURCE_CHANGED" }
            check(MessageDigest.isEqual(hash, hash(destination, maxBytes, authorize))) { "SNAPSHOT_COPY_CHANGED" }
            authorize()
            return Evidence(total, hash.joinToString("") { "%02x".format(it.toInt() and 255) })
        } catch (failure: Throwable) {
            // Only the newly-created staging file is eligible for cleanup; never touch the source.
            if (!destination.delete() && destination.exists()) failure.addSuppressed(IllegalStateException("SNAPSHOT_CLEANUP_FAILED"))
            throw failure
        }
    }

    internal fun verify(sourceRoot: File, source: File, evidence: Evidence, authorize: () -> Unit) {
        authorize()
        val root = sourceRoot.canonicalFile
        check(source.isFile && source.canonicalPath.startsWith(root.path + File.separator)) { "SNAPSHOT_SOURCE_CHANGED" }
        val prefix = sourceRoot.absolutePath + File.separator
        check(source.absolutePath.startsWith(prefix)) { "SNAPSHOT_SOURCE_SCOPE" }
        val relative = source.absolutePath.removePrefix(prefix)
        check(File(root, relative).absolutePath == source.canonicalPath) { "SNAPSHOT_SOURCE_LINK" }
        check(source.length() == evidence.bytes) { "SNAPSHOT_SOURCE_CHANGED" }
        val actual = hash(source, evidence.bytes, authorize).joinToString("") { "%02x".format(it.toInt() and 255) }
        check(actual == evidence.sha256) { "SNAPSHOT_SOURCE_CHANGED" }
        authorize()
    }

    private fun hash(file: File, limit: Long, authorize: () -> Unit): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                authorize()
                val count = input.read(buffer)
                if (count < 0) break
                check(total <= limit - count) { "SNAPSHOT_CONTENT_LIMIT" }
                total += count
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }
}

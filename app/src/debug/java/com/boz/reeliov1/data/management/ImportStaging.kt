package com.boz.reeliov1.data.management

import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Private job-local staging. The owner hash partitions paths; it is not identity proof. */
internal class ImportStaging private constructor(val directory: File) {
    /** Remove only generated direct regular files. Unknown objects and symlinks are retained. */
    fun cleanup(): Boolean = try {
        cleanupChecked()
    } catch (_: java.io.IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun cleanupChecked(): Boolean {
        val owner = directory.parentFile ?: return false
        val root = owner.parentFile ?: return false
        if (listOf(root, owner, directory).any { !it.isDirectory || it.absoluteFile != it.canonicalFile }) return false
        val children = directory.listFiles() ?: return false
        for (file in children) {
            val known = file.name in setOf(".source.zip", "manifest.json", "data.json") ||
                file.name.matches(Regex("content-[0-9]{1,3}"))
            if (known && file.absoluteFile == file.canonicalFile && file.isFile) file.delete()
        }
        return directory.delete()
    }

    companion object {
        fun create(privateRoot: File, ownerUid: String, stagingDirId: String): ImportStaging {
            require(ownerUid.isNotEmpty())
            require(runCatching { UUID.fromString(stagingDirId).toString() == stagingDirId }.getOrDefault(false))
            val base = privateRoot.canonicalFile
            check(base.isDirectory) { "STAGING_ROOT_MISSING" }
            val ownerHash = MessageDigest.getInstance("SHA-256").digest(ownerUid.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            fun ensureDirectory(dir: File) {
                check((dir.isDirectory || dir.mkdir()) && dir.absoluteFile == dir.canonicalFile) { "STAGING_PARENT_INVALID" }
            }
            val root = File(base, "stage7f-import-staging-v2")
            ensureDirectory(root)
            val owner = File(root, ownerHash)
            ensureDirectory(owner)
            val directory = File(owner, stagingDirId)
            check(directory.mkdir()) { "STAGING_DIR_CREATION_FAILED" }
            return ImportStaging(directory)
        }
    }
}

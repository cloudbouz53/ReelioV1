package com.boz.reeliov1.data.local

import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

// Android bionic's Linux UAPI asm-generic/fcntl.h defines O_CLOEXEC as 02000000
// (0x80000), including API 24, before OsConstants exposed it in API 27.
// Passing it to open is atomic; setting FD_CLOEXEC afterwards would race with exec.
internal const val ANDROID_O_CLOEXEC = 0x80000

/** Serializes cooperative access to the experimental media root within this process only.
 * This is not a cross-process lock or protection against arbitrary same-UID file operations.
 */
internal object ExperimentalMediaLifecycle {
    val lock = Any()
}

/** Experimental primitive, not a resolver or an authorization boundary. Caller must fence its session. */
internal class ExclusiveMediaInstaller(
    private val context: Context,
    private val allocate: () -> String = { UUID.randomUUID().toString() }
) {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    fun install(owner: String, source: InputStream, expectedLength: Long, expectedHash: String): String =
        synchronized(ExperimentalMediaLifecycle.lock) {
        require(owner.isNotBlank() && expectedLength >= 0 && expectedHash.matches(Regex("[0-9a-f]{64}")))
        val base = context.noBackupFilesDir.canonicalFile
        val baseStat = Os.lstat(base.path)
        check(OsConstants.S_ISDIR(baseStat.st_mode) && baseStat.st_uid == Process.myUid() && baseStat.st_mode and 2 == 0 && (baseStat.st_mode and 16 == 0 || baseStat.st_gid == Process.myUid())) { "UNSAFE_PRIVATE_ROOT" }
        val root = File(base, "experimental-media")
        val ownerKey = MediaStorageKey.ownerHash(owner)
        val directory = File(root, ownerKey)
        ensureDirectory(root, base)
        ensureDirectory(directory, root)
        val key = allocate()
        val storageKey = MediaStorageKey.fromAllocation(owner, key)
        val target = File(directory, key)
        val fd = Os.open(target.path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW or ANDROID_O_CLOEXEC, 384)
        val identity = try {
            Os.fstat(fd)
        } catch (failure: Throwable) {
            // Without an inode identity, cleanup cannot safely remove the path.
            try { Os.close(fd) } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
            throw failure
        }
        var success = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(8192)
            var length = 0L
            while (true) {
                val n = source.read(buf)
                if (n == -1) break
                check(n > 0) { "INVALID_STREAM" }
                check(n.toLong() <= expectedLength - length) { "MEDIA_LENGTH_MISMATCH" }
                var written = 0
                while (written < n) {
                    val count = Os.write(fd, buf, written, n - written)
                    check(count > 0) { "MEDIA_WRITE_FAILED" }
                    written += count
                }
                digest.update(buf, 0, n)
                length += n
            }
            check(length == expectedLength && hex(digest.digest()) == expectedHash) { "MEDIA_VERIFICATION_FAILED" }
            Os.fsync(fd)
            syncDirectory(directory)
            Os.close(fd)
            success = true
            return storageKey.value
        } finally {
            if (!success) {
                try { Os.close(fd) } catch (_: ErrnoException) { }
                // Only remove the inode created here. This check is not atomic against same-UID mutation.
                try {
                    val now = Os.lstat(target.path)
                    if (identity.st_dev == now.st_dev && identity.st_ino == now.st_ino) Os.remove(target.path)
                } catch (_: ErrnoException) { }
            }
        }
    }

    /**
     * Re-read an allocation from disk. This is a point-in-time integrity check, not a
     * publication capability: callers must still fence the owner and coordinate all
     * file mutations with the database transition.
     */
    fun verify(owner: String, key: String, expectedLength: Long, expectedHash: String) =
        synchronized(ExperimentalMediaLifecycle.lock) {
        require(expectedLength >= 0 && expectedHash.matches(Regex("[0-9a-f]{64}")))
        val parsed = MediaStorageKey.parse(owner, key)
        val base = context.noBackupFilesDir.canonicalFile
        val baseStat = Os.lstat(base.path)
        check(OsConstants.S_ISDIR(baseStat.st_mode) && baseStat.st_uid == Process.myUid() && baseStat.st_mode and 2 == 0 && (baseStat.st_mode and 16 == 0 || baseStat.st_gid == Process.myUid())) { "UNSAFE_PRIVATE_ROOT" }
        val root = File(base, "experimental-media")
        val directory = File(root, MediaStorageKey.ownerHash(owner))
        for ((child, parent) in listOf(root to base, directory to root)) {
            val stat = Os.lstat(child.path)
            check(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_mode and 63 == 0) { "UNSAFE_MEDIA_DIRECTORY" }
            check(child.canonicalFile.parentFile == parent.canonicalFile && child.canonicalFile == child.absoluteFile) { "UNSAFE_MEDIA_PATH" }
        }
        val target = File(directory, parsed.value.substringAfter('/'))
        val fd = Os.open(target.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or ANDROID_O_CLOEXEC, 0)
        try {
            val before = Os.fstat(fd)
            check(OsConstants.S_ISREG(before.st_mode) && before.st_uid == Process.myUid() && before.st_mode and 63 == 0 && before.st_nlink == 1L && before.st_size == expectedLength) { "INVALID_MEDIA_FILE" }
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            var length = 0L
            while (true) {
                val count = Os.read(fd, buffer, 0, buffer.size)
                if (count == 0) break
                check(count.toLong() <= expectedLength - length) { "MEDIA_LENGTH_MISMATCH" }
                digest.update(buffer, 0, count)
                length += count
            }
            val after = Os.fstat(fd)
            val path = Os.lstat(target.path)
            check(length == expectedLength && hex(digest.digest()) == expectedHash &&
                before.st_dev == after.st_dev && before.st_ino == after.st_ino &&
                before.st_size == after.st_size && before.st_mtime == after.st_mtime &&
                before.st_ctime == after.st_ctime && after.st_dev == path.st_dev && after.st_ino == path.st_ino) { "MEDIA_VERIFICATION_FAILED" }
        } finally { Os.close(fd) }
    }

    private fun ensureDirectory(child: File, parent: File) {
        try { Os.mkdir(child.path, 448) } catch (e: ErrnoException) { if (e.errno != OsConstants.EEXIST) throw e }
        val stat = Os.lstat(child.path)
        check(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_mode and 63 == 0) { "UNSAFE_MEDIA_DIRECTORY" }
        check(child.canonicalFile.parentFile == parent.canonicalFile && child.canonicalFile == child.absoluteFile) { "UNSAFE_MEDIA_PATH" }
        syncDirectory(parent)
    }

    private fun syncDirectory(directory: File) {
        val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or ANDROID_O_CLOEXEC, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }
}

package com.boz.reeliov1.data.local

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class ExclusiveMediaInstallerTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun ownerDir(owner: String) = File(context.noBackupFilesDir.canonicalFile, "experimental-media/${hash(owner.toByteArray())}")
    private val bytes = "synthetic bytes".toByteArray()
    private fun attempt(owner: String, key: String, source: InputStream = ByteArrayInputStream(bytes), length: Long = bytes.size.toLong(), sha: String = hash(bytes)) =
        ExclusiveMediaInstaller(context) { key }.install(owner, source, length, sha)

    @Test fun installsAndProtectsExistingDestination() {
        val owner = UUID.randomUUID().toString(); val key = UUID.randomUUID().toString()
        try {
            val relative = attempt(owner, key)
            val entry = MediaLedgerEntry("media", owner, "reel", "video", relative, hash(bytes), bytes.size.toLong(), "PENDING", 1, 1)
            MediaLedgerValidation.requirePending(owner, entry)
            assertEquals(relative, MediaStorageKey.parse(owner, relative).value)
            assertTrue(runCatching { MediaStorageKey.parse("other-owner", relative) }.isFailure)
            val file = File(context.noBackupFilesDir.canonicalFile, "experimental-media/$relative")
            assertEquals(ownerDir(owner).canonicalFile, file.canonicalFile.parentFile)
            assertEquals(hash(bytes), hash(file.readBytes()))
            assertTrue(runCatching { attempt(owner, key) }.isFailure)
            assertArrayEquals(bytes, file.readBytes())
        } finally { ownerDir(owner).deleteRecursively() }
    }

    @Test fun invalidHashLengthAndInterruptedStreamCleanUp() {
        val owner = UUID.randomUUID().toString()
        try {
            assertTrue(runCatching { attempt(owner, UUID.randomUUID().toString(), sha = "0".repeat(64)) }.isFailure)
            assertTrue(runCatching { attempt(owner, UUID.randomUUID().toString(), length = 1) }.isFailure)
            val broken = object : InputStream() {
                var first = true
                override fun read(): Int = throw IOException("injected")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!first) throw IOException("injected")
                    first = false; b[off] = 7; return 1
                }
            }
            assertTrue(runCatching { attempt(owner, UUID.randomUUID().toString(), source = broken) }.isFailure)
            assertEquals(0, ownerDir(owner).listFiles()!!.size)
        } finally { ownerDir(owner).deleteRecursively() }
    }

    @Test fun concurrentExclusiveWritersHaveOneWinner() {
        val owner = UUID.randomUUID().toString(); val key = UUID.randomUUID().toString()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val jobs = (1..8).map { pool.submit<Boolean> { runCatching { attempt(owner, key) }.isSuccess } }
            assertEquals(1, jobs.count { it.get() })
            assertArrayEquals(bytes, File(ownerDir(owner), key).readBytes())
        } finally { pool.shutdownNow(); ownerDir(owner).deleteRecursively() }
    }

    @Test fun verificationWaitsForCooperativeInstallerToCloseWriter() {
        val owner = UUID.randomUUID().toString(); val key = UUID.randomUUID().toString()
        val started = CountDownLatch(1); val release = CountDownLatch(1); val verifying = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val source = object : InputStream() {
            private val delegate = ByteArrayInputStream(bytes)
            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return delegate.read(b, off, len)
            }
        }
        try {
            val install = pool.submit<String> { attempt(owner, key, source) }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            val relative = MediaStorageKey.fromAllocation(owner, key).value
            val verify = pool.submit {
                verifying.countDown()
                ExclusiveMediaInstaller(context).verify(owner, relative, bytes.size.toLong(), hash(bytes))
            }
            assertTrue(verifying.await(10, TimeUnit.SECONDS))
            try { verify.get(200, TimeUnit.MILLISECONDS); fail("verification passed with an open writer") }
            catch (_: TimeoutException) { }
            release.countDown()
            assertEquals(relative, install.get(10, TimeUnit.SECONDS))
            verify.get(10, TimeUnit.SECONDS)
        } finally { release.countDown(); pool.shutdownNow(); ownerDir(owner).deleteRecursively() }
    }

    @Test fun rejectsSymlinkDestinationAndParent() {
        val owner = UUID.randomUUID().toString(); val key = UUID.randomUUID().toString()
        val outside = File(context.noBackupFilesDir.canonicalFile, "outside-${UUID.randomUUID()}")
        check(outside.mkdir())
        try {
            attempt(owner, UUID.randomUUID().toString())
            val target = File(outside, "sentinel"); target.writeText("safe")
            Os.symlink(target.path, File(ownerDir(owner), key).path)
            assertTrue(runCatching { attempt(owner, key) }.isFailure)
            assertEquals("safe", target.readText())
            ownerDir(owner).deleteRecursively()
            Os.symlink(outside.path, ownerDir(owner).path)
            assertTrue(runCatching { attempt(owner, UUID.randomUUID().toString()) }.isFailure)
            assertEquals("safe", target.readText())
        } finally { runCatching { Os.remove(ownerDir(owner).path) }; outside.deleteRecursively() }
    }
    @Test fun verifiesPersistedMediaAndRejectsInvalidFiles() {
        val owner = UUID.randomUUID().toString()
        val key = UUID.randomUUID().toString()
        val installer = ExclusiveMediaInstaller(context) { key }
        try {
            val relative = installer.install(owner, ByteArrayInputStream(bytes), bytes.size.toLong(), hash(bytes))
            installer.verify(owner, relative, bytes.size.toLong(), hash(bytes))
            assertTrue(runCatching { installer.verify("other", relative, bytes.size.toLong(), hash(bytes)) }.isFailure)
            assertTrue(runCatching { installer.verify(owner, "../$key", bytes.size.toLong(), hash(bytes)) }.isFailure)
            assertTrue(runCatching { installer.verify(owner, relative, bytes.size.toLong() + 1, hash(bytes)) }.isFailure)
            assertTrue(runCatching { installer.verify(owner, relative, bytes.size.toLong(), "0".repeat(64)) }.isFailure)
            val file = File(ownerDir(owner), key)
            file.writeBytes(ByteArray(bytes.size) { 1 })
            assertTrue(runCatching { installer.verify(owner, relative, bytes.size.toLong(), hash(bytes)) }.isFailure)
            check(file.delete())
            assertTrue(runCatching { installer.verify(owner, relative, bytes.size.toLong(), hash(bytes)) }.isFailure)
            val outside = File(context.cacheDir, "verify-${UUID.randomUUID()}")
            try {
                outside.writeBytes(bytes)
                Os.symlink(outside.path, file.path)
                assertTrue(runCatching { installer.verify(owner, relative, bytes.size.toLong(), hash(bytes)) }.isFailure)
            } finally { outside.delete() }
        } finally { ownerDir(owner).deleteRecursively() }
    }

    @Test fun closeOnExecPlatformProbe() {
        val file = File(context.cacheDir, "cloexec-${UUID.randomUUID()}")
        try {
            val fd = Os.open(file.path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW or ANDROID_O_CLOEXEC, 384)
            try { assertNotEquals(0, Os.fcntlInt(fd, OsConstants.F_GETFD, 0) and OsConstants.FD_CLOEXEC) }
            finally { Os.close(fd) }
            val directoryFd = Os.open(context.cacheDir.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or ANDROID_O_CLOEXEC, 0)
            try { assertNotEquals(0, Os.fcntlInt(directoryFd, OsConstants.F_GETFD, 0) and OsConstants.FD_CLOEXEC) }
            finally { Os.close(directoryFd) }
        } finally { file.delete() }
    }

    @Test fun exclusiveNoFollowPlatformProbe() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "probe-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val file = File(root, "item")
            val flags = OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW
            Os.close(Os.open(file.path, flags, 384))
            try { Os.close(Os.open(file.path, flags, 384)); fail("exclusive creation replaced a file") }
            catch (e: ErrnoException) { assertEquals(OsConstants.EEXIST, e.errno) }
            val link = File(root, "link")
            Os.symlink(file.path, link.path)
            try { Os.close(Os.open(link.path, flags, 384)); fail("followed symlink") }
            catch (e: ErrnoException) { assertEquals(OsConstants.EEXIST, e.errno) }
        } finally { root.deleteRecursively() }
    }
}

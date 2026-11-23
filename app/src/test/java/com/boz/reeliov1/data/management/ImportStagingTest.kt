package com.boz.reeliov1.data.management

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ImportStagingTest {
    private lateinit var root: File
    @Before fun setup() { root = kotlin.io.path.createTempDirectory().toFile() }
    @After fun cleanup() { root.deleteRecursively() }

    @Test fun ownerAndJobAreScopedAndCleanupLeavesUnknownEvidence() {
        val first = ImportStaging.create(root, "owner-a", UUID.randomUUID().toString())
        val second = ImportStaging.create(root, "owner-b", UUID.randomUUID().toString())
        assertNotEquals(first.directory.parentFile, second.directory.parentFile)
        File(first.directory, ".source.zip").writeText("archive")
        File(first.directory, "content-0").writeText("media")
        val unknown = File(first.directory, "unknown").apply { writeText("keep") }
        val other = File(second.directory, "data.json").apply { writeText("keep") }

        assertFalse(first.cleanup())
        assertTrue(unknown.exists())
        assertTrue(other.exists())
        assertFalse(File(first.directory, "content-0").exists())
    }

    @Test fun cleanupDoesNotFollowLinksOrRecurse() {
        val job = ImportStaging.create(root, "owner", UUID.randomUUID().toString())
        val outside = File(root, "outside").apply { writeText("keep") }
        Files.createSymbolicLink(File(job.directory, "data.json").toPath(), outside.toPath())
        val nested = File(job.directory, "content-0").apply { mkdir() }
        File(nested, "data.json").writeText("keep")

        assertFalse(job.cleanup())
        assertEquals("keep", outside.readText())
        assertTrue(File(nested, "data.json").exists())
    }

    @Test fun refusesSymlinkedOwnerDirectory() {
        val stagingRoot = File(root, "stage7f-import-staging-v2").apply { mkdir() }
        val outside = File(root, "outside-dir").apply { mkdir() }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest("owner".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        Files.createSymbolicLink(File(stagingRoot, hash).toPath(), outside.toPath())
        assertThrows(IllegalStateException::class.java) {
            ImportStaging.create(root, "owner", UUID.randomUUID().toString())
        }
        assertTrue(outside.listFiles()!!.isEmpty())
    }

    @Test fun cannotReuseJobOrAcceptPathComponents() {
        val id = UUID.randomUUID().toString()
        ImportStaging.create(root, "owner", id)
        assertThrows(IllegalStateException::class.java) { ImportStaging.create(root, "owner", id) }
        assertThrows(IllegalArgumentException::class.java) { ImportStaging.create(root, "owner", "../escape") }
    }
}

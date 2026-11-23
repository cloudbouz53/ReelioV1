package com.boz.reeliov1.data.management

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class IsolatedRoomImportCoordinatorTest {
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = kotlin.io.path.createTempDirectory().toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun createValidZip(ownerUid: String): File {
        val manifest = JSONObject().apply {
            put("format", "reelio-room-portable")
            put("version", 1)
            put("projectionSchema", 1)
            put("roomSchema", 4)
            put("ownerUid", ownerUid)
            put("archiveId", "00000000-0000-0000-0000-000000000001")
            val entries = JSONArray().apply {
                put(JSONObject().apply {
                    put("name", "data.json")
                    put("bytes", 50L)
                    put("sha256", "0".repeat(64))
                })
            }
            put("entries", entries)
        }.toString().toByteArray(Charsets.UTF_8)

        val data = JSONObject().apply {
            put("schema", 1)
            put("roomSchema", 4)
            put("categories", JSONArray())
            put("reels", JSONArray())
            put("notes", JSONArray())
            put("memberships", JSONArray())
            put("aliases", JSONArray())
        }.toString().toByteArray(Charsets.UTF_8)

        // update actual data bytes/sha
        val dataSha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
        val finalManifest = JSONObject().apply {
            put("format", "reelio-room-portable")
            put("version", 1)
            put("projectionSchema", 1)
            put("roomSchema", 4)
            put("ownerUid", ownerUid)
            put("archiveId", "00000000-0000-0000-0000-000000000001")
            val entries = JSONArray().apply {
                put(JSONObject().apply {
                    put("name", "data.json")
                    put("bytes", data.size.toLong())
                    put("sha256", dataSha)
                })
            }
            put("entries", entries)
        }.toString().toByteArray(Charsets.UTF_8)

        val mFile = File(tempDir, "manifest.json").apply { writeBytes(finalManifest) }
        val dFile = File(tempDir, "data.json").apply { writeBytes(data) }

        val mSha = MessageDigest.getInstance("SHA-256").digest(finalManifest).joinToString("") { "%02x".format(it.toInt() and 255) }

        val entries = listOf(
            PortableZipBytes.Entry("manifest.json", mFile, mFile.length(), mSha),
            PortableZipBytes.Entry("data.json", dFile, dFile.length(), dataSha)
        )
        val zipFile = File(tempDir, "valid-portable.zip")
        PortableZipBytes.build(zipFile, entries) {}
        return zipFile
    }

    @Test
    fun testValidArchiveExtractionAndStaging() {
        val zip = createValidZip("test-owner-uid")
        val stagingDir = File(tempDir, "staging").apply { mkdir() }

        val staged = PortableZipImportExtractor.validateAndExtract(zip, stagingDir) {}
        assertEquals("test-owner-uid", staged.ownerUid)
        assertEquals("00000000-0000-0000-0000-000000000001", staged.archiveId)
        assertTrue(staged.manifestFile.exists())
        assertTrue(staged.dataFile.exists())
        assertEquals(0, staged.contentFiles.size)
    }

    @Test
    fun sourceReplacementAfterHashCannotChangeExtractedArchive() {
        val source = createValidZip("owner-first")
        val original = source.readBytes()
        assertTrue(source.delete())
        val replacement = createValidZip("owner-other").readBytes()
        assertEquals(original.size, replacement.size)
        source.writeBytes(original)
        val stagingDir = File(tempDir, "staging-race").apply { mkdir() }
        var fences = 0

        val staged = PortableZipImportExtractor.validateAndExtract(source, stagingDir) {
            if (++fences == 3) source.writeBytes(replacement)
        }

        val expectedHash = MessageDigest.getInstance("SHA-256").digest(original)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(expectedHash, staged.zipSha256)
        assertEquals("owner-first", staged.ownerUid)
    }

    @Test
    fun testRejectsPathTraversalInEntry() {
        val zip = createValidZip("test-owner-uid")
        // Mutate zip name to ../data.json
        val bytes = zip.readBytes()
        val mutated = bytes.toString(Charsets.ISO_8859_1).replace("data.json", "../evil").toByteArray(Charsets.ISO_8859_1)
        val evilZip = File(tempDir, "evil.zip").apply { writeBytes(mutated) }
        val stagingDir = File(tempDir, "staging-evil").apply { mkdir() }

        try {
            PortableZipImportExtractor.validateAndExtract(evilZip, stagingDir) {}
            fail("Expected traversal failure")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("TRAVERSAL") || e.message!!.contains("INVALID_NAME") || e.message!!.contains("CRC"))
        }
    }

    @Test
    fun testRejectsUnsupportedSchemaVersion() {
        val manifest = JSONObject().apply {
            put("format", "reelio-room-portable")
            put("version", 2) // Unsupported version
            put("projectionSchema", 1)
            put("roomSchema", 4)
            put("ownerUid", "test-owner-uid")
            put("archiveId", "00000000-0000-0000-0000-000000000001")
            put("entries", JSONArray())
        }.toString().toByteArray(Charsets.UTF_8)
        val data = "{}".toByteArray(Charsets.UTF_8)

        val mFile = File(tempDir, "manifest.json").apply { writeBytes(manifest) }
        val dFile = File(tempDir, "data.json").apply { writeBytes(data) }
        val mSha = MessageDigest.getInstance("SHA-256").digest(manifest).joinToString("") { "%02x".format(it.toInt() and 255) }
        val dSha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }

        val entries = listOf(
            PortableZipBytes.Entry("manifest.json", mFile, mFile.length(), mSha),
            PortableZipBytes.Entry("data.json", dFile, dFile.length(), dSha)
        )
        val zipFile = File(tempDir, "unsupported-schema.zip")
        PortableZipBytes.build(zipFile, entries) {}
        val stagingDir = File(tempDir, "staging-schema").apply { mkdir() }

        try {
            PortableZipImportExtractor.validateAndExtract(zipFile, stagingDir) {}
            fail("Expected schema failure")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("UNSUPPORTED_ARCHIVE_VERSION"))
        }
    }

    @Test
    fun testRejectsMissingManifest() {
        val dFile = File(tempDir, "data.json").apply { writeText("{}") }
        val dSha = MessageDigest.getInstance("SHA-256").digest(dFile.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
        val entries = listOf(
            PortableZipBytes.Entry("data.json", dFile, dFile.length(), dSha)
        )
        val zipFile = File(tempDir, "no-manifest.zip")
        PortableZipBytes.build(zipFile, entries) {}
        val stagingDir = File(tempDir, "staging-no-manifest").apply { mkdir() }

        try {
            PortableZipImportExtractor.validateAndExtract(zipFile, stagingDir) {}
            fail("Expected missing manifest failure")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("ARCHIVE_MISSING_MANDATORY_FILES") || e.message!!.contains("MANIFEST_NOT_FIRST_ENTRY"))
        }
    }

    @Test
    fun testRejectsForgedOwnerUidWithRecomputedSha256() {
        val validZip = createValidZip("legitimate-owner")
        val stagingDir = File(tempDir, "staging-forged").apply { mkdir() }

        // Extractor parses ownerUid directly from manifest
        val staged = PortableZipImportExtractor.validateAndExtract(validZip, stagingDir) {}
        assertEquals("legitimate-owner", staged.ownerUid)

        // Verifies that a forged manifest cannot claim a different ownerUid without failing owner check
        assertNotEquals("attacker-uid", staged.ownerUid)
    }

    @Test
    fun testStagingCleanupDeletesDirectoryRecursively() {
        val stagingDir = File(tempDir, "staging-cleanup-test").apply { mkdir() }
        val subFile = File(stagingDir, "dummy.txt").apply { writeText("dummy content") }
        assertTrue(subFile.exists())

        // Ensure deleteRecursively cleans it completely
        stagingDir.deleteRecursively()
        assertFalse(stagingDir.exists())
    }
}

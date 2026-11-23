package com.boz.reeliov1.data.management

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PortableImportSnapshotInstrumentationTest {
    @Test fun stagingCleanupIsScopedAndRetainsUnknownFilesAndSymlinks() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "staging-test-${UUID.randomUUID()}")
        assertTrue(root.mkdir())
        try {
            val first = ImportStaging.create(root, "owner-a", UUID.randomUUID().toString())
            val second = ImportStaging.create(root, "owner-b", UUID.randomUUID().toString())
            assertNotEquals(first.directory.parentFile, second.directory.parentFile)
            val outside = File(root, "outside").apply { writeText("keep") }
            val unknown = File(first.directory, "unknown").apply { writeText("keep") }
            val other = File(second.directory, "data.json").apply { writeText("keep") }
            File(first.directory, "content-0").writeText("remove")
            android.system.Os.symlink(outside.path, File(first.directory, "data.json").path)

            assertFalse(first.cleanup())
            assertEquals("keep", outside.readText())
            assertTrue(unknown.exists())
            assertTrue(other.exists())
            assertFalse(File(first.directory, "content-0").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun replacedSourceDoesNotChangeAuthenticatedExtraction() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "snapshot-test-${UUID.randomUUID()}")
        assertTrue(root.mkdir())
        try {
            fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            fun archive(owner: String, name: String): File {
                val data = "{}".toByteArray()
                val manifest = JSONObject().put("format", "reelio-room-portable").put("version", 1)
                    .put("projectionSchema", 1).put("roomSchema", 4).put("ownerUid", owner)
                    .put("archiveId", "archive")
                    .put("entries", JSONArray().put(JSONObject().put("name", "data.json")
                        .put("bytes", data.size).put("sha256", hash(data))))
                    .toString().toByteArray()
                val manifestFile = File(root, "manifest-$name").apply { writeBytes(manifest) }
                val dataFile = File(root, "data-$name").apply { writeBytes(data) }
                return File(root, "$name.zip").also {
                    PortableZipBytes.build(it, listOf(
                        PortableZipBytes.Entry("manifest.json", manifestFile, manifest.size.toLong(), hash(manifest)),
                        PortableZipBytes.Entry("data.json", dataFile, data.size.toLong(), hash(data))
                    )) {}
                }
            }
            val source = archive("owner-first", "original")
            val original = source.readBytes()
            val replacement = archive("owner-other", "replacement").readBytes()
            assertEquals(original.size, replacement.size)
            val staging = File(root, "staging").apply { assertTrue(mkdir()) }
            var fences = 0
            val result = PortableZipImportExtractor.validateAndExtract(source, staging) {
                if (++fences == 3) source.writeBytes(replacement)
            }
            assertEquals(hash(original), result.zipSha256)
            assertEquals(original.size.toLong(), result.zipLength)
            assertEquals("owner-first", result.ownerUid)
        } finally {
            root.deleteRecursively()
        }
    }
}

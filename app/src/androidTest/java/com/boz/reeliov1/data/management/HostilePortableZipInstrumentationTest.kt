package com.boz.reeliov1.data.management

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Native independent verifier acceptance. Never extracts; expectations are trusted private evidence.
 * Structural mutations use a recomputed whole-file digest so rejection cannot hide behind that hash.
 * Authentication is exercised separately with real Keystore in OwnerArchiveAuthentication tests.
 */
@RunWith(AndroidJUnit4::class)
class HostilePortableZipInstrumentationTest {
    @get:Rule val temp = TemporaryFolder()
    private fun entries(): List<PortableZipBytes.Entry> = listOf("manifest.json", "data.json").map { name ->
        val f = File(temp.root, name).apply { writeText(if (name == "manifest.json") "{\"version\":1,\"projectionSchema\":1}" else "synthetic") }
        PortableZipBytes.Entry(name, f, f.length(), PortableRoomProjection.digest(f.readBytes()))
    }
    private fun reject(zip: File, expected: List<PortableZipBytes.Entry>, digest: PortableZipBytes.Digest) {
        val before = temp.root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(temp.root).path to it.readBytes().toList() }
        try {
            PortableZipBytes.verify(zip, expected, digest) {}
            fail("Hostile archive accepted")
        } catch (_: IllegalStateException) {
        } catch (_: IllegalArgumentException) {
        } catch (_: java.io.EOFException) {
        }
        val after = temp.root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(temp.root).path to it.readBytes().toList() }
        assertEquals("Verifier must not extract, delete, or modify recovery evidence", before, after)
    }
    private fun mutation(change: (ByteArray) -> ByteArray) {
        val e = entries(); val zip = File(temp.root, "private.zip")
        PortableZipBytes.build(zip, e) {}
        val bytes = change(zip.readBytes()); zip.writeBytes(bytes)
        reject(zip, e, PortableZipBytes.Digest(bytes.size.toLong(), PortableRoomProjection.digest(bytes)))
    }
    private fun header(change: (ByteArray) -> Unit) = mutation { it.apply(change) }
    private fun central(b: ByteArray): Int = (0..b.size - 4).first {
        b[it] == 0x50.toByte() && b[it + 1] == 0x4b.toByte() && b[it + 2] == 1.toByte() && b[it + 3] == 2.toByte()
    }
    private fun name(value: ByteArray) = header { value.copyInto(it, 30) }
    @Test fun validPrivateProfile() {
        val e = entries(); val zip = File(temp.root, "private.zip")
        val digest = PortableZipBytes.build(zip, e) {}
        PortableZipBytes.verify(zip, e, digest) {}
    }
    @Test fun duplicateEntriesStructural() = mutation {
        it.toString(Charsets.ISO_8859_1).replace("data.json", "manifest.json").toByteArray(Charsets.ISO_8859_1)
    }
    @Test fun traversalStructural() = name("../evil.json!".toByteArray())
    @Test fun absolutePathStructural() = name("/evil.json!!!".toByteArray())
    @Test fun malformedNulNameStructural() = name(byteArrayOf(0))
    @Test fun malformedUtf8NameStructural() = name(byteArrayOf(0xc0.toByte(), 0xaf.toByte()))
    @Test fun truncatedStructural() = mutation { it.copyOf(it.size - 1) }
    @Test fun centralDirectoryStructural() = header { it[central(it)] = 0 }
    @Test fun incorrectCrcIntegrity() = header { it[14] = (it[14].toInt() xor 1).toByte() }
    @Test fun incorrectEntryShaIntegrity() {
        val e = entries(); val zip = File(temp.root, "private.zip"); val d = PortableZipBytes.build(zip, e) {}
        reject(zip, e.map { it.copy(sha256 = "0".repeat(64)) }, d)
    }
    @Test fun incorrectArchiveShaIntegrity() {
        val e = entries(); val zip = File(temp.root, "private.zip"); val d = PortableZipBytes.build(zip, e) {}
        reject(zip, e, d.copy(sha256 = "0".repeat(64)))
    }
    @Test fun manifestEntryMismatchStructural() {
        val e = entries(); val zip = File(temp.root, "private.zip"); val d = PortableZipBytes.build(zip, e) {}
        reject(zip, e.map { if (it.name == "data.json") it.copy(name = "content-0") else it }, d)
    }
    @Test fun missingRequiredEntryStructural() {
        val e = entries(); val zip = File(temp.root, "private.zip"); val d = PortableZipBytes.build(zip, e.take(1)) {}
        reject(zip, e, d)
    }
    @Test fun unexpectedEntryStructural() {
        val e = entries(); val zip = File(temp.root, "private.zip"); val d = PortableZipBytes.build(zip, e) {}
        reject(zip, e.take(1), d)
    }
    @Test fun unsupportedSchemaIntegrityBeforeParsing() {
        val e = entries(); e.first().file.writeText("{\"version\":1,\"projectionSchema\":2}")
        val changed = e.map { it.copy(length = it.file.length(), sha256 = PortableRoomProjection.digest(it.file.readBytes())) }
        val zip = File(temp.root, "private.zip"); val d = PortableZipBytes.build(zip, changed) {}
        reject(zip, e, d)
    }
    @Test fun oversizedEntryStructural() = header { it[25] = 127 }
    @Test fun excessiveCountStructural() = header { it[it.size - 14] = 0xff.toByte(); it[it.size - 13] = 0x7f }
    @Test fun decompressionBombStructuralNoInflation() {
        val e = entries(); val zip = File(temp.root, "private.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("manifest.json")); repeat(128) { out.write(ByteArray(65536)) }; out.closeEntry()
        }
        reject(zip, e, PortableZipBytes.Digest(zip.length(), PortableRoomProjection.digest(zip.readBytes())))
    }
    @Test fun zip64Structural() = header { it[4] = 45 }
    @Test fun encryptionStructural() = header { it[6] = 1 }
    @Test fun descriptorStructural() = header { it[6] = 8 }
    @Test fun symlinkStructural() = header { val c = central(it); it[c + 5] = 3; it[c + 40] = 0xff.toByte(); it[c + 41] = 0xa1.toByte() }
    @Test fun tamperedPrivateBytesIntegrity() = header { it[43] = (it[43].toInt() xor 1).toByte() }
}

package com.boz.reeliov1.data.management

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PortableZipBytesTest {
    @get:Rule val temp = TemporaryFolder()
    private fun entries(): List<PortableZipBytes.Entry> {
        val file = temp.newFile(); file.writeText("synthetic portable content")
        return listOf(PortableZipBytes.Entry("manifest.json", file, file.length(), PortableRoomProjection.digest(file.readBytes())))
    }
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Expected archive rejection") } catch (e: Exception) { /* assertion errors are not swallowed */ }
    }
    private fun tamper(change: (ByteArray) -> ByteArray) {
        val entries = entries(); val zip = File(temp.root, "archive")
        val digest = PortableZipBytes.build(zip, entries) {}
        zip.writeBytes(change(zip.readBytes()))
        rejected { PortableZipBytes.verify(zip, entries, digest) {} }
    }
    @Test fun roundTrip() {
        val entries = entries(); val zip = File(temp.root, "archive")
        val digest = PortableZipBytes.build(zip, entries) {}
        PortableZipBytes.verify(zip, entries, digest) {}
        java.util.zip.ZipFile(zip).use { assertEquals("manifest.json", it.entries().nextElement().name) }
    }
    @Test fun deterministicBytes() {
        val entries = entries(); val a = File(temp.root, "a"); val b = File(temp.root, "b")
        assertEquals(PortableZipBytes.build(a, entries) {}, PortableZipBytes.build(b, entries) {})
        assertArrayEquals(a.readBytes(), b.readBytes())
    }
    private fun unsupported(change: (ByteArray) -> Unit) {
        val e = entries(); val zip = File(temp.root, "out")
        PortableZipBytes.build(zip, e) {}
        val bytes = zip.readBytes(); change(bytes); zip.writeBytes(bytes)
        rejected { PortableZipBytes.verify(zip, e, PortableZipBytes.Digest(zip.length(), PortableRoomProjection.digest(bytes))) {} }
    }
    @Test fun verifierRejectsTraversal() = unsupported { b -> "../evil.json!".toByteArray().copyInto(b, 30) }
    @Test fun verifierRejectsZip64() = unsupported { it[4] = 45 }
    @Test fun verifierRejectsDescriptors() = unsupported { it[6] = 8 }
    @Test fun verifierRejectsOversizedHeader() = unsupported { it[25] = 127 }
    @Test fun verifierRejectsSymlinkAttributes() = unsupported { b ->
        val signature = byteArrayOf(0x50, 0x4b, 0x01, 0x02)
        val offset = (0..b.size - 4).first { b.copyOfRange(it, it + 4).contentEquals(signature) }
        b[offset + 5] = 3 // Unix creator; attributes are not supported even for regular files.
        b[offset + 40] = 0xff.toByte(); b[offset + 41] = 0xa1.toByte()
    }
    @Test fun verifierRejectsDuplicateNames() {
        val base = entries().first()
        val e = listOf(base.copy(name = "content-0"), base.copy(name = "content-1"))
        val zip = File(temp.root, "out"); PortableZipBytes.build(zip, e) {}
        val changed = zip.readBytes().toString(Charsets.ISO_8859_1).replace("content-1", "content-0").toByteArray(Charsets.ISO_8859_1)
        zip.writeBytes(changed)
        rejected { PortableZipBytes.verify(zip, e, PortableZipBytes.Digest(zip.length(), PortableRoomProjection.digest(changed))) {} }
    }
    @Test fun truncated() = tamper { it.copyOf(it.size - 1) }
    @Test fun corruptContent() = tamper { it.apply { this[43] = (this[43].toInt() xor 1).toByte() } }
    @Test fun trailingBytes() = tamper { it + byteArrayOf(0) }
    @Test fun encryptionFlag() = tamper { it.apply { this[6] = 1 } }
    @Test fun traversal() = rejected { PortableZipBytes.build(File(temp.root, "out"), entries().map { it.copy(name = "../data.json") }) {} }
    @Test fun duplicates() = rejected { val e = entries(); PortableZipBytes.build(File(temp.root, "out"), e + e) {} }
    @Test fun oversized() = rejected { PortableZipBytes.build(File(temp.root, "out"), entries().map { it.copy(length = PortableZipBytes.MAX_ENTRY + 1) }) {} }
    @Test fun excessiveCount() = rejected { PortableZipBytes.build(File(temp.root, "out"), List(259) { entries().first() }) {} }
    @Test fun missingSource() = rejected { val e = entries(); e.first().file.delete(); PortableZipBytes.build(File(temp.root, "out"), e) {} }
    @Test fun tamperedSource() = rejected { val e = entries(); e.first().file.writeText("changed"); PortableZipBytes.build(File(temp.root, "out"), e) {} }
    @Test fun incorrectEntryDigest() = rejected { PortableZipBytes.build(File(temp.root, "out"), entries().map { it.copy(sha256 = "0".repeat(64)) }) {} }
    @Test fun incorrectWholeDigest() {
        val e = entries(); val zip = File(temp.root, "out"); val d = PortableZipBytes.build(zip, e) {}
        rejected { PortableZipBytes.verify(zip, e, d.copy(sha256 = "0".repeat(64))) {} }
    }
    @Test fun exactCorrespondence() {
        val e = entries(); val zip = File(temp.root, "out"); val d = PortableZipBytes.build(zip, e) {}
        rejected { PortableZipBytes.verify(zip, e.map { it.copy(name = "data.json") }, d) {} }
    }
    @Test fun compressedBombRejected() {
        val e = entries(); val zip = File(temp.root, "out")
        ZipOutputStream(zip.outputStream()).use { it.putNextEntry(ZipEntry("manifest.json")); it.write(ByteArray(1024 * 1024)); it.closeEntry() }
        rejected { PortableZipBytes.verify(zip, e, PortableZipBytes.Digest(zip.length(), PortableRoomProjection.digest(zip.readBytes()))) {} }
    }
    @Test fun cancellationRetainsUntrustedPartial() {
        val e = entries(); val zip = File(temp.root, "out"); var n = 0
        rejected { PortableZipBytes.build(zip, e) { if (++n == 3) throw java.util.concurrent.CancellationException() } }
        assertTrue(zip.exists())
    }
    private fun changedManifest(text: String) {
        val source = temp.newFile(); source.writeText("{\"format\":\"reelio-room-portable\",\"version\":1}")
        val expected = listOf(PortableZipBytes.Entry("manifest.json", source, source.length(), PortableRoomProjection.digest(source.readBytes())))
        source.writeText(text)
        val changed = listOf(expected.first().copy(length = source.length(), sha256 = PortableRoomProjection.digest(source.readBytes())))
        val zip = File(temp.root, "changed")
        val digest = PortableZipBytes.build(zip, changed) {}
        rejected { PortableZipBytes.verify(zip, expected, digest) {} }
    }
    @Test fun malformedManifestRejectedBeforeParsing() = changedManifest("{malformed}")
    @Test fun unsupportedVersionRejectedBeforeParsing() = changedManifest("{\"format\":\"reelio-room-portable\",\"version\":2}")
    @Test fun duplicateJsonKeysRejectedBeforeParsing() = changedManifest("{\"version\":1,\"version\":2}")
    @Test fun deterministicAcrossTimezones() {
        val previous = java.util.TimeZone.getDefault()
        try {
            val entries = entries(); val a = File(temp.root, "a"); val b = File(temp.root, "b")
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Honolulu"))
            PortableZipBytes.build(a, entries) {}
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tokyo"))
            PortableZipBytes.build(b, entries) {}
            assertArrayEquals(a.readBytes(), b.readBytes())
        } finally { java.util.TimeZone.setDefault(previous) }
    }
    @Test fun existingArtifactNotOverwritten() {
        val zip = temp.newFile(); zip.writeText("recovery evidence")
        rejected { PortableZipBytes.build(zip, entries()) {} }
        assertEquals("recovery evidence", zip.readText())
    }
}

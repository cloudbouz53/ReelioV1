package com.boz.reeliov1.data.management

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Restricted STORED ZIP profile. Expected entries are trusted private evidence, never ZIP input.
 * Verification never extracts, parses untrusted JSON, or uses an entry name as a filesystem path.
 */
internal object PortableZipBytes {
    const val MAX_ENTRY = 256L * 1024 * 1024
    const val MAX_TOTAL = 530L * 1024 * 1024
    const val MAX_COUNT = 258
    data class Entry(val name: String, val file: File, val length: Long, val sha256: String)
    data class Digest(val length: Long, val sha256: String)

    private fun validate(entries: List<Entry>) {
        require(entries.size in 1..MAX_COUNT)
        require(entries.map { it.name }.distinct().size == entries.size)
        var total = 0L
        entries.forEach {
            require(it.name in setOf("manifest.json", "data.json") || it.name.matches(Regex("content-[0-9]{1,3}")))
            require(it.length in 0..MAX_ENTRY && it.sha256.matches(Regex("[0-9a-f]{64}")))
            total += it.length
            require(total <= MAX_TOTAL)
        }
    }

    fun build(destination: File, entries: List<Entry>, fence: () -> Unit): Digest {
        validate(entries)
        fence()
        check(destination.createNewFile()) { "ARCHIVE_EXISTS" }
        // Retain incomplete private artifacts as uncertain evidence. Never adopt/overwrite them.
        destination.outputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                for (entry in entries) {
                    fence()
                    val crc = CRC32()
                    check(hash(entry.file, entry.length, fence) { b, n -> crc.update(b, 0, n) } == Digest(entry.length, entry.sha256))
                    val header = ZipEntry(entry.name).apply {
                        method = ZipEntry.STORED; size = entry.length; compressedSize = entry.length
                        this.crc = crc.value
                        // ZIP stores local DOS time. Fix the encoded value across host timezones.
                        time = java.util.GregorianCalendar().apply {
                            clear(); set(1980, java.util.Calendar.JANUARY, 2, 0, 0, 0)
                        }.timeInMillis
                    }
                    zip.putNextEntry(header)
                    entry.file.inputStream().use { input ->
                        val buffer = ByteArray(65536)
                        var length = 0L
                        while (true) {
                            fence()
                            val n = input.read(buffer)
                            if (n < 0) break
                            length += n; check(length <= entry.length)
                            zip.write(buffer, 0, n)
                        }
                        check(length == entry.length)
                    }
                    zip.closeEntry()
                }
                zip.finish()
                raw.fd.sync()
            }
        }
        return hash(destination, MAX_TOTAL + 65536, fence)
    }

    /** Independent structural reader: local headers AND central directory must correspond exactly.
     * Rejects encryption, descriptors, compression, ZIP64, extras, comments, symlinks, prefixes,
     * suffixes, duplicates, unsupported flags/versions, mismatched CRC and noncanonical names.
     * The exact manifest digest is supplied from trusted snapshot-derived metadata.
     */
    fun verify(archive: File, entries: List<Entry>, expected: Digest, fence: () -> Unit) {
        validate(entries)
        require(expected.length in 22..(MAX_TOTAL + 65536))
        check(archive.length() == expected.length)
        RandomAccessFile(archive, "r").use { input ->
            fun u16(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
            fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
            fun name(length: Int, expectedName: String) {
                check(length == expectedName.length)
                val bytes = ByteArray(length); input.readFully(bytes)
                check(bytes.contentEquals(expectedName.toByteArray(Charsets.US_ASCII)))
            }
            data class Seen(val offset: Long, val crc: Long, val time: Int, val date: Int)
            val seen = entries.map { entry ->
                fence()
                val offset = input.filePointer
                check(u32() == 0x04034b50L && u16() == 10 && u16() == 0x800 && u16() == 0)
                val time = u16(); val date = u16()
                check(time == 0 && date == 34) { "ARCHIVE_TIMESTAMP_UNSUPPORTED" }
                val crc = u32()
                check(u32() == entry.length && u32() == entry.length)
                val names = u16(); check(u16() == 0); name(names, entry.name)
                val digest = MessageDigest.getInstance("SHA-256"); val checksum = CRC32()
                val buffer = ByteArray(65536); var remaining = entry.length
                while (remaining > 0) {
                    fence()
                    val n = minOf(buffer.size.toLong(), remaining).toInt()
                    input.readFully(buffer, 0, n)
                    digest.update(buffer, 0, n); checksum.update(buffer, 0, n); remaining -= n
                }
                check(checksum.value == crc && hex(digest.digest()) == entry.sha256) { "ARCHIVE_ENTRY_CORRUPT" }
                Seen(offset, crc, time, date)
            }
            val centralOffset = input.filePointer
            entries.forEachIndexed { index, entry ->
                fence()
                val record = seen[index]
                check(u32() == 0x02014b50L && u16() == 10 && u16() == 10 && u16() == 0x800 && u16() == 0)
                check(u16() == record.time && u16() == record.date && u32() == record.crc)
                check(u32() == entry.length && u32() == entry.length)
                val names = u16()
                check(u16() == 0 && u16() == 0 && u16() == 0 && u16() == 0 && u32() == 0L && u32() == record.offset)
                name(names, entry.name)
            }
            val centralSize = input.filePointer - centralOffset
            check(u32() == 0x06054b50L && u16() == 0 && u16() == 0)
            check(u16() == entries.size && u16() == entries.size && u32() == centralSize && u32() == centralOffset && u16() == 0)
            check(input.filePointer == expected.length)
        }
        check(hash(archive, expected.length, fence) == expected) { "ARCHIVE_DIGEST_MISMATCH" }
        fence()
    }

    private fun hash(file: File, limit: Long, fence: () -> Unit, consume: (ByteArray, Int) -> Unit = { _, _ -> }): Digest {
        check(file.isFile && file.length() <= limit)
        val digest = MessageDigest.getInstance("SHA-256"); var total = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                fence(); val n = input.read(buffer); if (n < 0) break
                total += n; check(total <= limit)
                digest.update(buffer, 0, n); consume(buffer, n)
            }
        }
        return Digest(total, hex(digest.digest()))
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}

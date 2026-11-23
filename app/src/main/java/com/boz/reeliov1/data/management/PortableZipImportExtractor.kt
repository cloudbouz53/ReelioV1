package com.boz.reeliov1.data.management

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32
import org.json.JSONObject

/**
 * Validates untrusted Portable Room ZIP v1 archives without general-purpose decompressors.
 * Extracts STORED entries safely to private staging files with verified SHA-256 and CRC32.
 */
internal object PortableZipImportExtractor {

    const val MAX_ZIP_BYTES = 530L * 1024 * 1024 + 65536
    const val MAX_MANIFEST_BYTES = 128 * 1024
    const val MAX_DATA_BYTES = 8 * 1024 * 1024
    const val MAX_CONTENT_BYTES = 256L * 1024 * 1024
    const val MAX_ENTRY_COUNT = 258

    data class StagedEntry(
        val name: String,
        val stagedFile: File,
        val length: Long,
        val sha256: String
    )

    data class StagedArchive(
        val zipLength: Long,
        val zipSha256: String,
        val manifestFile: File,
        val dataFile: File,
        val contentFiles: List<StagedEntry>,
        val ownerUid: String,
        val jobId: String,
        val snapshotId: String,
        val archiveId: String
    )

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    fun validateAndExtract(
        zipFile: File,
        stagingDir: File,
        fence: () -> Unit
    ): StagedArchive {
        check(zipFile.isFile && zipFile.length() <= MAX_ZIP_BYTES) { "ARCHIVE_OVERSIZED_OR_MISSING" }
        check(stagingDir.isDirectory && stagingDir.listFiles()!!.isEmpty()) { "STAGING_DIR_DIRTY" }
        fence()

        // The source may change between reads. Authenticate the exact private bytes
        // parsed below, rather than hashing one version and extracting another.
        val snapshot = File(stagingDir, ".source.zip")
        check(snapshot.createNewFile()) { "ARCHIVE_SNAPSHOT_EXISTS" }
        val fullSha = MessageDigest.getInstance("SHA-256")
        var totalRead = 0L
        zipFile.inputStream().use { input ->
            snapshot.outputStream().use { output ->
                val buf = ByteArray(65536)
                while (true) {
                    fence()
                    val n = input.read(buf)
                    if (n < 0) break
                    totalRead += n
                    check(totalRead <= MAX_ZIP_BYTES) { "ARCHIVE_EXCEEDS_MAX_BYTES" }
                    fullSha.update(buf, 0, n)
                    output.write(buf, 0, n)
                }
                output.fd.sync()
            }
        }
        val archiveSha256 = hex(fullSha.digest())
        val archiveLength = totalRead

        val stagedEntries = mutableListOf<StagedEntry>()
        val seenNames = mutableSetOf<String>()

        RandomAccessFile(snapshot, "r").use { input ->
            fun u16(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
            fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
            fun readName(length: Int): String {
                check(length in 1..256) { "INVALID_NAME_LENGTH" }
                val bytes = ByteArray(length)
                input.readFully(bytes)
                val s = String(bytes, Charsets.US_ASCII)
                check(s.length == length) { "NON_ASCII_NAME" }
                return s
            }

            data class LocalRecord(val name: String, val offset: Long, val crc: Long, val size: Long, val time: Int, val date: Int)
            val localRecords = mutableListOf<LocalRecord>()

            while (true) {
                fence()
                val offset = input.filePointer
                val sig = u32()
                if (sig == 0x02014b50L) {
                    // Central directory started
                    input.seek(offset)
                    break
                }
                check(sig == 0x04034b50L) { "INVALID_LOCAL_HEADER_SIGNATURE: 0x${sig.toString(16)}" }
                check(localRecords.size < MAX_ENTRY_COUNT) { "EXCESSIVE_ENTRIES_COUNT" }

                val version = u16()
                val flags = u16()
                val method = u16()
                check(version == 10) { "UNSUPPORTED_ZIP_VERSION: $version" }
                check(flags == 0x800) { "UNSUPPORTED_ZIP_FLAGS: 0x${flags.toString(16)}" }
                check(method == 0) { "UNSUPPORTED_COMPRESSION_METHOD: $method (STORED only)" }

                val time = u16()
                val date = u16()
                val crc = u32()
                val compSize = u32()
                val uncompSize = u32()
                check(compSize == uncompSize) { "COMPRESSED_UNCOMPRESSED_MISMATCH" }

                val nameLen = u16()
                val extraLen = u16()
                check(extraLen == 0) { "EXTRA_FIELD_FORBIDDEN" }

                val name = readName(nameLen)
                check(name !in seenNames) { "DUPLICATE_ENTRY: $name" }
                check(!name.contains("..") && !name.startsWith("/") && !name.contains("\\")) { "PATH_TRAVERSAL_REJECTED: $name" }

                val maxEntrySize = when {
                    name == "manifest.json" -> MAX_MANIFEST_BYTES.toLong()
                    name == "data.json" -> MAX_DATA_BYTES.toLong()
                    name.matches(Regex("content-[0-9]{1,3}")) -> MAX_CONTENT_BYTES
                    else -> error("UNEXPECTED_ENTRY_NAME: $name")
                }
                check(uncompSize in 0..maxEntrySize) { "ENTRY_TOO_LARGE: $name ($uncompSize > $maxEntrySize)" }

                seenNames.add(name)

                // Stream extract directly to staged file while verifying CRC32 and SHA-256
                val targetFile = File(stagingDir, name)
                check(targetFile.canonicalPath.startsWith(stagingDir.canonicalPath + File.separator)) { "TRAVERSAL_ATTEMPT" }
                val entrySha = MessageDigest.getInstance("SHA-256")
                val entryCrc = CRC32()

                targetFile.outputStream().use { out ->
                    val buffer = ByteArray(65536)
                    var remaining = uncompSize
                    while (remaining > 0) {
                        fence()
                        val n = minOf(buffer.size.toLong(), remaining).toInt()
                        input.readFully(buffer, 0, n)
                        entrySha.update(buffer, 0, n)
                        entryCrc.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        remaining -= n
                    }
                    out.fd.sync()
                }

                check(entryCrc.value == crc) { "CRC_MISMATCH: $name" }
                val digestStr = hex(entrySha.digest())

                stagedEntries.add(StagedEntry(name, targetFile, uncompSize, digestStr))
                localRecords.add(LocalRecord(name, offset, crc, uncompSize, time, date))
            }

            // Central directory validation
            val centralOffset = input.filePointer
            localRecords.forEachIndexed { index, local ->
                fence()
                val cSig = u32()
                check(cSig == 0x02014b50L) { "CENTRAL_HEADER_SIGNATURE_MISMATCH" }
                val madeBy = u16()
                val versionNeeded = u16()
                val flags = u16()
                val method = u16()
                check(madeBy == 10 && versionNeeded == 10 && flags == 0x800 && method == 0) { "CENTRAL_HEADER_FLAGS_MISMATCH" }
                val time = u16()
                val date = u16()
                val crc = u32()
                val compSize = u32()
                val uncompSize = u32()
                val nameLen = u16()
                val extraLen = u16()
                val commentLen = u16()
                val diskStart = u16()
                val intAttr = u16()
                val extAttr = u32()
                val localOffset = u32()

                check(extraLen == 0 && commentLen == 0 && diskStart == 0 && intAttr == 0 && extAttr == 0L) { "INVALID_CENTRAL_METADATA" }
                check(time == local.time && date == local.date && crc == local.crc) { "LOCAL_CENTRAL_FIELD_MISMATCH" }
                check(compSize == local.size && uncompSize == local.size && localOffset == local.offset) { "LOCAL_CENTRAL_SIZE_MISMATCH" }

                val name = readName(nameLen)
                check(name == local.name) { "LOCAL_CENTRAL_NAME_MISMATCH" }
            }

            val centralSize = input.filePointer - centralOffset
            val eocdSig = u32()
            check(eocdSig == 0x06054b50L) { "EOCD_SIGNATURE_MISMATCH" }
            val diskNum = u16()
            val cdStartDisk = u16()
            val totalEntriesOnDisk = u16()
            val totalEntries = u16()
            val cdSizeBytes = u32()
            val cdOffsetBytes = u32()
            val commentLen = u16()

            check(diskNum == 0 && cdStartDisk == 0 && commentLen == 0) { "INVALID_EOCD_ATTRIBUTES" }
            check(totalEntriesOnDisk == localRecords.size && totalEntries == localRecords.size) { "EOCD_COUNT_MISMATCH" }
            check(cdSizeBytes == centralSize && cdOffsetBytes == centralOffset) { "EOCD_SIZE_OFFSET_MISMATCH" }
            check(input.filePointer == archiveLength) { "TRAILING_BYTES_AFTER_EOCD" }
        }

        // Verify ordering: manifest.json first, data.json second, followed by content-0..N
        check(stagedEntries.size >= 2) { "ARCHIVE_MISSING_MANDATORY_FILES" }
        check(stagedEntries[0].name == "manifest.json") { "MANIFEST_NOT_FIRST_ENTRY" }
        check(stagedEntries[1].name == "data.json") { "DATA_NOT_SECOND_ENTRY" }

        val manifestFile = stagedEntries[0].stagedFile
        val manifestJson = JSONObject(manifestFile.readText(Charsets.UTF_8))
        check(manifestJson.getString("format") == "reelio-room-portable") { "INVALID_ARCHIVE_FORMAT" }
        check(manifestJson.getInt("version") == 1) { "UNSUPPORTED_ARCHIVE_VERSION" }
        check(manifestJson.getInt("projectionSchema") == 1) { "UNSUPPORTED_PROJECTION_SCHEMA" }
        check(manifestJson.getInt("roomSchema") == 4) { "UNSUPPORTED_ROOM_SCHEMA" }

        val ownerUid = manifestJson.getString("ownerUid")
        val jobId = manifestJson.optString("jobId", "")
        val snapshotId = manifestJson.optString("snapshotId", "")
        val archiveId = manifestJson.getString("archiveId")
        val declaredEntries = manifestJson.getJSONArray("entries")

        // Validate declared entries in manifest against staged entries
        check(declaredEntries.length() == stagedEntries.size - 1) { "MANIFEST_ENTRY_COUNT_MISMATCH" }
        for (i in 0 until declaredEntries.length()) {
            val dec = declaredEntries.getJSONObject(i)
            val staged = stagedEntries[i + 1]
            check(dec.getString("name") == staged.name) { "ENTRY_NAME_MISMATCH: ${staged.name}" }
            check(dec.getLong("bytes") == staged.length) { "ENTRY_BYTE_MISMATCH: ${staged.name}" }
            check(dec.getString("sha256") == staged.sha256) { "ENTRY_SHA_MISMATCH: ${staged.name}" }
        }

        val dataFile = stagedEntries[1].stagedFile
        val contentFiles = stagedEntries.drop(2)

        return StagedArchive(
            zipLength = archiveLength,
            zipSha256 = archiveSha256,
            manifestFile = manifestFile,
            dataFile = dataFile,
            contentFiles = contentFiles,
            ownerUid = ownerUid,
            jobId = jobId,
            snapshotId = snapshotId,
            archiveId = archiveId
        )
    }
}

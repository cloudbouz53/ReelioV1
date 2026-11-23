package com.boz.platformdetector.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

class AndroidMediaMuxerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildMp4WithMvhd(timescale: Int, duration: Long, version: Int = 0, box64: Boolean = false): ByteArray {
        val mvhdPayload = ByteBuffer.allocate(if (version == 0) 100 else 112).apply {
            put(version.toByte())
            put(0); put(0); put(0) // flags
            if (version == 0) {
                putInt(0); putInt(0) // creation, mod time
                putInt(timescale); putInt(duration.toInt())
            } else {
                putLong(0); putLong(0) // creation, mod time (64-bit)
                putInt(timescale); putLong(duration)
            }
            put(ByteArray(80)) // remaining fields
        }.array()

        val mvhdBox = ByteBuffer.allocate(mvhdPayload.size + 8).apply {
            putInt(mvhdPayload.size + 8)
            put("mvhd".toByteArray(Charsets.US_ASCII))
            put(mvhdPayload)
        }.array()

        val moovBox = if (box64) {
            val totalLen = mvhdBox.size + 16
            ByteBuffer.allocate(totalLen).apply {
                putInt(1)
                put("moov".toByteArray(Charsets.US_ASCII))
                putLong(totalLen.toLong())
                put(mvhdBox)
            }.array()
        } else {
            ByteBuffer.allocate(mvhdBox.size + 8).apply {
                putInt(mvhdBox.size + 8)
                put("moov".toByteArray(Charsets.US_ASCII))
                put(mvhdBox)
            }.array()
        }

        val ftypPayload = "isom\u0000\u0000\u0002\u0000isomiso2mp41".toByteArray(Charsets.ISO_8859_1)
        val ftypBox = ByteBuffer.allocate(ftypPayload.size + 8).apply {
            putInt(ftypPayload.size + 8)
            put("ftyp".toByteArray(Charsets.US_ASCII))
            put(ftypPayload)
        }.array()

        return ftypBox + moovBox
    }

    @Test
    fun extractMp4Duration_version0Mvhd() {
        val data = buildMp4WithMvhd(timescale = 1000, duration = 15500L, version = 0)
        val file = tempFolder.newFile("v0.mp4").apply { writeBytes(data) }
        assertEquals(15500L, extractMp4DurationMs(file))
    }

    @Test
    fun extractMp4Duration_version1Mvhd() {
        val data = buildMp4WithMvhd(timescale = 600, duration = 18000L, version = 1)
        val file = tempFolder.newFile("v1.mp4").apply { writeBytes(data) }
        assertEquals(30000L, extractMp4DurationMs(file))
    }

    @Test
    fun extractMp4Duration_64BitMoovBox() {
        val data = buildMp4WithMvhd(timescale = 1000, duration = 42000L, version = 0, box64 = true)
        val file = tempFolder.newFile("box64.mp4").apply { writeBytes(data) }
        assertEquals(42000L, extractMp4DurationMs(file))
    }

    @Test
    fun extractMp4Duration_mdatPrecedingMoov() {
        // Prepend mdat box between ftyp and moov
        val ftypPayload = "isom\u0000\u0000\u0002\u0000isomiso2mp41".toByteArray(Charsets.ISO_8859_1)
        val ftypBox = ByteBuffer.allocate(ftypPayload.size + 8).apply {
            putInt(ftypPayload.size + 8)
            put("ftyp".toByteArray(Charsets.US_ASCII))
            put(ftypPayload)
        }.array()

        val mdatPayload = ByteArray(1024 * 64) { 0x55.toByte() }
        val mdatBox = ByteBuffer.allocate(mdatPayload.size + 8).apply {
            putInt(mdatPayload.size + 8)
            put("mdat".toByteArray(Charsets.US_ASCII))
            put(mdatPayload)
        }.array()

        val mp4 = buildMp4WithMvhd(timescale = 1000, duration = 21000L, version = 0)
        val moovOnly = mp4.copyOfRange(ftypBox.size, mp4.size)

        val combined = ftypBox + mdatBox + moovOnly
        val file = tempFolder.newFile("mdat_before_moov.mp4").apply { writeBytes(combined) }
        assertEquals(21000L, extractMp4DurationMs(file))
    }

    @Test
    fun extractMp4Duration_invalidOrMissingFile() {
        val missing = File(tempFolder.root, "nonexistent.mp4")
        assertNull(extractMp4DurationMs(missing))

        val empty = tempFolder.newFile("empty.mp4")
        assertNull(extractMp4DurationMs(empty))

        val truncated = tempFolder.newFile("truncated.mp4").apply { writeBytes(byteArrayOf(0, 0, 0, 4)) }
        assertNull(extractMp4DurationMs(truncated))
    }

    @Test
    fun extractMp4Duration_zeroTimescale() {
        val data = buildMp4WithMvhd(timescale = 0, duration = 10000L, version = 0)
        val file = tempFolder.newFile("zero_timescale.mp4").apply { writeBytes(data) }
        assertNull(extractMp4DurationMs(file))
    }
}

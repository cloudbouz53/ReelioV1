package com.boz.platformdetector.download

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Minimal ISO-BMFF builder: ftyp, then moov (one trak per sample entry) and mdat in the given order. */
internal object Mp4Fixture {
    fun box(type: String, vararg children: ByteArray): ByteArray {
        val body = children.fold(ByteArray(0)) { a, b -> a + b }
        val size = 8 + body.size
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) +
            type.toByteArray(Charsets.US_ASCII) + body
    }
    private fun trak(entry: String) = box("trak", box("tkhd", ByteArray(84)), box("mdia", box("mdhd", ByteArray(24)),
        box("minf", box("stbl", box("stsd", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1), box(entry, ByteArray(70)))))))
    fun file(vararg entries: String, moovFirst: Boolean = true, mdatBytes: Int = 1024): ByteArray {
        val ftyp = box("ftyp", "isom".toByteArray(), ByteArray(4))
        val moov = box("moov", box("mvhd", ByteArray(100)), *entries.map(::trak).toTypedArray())
        val mdat = box("mdat", ByteArray(mdatBytes))
        return ByteArrayOutputStream().apply { write(ftyp); if (moovFirst) { write(moov); write(mdat) } else { write(mdat); write(moov) } }.toByteArray()
    }
}

class Mp4CodecProbeTest {
    @Test fun readsEveryTrackSampleEntry() {
        assertEquals(listOf("vp09", "mp4a"), Mp4CodecProbe.sampleEntries(Mp4Fixture.file("vp09", "mp4a")))
        assertEquals(listOf("avc1", "mp4a"), Mp4CodecProbe.sampleEntries(Mp4Fixture.file("avc1", "mp4a")))
    }

    @Test fun moovBeyondTheHead_isUnknownRatherThanGuessed() {
        val file = Mp4Fixture.file("vp09", "mp4a", moovFirst = false, mdatBytes = 300_000)
        assertNull(Mp4CodecProbe.sampleEntries(file.copyOf(Mp4CodecProbe.HEAD_BYTES.toInt())))
    }

    @Test fun nonMp4OrTruncatedBytes_areUnknown() {
        assertNull(Mp4CodecProbe.sampleEntries(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 1, 2, 3, 4, 5)))
        assertNull(Mp4CodecProbe.sampleEntries(Mp4Fixture.file("avc1").copyOf(60)))
        assertNull(Mp4CodecProbe.sampleEntries(ByteArray(0)))
    }

    @Test fun probedCodecs_steerSelectionAwayFromVp9InMp4() {
        fun progressive(codec: String?, height: Int?) = com.boz.platformdetector.extraction.MediaStream(
            okhttp3.HttpUrl.Builder().scheme("https").host("video.example").addPathSegment("$codec").build(),
            com.boz.platformdetector.extraction.StreamKind.PROGRESSIVE, "video/mp4", codec, height = height)
        val choice = DownloadSelection.choose(listOf(progressive("vp09,mp4a", 1080), progressive("avc1,mp4a", null)), 34)
        assertEquals("avc1,mp4a", choice?.video?.codec)
        assertEquals(Container.MP4, choice?.container)
    }
}

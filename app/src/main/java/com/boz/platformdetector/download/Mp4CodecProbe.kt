package com.boz.platformdetector.download

/**
 * Reads track sample-entry codes (avc1, vp09, mp4a, ...) from the head of an ISO-BMFF file, so a
 * progressive URL that carries no codec metadata can be ranked before it is downloaded in full.
 * Returns null unless a complete moov box lies within [head] (for example, a moov-at-end file).
 */
object Mp4CodecProbe {
    const val HEAD_BYTES = 256L * 1024

    fun sampleEntries(head: ByteArray): List<String>? {
        val moov = boxes(head, 0, head.size).firstOrNull { it.type == "moov" } ?: return null
        val codes = boxes(head, moov.body, moov.end).filter { it.type == "trak" }.mapNotNull { trak ->
            val stsd = path(head, trak, "mdia", "minf", "stbl", "stsd") ?: return@mapNotNull null
            // stsd: version/flags(4) + entry count(4), then sample-entry boxes.
            boxes(head, stsd.body + 8, stsd.end).firstOrNull()?.type
        }
        return codes.takeIf { it.isNotEmpty() }
    }

    private class Box(val type: String, val body: Int, val end: Int)

    private fun path(data: ByteArray, from: Box, vararg types: String): Box? =
        types.fold(from as Box?) { box, type -> box?.let { boxes(data, it.body, it.end).firstOrNull { child -> child.type == type } } }

    private fun boxes(data: ByteArray, start: Int, end: Int): List<Box> {
        val result = mutableListOf<Box>()
        var offset = start
        while (offset + 8 <= end) {
            var size = u32(data, offset)
            var header = 8
            if (size == 1L) {
                if (offset + 16 > end) break
                size = (u32(data, offset + 8) shl 32) or u32(data, offset + 12)
                header = 16
            } else if (size == 0L) size = (end - offset).toLong()
            if (size < header || offset + size > end) break // Truncated: the rest is beyond the head.
            val type = String(data, offset + 4, 4, Charsets.US_ASCII)
            result += Box(type, offset + header, (offset + size).toInt())
            offset += size.toInt()
        }
        return result
    }

    private fun u32(data: ByteArray, offset: Int): Long = (0 until 4).fold(0L) { value, i -> (value shl 8) or (data[offset + i].toLong() and 0xff) }
}

package com.boz.platformdetector.extraction.instagram

import com.boz.platformdetector.extraction.DashManifest
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.RangePolicy
import com.boz.platformdetector.extraction.StreamKind
import okhttp3.HttpUrl
import org.w3c.dom.Element

/** Only metadata and literal BaseURLs; never executes XML, resolves DTDs or fetches resources. */
internal object InstagramDash {
    data class Parsed(val streams: List<MediaStream>, val durationSeconds: Double?, val valid: Boolean = false) {
        override fun toString(): String = "Parsed(streams=${streams.size}, durationSeconds=$durationSeconds)"
    }

    fun parse(xml: String, base: HttpUrl): Parsed {
        val root = DashManifest.parse(xml, maxChars = 262_144) ?: return Parsed(emptyList(), null)
        val streams = mutableListOf<MediaStream>()
        val representations = root.getElementsByTagNameNS("*", "Representation")
        for (index in 0 until minOf(representations.length, 128)) {
            val representation = representations.item(index) as? Element ?: continue
            val adaptation = representation.parentNode as? Element ?: continue
            fun attr(name: String): String? = representation.getAttribute(name).ifBlank {
                adaptation.getAttribute(name)
            }.takeIf { it.isNotBlank() }
            val mime = attr("mimeType")
            val kind = when {
                mime?.startsWith("video/") == true || attr("contentType") == "video" -> StreamKind.VIDEO_ONLY
                mime?.startsWith("audio/") == true || attr("contentType") == "audio" -> StreamKind.AUDIO_ONLY
                else -> continue
            }
            val target = DashManifest.standaloneUrl(representation, base) ?: continue
            streams += MediaStream(target, kind, mimeType = mime, codec = attr("codecs"),
                width = attr("width")?.toIntOrNull()?.takeIf { it > 0 },
                height = attr("height")?.toIntOrNull()?.takeIf { it > 0 },
                bitrate = attr("bandwidth")?.toLongOrNull()?.takeIf { it > 0 },
                fps = attr("frameRate")?.let(::frameRate), qualityLabel = attr("FBQualityLabel"),
                contentLength = attr("FBContentLength")?.toLongOrNull()?.takeIf { it > 0 },
                rangePolicy = RangePolicy.HEADER, expiresAt = instagramExpiry(target))
        }
        val duration = Regex("PT(?:(\\d+(?:\\.\\d+)?)H)?(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)S)?")
            .matchEntire(root.getAttribute("mediaPresentationDuration"))?.let {
                it.groupValues[1].toDoubleOrNull().orZero() * 3600 +
                    it.groupValues[2].toDoubleOrNull().orZero() * 60 + it.groupValues[3].toDoubleOrNull().orZero()
            }?.takeIf { it > 0 && it.isFinite() }
        return Parsed(streams.distinctBy { it.kind to it.url }, duration, valid = representations.length > 0)
    }

    private fun frameRate(value: String): Double? {
        val parts = value.split('/')
        val numerator = parts[0].toDoubleOrNull() ?: return null
        val rate = if (parts.size == 2) numerator / (parts[1].toDoubleOrNull() ?: return null) else numerator
        return rate.takeIf { it > 0 && it.isFinite() }
    }

    private fun Double?.orZero(): Double = this ?: 0.0
}

internal fun instagramExpiry(url: HttpUrl): Long? = url.queryParameter("oe")?.takeIf {
    it.length in 1..16 && it.all { char -> char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F' }
}?.toLongOrNull(16)?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000)

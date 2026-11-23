package com.boz.platformdetector.download

import com.boz.platformdetector.extraction.DashManifest
import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.StreamKind
import okhttp3.HttpUrl
import org.w3c.dom.Element

/** Bounded VOD DASH. BaseURL, SegmentList and finite SegmentTemplate timelines/durations.
 * SegmentBase files already contain their initialization and media and are fetched once. */
object DashDownloadPlan {
    fun expand(xml: String, base: HttpUrl, manifest: MediaStream): List<TrackSource> {
        val family = SourceFamily()
        val root = DashManifest.parse(xml) ?: throw DownloadFailure("INVALID_DASH")
        if (root.getAttribute("type") == "dynamic") throw DownloadFailure("DASH_LIVE_UNSUPPORTED")
        if (root.getElementsByTagNameNS("*", "ContentProtection").length > 0) throw DownloadFailure("ENCRYPTED_DASH")
        if (root.getElementsByTagNameNS("*", "Period").length > 1) throw DownloadFailure("DASH_MULTIPERIOD")
        val reps = root.getElementsByTagNameNS("*", "Representation")
        if (reps.length > 128) throw DownloadFailure("MANIFEST_LIMIT")
        return (0 until reps.length).mapNotNull { index ->
            val rep = reps.item(index) as? Element ?: return@mapNotNull null
            val lineage = generateSequence(rep) { it.parentNode as? Element }.toList().asReversed()
            fun attr(name: String): String? = lineage.asReversed().firstNotNullOfOrNull {
                it.getAttribute(name).takeIf(String::isNotBlank)
            }
            val mime = attr("mimeType")
            val kind = when (attr("contentType") ?: mime?.substringBefore('/')) {
                "video" -> StreamKind.VIDEO_ONLY
                "audio" -> StreamKind.AUDIO_ONLY
                else -> return@mapNotNull null
            }
            var target = base
            lineage.forEach { element -> element.children("BaseURL").firstOrNull()?.textContent?.trim()?.let {
                target = HlsDownloadPlan.resolve(target, it)
            } }
            val stream = manifest.copy(url = target, kind = kind, mimeType = mime, codec = attr("codecs"),
                height = attr("height")?.toIntOrNull(), width = attr("width")?.toIntOrNull(),
                bitrate = attr("bandwidth")?.toLongOrNull(), inlineManifest = null)
            if (DownloadSelection.av1(stream.codec)) return@mapNotNull null
            val standalone = DashManifest.standaloneUrl(rep, base)
            if (standalone != null) return@mapNotNull TrackSource(stream.copy(url = standalone), family = family, credentialOrigin = manifest.url)
            val lists = lineage.flatMap { it.children("SegmentList") }
            val templates = lineage.flatMap { it.children("SegmentTemplate") }
            val resources = when {
                lists.isNotEmpty() -> segmentList(lists, target)
                templates.isNotEmpty() -> template(templates, target, rep, lineage)
                else -> return@mapNotNull null
            }
            TrackSource(stream, resources, family, manifest.url)
        }
    }

    private fun segmentList(lists: List<Element>, base: HttpUrl): List<SegmentResource> {
        val resources = mutableListOf<SegmentResource>()
        lists.asReversed().firstNotNullOfOrNull { it.children("Initialization").firstOrNull() }?.let {
            resources += SegmentResource(HlsDownloadPlan.resolve(base, it.getAttribute("sourceURL")), range(it.getAttribute("range")))
        }
        val segments = lists.asReversed().firstNotNullOfOrNull { it.children("SegmentURL").takeIf(List<Element>::isNotEmpty) }
            ?: throw DownloadFailure("INVALID_DASH")
        if (segments.size > HlsDownloadPlan.MAX_SEGMENTS) throw DownloadFailure("SEGMENT_LIMIT")
        segments.forEach { resources += SegmentResource(HlsDownloadPlan.resolve(base, it.getAttribute("media")), range(it.getAttribute("mediaRange"))) }
        return resources
    }

    private fun template(templates: List<Element>, base: HttpUrl, rep: Element, lineage: List<Element>): List<SegmentResource> {
        fun attr(name: String) = templates.asReversed().firstNotNullOfOrNull { it.getAttribute(name).takeIf(String::isNotBlank) }
        val media = attr("media") ?: throw DownloadFailure("DASH_TEMPLATE_UNSUPPORTED")
        val resources = mutableListOf<SegmentResource>()
        val id = rep.getAttribute("id")
        val bandwidth = rep.getAttribute("bandwidth")
        val timescale = attr("timescale")?.toLongOrNull() ?: 1L
        var number = attr("startNumber")?.toLongOrNull() ?: 1L
        if (timescale <= 0 || number < 0) throw DownloadFailure("INVALID_DASH")
        fun substitute(pattern: String, time: Long): HttpUrl {
            val dollar = '$'
            var value = pattern.replace("$dollar$dollar", "\u0001")
                .replace("${dollar}RepresentationID$dollar", id).replace("${dollar}Bandwidth$dollar", bandwidth)
            value = Regex("\\$(Number|Time)(?:%0([1-9][0-9]?)d)?\\$").replace(value) { match ->
                val digits = match.groupValues[2].toIntOrNull() ?: 0
                (if (match.groupValues[1] == "Number") number else time).toString().padStart(digits, '0')
            }
            if ('$' in value) throw DownloadFailure("DASH_TEMPLATE_UNSUPPORTED")
            return HlsDownloadPlan.resolve(base, value.replace('\u0001', '$'))
        }
        attr("initialization")?.let { resources += SegmentResource(substitute(it, 0)) }
        var count = 0
        fun add(time: Long) {
            if (++count > HlsDownloadPlan.MAX_SEGMENTS) throw DownloadFailure("SEGMENT_LIMIT")
            resources += SegmentResource(substitute(media, time))
            if (number == Long.MAX_VALUE) throw DownloadFailure("INVALID_DASH")
            number++
        }
        val timeline = templates.asReversed().firstNotNullOfOrNull { it.children("SegmentTimeline").firstOrNull() }
        if (timeline != null) {
            val entries = timeline.children("S")
            if (entries.size > HlsDownloadPlan.MAX_SEGMENTS) throw DownloadFailure("SEGMENT_LIMIT")
            var time = 0L
            entries.forEach { s ->
                time = s.getAttribute("t").takeIf(String::isNotBlank)?.toLongOrNull() ?: time
                val duration = s.getAttribute("d").toLongOrNull()?.takeIf { it > 0 } ?: throw DownloadFailure("INVALID_DASH")
                val repeats = s.getAttribute("r").takeIf(String::isNotBlank)?.toIntOrNull() ?: 0
                if (repeats !in 0 until HlsDownloadPlan.MAX_SEGMENTS) throw DownloadFailure("DASH_TEMPLATE_UNSUPPORTED")
                repeat(repeats + 1) {
                    add(time)
                    if (time > Long.MAX_VALUE - duration) throw DownloadFailure("INVALID_DASH")
                    time += duration
                }
            }
        } else {
            val duration = attr("duration")?.toLongOrNull()?.takeIf { it > 0 } ?: throw DownloadFailure("DASH_TEMPLATE_UNSUPPORTED")
            val seconds = lineage.firstNotNullOfOrNull { element ->
                val value = element.getAttribute(if (element.localName == "MPD") "mediaPresentationDuration" else "duration")
                isoDuration(value)
            } ?: throw DownloadFailure("DASH_TEMPLATE_UNSUPPORTED")
            val countValue = kotlin.math.ceil(seconds * timescale / duration)
            if (countValue <= 0 || countValue > HlsDownloadPlan.MAX_SEGMENTS) throw DownloadFailure("SEGMENT_LIMIT")
            repeat(countValue.toInt()) { index -> add(index.toLong() * duration) }
        }
        if (count == 0) throw DownloadFailure("INVALID_DASH")
        return resources
    }

    private fun range(value: String): ByteSlice? {
        if (value.isBlank()) return null
        val m = Regex("([0-9]+)-([0-9]+)").matchEntire(value) ?: throw DownloadFailure("INVALID_RANGE")
        val start = m.groupValues[1].toLongOrNull() ?: throw DownloadFailure("INVALID_RANGE")
        val end = m.groupValues[2].toLongOrNull() ?: throw DownloadFailure("INVALID_RANGE")
        if (end < start || end == Long.MAX_VALUE) throw DownloadFailure("INVALID_RANGE")
        return ByteSlice(start, end - start + 1)
    }

    private fun isoDuration(value: String): Double? = Regex("PT(?:(\\d+(?:\\.\\d+)?)H)?(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)S)?")
        .matchEntire(value)?.let { (it.groupValues[1].toDoubleOrNull() ?: 0.0) * 3600 +
            (it.groupValues[2].toDoubleOrNull() ?: 0.0) * 60 + (it.groupValues[3].toDoubleOrNull() ?: 0.0) }
        ?.takeIf { it > 0 && it.isFinite() }

    private fun Element.children(name: String): List<Element> = (0 until childNodes.length)
        .mapNotNull { childNodes.item(it) as? Element }.filter { it.localName == name }
}

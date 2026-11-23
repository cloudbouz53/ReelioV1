package com.boz.platformdetector.extraction.facebook

import com.boz.platformdetector.extraction.MediaStream
import com.boz.platformdetector.extraction.RangePolicy
import com.boz.platformdetector.extraction.StreamKind
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import okhttp3.HttpUrl
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** Literal, on-demand MPDs only. DTDs/entities are rejected before the XML parser sees them. */
internal object FacebookDash {
    fun streams(xml: String, manifestUrl: HttpUrl, hasRemoteManifest: Boolean): List<MediaStream> {
        if (xml.length > 1_048_576 || Regex("<!\\s*(?:DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(xml)) return emptyList()
        val root = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
            }
            factory.newDocumentBuilder().apply { setErrorHandler(DefaultHandler()) }
                .parse(InputSource(StringReader(xml))).documentElement
        } catch (_: SAXException) {
            return emptyList()
        } catch (_: ParserConfigurationException) {
            return emptyList()
        } catch (_: java.io.IOException) {
            return emptyList()
        }
        if (root.localName != "MPD") return emptyList()
        val representations = mutableListOf<MediaStream>()
        val nodes = root.getElementsByTagNameNS("*", "Representation")
        if (nodes.length > 256) return emptyList()
        for (i in 0 until nodes.length) {
            val representation = nodes.item(i) as? Element ?: continue
            val ancestors = generateSequence(representation) { it.parentNode as? Element }.toList().asReversed()
            if (ancestors.any { it.children("SegmentTemplate").isNotEmpty() || it.children("SegmentList").isNotEmpty() }) continue
            var base = manifestUrl
            var literalBase = false
            for (element in ancestors) {
                element.children("BaseURL").firstOrNull()?.textContent?.trim()?.let { value ->
                    val resolved = base.resolve(value)
                    if (resolved != null) { base = resolved; literalBase = true }
                }
            }
            if (!literalBase) continue
            fun attribute(name: String): String? = ancestors.asReversed().firstNotNullOfOrNull {
                it.getAttribute(name).takeIf(String::isNotBlank)
            }
            val mime = attribute("mimeType")
            val type = attribute("contentType") ?: mime?.substringBefore('/')
            val kind = when (type) {
                "video" -> StreamKind.VIDEO_ONLY
                "audio" -> StreamKind.AUDIO_ONLY
                else -> continue
            }
            val fps = attribute("frameRate")?.split('/')?.let { parts ->
                val numerator = parts[0].toDoubleOrNull()
                val denominator = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
                numerator?.div(denominator)?.takeIf { it.isFinite() && it > 0 }
            }
            representations += MediaStream(base, kind, mimeType = mime, codec = attribute("codecs"),
                width = attribute("width")?.toIntOrNull(), height = attribute("height")?.toIntOrNull(),
                bitrate = attribute("bandwidth")?.toLongOrNull(), fps = fps,
                qualityLabel = attribute("FBQualityLabel"), rangePolicy = RangePolicy.HEADER,
                expiresAt = facebookExpiry(base))
        }
        val expiry = if (hasRemoteManifest) facebookExpiry(manifestUrl)
            else representations.mapNotNull { it.expiresAt }.minOrNull()
        return listOf(MediaStream(manifestUrl, StreamKind.DASH_MANIFEST, mimeType = "application/dash+xml",
            inlineManifest = xml, expiresAt = expiry)) + representations
    }

    private fun Element.children(name: String): List<Element> = (0 until childNodes.length)
        .mapNotNull { childNodes.item(it) as? Element }.filter { it.localName == name }
}

internal fun facebookExpiry(url: HttpUrl): Long? = url.queryParameter("oe")?.toLongOrNull(16)
    ?.takeIf { it > 0 && it <= Long.MAX_VALUE / 1000 }?.times(1000)

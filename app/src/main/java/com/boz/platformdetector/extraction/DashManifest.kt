package com.boz.platformdetector.extraction

import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.HttpUrl
import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException

/** Bounded, offline DASH metadata parsing. No DTDs, entities or external resources. */
internal object DashManifest {
    fun parse(xml: String, maxChars: Int = 1_048_576): Element? {
        if (xml.length > maxChars || xml.contains("<!DOCTYPE", true) || xml.contains("<!ENTITY", true)) return null
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            factory.newDocumentBuilder().apply {
                setEntityResolver { _, _ -> InputSource(StringReader("")) }
                setErrorHandler(object : ErrorHandler {
                    override fun warning(exception: SAXParseException) = Unit
                    override fun error(exception: SAXParseException): Nothing = throw exception
                    override fun fatalError(exception: SAXParseException): Nothing = throw exception
                })
            }.parse(InputSource(StringReader(xml))).documentElement.takeIf { it.localName == "MPD" }
        } catch (_: Exception) {
            null
        }
    }

    fun firstStandalone(xml: String, base: HttpUrl): HttpUrl? {
        val root = parse(xml) ?: return null
        val representations = root.getElementsByTagNameNS("*", "Representation")
        for (index in 0 until minOf(representations.length, 128)) {
            val representation = representations.item(index) as? Element ?: continue
            standaloneUrl(representation, base)?.let { return it }
        }
        return null
    }

    /** Resolve MPD -> Period -> AdaptationSet -> Representation BaseURLs, excluding segmented tracks. */
    fun standaloneUrl(representation: Element, base: HttpUrl): HttpUrl? {
        val lineage = generateSequence(representation) { it.parentNode as? Element }.toList().asReversed()
        if (lineage.any { element -> children(element).any { it.localName in setOf("SegmentTemplate", "SegmentList") } }) return null
        val (target, hasBase) = resolvedBase(lineage, base) ?: return null
        return target.takeIf { hasBase && it.encodedPathSegments.lastOrNull()?.isNotEmpty() == true }
    }

    class Initialization(val url: HttpUrl, val offset: Long = 0, val length: Long? = null)

    /** Only literal initialization references, with the two representation-scoped substitutions. */
    fun firstInitialization(xml: String, base: HttpUrl): Initialization? {
        val root = parse(xml) ?: return null
        val representations = root.getElementsByTagNameNS("*", "Representation")
        for (index in 0 until minOf(representations.length, 128)) {
            val representation = representations.item(index) as? Element ?: continue
            val lineage = generateSequence(representation) { it.parentNode as? Element }.toList().asReversed()
            val target = resolvedBase(lineage, base)?.first ?: continue
            var initialization: String? = null
            var byteRange: String? = null
            for (element in lineage) {
                for (child in children(element)) {
                    if (child.localName == "SegmentTemplate" && child.hasAttribute("initialization")) {
                        initialization = child.getAttribute("initialization")
                        byteRange = null
                    }
                    if (child.localName == "SegmentList") {
                        children(child).firstOrNull { it.localName == "Initialization" }?.let {
                            initialization = it.getAttribute("sourceURL")
                            byteRange = it.getAttribute("range").takeIf(String::isNotBlank)
                        }
                    }
                }
            }
            var literal = initialization ?: continue
            for ((name, attribute) in listOf("RepresentationID" to "id", "Bandwidth" to "bandwidth")) {
                val token = "$" + name + "$"
                if (token in literal) {
                    val value = representation.getAttribute(attribute)
                    if (!Regex("[A-Za-z0-9_.-]+").matches(value)) { literal = "$"; break }
                    literal = literal.replace(token, value)
                }
            }
            if ('$' in literal || (literal.isBlank() && byteRange == null)) continue
            val url = target.resolve(literal)?.takeIf { it.username.isEmpty() && it.password.isEmpty() } ?: continue
            val range = byteRange
            if (range != null) {
                val match = Regex("([0-9]+)-([0-9]+)").matchEntire(range) ?: continue
                val start = match.groupValues[1].toLongOrNull() ?: continue
                val end = match.groupValues[2].toLongOrNull() ?: continue
                if (end < start || end == Long.MAX_VALUE) continue
                return Initialization(url, start, end - start + 1)
            }
            return Initialization(url)
        }
        return null
    }

    private fun children(element: Element): List<Element> = (0 until element.childNodes.length)
        .mapNotNull { element.childNodes.item(it) as? Element }

    private fun resolvedBase(lineage: List<Element>, base: HttpUrl): Pair<HttpUrl, Boolean>? {
        var target = base
        var hasBase = false
        for (element in lineage) {
            val literal = children(element).firstOrNull { it.localName == "BaseURL" }?.textContent?.trim()
            if (literal != null) {
                if (literal.isBlank()) return null
                target = target.resolve(literal) ?: return null
                if (target.username.isNotEmpty() || target.password.isNotEmpty()) return null
                hasBase = true
            }
        }
        return target to hasBase
    }
}

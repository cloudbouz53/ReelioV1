package com.boz.platformdetector.extraction

import okhttp3.HttpUrl

/** Literal HLS references only; parsing never performs IO or retains playlist text in summaries. */
internal object HlsManifest {
    class Resource(val url: HttpUrl, val variant: Boolean = false, val offset: Long = 0, val length: Long? = null)
    class Selection(val resource: Resource? = null, val failure: ValidationManifestFailure? = null)

    fun select(text: String, base: HttpUrl, allowVariant: Boolean): Selection {
        val lines = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t').lineSequence().map(String::trim).toList()
        if (lines.firstOrNull() != "#EXTM3U") return Selection(failure = ValidationManifestFailure.INVALID_MANIFEST)
        val master = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF:") }
        if (master >= 0) {
            if (!allowVariant) return Selection(failure = ValidationManifestFailure.NO_VARIANT)
            val uri = lines.drop(master + 1).firstOrNull { it.isNotEmpty() }
                ?.takeUnless { it.startsWith('#') }
            val url = uri?.let(base::resolve)?.takeIf(::usable)
                ?: return Selection(failure = ValidationManifestFailure.NO_VARIANT)
            return Selection(Resource(url, variant = true))
        }
        val map = lines.firstOrNull { it.startsWith("#EXT-X-MAP:") }
        if (map != null) {
            val attributes = attributes(map.substringAfter(':'))
            val url = attributes["URI"]?.let(base::resolve)?.takeIf(::usable)
                ?: return Selection(failure = ValidationManifestFailure.NO_SEGMENT)
            return ranged(url, attributes["BYTERANGE"])
        }
        val segmentIndex = lines.indexOfFirst { it.isNotEmpty() && !it.startsWith('#') }
        if (segmentIndex < 0) return Selection(failure = ValidationManifestFailure.NO_SEGMENT)
        val url = base.resolve(lines[segmentIndex])?.takeIf(::usable)
            ?: return Selection(failure = ValidationManifestFailure.NO_SEGMENT)
        val range = lines.take(segmentIndex).lastOrNull { it.startsWith("#EXT-X-BYTERANGE:") }
        return ranged(url, range?.substringAfter(':'))
    }

    private fun ranged(url: HttpUrl, range: String?): Selection {
        if (range == null) return Selection(Resource(url))
        val match = Regex("([0-9]+)(?:@([0-9]+))?").matchEntire(range)
            ?: return Selection(failure = ValidationManifestFailure.INVALID_BYTE_RANGE)
        val length = match.groupValues[1].toLongOrNull()?.takeIf { it > 0 }
            ?: return Selection(failure = ValidationManifestFailure.INVALID_BYTE_RANGE)
        val offset = if (match.groupValues[2].isEmpty()) 0L else match.groupValues[2].toLongOrNull()
            ?: return Selection(failure = ValidationManifestFailure.INVALID_BYTE_RANGE)
        if (offset > Long.MAX_VALUE - length) return Selection(failure = ValidationManifestFailure.INVALID_BYTE_RANGE)
        return Selection(Resource(url, offset = offset, length = length))
    }

    private fun usable(url: HttpUrl): Boolean = url.username.isEmpty() && url.password.isEmpty()

    private fun attributes(value: String): Map<String, String> =
        Regex("([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]*))(?:,|$)").findAll(value)
            .associate { it.groupValues[1] to if (it.groups[2] != null) it.groupValues[2] else it.groupValues[3] }
}

package com.boz.platformdetector.extraction

import okhttp3.HttpUrl

/** Removes user info, query and fragment, retaining at most three path segments.
 * Long, token-like, encoded and IP-shaped segments are redacted; omitted segments use `/...`.
 * Never pass raw signed URLs to a logger.
 */
object UrlSanitizer {
    private val ipv4 = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")
    private val hexToken = Regex("""[A-Fa-f0-9]{16,}""")
    private val token = Regex("""[A-Za-z0-9_-]{24,}""")

    /** Model summaries expose only the sanitized origin; even short path segments may be secrets. */
    internal fun origin(url: HttpUrl): String = safe(url.newBuilder().encodedPath("/").build())

    fun safe(url: HttpUrl): String {
        val segments = url.encodedPathSegments
        val path = segments.take(3).joinToString("/", prefix = "/") { segment ->
            if (segment.length > 40 || segment.any { it == '=' || it == '%' || it == ':' } ||
                ipv4.matches(segment) || hexToken.matches(segment) ||
                (token.matches(segment) && segment.any { it in 'A'..'Z' } && segment.any { it in '0'..'9' })) {
                "[redacted]"
            } else segment
        }
        val suffix = if (segments.size > 3) "/..." else ""
        val host = if (':' in url.host) "[${url.host}]" else url.host
        return "${url.scheme}://$host$path$suffix"
    }
}

/** Safe structured telemetry, with durations in milliseconds. */
data class ExtractionDiagnostics(
    val platform: Platform? = null,
    val strategy: String? = null,
    val requestCount: Int = 0,
    val redirectCount: Int = 0,
    val extractionMs: Long = 0,
    val parseMs: Long = 0,
    val challengeMs: Long = 0,
    val jsMs: Long = 0,
    val streamCount: Int = 0,
    val selectedStream: String? = null,
    val validationMs: Long = 0,
    val failureCategory: ErrorCategory? = null,
    val extras: Map<String, String> = emptyMap(),
) {
    override fun toString(): String = "ExtractionDiagnostics(platform=$platform, requestCount=$requestCount, " +
        "redirectCount=$redirectCount, extractionMs=$extractionMs, streamCount=$streamCount, " +
        "failureCategory=$failureCategory, selectedStream=<redacted>, extras=<redacted:${extras.size}>)"
}

/** Optional sink. The engine supplies sanitized snapshots only. */
fun interface ExtractionLogger {
    fun log(diagnostics: ExtractionDiagnostics)
}

/** Per-extraction, thread-safe recorder. Use only the documented safe extra keys. */
class DiagnosticsRecorder(val platform: Platform? = null) {
    companion object {
        /** Keys permitted in diagnostics and live metrics. Values must match
         * `[A-Za-z0-9_. -]{1,64}`; never put credentials or raw visitorData in them.
         */
        val SAFE_EXTRA_KEYS: Set<String> = java.util.Collections.unmodifiableSet(setOf(
            "visitorDataCache", "client", "clientsTried", "jsInvoked", "directFormats",
            "cipherFormats", "sabrOnlyFormats", "playability", "challengePresent",
            "powIterations", "cookieBoundValidation", "noCookieStatus", "payloadSource",
            "targetMatched", "httpMs", "rangeIgnored",
        ))
    }

    private var data = ExtractionDiagnostics(platform = platform)

    @Synchronized fun request() { data = data.copy(requestCount = data.requestCount + 1) }
    @Synchronized fun redirect() { data = data.copy(redirectCount = data.redirectCount + 1) }
    @Synchronized internal fun http(milliseconds: Long) {
        val total = (data.extras["httpMs"]?.toLongOrNull() ?: 0L) + milliseconds.coerceAtLeast(0)
        data = data.copy(extras = data.extras + ("httpMs" to total.toString()))
    }
    @Synchronized fun strategy(value: String) { if (SAFE_TOKEN_PATTERN.matches(value)) data = data.copy(strategy = value) }
    @Synchronized fun parse(milliseconds: Long) { data = data.copy(parseMs = data.parseMs + milliseconds.coerceAtLeast(0)) }
    @Synchronized fun challenge(milliseconds: Long) { data = data.copy(challengeMs = data.challengeMs + milliseconds.coerceAtLeast(0)) }
    @Synchronized fun js(milliseconds: Long) { data = data.copy(jsMs = data.jsMs + milliseconds.coerceAtLeast(0)) }
    @Synchronized fun validation(milliseconds: Long) { data = data.copy(validationMs = data.validationMs + milliseconds.coerceAtLeast(0)) }
    @Synchronized fun extra(key: String, value: String) {
        if (key in SAFE_EXTRA_KEYS && SAFE_TOKEN_PATTERN.matches(value)) {
            data = data.copy(extras = data.extras + (key to value))
        }
    }
    @Synchronized fun finish(milliseconds: Long, streams: List<MediaStream>, failure: ErrorCategory? = null) {
        data = data.copy(extractionMs = milliseconds, streamCount = streams.size,
            selectedStream = streams.firstOrNull()?.url?.let(UrlSanitizer::safe), failureCategory = failure)
    }
    @Synchronized fun snapshot(): ExtractionDiagnostics = data.copy(extras = data.extras.toMap())
}

/** Shared bounded token policy for diagnostic values and platform failure detail. */
internal val SAFE_TOKEN_PATTERN = Regex("[A-Za-z0-9_. -]{1,64}")

internal fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000

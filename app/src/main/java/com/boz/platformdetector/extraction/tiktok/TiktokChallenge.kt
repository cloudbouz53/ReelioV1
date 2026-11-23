package com.boz.platformdetector.extraction.tiktok

import com.boz.platformdetector.extraction.DiagnosticsRecorder
import com.boz.platformdetector.extraction.ErrorCategory
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Cookie
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/** Bounded HTML attribute reader. It does not execute or interpret challenge JavaScript. */
internal object TiktokHtml {
    private val tags = Regex("<[A-Za-z][^>]{0,65536}>")
    private val attributes = Regex("([A-Za-z_:][A-Za-z0-9_:.-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))")
    fun attributesForId(html: String, id: String): Map<String, String>? = tags.findAll(html).map { tag ->
        attributes.findAll(tag.value).associate {
            it.groupValues[1].lowercase() to (it.groups[2]?.value ?: it.groups[3]?.value ?: it.groupValues[4])
        }
    }.firstOrNull { it["id"] == id }
    fun challengePresent(html: String) = attributesForId(html, "cs") != null ||
        attributesForId(html, "wci") != null || html.contains("Please wait...", ignoreCase = true) ||
        ("__UNIVERSAL_DATA_FOR_REHYDRATION__" !in html && html.contains("SlardarWAF"))
}

internal data class TiktokChallenge(
    val payload: JsonObject,
    val prefix: ByteArray,
    val expected: ByteArray,
    val cookieName: String,
    val originalRequestCookie: Pair<String, String>?,
) {
    override fun toString(): String = "TiktokChallenge(payload=<redacted>, prefixBytes=${prefix.size}, " +
        "digestBytes=${expected.size}, cookies=<redacted>)"

    companion object {
        fun parse(html: String): TiktokChallenge {
            val encoded = TiktokHtml.attributesForId(html, "cs")?.get("class")
                ?: tiktokFailure(ErrorCategory.CHALLENGE_REQUIRED, "unsupported-challenge")
            val cookieName = TiktokHtml.attributesForId(html, "wci")?.get("class")
                ?: tiktokFailure(ErrorCategory.CHALLENGE_REQUIRED, "unsupported-cookie-variant")
            if (!Regex("[A-Za-z0-9_-]{1,128}").matches(cookieName)) malformed()
            val bytes = encoded.decodeBase64() ?: malformed()
            val payload = try { Json.parseToJsonElement(bytes.utf8()) as? JsonObject ?: malformed() }
                catch (_: SerializationException) { malformed() }
            val version = payload["v"] as? JsonObject ?: malformed()
            fun decode(key: String): ByteArray = ((version[key] as? JsonPrimitive)?.contentOrNull
                ?.decodeBase64() ?: malformed()).toByteArray()
            val prefix = decode("a")
            val digest = decode("c")
            if (prefix.isEmpty() || prefix.size > 16_384 || digest.size != 32) malformed()
            val originalName = TiktokHtml.attributesForId(html, "rci")?.get("class")
            // An explicitly empty original-request cookie must still replace a stale session value.
            val originalValue = TiktokHtml.attributesForId(html, "rs")?.get("class")
            val original = if (originalName != null && originalValue != null) {
                if (!Regex("[A-Za-z0-9_-]{1,128}").matches(originalName) ||
                    !Regex("[A-Za-z0-9_+/=.-]{0,4096}").matches(originalValue)) malformed()
                originalName to originalValue
            } else null
            return TiktokChallenge(payload, prefix, digest, cookieName, original)
        }
        private fun malformed(): Nothing = tiktokFailure(ErrorCategory.CHALLENGE_FAILED, "malformed-payload")
    }

    /** Same compact JSON object, adding d = base64(ASCII decimal answer), then base64(UTF-8 JSON). */
    fun cookies(answer: Int, now: Long = System.currentTimeMillis()): List<Cookie> {
        val answer64 = answer.toString().toByteArray(Charsets.US_ASCII).toByteString().base64()
        val value = JsonObject(payload + ("d" to JsonPrimitive(answer64))).toString()
            .toByteArray(Charsets.UTF_8).toByteString().base64()
        fun cookie(name: String, data: String) = Cookie.Builder().name(name).value(data)
            .domain("tiktok.com").path("/").secure().expiresAt(now + 120_000).build()
        return listOf(cookie(cookieName, value)) + listOfNotNull(originalRequestCookie?.let { cookie(it.first, it.second) })
    }
}

internal class TiktokPowSolver(
    private val maxNonce: Int = 1_000_000,
    private val timeoutMs: Long = 5_000,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    init { require(maxNonce in 0..1_000_000); require(timeoutMs >= 0) }

    suspend fun solve(challenge: TiktokChallenge, recorder: DiagnosticsRecorder): Int = withContext(Dispatchers.Default) {
        val started = nanoTime()
        var iterations = 0
        val base = MessageDigest.getInstance("SHA-256").apply { update(challenge.prefix) }
        // Most providers can clone SHA-256 state. The fallback remains API 24 safe.
        val clonable = try { base.clone(); true } catch (_: CloneNotSupportedException) { false }
        val fallback = if (clonable) null else MessageDigest.getInstance("SHA-256")
        try {
            for (nonce in 0..maxNonce) {
                if (nonce % 256 == 0) {
                    currentCoroutineContext().ensureActive()
                    if ((nanoTime() - started) / 1_000_000 >= timeoutMs) {
                        tiktokFailure(ErrorCategory.CHALLENGE_FAILED, "timeout")
                    }
                }
                val digest = if (clonable) base.clone() as MessageDigest else fallback!!.apply {
                    reset(); update(challenge.prefix)
                }
                val result = digest.digest(nonce.toString().toByteArray(Charsets.US_ASCII))
                iterations++
                if (MessageDigest.isEqual(result, challenge.expected)) {
                    currentCoroutineContext().ensureActive()
                    if ((nanoTime() - started) / 1_000_000 >= timeoutMs) {
                        tiktokFailure(ErrorCategory.CHALLENGE_FAILED, "timeout")
                    }
                    return@withContext nonce
                }
            }
            currentCoroutineContext().ensureActive()
            if ((nanoTime() - started) / 1_000_000 >= timeoutMs) {
                tiktokFailure(ErrorCategory.CHALLENGE_FAILED, "timeout")
            }
            tiktokFailure(ErrorCategory.CHALLENGE_FAILED, "not-found-within-bound")
        } finally {
            recorder.extra("powIterations", iterations.toString())
        }
    }
}

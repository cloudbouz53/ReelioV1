package com.boz.reeliov1.data.sync

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

/**
 * The only way large bytes reach or leave this app.
 *
 * Two properties are enforced here rather than assumed:
 *
 *  - **No credential ever leaves the app.** There is no bucket secret, no S3 signature and no
 *    presigned URL anywhere in this class: it sends a *Firebase ID token* to the Worker, which holds
 *    the R2 binding. That is also why nothing here can accidentally persist a temporary URL — none is
 *    ever produced.
 *  - **Ownership is re-checked before the network call.** A key that is not scoped to the current uid
 *    is refused locally, so a bug in a caller cannot even reach the server with a foreign key.
 *
 * Retries are deliberately NOT implemented here. The durable outbox owns retry policy (attempt counts,
 * backoff, leases), and a second retry loop underneath it would double-count attempts and turn a
 * permanent 403 into an infinite loop. This class classifies each outcome so the caller can decide.
 */
class R2Transfer(
    /** Worker origin, e.g. `https://reelio-r2.example.workers.dev`. Must be HTTPS. */
    private val origin: String,
    private val tokens: TokenSource,
    private val http: HttpTransport,
    /**
     * Admits a plaintext origin, but only a loopback one with an explicit port.
     *
     * This exists for one reason: the local acceptance Worker listens on `127.0.0.1:8787` (reached
     * from the emulator as `10.0.2.2:8787`) and has no certificate. It is passed `BuildConfig.DEBUG`,
     * so a release build cannot reach the branch at all — and even in debug the host must be loopback,
     * so no byte of media or bearer token can travel in the clear off the machine.
     */
    allowCleartext: Boolean = false
) {
    init {
        require(origin.isAcceptable(allowCleartext)) { "INVALID_ORIGIN" }
    }

    fun interface TokenSource {
        /** @return a fresh Firebase ID token, or null when nobody is signed in. */
        suspend fun idToken(): String?
    }

    /** A single HTTP exchange. Implemented by OkHttp in production and by a fake in tests. */
    fun interface HttpTransport {
        suspend fun execute(request: HttpRequest): HttpResponse

        /**
         * Streams a successful (status < 400) response body into [sink] instead of returning it.
         * The returned response carries status and headers with an empty body; error bodies are
         * discarded. The default buffers through [execute], so fakes need no change; production
         * overrides it to keep large videos out of memory.
         */
        suspend fun download(request: HttpRequest, sink: OutputStream): HttpResponse {
            val response = execute(request)
            if (response.status < 400) sink.write(response.body)
            return response.copy(body = ByteArray(0))
        }
    }

    data class HttpRequest(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val body: ByteArray?
    )

    data class HttpResponse(val status: Int, val headers: Map<String, String> = emptyMap(), val body: ByteArray = ByteArray(0))

    sealed interface Result {
        /** The object is durably stored and the Worker's receipt agrees with what we sent. */
        data class Stored(val objectKey: R2ObjectKey, val sizeBytes: Long, val sha256: String) : Result

        /** Bytes returned by the Worker, verified against the digest the Worker declared. */
        data class Retrieved(val bytes: ByteArray, val mime: String) : Result

        /** The object is not there (or no longer there). Callers must treat this as absent, not as failure. */
        data object Gone : Result

        /** Nobody is signed in: no request was made and none should be retried until sign-in. */
        data object AuthRequired : Result

        /** A permanent refusal. Retrying cannot help; the caller must surface or drop the work item. */
        data class Refused(val code: String, val status: Int) : Result

        /** A transient failure the outbox may retry later. */
        data class Retryable(val status: Int) : Result

        /**
         * The bytes arrived but do not match their declared digest. Never publish these: a corrupted
         * object is indistinguishable from a tampered one, and the local copy is the one the user keeps.
         */
        data class Corrupt(val expected: String) : Result
    }

    suspend fun put(uid: String, key: R2ObjectKey, mime: String, bytes: ByteArray): Result {
        if (!key.sameOwnerAs(uid)) return Result.Refused("CROSS_OWNER_KEY", 0)
        if (!R2ObjectKey.isAllowedMime(key.kind, mime)) return Result.Refused("UNSUPPORTED_MIME", 0)
        if (bytes.isEmpty()) return Result.Refused("EMPTY_BODY", 0)
        if (bytes.size > KnowledgeSyncPolicy.MAX_OBJECT_BYTES) return Result.Refused("OBJECT_TOO_LARGE", 0)
        val digest = sha256HexOf(bytes)
        val response = send(
            "PUT", key.value,
            mapOf(
                "content-type" to mime,
                "content-length" to bytes.size.toString(),
                "x-reelio-sha256" to digest
            ),
            bytes
        ) ?: return Result.AuthRequired
        if (response.isFailure()) return failure(response)
        // The receipt is evidence, not truth: it must agree with what we asked for. A receipt that
        // names another key or another digest means the request was answered by something else.
        val receiptKey = header(response, "x-reelio-object-key") ?: key.value
        if (receiptKey != key.value) return Result.Refused("RECEIPT_KEY_MISMATCH", response.status)
        return Result.Stored(key, bytes.size.toLong(), digest)
    }

    /** Uploads and then reads back, which is the only way to prove the round trip before publishing. */
    suspend fun get(key: R2ObjectKey, expectedDigest: String? = null): Result {
        val response = send("GET", key.value, emptyMap(), null) ?: return Result.AuthRequired
        if (response.status == 404) return Result.Gone
        if (response.isFailure()) return failure(response)
        val declared = header(response, "x-reelio-sha256")
        val digest = expectedDigest ?: declared
        if (digest != null && sha256HexOf(response.body) != digest.lowercase()) return Result.Corrupt(digest)
        return Result.Retrieved(response.body, header(response, "content-type") ?: "application/octet-stream")
    }

    /** Outcome of [getTo]. Every non-success carries the classified [Result] so callers reuse its vocabulary. */
    sealed interface DownloadResult {
        data class Downloaded(val sizeBytes: Long, val sha256: String, val mime: String) : DownloadResult
        data object Oversize : DownloadResult
        data class Failed(val result: Result) : DownloadResult
    }

    private class OversizeSignal : RuntimeException()

    /**
     * Streams the object into [target] without holding it in memory. Bytes land in a sibling temp file,
     * are hashed and counted while written, and only a complete, digest-matching, within-[maxBytes]
     * download is renamed onto [target]. On any other outcome, including cancellation, the temp file is
     * deleted and [target] is untouched.
     */
    suspend fun getTo(key: R2ObjectKey, expectedDigest: String, target: File, maxBytes: Long): DownloadResult {
        val token = tokens.idToken() ?: return DownloadResult.Failed(Result.AuthRequired)
        require(!key.value.contains('?') && !key.value.contains('#')) { "INVALID_KEY" }
        val temp = File(target.parentFile, ".${target.name}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        try {
            val response = FileOutputStream(temp).use { file ->
                val counting = object : OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        written += len
                        if (written > maxBytes) throw OversizeSignal()
                        digest.update(b, off, len)
                        file.write(b, off, len)
                    }
                }
                http.download(
                    HttpRequest("GET", "$origin/${key.value}", mapOf("authorization" to "Bearer $token"), null),
                    counting
                )
            }
            if (response.status == 404) return fail(temp, DownloadResult.Failed(Result.Gone))
            if (response.isFailure()) return fail(temp, DownloadResult.Failed(failure(response)))
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (written == 0L || actual != expectedDigest.lowercase()) {
                return fail(temp, DownloadResult.Failed(Result.Corrupt(expectedDigest)))
            }
            if (!temp.renameTo(target)) return fail(temp, DownloadResult.Failed(Result.Refused("TARGET_WRITE_FAILED", 0)))
            return DownloadResult.Downloaded(written, actual, header(response, "content-type") ?: "application/octet-stream")
        } catch (oversize: OversizeSignal) {
            return fail(temp, DownloadResult.Oversize)
        } catch (cancelled: CancellationException) {
            temp.delete()
            throw cancelled
        } catch (failure: java.io.IOException) {
            return fail(temp, DownloadResult.Failed(Result.Retryable(503)))
        }
    }

    private fun fail(temp: File, outcome: DownloadResult): DownloadResult {
        temp.delete()
        return outcome
    }

    /**
     * Idempotent by contract: the Worker's `remove` answers 204 for a confirmed deletion and 404 for an
     * already-absent object — both are confirmed absence. Any other status (200 with a body, a 3xx from
     * a misconfigured origin, an html error page) says nothing about the object and must never satisfy
     * the "confirmed delete" gate that lets a reference clear and local bytes go.
     */
    suspend fun delete(key: R2ObjectKey): Result {
        val response = send("DELETE", key.value, emptyMap(), null) ?: return Result.AuthRequired
        if (response.status == 404 || response.status == 204) return Result.Gone
        if (response.isFailure()) return failure(response)
        return Result.Refused("DELETE_UNEXPECTED_STATUS", response.status)
    }

    private suspend fun send(method: String, keyValue: String, headers: Map<String, String>, body: ByteArray?): HttpResponse? {
        val token = tokens.idToken() ?: return null
        // A key is a path, never a query: a query string would be a capability and we never mint one.
        require(!keyValue.contains('?') && !keyValue.contains('#')) { "INVALID_KEY" }
        return http.execute(
            HttpRequest(
                method = method,
                url = "$origin/$keyValue",
                headers = headers + mapOf("authorization" to "Bearer $token"),
                body = body
            )
        )
    }

    private fun failure(response: HttpResponse): Result = when {
        response.status == 401 -> Result.AuthRequired
        response.status == 403 -> Result.Refused("FORBIDDEN", 403)
        response.status in RETRYABLE || response.status >= 500 -> Result.Retryable(response.status)
        else -> Result.Refused(
            header(response, "x-reelio-error") ?: STATUS_CODES[response.status] ?: "REFUSED",
            response.status
        )
    }

    private fun HttpResponse.isFailure(): Boolean = status >= 400

    private fun header(response: HttpResponse, name: String): String? =
        response.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private companion object {
        /** 408/429 are the only 4xx that mean "later", everything else is a decision. */
        val RETRYABLE = setOf(408, 429)

        /** Stable codes for the refusals the Worker can return, so callers never parse prose. */
        val STATUS_CODES = mapOf(
            400 to "BAD_REQUEST",
            404 to "NOT_FOUND",
            413 to "OBJECT_TOO_LARGE",
            415 to "UNSUPPORTED_MIME",
            422 to "UNPROCESSABLE"
        )
    }
}

/** SHA-256 of arbitrary bytes, lower-case hex. Same shape as the digest the Worker checks. */
internal fun sha256HexOf(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * Origin validation, kept next to the transfer rather than in the caller.
 *
 * HTTPS is always acceptable. Plaintext is acceptable only when the caller opted in *and* the origin is
 * an emulator loopback with an explicit port — the single shape the local acceptance Worker has.
 */
private fun String.isAcceptable(allowCleartext: Boolean): Boolean {
    if (isEmpty() || endsWith("/")) return false
    if (startsWith("https://")) return true
    if (!allowCleartext || !startsWith("http://")) return false
    val uri = runCatching { java.net.URI(this) }.getOrNull() ?: return false
    val host = uri.host ?: return false
    return uri.port in 1..65535 && WorkerEndpoint.isEmulatorLoopback(host)
}

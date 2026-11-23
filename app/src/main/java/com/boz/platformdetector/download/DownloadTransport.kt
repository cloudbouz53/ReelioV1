package com.boz.platformdetector.download

import com.boz.platformdetector.extraction.PlatformSession
import com.boz.platformdetector.extraction.RangePolicy
import com.boz.platformdetector.extraction.RedirectPolicy
import com.boz.platformdetector.extraction.RequestContext
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

data class ByteSlice(val offset: Long, val length: Long) {
    init { require(offset >= 0 && length > 0 && offset <= Long.MAX_VALUE - length) }
    val header: String get() = "bytes=$offset-${offset + length - 1}"
}

object RangeChunks {
    const val SIZE = 10L * 1024 * 1024
    fun next(offset: Long, total: Long? = null, size: Long = SIZE): ByteSlice {
        require(size > 0 && offset >= 0 && (total == null || total > offset))
        return ByteSlice(offset, minOf(size, total?.minus(offset) ?: size))
    }
}

/** Derived client retains the extraction session's jar, pool and dispatcher. Body consumption is
 * attached to cancellation, including after response headers arrive. No requests are logged. */
class DownloadTransport(session: PlatformSession, private val chunkSize: Long = RangeChunks.SIZE) {
    private val client = session.client.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(30, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
        .build()

    suspend fun <T> read(url: HttpUrl, context: RequestContext, slice: ByteSlice? = null, credentialOrigin: HttpUrl = url,
        consume: (Response, HttpUrl) -> T): T {
        if (credentialOrigin.isHttps && !url.isHttps) throw DownloadFailure("REDIRECT_FAILURE")
        var request = context.applyTo(Request.Builder().url(url)).removeHeader("Range")
            .header("Accept-Encoding", "identity").get().apply { slice?.let { header("Range", it.header) } }.build()
        if (!RedirectPolicy.keepsMediaCredentials(credentialOrigin, url)) {
            request = request.newBuilder().removeHeader("Cookie").removeHeader("Authorization").removeHeader("Proxy-Authorization").build()
        }
        val visited = mutableSetOf<HttpUrl>()
        repeat(6) { hop ->
            currentCoroutineContext().ensureActive()
            if (!visited.add(request.url.newBuilder().fragment(null).build())) throw DownloadFailure("REDIRECT_FAILURE")
            sealedRead(request) { response ->
                if (response.code !in setOf(301, 302, 303, 307, 308)) {
                    ReadResult.Value(consume(response, request.url))
                } else {
                    if (hop == 5) throw DownloadFailure("REDIRECT_FAILURE")
                    val next = response.header("Location")?.let(request.url::resolve)
                        ?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
                        ?: throw DownloadFailure("REDIRECT_FAILURE")
                    if (request.url.isHttps && !next.isHttps) throw DownloadFailure("REDIRECT_FAILURE")
                    val builder = request.newBuilder().url(next)
                    if (!RedirectPolicy.keepsMediaCredentials(credentialOrigin, next)) {
                        builder.removeHeader("Cookie").removeHeader("Authorization").removeHeader("Proxy-Authorization")
                    }
                    ReadResult.Redirect(builder.build())
                }
            }.let { result ->
                when (result) {
                    is ReadResult.Value -> return result.value
                    is ReadResult.Redirect -> request = result.request
                }
            }
        }
        throw DownloadFailure("REDIRECT_FAILURE")
    }

    private sealed interface ReadResult<out T> {
        class Value<T>(val value: T) : ReadResult<T>
        class Redirect(val request: Request) : ReadResult<Nothing>
    }

    private suspend fun <T> sealedRead(request: Request, consume: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resumeWith(Result.failure(e)) }
                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching { response.use(consume) })
                }
            })
        }

    suspend fun text(url: HttpUrl, context: RequestContext, credentialOrigin: HttpUrl = url): Pair<String, HttpUrl> {
        val coroutine = currentCoroutineContext()
        return read(url, context, credentialOrigin = credentialOrigin) { response, resolved ->
            checkHttp(response)
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val input = response.body.byteStream()
            while (true) {
                coroutine.ensureActive()
                val count = input.read(buffer, 0, minOf(buffer.size, 1_048_577 - output.size()))
                if (count < 0) break
                output.write(buffer, 0, count)
                if (output.size() > 1_048_576) throw DownloadFailure("MANIFEST_TOO_LARGE")
            }
            output.toString("UTF-8") to resolved
        }
    }

    suspend fun download(url: HttpUrl, context: RequestContext, policy: RangePolicy, file: File,
        credentialOrigin: HttpUrl = url,
        progress: (Long, Long?) -> Unit = { _, _ -> }) {
        val coroutine = currentCoroutineContext()
        RandomAccessFile(file, "rw").use { output ->
            output.setLength(0)
            var offset = 0L
            var total: Long? = null
            repeat(10_000) {
                coroutine.ensureActive()
                val slice = if (policy == RangePolicy.NONE) null else RangeChunks.next(offset, total, chunkSize)
                val finished = read(url, context, slice, credentialOrigin) { response, _ ->
                    if (response.code == 416 && slice != null && offset > 0 && total == null) {
                        val size = Regex("bytes \\*/([0-9]+)", RegexOption.IGNORE_CASE)
                            .matchEntire(response.header("Content-Range").orEmpty())?.groupValues?.get(1)?.toLongOrNull()
                        if (size == offset) {
                            progress(offset, offset)
                            return@read true
                        }
                    }
                    checkHttp(response)
                    val body = response.body
                    val length = body.contentLength().takeIf { it >= 0 }
                    val expected: Long?
                    if (response.code == 206) {
                        if (slice == null) throw DownloadFailure("INVALID_RANGE")
                        val range = contentRange(response)
                        if (range.first != offset || range.second >= offset + slice.length) throw DownloadFailure("INVALID_RANGE")
                        if (total != null && range.third != null && total != range.third) throw DownloadFailure("INVALID_RANGE")
                        total = range.third ?: total
                        expected = range.second - range.first + 1
                        if (length != null && length != expected) throw DownloadFailure("INVALID_RANGE")
                    } else {
                        // A 200 is the whole body. Restart in place if range support disappears.
                        // Consume this response once; never append full content after old chunks.
                        output.setLength(0)
                        output.seek(0)
                        offset = 0
                        total = length
                        expected = length
                    }
                    var used = 0L
                    val buffer = ByteArray(64 * 1024)
                    val input = body.byteStream()
                    while (true) {
                        coroutine.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        used += count
                        if (expected != null && used > expected) throw DownloadFailure("INVALID_RANGE")
                        output.write(buffer, 0, count)
                        progress(offset + used, total)
                    }
                    if (used == 0L || (expected != null && expected != used)) throw DownloadFailure("TRUNCATED_MEDIA")
                    offset += used
                    response.code == 200 || offset == total || (total == null && slice != null && used < slice.length)
                }
                if (finished) return
            }
            throw DownloadFailure("REQUEST_LIMIT")
        }
    }

    /** Byte ranges in manifests are exact resources. A server ignoring Range is sliced locally. */
    suspend fun segments(resources: List<SegmentResource>, context: RequestContext, file: File,
        credentialOrigin: HttpUrl = resources.first().url,
        progress: (Long, Long?) -> Unit) {
        val coroutine = currentCoroutineContext()
        file.outputStream().use { output ->
            var used = 0L
            val total = if (resources.all { it.slice != null }) resources.sumOf { it.slice!!.length } else null
            resources.forEach { resource ->
                read(resource.url, context, resource.slice, credentialOrigin) { response, _ ->
                    checkHttp(response)
                    val input = response.body.byteStream()
                    val slice = resource.slice
                    if (response.code == 206) {
                        val range = contentRange(response)
                        if (slice == null || range.first != slice.offset || range.second != slice.offset + slice.length - 1)
                            throw DownloadFailure("INVALID_RANGE")
                    } else if (slice != null) {
                        discard(input, slice.offset) { coroutine.ensureActive() }
                    }
                    val expected = slice?.length ?: response.body.contentLength().takeIf { it >= 0 }
                    var copied = 0L
                    val buffer = ByteArray(64 * 1024)
                    while (expected == null || copied < expected) {
                        coroutine.ensureActive()
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), expected?.minus(copied) ?: buffer.size.toLong()).toInt())
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        copied += count
                        used += count
                        progress(used, total)
                    }
                    if (copied == 0L || (expected != null && copied != expected)) throw DownloadFailure("TRUNCATED_MEDIA")
                }
            }
        }
    }

    private fun discard(input: InputStream, count: Long, check: () -> Unit) {
        var remaining = count
        val buffer = ByteArray(8192)
        while (remaining > 0) {
            check()
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw DownloadFailure("TRUNCATED_MEDIA")
            remaining -= read
        }
    }

    private fun contentRange(response: Response): Triple<Long, Long, Long?> {
        val match = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)", RegexOption.IGNORE_CASE)
            .matchEntire(response.header("Content-Range").orEmpty()) ?: throw DownloadFailure("INVALID_RANGE")
        val start = match.groupValues[1].toLongOrNull() ?: throw DownloadFailure("INVALID_RANGE")
        val end = match.groupValues[2].toLongOrNull() ?: throw DownloadFailure("INVALID_RANGE")
        val total = if (match.groupValues[3] == "*") null else match.groupValues[3].toLongOrNull() ?: throw DownloadFailure("INVALID_RANGE")
        if (start > end || end == Long.MAX_VALUE || (total != null && end >= total)) throw DownloadFailure("INVALID_RANGE")
        return Triple(start, end, total)
    }

    private fun checkHttp(response: Response) {
        if (response.code != 200 && response.code != 206) throw DownloadFailure("HTTP_${response.code}")
    }
}

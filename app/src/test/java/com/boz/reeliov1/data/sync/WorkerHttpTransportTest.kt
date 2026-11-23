package com.boz.reeliov1.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regression tests for the HTTP shape [WorkerHttpTransport] produces.
 *
 * These exist because a fake transport that only inspects the key and the bytes cannot notice a wrong
 * `content-type`, and the Worker rejects anything outside its closed MIME set with 415. The real
 * failure: every upload left the device as `application/octet-stream`, so no object could ever be
 * stored — a defect that only an end-to-end run against the real Worker exposed.
 */
class WorkerHttpTransportTest {

    private val transport = WorkerHttpTransport()

    private fun request(
        method: String,
        headers: Map<String, String>,
        body: ByteArray?
    ) = R2Transfer.HttpRequest(method = method, url = "https://worker.test/u/x/content/a.txt", headers = headers, body = body)

    @Test
    fun `an upload keeps the media type the transfer declared`() {
        val built = transport.buildRequest(
            request("PUT", mapOf("content-type" to "text/plain"), byteArrayOf(1, 2, 3))
        )
        assertEquals("text/plain", built.body?.contentType().toString())
        assertEquals(3L, built.body?.contentLength())
    }

    @Test
    fun `a media upload keeps its video media type rather than the generic fallback`() {
        val built = transport.buildRequest(
            request("PUT", mapOf("content-type" to "video/mp4"), ByteArray(1024))
        )
        assertEquals("video/mp4", built.body?.contentType().toString())
    }

    @Test
    fun `the header name is matched case-insensitively`() {
        val built = transport.buildRequest(
            request("PUT", mapOf("Content-Type" to "application/json"), "{}".toByteArray())
        )
        assertEquals("application/json", built.body?.contentType().toString())
    }

    @Test
    fun `an unparsable declaration falls back instead of throwing`() {
        assertEquals(
            "application/octet-stream",
            WorkerHttpTransport.mediaTypeOf(mapOf("content-type" to "not a media type")).toString()
        )
        assertEquals("application/octet-stream", WorkerHttpTransport.mediaTypeOf(emptyMap()).toString())
    }

    @Test
    fun `a bodyless method carries no body and no content type`() {
        for (method in listOf("GET", "DELETE")) {
            val built = transport.buildRequest(request(method, emptyMap(), null))
            assertNull("$method must not invent a body", built.body)
        }
    }

    @Test
    fun `a put with no bytes still declares the transfer media type`() {
        val built = transport.buildRequest(request("PUT", mapOf("content-type" to "text/plain"), ByteArray(0)))
        assertEquals("text/plain", built.body?.contentType().toString())
        assertEquals(0L, built.body?.contentLength())
    }
}

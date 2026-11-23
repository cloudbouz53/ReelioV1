package com.boz.reeliov1.data.sync

import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class R2TransferGetToTest {

    @get:Rule val folder = TemporaryFolder()

    private val uid = "uid-alpha"
    private val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, "reel-1", "video/mp4")
    private val bytes = "streamed video bytes".toByteArray()

    private fun transfer(
        token: String? = "id-token",
        status: Int = 200,
        headers: Map<String, String> = mapOf("content-type" to "video/mp4"),
        body: ByteArray = bytes,
        onExecute: () -> Unit = {}
    ) = R2Transfer("https://r2.reelio.test", { token }, R2Transfer.HttpTransport {
        onExecute()
        R2Transfer.HttpResponse(status, headers, body)
    })

    private fun target() = File(folder.root, "video.out")

    private fun assertNoLeftovers() {
        assertFalse(target().exists())
        assertEquals(emptyList<String>(), folder.root.list()!!.toList())
    }

    @Test fun `downloads, verifies and renames onto target`() = runBlocking {
        val result = transfer().getTo(key, sha256HexOf(bytes), target(), 1024)
        assertEquals(R2Transfer.DownloadResult.Downloaded(bytes.size.toLong(), sha256HexOf(bytes), "video/mp4"), result)
        assertEquals(bytes.toList(), target().readBytes().toList())
        assertEquals(listOf("video.out"), folder.root.list()!!.toList())
    }

    @Test fun `digest mismatch leaves no file`() = runBlocking {
        val result = transfer().getTo(key, sha256HexOf("other".toByteArray()), target(), 1024)
        assertTrue(result is R2Transfer.DownloadResult.Failed && result.result is R2Transfer.Result.Corrupt)
        assertNoLeftovers()
    }

    @Test fun `oversize leaves no file`() = runBlocking {
        val result = transfer().getTo(key, sha256HexOf(bytes), target(), bytes.size - 1L)
        assertEquals(R2Transfer.DownloadResult.Oversize, result)
        assertNoLeftovers()
    }

    @Test fun `signed out makes no request`() = runBlocking {
        var calls = 0
        val result = transfer(token = null, onExecute = { calls++ }).getTo(key, sha256HexOf(bytes), target(), 1024)
        assertEquals(R2Transfer.DownloadResult.Failed(R2Transfer.Result.AuthRequired), result)
        assertEquals(0, calls)
        assertNoLeftovers()
    }

    @Test fun `401 is auth required`() = runBlocking {
        val result = transfer(status = 401, body = ByteArray(0)).getTo(key, sha256HexOf(bytes), target(), 1024)
        assertEquals(R2Transfer.DownloadResult.Failed(R2Transfer.Result.AuthRequired), result)
        assertNoLeftovers()
    }

    @Test fun `404 is gone`() = runBlocking {
        val result = transfer(status = 404, body = ByteArray(0)).getTo(key, sha256HexOf(bytes), target(), 1024)
        assertEquals(R2Transfer.DownloadResult.Failed(R2Transfer.Result.Gone), result)
        assertNoLeftovers()
    }

    @Test fun `503 is retryable`() = runBlocking {
        val result = transfer(status = 503, body = ByteArray(0)).getTo(key, sha256HexOf(bytes), target(), 1024)
        assertEquals(R2Transfer.DownloadResult.Failed(R2Transfer.Result.Retryable(503)), result)
        assertNoLeftovers()
    }

    @Test fun `empty body is corrupt`() = runBlocking {
        val result = transfer(body = ByteArray(0)).getTo(key, sha256HexOf(ByteArray(0)), target(), 1024)
        assertTrue(result is R2Transfer.DownloadResult.Failed)
        assertNoLeftovers()
    }

    @Test fun `cancellation rethrows and cleans up`() {
        val cancelling = R2Transfer("https://r2.reelio.test", { "t" }, object : R2Transfer.HttpTransport {
            override suspend fun execute(request: R2Transfer.HttpRequest) = R2Transfer.HttpResponse(200)
            override suspend fun download(request: R2Transfer.HttpRequest, sink: OutputStream): R2Transfer.HttpResponse {
                sink.write(bytes, 0, 4)
                throw CancellationException("stop")
            }
        })
        var thrown = false
        try {
            runBlocking { cancelling.getTo(key, sha256HexOf(bytes), target(), 1024) }
        } catch (_: CancellationException) { thrown = true }
        assertTrue(thrown)
        assertNoLeftovers()
    }
}

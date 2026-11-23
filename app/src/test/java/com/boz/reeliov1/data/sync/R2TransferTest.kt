package com.boz.reeliov1.data.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Android half of the R2 contract.
 *
 * The vector at the top is the *same constant* the Worker's `scope.test.mjs` pins. The owner scope is
 * computed independently in Kotlin and in JavaScript, and it is the only thing standing between one
 * user's objects and another's — so a silent divergence must fail a test here rather than surface as a
 * cross-user read in production.
 */
class R2TransferTest {

    private val uid = "uid-alpha"
    private val origin = "https://r2.reelio.test"

    /** `printf 'uid-alpha' | shasum -a 256 | cut -c1-32`, pinned identically in the Worker tests. */
    private val pinnedScope = "b0e843addc89276db52813198542c7c0"

    /** A recording transport: every assertion about "what we send" is made against it. */
    private class Recorder(
        private val replyBody: ByteArray,
        private val reply: Pair<Int, Map<String, String>>
    ) : R2Transfer.HttpTransport {
        val requests = mutableListOf<R2Transfer.HttpRequest>()
        val bodies = mutableListOf<ByteArray?>()

        override suspend fun execute(request: R2Transfer.HttpRequest): R2Transfer.HttpResponse {
            requests += request
            bodies += request.body
            return R2Transfer.HttpResponse(reply.first, reply.second, replyBody)
        }
    }

    private fun transfer(
        uidToken: String? = "id-token",
        replyBody: ByteArray = ByteArray(0),
        reply: Pair<Int, Map<String, String>> = 200 to emptyMap()
    ): Pair<R2Transfer, Recorder> {
        val recorder = Recorder(replyBody, reply)
        return R2Transfer(origin, { uidToken }, recorder) to recorder
    }

    private fun key(kind: R2ObjectKey.Kind = R2ObjectKey.Kind.VIDEO, mime: String = "video/mp4", id: String = "reel-1") =
        R2ObjectKey.allocate(uid, kind, id, mime)

    @Test
    fun ownerScopeMatchesTheWorkerConstant() {
        assertEquals(pinnedScope, R2ObjectKey.ownerScopeOf(uid))
        assertEquals("aee8db93f9204a5b70b9d79846f7f2ab", R2ObjectKey.ownerScopeOf("uid-beta"))
        assertEquals(pinnedScope, key().value.split('/')[1])
    }

    @Test
    fun anUploadSendsTheDigestAndNeverACredential() = runBlocking {
        val (r2, recorder) = transfer()
        val bytes = "hello".toByteArray()
        val result = r2.put(uid, key(), "video/mp4", bytes)

        assertTrue(result is R2Transfer.Result.Stored)
        assertEquals(sha256HexOf(bytes), (result as R2Transfer.Result.Stored).sha256)
        val sent = recorder.requests.single()
        assertEquals("PUT", sent.method)
        assertEquals("$origin/${key().value}", sent.url)
        assertEquals("Bearer id-token", sent.headers["authorization"])
        assertEquals(sha256HexOf(bytes), sent.headers["x-reelio-sha256"])
        assertEquals(bytes.size.toString(), sent.headers["content-length"])
        // No S3-style signature, no bucket, no expiry: the only credential is the ID token.
        assertTrue(sent.headers.keys.none { it.contains("x-amz", ignoreCase = true) })
        assertTrue(!sent.url.contains("?"))
        assertArrayEquals(bytes, recorder.bodies.single())
    }

    @Test
    fun aForeignKeyIsRefusedBeforeTheNetworkCall() = runBlocking {
        val (r2, recorder) = transfer()
        val foreign = R2ObjectKey.allocate("uid-mallory", R2ObjectKey.Kind.VIDEO, "reel-1", "video/mp4")
        assertEquals(R2Transfer.Result.Refused("CROSS_OWNER_KEY", 0), r2.put(uid, foreign, "video/mp4", byteArrayOf(1)))
        assertTrue("no request may leave the device", recorder.requests.isEmpty())
    }

    @Test
    fun aSignedOutDeviceMakesNoRequest() = runBlocking {
        val (r2, recorder) = transfer(uidToken = null)
        assertEquals(R2Transfer.Result.AuthRequired, r2.put(uid, key(), "video/mp4", byteArrayOf(1)))
        assertEquals(R2Transfer.Result.AuthRequired, r2.get(key()))
        assertEquals(R2Transfer.Result.AuthRequired, r2.delete(key()))
        assertTrue(recorder.requests.isEmpty())
    }

    @Test
    fun aRejectedTokenIsNotRetriedAsATransientFailure() = runBlocking {
        assertEquals(
            R2Transfer.Result.AuthRequired,
            transfer(reply = 401 to emptyMap()).first.put(uid, key(), "video/mp4", byteArrayOf(1))
        )
    }

    @Test
    fun permanentRefusalsAreDistinguishedFromRetryableFailures() = runBlocking {
        assertEquals(
            R2Transfer.Result.Refused("FORBIDDEN", 403),
            transfer(reply = 403 to emptyMap()).first.put(uid, key(), "video/mp4", byteArrayOf(1))
        )
        assertEquals(
            R2Transfer.Result.Refused("OBJECT_TOO_LARGE", 413),
            transfer(reply = 413 to emptyMap()).first.put(uid, key(), "video/mp4", byteArrayOf(1))
        )
        for (status in listOf(408, 429, 500, 502, 503)) {
            assertEquals(
                R2Transfer.Result.Retryable(status),
                transfer(reply = status to emptyMap()).first.put(uid, key(), "video/mp4", byteArrayOf(1))
            )
        }
    }

    @Test
    fun anInvalidMimeOrEmptyBodyIsRefusedLocally() = runBlocking {
        val (r2, recorder) = transfer()
        assertEquals(R2Transfer.Result.Refused("UNSUPPORTED_MIME", 0), r2.put(uid, key(), "text/html", byteArrayOf(1)))
        assertEquals(R2Transfer.Result.Refused("EMPTY_BODY", 0), r2.put(uid, key(), "video/mp4", ByteArray(0)))
        assertTrue(recorder.requests.isEmpty())
    }

    @Test
    fun aDownloadIsVerifiedAgainstTheDeclaredDigest() = runBlocking {
        val bytes = "verified bytes".toByteArray()
        val headers = mapOf("x-reelio-sha256" to sha256HexOf(bytes), "content-type" to "text/plain")
        val (r2, _) = transfer(replyBody = bytes, reply = 200 to headers)
        val result = r2.get(key(R2ObjectKey.Kind.CONTENT, "text/plain", "note-1"))
        assertTrue(result is R2Transfer.Result.Retrieved)
        assertEquals("text/plain", (result as R2Transfer.Result.Retrieved).mime)
        assertArrayEquals(bytes, result.bytes)
    }

    @Test
    fun corruptedBytesAreNeverAccepted() = runBlocking {
        val headers = mapOf("x-reelio-sha256" to "0".repeat(64))
        val (r2, _) = transfer(replyBody = "tampered".toByteArray(), reply = 200 to headers)
        assertTrue(r2.get(key(R2ObjectKey.Kind.CONTENT, "text/plain", "note-1")) is R2Transfer.Result.Corrupt)
    }

    @Test
    fun anExpectedDigestOfOurOwnAlsoVerifiesTheDownload() = runBlocking {
        val bytes = "bytes".toByteArray()
        val (r2, _) = transfer(replyBody = bytes, reply = 200 to mapOf("content-type" to "text/plain"))
        assertTrue(
            r2.get(key(R2ObjectKey.Kind.CONTENT, "text/plain", "note-1"), sha256HexOf("something else".toByteArray()))
                is R2Transfer.Result.Corrupt
        )
        assertTrue(
            r2.get(key(R2ObjectKey.Kind.CONTENT, "text/plain", "note-1"), sha256HexOf(bytes))
                is R2Transfer.Result.Retrieved
        )
    }

    @Test
    fun aMissingObjectIsAbsentRatherThanFailed() = runBlocking {
        assertEquals(R2Transfer.Result.Gone, transfer(reply = 404 to emptyMap()).first.get(key()))
        // Deleting something already gone is success: a retried tombstone sweep must converge.
        assertEquals(R2Transfer.Result.Gone, transfer(reply = 404 to emptyMap()).first.delete(key()))
        assertEquals(R2Transfer.Result.Gone, transfer(reply = 204 to emptyMap()).first.delete(key()))
    }

    @Test
    fun aNonHttpsOriginIsRefusedAtConstruction() {
        val plain = runCatching { R2Transfer("http://r2.reelio.test", { null }, Recorder(ByteArray(0), 200 to emptyMap())) }
        assertEquals("INVALID_ORIGIN", plain.exceptionOrNull()?.message)
        val trailing = runCatching { R2Transfer("$origin/", { null }, Recorder(ByteArray(0), 200 to emptyMap())) }
        assertEquals("INVALID_ORIGIN", trailing.exceptionOrNull()?.message)
    }

    @Test
    fun anExplicitlyPermittedLoopbackOriginIsUsableForLocalAcceptance() {
        // `WorkerEndpoint.resolve(loopback, debug = true)` already admits a plaintext emulator origin,
        // so refusing it here made the two disagree and the local Worker path unreachable. The opt-in
        // is per instance and never implied by the origin string alone.
        for (cleartext in listOf("http://10.0.2.2:8787", "http://127.0.0.1:8787")) {
            val recorder = Recorder(ByteArray(2), 200 to mapOf("x-reelio-object-key" to key().value))
            val transfer = R2Transfer(cleartext, { "id-token" }, recorder, allowCleartext = true)
            val result = runBlocking { transfer.put(uid, key(), "video/mp4", byteArrayOf(1, 2)) }
            assertTrue(result is R2Transfer.Result.Stored)
            assertTrue(recorder.requests.single().url.startsWith("$cleartext/"))
        }
    }

    @Test
    fun theSameLoopbackOriginIsStillRefusedWithoutTheOptIn() {
        val refused = runCatching {
            R2Transfer("http://10.0.2.2:8787", { null }, Recorder(ByteArray(0), 200 to emptyMap()))
        }
        assertEquals("INVALID_ORIGIN", refused.exceptionOrNull()?.message)
    }

    @Test
    fun theOptInNeverAdmitsANonLoopbackOrPortlessCleartextOrigin() {
        for (candidate in listOf(
            "http://worker.example.com:8787",
            "http://192.168.1.44:8787",
            "http://10.0.2.2",
            "http://127.0.0.1",
            "http://10.0.2.2:8787/"
        )) {
            val refused = runCatching { R2Transfer(candidate, { null }, Recorder(ByteArray(0), 200 to emptyMap()), allowCleartext = true) }
            assertEquals("$candidate must be refused", "INVALID_ORIGIN", refused.exceptionOrNull()?.message)
        }
    }

    @Test
    fun theTransferNeverExposesAUrlForPersistentStorage() {
        // Structural guarantee: the only URL in the class is built per call from the origin and the key,
        // and no result type carries a URL at all — so there is nothing a caller could persist.
        val results = listOf(
            R2Transfer.Result.Stored::class.java,
            R2Transfer.Result.Retrieved::class.java,
            R2Transfer.Result.Refused::class.java,
            R2Transfer.Result.Retryable::class.java,
            R2Transfer.Result.Corrupt::class.java
        )
        for (type in results) {
            assertTrue(
                "${type.simpleName} must not carry a URL",
                type.declaredFields.none { it.name.contains("url", ignoreCase = true) }
            )
        }
        assertTrue(R2Transfer.HttpRequest::class.java.declaredFields.any { it.name == "url" })
    }
}

package com.boz.reeliov1.data.sync

import java.util.concurrent.TimeUnit
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The production [R2Transfer.HttpTransport].
 *
 * It is deliberately dumb: it performs exactly one exchange and reports the status, headers and body.
 * Every decision — retry, refuse, auth-required, digest mismatch — belongs to [R2Transfer], so there is
 * one place where an outcome is classified rather than two that can disagree.
 *
 * Two safety properties are set here rather than left to defaults:
 *  - **Redirects are refused.** A Worker that redirects to another host would defeat the
 *    ownership check, because the request carried an ID token for the original origin.
 *  - **No cookie jar and no interceptor that logs.** Neither the ID token nor media bytes may be
 *    persisted anywhere by the HTTP layer.
 */
class WorkerHttpTransport(
    private val client: OkHttpClient = defaultClient()
) : R2Transfer.HttpTransport {

    override suspend fun execute(request: R2Transfer.HttpRequest): R2Transfer.HttpResponse {
        val call = client.newCall(buildRequest(request))
        return try {
            call.execute().use { response ->
                R2Transfer.HttpResponse(
                    status = response.code,
                    headers = response.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() },
                    body = response.body.bytes(),
                )
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // Cancellation is not a network outcome. It must propagate, or a caller that has already
            // given up would still be told "retryable" and the work would be attempted again.
            throw cancelled
        } catch (failure: java.io.IOException) {
            // A transport failure is the single most common real outcome (offline, DNS, refused
            // connection) and it used to escape as an exception, skipping [R2Transfer]'s classification
            // entirely: the outbox never learned the attempt was retryable, and any caller that did not
            // wrap the call crashed. 503 is the Worker's own "try again" status, so this reports exactly
            // what the classification would have decided had the request reached the Worker at all.
            R2Transfer.HttpResponse(status = 503, headers = mapOf(TRANSPORT_ERROR to failure.javaClass.simpleName))
        }
    }

    override suspend fun download(request: R2Transfer.HttpRequest, sink: java.io.OutputStream): R2Transfer.HttpResponse {
        return try {
            client.newCall(buildRequest(request)).execute().use { response ->
                if (response.code < 400) response.body.byteStream().use { it.copyTo(sink) }
                R2Transfer.HttpResponse(
                    status = response.code,
                    headers = response.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() },
                )
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: java.io.IOException) {
            R2Transfer.HttpResponse(status = 503, headers = mapOf(TRANSPORT_ERROR to failure.javaClass.simpleName))
        }
    }

    internal fun buildRequest(request: R2Transfer.HttpRequest): Request {
        val builder = Request.Builder().url(request.url)
        for ((name, value) in request.headers) builder.header(name, value)
        val body = request.body
        builder.method(
            request.method,
            when {
                // The media type must be the one the transfer chose. `toRequestBody(type)` *replaces*
                // any content-type header set above, so a constant here silently rewrote every upload
                // to octet-stream and the Worker answered 415 UNSUPPORTED_MIME — a media path that
                // never worked, invisible to a fake transport that only inspected key and bytes.
                body != null -> body.toRequestBody(mediaTypeOf(request.headers))
                request.method == "GET" || request.method == "HEAD" || request.method == "DELETE" -> null
                else -> ByteArray(0).toRequestBody(mediaTypeOf(request.headers))
            }
        )
        return builder.build()
    }

    companion object {
        /** Diagnostic header on a locally classified transport failure; never sent to a server. */
        const val TRANSPORT_ERROR = "x-reelio-transport-error"

        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        /** Header lookup is case-insensitive; an unparsable declaration falls back rather than throwing. */
        internal fun mediaTypeOf(headers: Map<String, String>): MediaType {
            val declared = headers.entries
                .firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value
                ?: return OCTET_STREAM
            return runCatching { declared.toMediaType() }.getOrDefault(OCTET_STREAM)
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * Binds the knowledge tier into a live session: `Room -> mapper -> outbox -> Firestore` and
 * `Firestore -> base table -> Room`.
 *
 * Instances are bound to one [FirebaseSyncStore], which is bound to one owner and one generation. A
 * switch of account therefore builds a new runtime rather than re-pointing this one, so no coroutine can
 * carry a write across owners.
 */
class KnowledgeRuntime(
    db: com.boz.reeliov1.data.local.ReelioDatabase,
    private val store: com.boz.reeliov1.data.local.FirebaseSyncStore,
    /** Null when no Worker is configured: the tier then publishes knowledge without media transfer. */
    transfer: R2Transfer?
) {
    private val registry = RoomKnowledgeSync.registry(db, store)

    val bridge = KnowledgeSyncBridge(
        RoomKnowledgeSync.outbox(db, store),
        RoomKnowledgeSync.local(db, store),
        // A missing Worker is represented as an unreachable transport rather than a null bridge: the
        // upload then fails closed as Retryable, the mutation stays in the outbox, and nothing is
        // published with a reference to an object that was never stored.
        transfer ?: UNCONFIGURED,
        RoomKnowledgeSync.content(db, store.uid),
        registry
    )

    private val pump = KnowledgeSyncPump.of(bridge, RoomKnowledgeSync.pending(db, store.uid), RoomKnowledgeSync.inbound(db, store.uid))

    /** Loads durable object references once, so an uploaded AI output is never re-uploaded or lost. */
    suspend fun prepare() = registry.preload()

    /**
     * One bounded exchange with the cloud.
     *
     * The order matters and is not interchangeable:
     *  1. **pull** — apply what the cloud already holds, so a resolution is made against the newest
     *     remote state and a stale local row is not needlessly re-published.
     *  2. **push** — enqueue this device's unsynced knowledge. Enqueuing is durable in Room, so a crash
     *     immediately afterwards loses nothing; the next drain sends it.
     */
    suspend fun cycle(limit: Int = KnowledgeSyncPump.DEFAULT_LIMIT): Cycle {
        val pulled = pump.pull(store.uid, limit)
        val pushed = pump.push(store.uid, limit)
        return Cycle(pulled = pulled, pushed = pushed)
    }

    data class Cycle(val pulled: KnowledgeSyncPump.Pull, val pushed: KnowledgeSyncPump.Push)

    private companion object {
        /** Refuses every request with an auth-required outcome, which the outbox treats as retryable. */
        val UNCONFIGURED = R2Transfer(
            // `R2Transfer` requires a syntactically valid origin; this one is never contacted because the
            // transport answers without touching the network.
            "https://worker.invalid",
            R2Transfer.TokenSource { null },
            R2Transfer.HttpTransport { R2Transfer.HttpResponse(status = 503) }
        )
    }
}

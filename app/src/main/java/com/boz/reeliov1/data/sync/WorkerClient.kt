package com.boz.reeliov1.data.sync

import com.boz.reeliov1.BuildConfig
import com.boz.reeliov1.data.auth.FirebaseAccount

/**
 * Where the Worker origin comes from, and what an unconfigured build does.
 *
 * There is exactly one source — [BuildConfig.REELIO_WORKER_URL] — and it is validated before use by
 * [WorkerEndpoint]. The release build type hard-codes that field to blank, so:
 *
 *  - a release APK can never contain a Worker origin, a test origin or a cleartext one;
 *  - an unconfigured debug build still runs fully offline, because [transfer] returns null and the
 *    knowledge tier publishes only what fits inline, leaving oversize work in the durable outbox
 *    instead of dropping it.
 */
object WorkerClient {

    /** The validated endpoint for this build. Call to learn *why* cloud transfer is off. */
    fun endpoint(): WorkerEndpoint = WorkerEndpoint.resolve(BuildConfig.REELIO_WORKER_URL, debug = BuildConfig.DEBUG)

    /**
     * An R2 transfer bound to the signed-in account, or null when no usable Worker is configured.
     *
     * The token source forces a refresh on every call: the Worker must be able to reject a revoked
     * principal, which it cannot do if it is shown a long-lived cached token.
     */
    fun transfer(account: FirebaseAccount): R2Transfer? {
        val available = endpoint() as? WorkerEndpoint.Available ?: return null
        return R2Transfer(
            available.origin,
            R2Transfer.TokenSource {
                // Null means "nobody is signed in": R2Transfer turns that into AuthRequired without a
                // request, so an unauthenticated transfer can never reach the Worker.
                runCatching { account.idToken(forceRefresh = true) }.getOrNull()
            },
            WorkerHttpTransport(),
            // The endpoint has already been validated by `WorkerEndpoint.resolve(..., debug = DEBUG)`,
            // which is the only place a plaintext loopback origin is ever admitted. Passing the same
            // flag here keeps the two in agreement instead of handing out an origin that the transfer
            // class then refuses to construct — which used to crash the sync path of a debug build
            // pointed at a local Worker.
            allowCleartext = BuildConfig.DEBUG
        )
    }
}

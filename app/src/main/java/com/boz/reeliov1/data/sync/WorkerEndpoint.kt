package com.boz.reeliov1.data.sync

/**
 * The Cloudflare Worker origin, validated before anything can be sent to it.
 *
 * This is the only cloud address an APK carries. Two things must therefore be true and are decided
 * here rather than at a call site:
 *
 *  - **No credential is ever part of the address.** A Worker speaks for R2; it is reached with a
 *    Firebase ID token and nothing else. An origin that embeds userinfo is refused, because accepting
 *    it would smuggle a secret into a build and into logs.
 *  - **A refusal is a value, not an exception.** [Unavailable] carries the code the UI shows, so
 *    "cloud is off" is never silent. An `IllegalStateException` here would turn missing configuration
 *    into a crash on start-up, which is exactly how a fail-closed path gets weakened.
 *
 * Plain `http` is accepted only for an emulator loopback host AND only when the caller passes
 * `debug = true`, which is bound to `BuildConfig.DEBUG`. A release build therefore cannot downgrade to
 * cleartext even if a Gradle property tries to inject one.
 */
sealed interface WorkerEndpoint {
    /** A usable origin: `scheme://host[:port]`, no trailing slash, no path, no query, no fragment. */
    data class Available(val origin: String) : WorkerEndpoint

    /** No usable origin. [code] is stable, upper-snake, and safe to localise. */
    data class Unavailable(val code: String) : WorkerEndpoint {
        /** Always null: a refused endpoint must never leak a partially parsed address to a caller. */
        fun originOrNull(): String? = null
    }

    companion object {
        fun resolve(raw: String?, debug: Boolean): WorkerEndpoint {
            val candidate = raw?.trim().orEmpty()
            if (candidate.isEmpty()) return Unavailable("WORKER_NOT_CONFIGURED")

            val uri = try {
                java.net.URI(candidate)
            } catch (_: java.net.URISyntaxException) {
                return Unavailable("INVALID_ORIGIN")
            }

            val scheme = uri.scheme?.lowercase() ?: return Unavailable("INVALID_ORIGIN")
            // Only `http` can be "insecure but tolerated on loopback". Any other scheme is not a
            // Worker transport at all, so reporting it as INSECURE_ORIGIN would misdirect the fix.
            if (scheme != "https" && scheme != "http") return Unavailable("INVALID_ORIGIN")
            val host = uri.host ?: return Unavailable("INVALID_ORIGIN")
            if (host.isEmpty()) return Unavailable("INVALID_ORIGIN")
            if (uri.rawUserInfo != null) return Unavailable("CREDENTIALS_IN_ORIGIN")
            if (uri.rawQuery != null || uri.rawFragment != null) return Unavailable("INVALID_ORIGIN")

            // `URI.path` is "" for `https://host` and "/" for `https://host/`; anything else is a
            // prefix the Worker does not serve, and silently keeping it would 404 every request.
            val path = uri.path.orEmpty()
            if (path.isNotEmpty() && path != "/") return Unavailable("INVALID_ORIGIN")

            val origin = buildString {
                append(scheme).append("://").append(host)
                if (uri.port != -1) append(':').append(uri.port)
            }

            return when {
                scheme == "https" -> Available(origin)
                scheme == "http" && debug && isEmulatorLoopback(host) -> Available(origin)
                else -> Unavailable("INSECURE_ORIGIN")
            }
        }

        /**
         * The Android emulator reaches the host machine through `10.0.2.2`; a device-local mock uses
         * `127.0.0.1`. Both are loopback-scoped, so plaintext never leaves the machine.
         *
         * Shared with [R2Transfer] rather than duplicated: if the two disagreed, `resolve` could hand
         * out an origin the transfer class then refuses to construct, turning a misconfiguration into
         * a crash on the sync path.
         */
        internal fun isEmulatorLoopback(host: String): Boolean =
            host == "10.0.2.2" || host == "127.0.0.1" || host == "localhost"
    }
}

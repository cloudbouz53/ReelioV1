package com.boz.platformdetector.extraction

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** In-memory only, scoped to a single platform. Cookie matching still enforces host/path/TLS. */
private class SessionCookieJar : CookieJar {
    private val cookies = mutableListOf<Cookie>()
    @Synchronized override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        cookies.forEach { cookie ->
            this.cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
            if (cookie.expiresAt > System.currentTimeMillis()) this.cookies += cookie
        }
    }
    @Synchronized override fun loadForRequest(url: HttpUrl): List<Cookie> {
        cookies.removeAll { it.expiresAt <= System.currentTimeMillis() }
        return cookies.filter { it.matches(url) }
    }
}

/** Owns one base connection pool/dispatcher and one cookie-isolated session per platform.
 * Inject a base client in JVM tests. Clients derived with newBuilder share network resources.
 */
class ExtractionHttpClient(
    val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS).build(),
) {
    private val sessions = Platform.entries.associateWith {
        val jar = SessionCookieJar()
        PlatformSession(baseClient.newBuilder().cookieJar(jar)
            .addNetworkInterceptor { chain ->
                // Keep destination-matching session cookies and let explicit media cookies
                // override cookies with the same name after OkHttp's BridgeInterceptor.
                val explicitCookie = chain.call().request().header("Cookie")
                val request = chain.request()
                if (explicitCookie == null) chain.proceed(request) else {
                    val explicit = explicitCookie.split(';').map(String::trim).filter(String::isNotEmpty)
                    val names = explicit.map { it.substringBefore('=') }.toSet()
                    val matching = request.header("Cookie").orEmpty().split(';')
                        .map(String::trim).filter { it.isNotEmpty() && it.substringBefore('=') !in names }
                    chain.proceed(request.newBuilder().header("Cookie", (matching + explicit).joinToString("; ")).build())
                }
            }
            .followRedirects(false).followSslRedirects(false).build(), jar)
    }
    fun session(platform: Platform): PlatformSession = sessions.getValue(platform)
}

/** Platform-scoped HTTP transport. Callers own and must close returned responses. */
class PlatformSession internal constructor(
    val client: OkHttpClient,
    private val jar: CookieJar,
    private val recorder: DiagnosticsRecorder? = null,
) {
    /** Same cookies and client, but diagnostics bound to a particular extraction. */
    fun recording(recorder: DiagnosticsRecorder): PlatformSession = PlatformSession(client, jar, recorder)

    /** Enqueue without blocking; coroutine cancellation cancels the underlying call. */
    suspend fun execute(request: Request): Response = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        val started = System.nanoTime()
        recorder?.request()
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                recorder?.http(elapsedMs(started))
                continuation.resumeWith(Result.failure(e))
            }
            override fun onResponse(call: Call, response: Response) {
                recorder?.http(elapsedMs(started))
                continuation.resume(response) { _, value, _ -> value.close() }
            }
        })
    }

    /** Bounded body readers use this so cancellation also covers reading after headers arrive. */
    internal suspend fun <T> readResponse(request: Request, reader: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            val started = System.nanoTime()
            recorder?.request()
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    recorder?.http(elapsedMs(started))
                    continuation.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching { response.use(reader) }
                    recorder?.http(elapsedMs(started))
                    continuation.resumeWith(result)
                }
            })
        }

    /** Snapshot matching, unexpired cookies. Values are sensitive; do not log them. */
    fun cookiesFor(url: HttpUrl): List<Cookie> = jar.loadForRequest(url).toList()

    /** Add a platform challenge cookie. Domain/path matching is enforced when it is sent. */
    fun addCookie(url: HttpUrl, cookie: Cookie) { jar.saveFromResponse(url, listOf(cookie)) }

    fun requestContext(url: HttpUrl, headers: Map<String, String> = emptyMap()): RequestContext =
        RequestContext(headers, cookiesFor(url).associate { it.name to it.value })
}

/** Minimal browser navigation profile; caller supplies a desktop/mobile Chrome-like UA. */
object HeaderProfiles {
    fun document(userAgent: String, acceptLanguage: String = "en-US,en;q=0.9"): RequestContext = RequestContext(
        mapOf("User-Agent" to userAgent, "Accept-Language" to acceptLanguage,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Sec-Fetch-Mode" to "navigate", "Sec-Fetch-Dest" to "document", "Sec-Fetch-Site" to "none"),
    )
}

/** Final response (caller closes it), resolved URL and redirects actually followed. */
data class RedirectResolution(val response: Response, val url: HttpUrl, val hopCount: Int) {
    override fun toString(): String = "RedirectResolution(status=${response.code}, url=${UrlSanitizer.origin(url)}, hopCount=$hopCount)"
}

/** Shared redirect parsing; navigation and media probes intentionally use different credential policies. */
internal object RedirectPolicy {
    fun isRedirect(status: Int): Boolean = status in setOf(301, 302, 303, 307, 308)

    // HttpUrl.resolve accepts only HTTP(S) destinations.
    fun target(current: HttpUrl, location: String): HttpUrl? = current.resolve(location)

    fun identity(url: HttpUrl): HttpUrl = url.newBuilder().fragment(null).build()

    fun keepsMediaCredentials(original: HttpUrl, target: HttpUrl): Boolean {
        val domain = original.topPrivateDomain()
        return if (domain != null) domain == target.topPrivateDomain() else original.host == target.host
    }
}

/** Manual, bounded redirect traversal. Redirect responses are closed before following.
 * Credentials are dropped across origins; the destination's session cookies still apply.
 */
class RedirectResolver(
    private val maxHops: Int = 5,
    private val normalizeTarget: (HttpUrl) -> HttpUrl = { it },
) {
    init { require(maxHops >= 0) }

    suspend fun resolve(request: Request, session: PlatformSession, recorder: DiagnosticsRecorder? = null): RedirectResolution =
        traverse(request, session, recorder, closeTerminal = false) { response, url, hops ->
            RedirectResolution(response, url, hops)
        }

    /** Keeps cancellation attached to the terminal call through bounded synchronous body parsing. */
    internal suspend fun <T> readResolved(request: Request, session: PlatformSession,
        recorder: DiagnosticsRecorder? = null, reader: (Response, HttpUrl) -> T): T =
        traverse(request, session, recorder, closeTerminal = true) { response, url, _ -> reader(response, url) }

    private class Terminal<T>(val value: T)

    private suspend fun <T> traverse(request: Request, session: PlatformSession, recorder: DiagnosticsRecorder?,
        closeTerminal: Boolean, reader: (Response, HttpUrl, Int) -> T): T {
        var current = request
        var hops = 0
        val visited = mutableSetOf<HttpUrl>()
        var terminal: Terminal<T>? = null
        while (terminal == null) {
            if (!visited.add(RedirectPolicy.identity(current.url))) fail()
            val consume: (Response) -> Terminal<T>? = { response ->
                if (!RedirectPolicy.isRedirect(response.code)) {
                    Terminal(reader(response, current.url, hops))
                } else {
                    current = response.use {
                        if (hops >= maxHops) fail()
                        val location = it.header("Location") ?: fail()
                        val next = normalizeTarget(RedirectPolicy.target(current.url, location) ?: fail())
                        val builder = current.newBuilder().url(next)
                        if (next.host != current.url.host || next.scheme != current.url.scheme || next.port != current.url.port) {
                            builder.removeHeader("Authorization").removeHeader("Proxy-Authorization").removeHeader("Cookie")
                        }
                        if (it.code == 303 || ((it.code == 301 || it.code == 302) && current.method == "POST")) {
                            if (current.method != "HEAD") builder.get().removeHeader("Content-Type").removeHeader("Content-Length")
                        }
                        builder.build()
                    }
                    hops++
                    recorder?.redirect()
                    null
                }
            }
            terminal = if (closeTerminal) session.readResponse(current, consume)
            else withContext(Dispatchers.IO) { consume(session.execute(current)) }
        }
        return terminal.value
    }

    private fun fail(): Nothing = throw ExtractionException(ErrorMapper.error(ErrorCategory.REDIRECT_FAILURE))
}

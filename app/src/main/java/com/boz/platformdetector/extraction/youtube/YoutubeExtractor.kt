package com.boz.platformdetector.extraction.youtube

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ErrorMapper
import com.boz.platformdetector.extraction.ExtractionContext
import com.boz.platformdetector.extraction.ExtractionError
import com.boz.platformdetector.extraction.ExtractionException
import com.boz.platformdetector.extraction.ExtractionResult
import com.boz.platformdetector.extraction.MediaExtractor
import com.boz.platformdetector.extraction.Platform
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.Request

/** Single wiring entry point. Owns a bounded visitor cache; all HTTP uses the supplied core session. */
class YoutubeExtractor internal constructor(
    clientOrder: List<YoutubeClient>,
    private val jsSolver: JsChallengeSolver,
    private val visitors: VisitorDataCache,
    private val requestSpacingMs: Long,
) : MediaExtractor {
    constructor(
        clientOrder: List<YoutubeClient> = listOf(YoutubeClient.VISIONOS, YoutubeClient.ANDROID_VR),
        jsSolver: JsChallengeSolver = UnavailableJsChallengeSolver(),
    ) : this(clientOrder, jsSolver, VisitorDataCache(), 0)

    private val clients = clientOrder.toList()
    private val pacing = Mutex()
    private var lastRequestAt = 0L
    override val platform = Platform.YOUTUBE
    init { require(clients.isNotEmpty() && clients.distinct().size == clients.size); require(requestSpacingMs >= 0) }

    // Claim known hosts even for bad shapes so the extractor can return INVALID_URL.
    override fun supports(url: HttpUrl): Boolean = YoutubeUrls.isHost(url)

    override suspend fun extract(url: HttpUrl, context: ExtractionContext): ExtractionResult {
        val id = YoutubeUrls.videoId(url)
            ?: return ExtractionResult.Failure(youtubeError(ErrorCategory.INVALID_URL, "invalid-video-url"))
        val recorder = context.recorder
        recorder.strategy("innertube-player")
        recorder.extra("jsInvoked", "false")
        var refreshed = false
        var missedCache = false
        suspend fun visitor(profile: ClientProfile): VisitorDataCache.Lease {
            val lease = visitors.get {
                val response = requestJson(playerRequest(profile), context)
                (response as? JsonObject)?.obj("responseContext")?.str("visitorData")
                    ?.takeIf { it.length in 1..4096 && it.none { c -> c == '\r' || c == '\n' } }
                    ?: throw ExtractionException(youtubeError(ErrorCategory.PARSE_DRIFT, "missing-visitor"))
            }
            missedCache = missedCache || !lease.hit
            recorder.extra("visitorDataCache", if (missedCache) "miss" else "hit")
            return lease
        }
        val errors = mutableListOf<ExtractionError>()
        val tried = mutableListOf<String>()
        var directCount = 0
        var cipherCount = 0
        var sabrOnlyCount = 0
        for (client in clients) {
            val profile = clientProfiles.getValue(client)
            tried += client.name
            recorder.extra("client", client.name)
            recorder.extra("clientsTried", tried.joinToString("."))
            var retry: Boolean
            do {
                retry = false
                try {
                    val lease = visitor(profile)
                    val tree = requestJson(playerRequest(profile, lease.value, id), context)
                    val started = System.nanoTime()
                    val parsed = try {
                        withContext(Dispatchers.Default) { YoutubePlayerParser.parse(tree, id, profile) }
                    } finally { recorder.parse(milliseconds(started)) }
                    directCount += parsed.directCount
                    cipherCount += parsed.cipherCount
                    if (parsed.sabrReference != null && parsed.media?.streams.isNullOrEmpty()) sabrOnlyCount++
                    recorder.extra("directFormats", directCount.toString())
                    recorder.extra("cipherFormats", cipherCount.toString())
                    recorder.extra("sabrOnlyFormats", sabrOnlyCount.toString())
                    recorder.extra("playability", parsed.playability)
                    recorder.extra("targetMatched", if (parsed.media != null) "true" else "false")
                    var failure = parsed.error
                    if (parsed.media?.streams?.isNotEmpty() == true) return ExtractionResult.Success(parsed.media)
                    if (parsed.pending.isNotEmpty()) {
                        recorder.extra("jsInvoked", "true")
                        val jsStart = System.nanoTime()
                        val solved = try {
                            withTimeoutOrNull(5_000) { jsSolver.solve(parsed.playerVersion, parsed.pending.map { it.challenge }) }
                        } finally {
                            val duration = milliseconds(jsStart)
                            recorder.js(duration)
                            recorder.challenge(duration)
                        }
                        if (solved is JsChallengeResult.Solved) {
                            val streams = parsed.pending.mapIndexedNotNull { index, candidate ->
                                solved.urls[index]?.let { YoutubePlayerParser.mediaUrl(it.toString()) }?.let {
                                    candidate.template.copy(url = it, expiresAt = YoutubePlayerParser.expiry(it))
                                }
                            }
                            if (streams.isNotEmpty() && parsed.media != null) return ExtractionResult.Success(parsed.media.copy(streams = streams))
                        }
                        failure = youtubeError(ErrorCategory.CIPHER_REQUIRED, if (solved == null) "js-timeout" else "js-unavailable")
                    }
                    val error = failure ?: youtubeError(ErrorCategory.NO_USABLE_STREAMS, "empty-streams")
                    errors += error
                    if (!refreshed && error.category in setOf(ErrorCategory.BOT_CHECK, ErrorCategory.LOGIN_REQUIRED)) {
                        refreshed = true
                        val challengeStart = System.nanoTime()
                        try {
                            visitors.invalidate(lease)
                            visitor(profile)
                        } finally { recorder.challenge(milliseconds(challengeStart)) }
                        retry = true
                    }
                } catch (failure: ExtractionException) {
                    errors += failure.error
                    if (failure.error.category == ErrorCategory.RATE_LIMITED) return ExtractionResult.Failure(failure.error)
                } catch (failure: IOException) {
                    errors += ErrorMapper.exception(failure)
                }
            } while (retry)
        }
        return ExtractionResult.Failure(errors.maxByOrNull { failurePriority(it.category) }
            ?: youtubeError(ErrorCategory.NO_USABLE_STREAMS, "clients-exhausted"))
    }

    private suspend fun requestJson(request: Request, context: ExtractionContext) = run {
        if (requestSpacingMs > 0) pacing.withLock {
            val now = System.nanoTime() / 1_000_000
            val remaining = requestSpacingMs - (now - lastRequestAt)
            if (remaining > 0) delay(remaining)
            lastRequestAt = System.nanoTime() / 1_000_000
        }
        context.session.readResponse(request) { response ->
            if (!response.isSuccessful) {
                val category = if (response.code == 429) ErrorCategory.RATE_LIMITED else ErrorCategory.HTTP_FAILURE
                throw ExtractionException(ExtractionError(category, "YouTube HTTP request failed", response.code, "api-http"))
            }
            val source = response.body.source()
            source.request(MAX_RESPONSE_BYTES + 1)
            if (source.buffer.size > MAX_RESPONSE_BYTES) throw ExtractionException(youtubeError(ErrorCategory.PARSE_DRIFT, "body-limit"))
            val started = System.nanoTime()
            try {
                Json.parseToJsonElement(source.readUtf8())
            } catch (_: SerializationException) {
                throw ExtractionException(youtubeError(ErrorCategory.PARSE_DRIFT, "invalid-json"))
            } finally { context.recorder.parse(milliseconds(started)) }
        }
    }

    private fun failurePriority(category: ErrorCategory): Int = when (category) {
        ErrorCategory.PRIVATE_CONTENT, ErrorCategory.AGE_RESTRICTED -> 100
        ErrorCategory.BOT_CHECK -> 95
        ErrorCategory.LOGIN_REQUIRED -> 90
        ErrorCategory.PO_TOKEN_REQUIRED -> 85
        ErrorCategory.CIPHER_REQUIRED -> 80
        ErrorCategory.SABR_REQUIRED -> 75
        ErrorCategory.KIDS_CLIENT_UNSUPPORTED -> 70
        ErrorCategory.CONTENT_NOT_FOUND, ErrorCategory.CONTENT_UNAVAILABLE -> 65
        ErrorCategory.ID_MISMATCH -> 60
        ErrorCategory.PARSE_DRIFT -> 50
        ErrorCategory.NO_MEDIA, ErrorCategory.NO_USABLE_STREAMS -> 40
        else -> 30
    }

    private fun milliseconds(started: Long): Long = (System.nanoTime() - started) / 1_000_000
    private companion object { const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024 }
}

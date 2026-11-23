package com.boz.platformdetector.extraction

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl

/** Platform implementation contract. Use context.session and recorder for all network work.
 * Return a typed failure or throw ExtractionException; never swallow caller cancellation.
 */
interface MediaExtractor {
    val platform: Platform
    fun supports(url: HttpUrl): Boolean
    suspend fun extract(url: HttpUrl, context: ExtractionContext): ExtractionResult
}

/** Per-call dependencies. Session cookies persist between calls; diagnostics do not. */
data class ExtractionContext(val session: PlatformSession, val recorder: DiagnosticsRecorder)

/** First supporting extractor wins in constructor order, constrained by detected platform. */
class ExtractorRegistry(extractors: List<MediaExtractor>) {
    private val extractors = extractors.toList()

    fun route(input: String): Pair<DetectedUrl, MediaExtractor> = PlatformDetector.detect(input).let { it to route(it) }

    fun route(detected: DetectedUrl): MediaExtractor = extractors.firstOrNull {
        it.platform == detected.platform && it.supports(detected.url)
    } ?: throw ExtractionException(ErrorMapper.error(ErrorCategory.UNSUPPORTED_URL))
}

/** Facade with an overall timeout including routing, extraction and optional bounded probes.
 * Constructor injection permits independent platform packages. A single instance retains sessions
 * for cold/warm runs. Set validateTopN > 0 to probe the top N candidates in rank order; only if none
 * pass, try up to validationFallbacks more candidates until one passes. Failed probes are removed.
 */
class ExtractionEngine(
    extractors: List<MediaExtractor>,
    private val http: ExtractionHttpClient = ExtractionHttpClient(),
    private val validator: MediaValidator = MediaValidator(),
    private val timeoutMs: Long = 45_000,
    private val validateTopN: Int = 0,
    private val validationFallbacks: Int = 2,
    private val maxHeight: Int? = null,
    private val logger: ExtractionLogger = ExtractionLogger {},
) {
    private val registry = ExtractorRegistry(extractors)
    init { require(timeoutMs > 0); require(validateTopN >= 0); require(validationFallbacks >= 0); require(maxHeight == null || maxHeight > 0) }

    /** Probe the first ranked stream using this engine's persistent platform session. */
    suspend fun validateTopStream(media: UnifiedMedia): ValidationResult? =
        StreamSelector.rank(media.streams, maxHeight).firstOrNull()?.let {
            validator.validate(it, media.requestContext, http.session(media.platform))
        }

    suspend fun extract(input: String): ExtractionResult {
        val started = System.nanoTime()
        var recorder = DiagnosticsRecorder()
        var ranked = emptyList<MediaStream>()
        val result = try {
            // withTimeoutOrNull recognizes only its own timeout; outer cancellation propagates.
            withTimeoutOrNull(timeoutMs) {
                val detected = PlatformDetector.detect(input)
                recorder = DiagnosticsRecorder(detected.platform)
                val extractor = registry.route(detected)
                val context = ExtractionContext(http.session(detected.platform).recording(recorder), recorder)
                when (val extracted = extractor.extract(detected.url, context)) {
                    is ExtractionResult.Failure -> extracted
                    is ExtractionResult.Success -> {
                        recorder.strategy(extracted.media.strategy)
                        val media = extracted.media
                        ranked = StreamSelector.rank(media.streams, maxHeight)
                        if (ranked.isEmpty() && media.contentType != ContentType.TEXT && (media.contentType == ContentType.VIDEO || media.images.isEmpty())) {
                            ExtractionResult.Failure(ErrorMapper.error(ErrorCategory.NO_USABLE_STREAMS))
                        } else {
                            val postBound = media.platform in setOf(Platform.INSTAGRAM, Platform.FACEBOOK) &&
                                media.contentType == ContentType.CAROUSEL && media.images.isNotEmpty()
                            if (validateTopN > 0 && ranked.isNotEmpty() && !postBound) {
                                val valid = mutableListOf<MediaStream>()
                                var firstFailure: ValidationResult? = null
                                var probedCount = 0
                                val validationStarted = System.nanoTime()
                                try {
                                    for (stream in ranked) {
                                        if (probedCount >= validateTopN && (valid.isNotEmpty() ||
                                            probedCount.toLong() >= validateTopN.toLong() + validationFallbacks)) break
                                        probedCount++
                                        val probe = validator.validate(stream, media.requestContext, context.session)
                                        if (probe.rangeIgnored) recorder.extra("rangeIgnored", "true")
                                        if (probe.ok) valid += stream
                                        else if (firstFailure == null) firstFailure = probe
                                    }
                                } finally {
                                    recorder.validation(elapsedMs(validationStarted))
                                }
                                if (valid.isEmpty()) throw ExtractionException(
                                    ErrorMapper.error(ErrorCategory.MEDIA_VALIDATION_FAILED, firstFailure?.status).copy(
                                        detail = firstFailure?.failureReason?.takeIf(SAFE_TOKEN_PATTERN::matches)
                                            ?: "media probe failed"))
                                ranked = valid + ranked.drop(probedCount)
                            }
                            ExtractionResult.Success(media.copy(streams = ranked,
                                expiresAt = ranked.mapNotNull { it.expiresAt }.minOrNull()))
                        }
                    }
                }
            } ?: ExtractionResult.Failure(ErrorMapper.error(ErrorCategory.TIMEOUT))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            currentCoroutineContext().ensureActive()
            ExtractionResult.Failure(ErrorMapper.exception(exception))
        }
        currentCoroutineContext().ensureActive()
        val failure = (result as? ExtractionResult.Failure)?.error
        recorder.finish(elapsedMs(started), ranked, failure?.category)
        val diagnostics = recorder.snapshot()
        // Logging is observational: logger failures cannot break extraction.
        try { logger.log(diagnostics) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { /* No-op. */ }
        return when (result) {
            is ExtractionResult.Success -> result.copy(diagnostics = diagnostics)
            // Defensive boundary: do not let an extractor's arbitrary exception/error text leak credentials.
            is ExtractionResult.Failure -> ExtractionResult.Failure(
                ErrorMapper.error(result.error.category, result.error.httpStatus).copy(
                    detail = result.error.detail?.takeIf(SAFE_TOKEN_PATTERN::matches),
                ), diagnostics,
            )
        }
    }
}

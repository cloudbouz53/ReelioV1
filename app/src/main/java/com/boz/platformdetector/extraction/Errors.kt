package com.boz.platformdetector.extraction

import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CancellationException

/** Stable categories; platform extractors may refine generic HTTP failures. */
enum class ErrorCategory {
    UNSUPPORTED_URL, INVALID_URL, CONTENT_NOT_FOUND, CONTENT_UNAVAILABLE, LOGIN_REQUIRED,
    PRIVATE_CONTENT, AGE_RESTRICTED, RATE_LIMITED, BOT_CHECK, CHALLENGE_REQUIRED,
    CHALLENGE_FAILED, NO_MEDIA, NO_USABLE_STREAMS, PARSE_DRIFT, REDIRECT_FAILURE,
    HTTP_FAILURE, MEDIA_VALIDATION_FAILED, TIMEOUT, CANCELLED, ID_MISMATCH,
    KIDS_CLIENT_UNSUPPORTED, CIPHER_REQUIRED, SABR_REQUIRED, PO_TOKEN_REQUIRED,
}

/** Use static, credential-free message/detail text, never response bodies or exception messages. */
data class ExtractionError(
    val category: ErrorCategory,
    val message: String,
    val httpStatus: Int? = null,
    val detail: String? = null,
)

/** Extractors may throw this for the engine to turn into a Failure. */
class ExtractionException(val error: ExtractionError) : Exception(error.category.name)

/** Extraction outcome with a per-run diagnostics snapshot. */
sealed interface ExtractionResult {
    data class Success(val media: UnifiedMedia, val diagnostics: ExtractionDiagnostics = ExtractionDiagnostics()) : ExtractionResult
    data class Failure(val error: ExtractionError, val diagnostics: ExtractionDiagnostics = ExtractionDiagnostics()) : ExtractionResult
}

/** Shared conservative mapping. No underlying exception text is retained. */
object ErrorMapper {
    fun http(status: Int): ExtractionError = error(
        when (status) {
            401 -> ErrorCategory.LOGIN_REQUIRED
            403 -> ErrorCategory.CONTENT_UNAVAILABLE
            404, 410 -> ErrorCategory.CONTENT_NOT_FOUND
            408, 504 -> ErrorCategory.TIMEOUT
            429 -> ErrorCategory.RATE_LIMITED
            else -> ErrorCategory.HTTP_FAILURE
        }, status,
    )

    fun exception(exception: Exception): ExtractionError {
        if (exception is CancellationException) throw exception
        return when (exception) {
            is ExtractionException -> exception.error
            is InterruptedIOException -> error(ErrorCategory.TIMEOUT)
            is IOException -> error(ErrorCategory.HTTP_FAILURE)
            else -> error(ErrorCategory.PARSE_DRIFT)
        }
    }

    fun error(category: ErrorCategory, status: Int? = null): ExtractionError =
        ExtractionError(category, category.name.lowercase().replace('_', ' '), status)
}

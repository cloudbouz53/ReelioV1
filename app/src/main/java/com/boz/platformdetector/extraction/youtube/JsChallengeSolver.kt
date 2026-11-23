package com.boz.platformdetector.extraction.youtube

import com.boz.platformdetector.extraction.ErrorCategory
import com.boz.platformdetector.extraction.ExtractionError
import okhttp3.HttpUrl

/** Sensitive challenge material. Never log this object or its fields. */
class JsFormatChallenge internal constructor(
    val itag: String?,
    val url: HttpUrl?,
    val signature: String?,
    val signatureParameter: String,
    val n: String?,
) {
    override fun toString(): String = "JsFormatChallenge(<redacted>)"
}

sealed interface JsChallengeResult {
    /** URLs indexed by the position in the input challenge list; omitted entries remain unusable. */
    class Solved(val urls: Map<Int, HttpUrl>) : JsChallengeResult {
        override fun toString(): String = "Solved(<redacted:${urls.size}>)"
    }
    class Unavailable(val error: ExtractionError) : JsChallengeResult
}

/**
 * Future lazy JS boundary, called only after all direct URLs/manifests in a response are exhausted.
 * playerVersion is the /s/player/<version>/ identifier, or null when the response has no player JS.
 * Implementations must cooperate with coroutine cancellation, cancel queued work, and impose their
 * own CPU/memory bounds. The caller additionally bounds solve() to five seconds. A missing player
 * version must yield Unavailable rather than execute guessed JS. Do not fetch or execute JS eagerly.
 */
fun interface JsChallengeSolver {
    suspend fun solve(playerVersion: String?, challenges: List<JsFormatChallenge>): JsChallengeResult
}

class UnavailableJsChallengeSolver : JsChallengeSolver {
    override suspend fun solve(playerVersion: String?, challenges: List<JsFormatChallenge>): JsChallengeResult =
        JsChallengeResult.Unavailable(ExtractionError(ErrorCategory.CIPHER_REQUIRED,
            "YouTube player transformation unavailable", detail = "js-unavailable"))
}

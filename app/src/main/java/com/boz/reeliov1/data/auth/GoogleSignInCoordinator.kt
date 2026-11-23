package com.boz.reeliov1.data.auth

import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Runs one Google credential request at a time under a [GoogleRequestWatchdog] and reports exactly one
 * classified [GoogleSignIn.Result] per accepted start (design D4, D6, D7). It never retries.
 *
 * The request function returns a [GoogleSignIn.Result], so provider exception types are already mapped
 * by [GoogleSignIn.requestIdToken] and this class stays testable on the JVM.
 *
 * Every attempt has its own identity: a result, stall or cancellation belonging to an earlier attempt
 * can never reach a later one. Call it from one thread (the main dispatcher).
 */
class GoogleSignInCoordinator(
    private val scope: CoroutineScope,
    private val launchDeadline: Duration = LAUNCH_DEADLINE,
    private val returnGrace: Duration = RETURN_GRACE
) {
    private class Attempt {
        lateinit var watchdog: GoogleRequestWatchdog
        var job: Job? = null
    }

    private var active: Attempt? = null

    /** Latest host state; false until the screen reports, so nothing runs against an unseen window. */
    private var hostInteractive = false

    val inFlight: Boolean get() = active != null

    fun onHostInteractive(interactive: Boolean) {
        hostInteractive = interactive
        active?.watchdog?.onHostInteractive(interactive)
    }

    /** Returns false, doing nothing, while another request is in flight. */
    fun start(request: suspend () -> GoogleSignIn.Result, onOutcome: (GoogleSignIn.Result) -> Unit): Boolean {
        if (active != null) return false
        val attempt = Attempt()
        active = attempt
        attempt.watchdog = GoogleRequestWatchdog(
            scope = scope,
            initialInteractive = hostInteractive,
            launchDeadline = launchDeadline,
            returnGrace = returnGrace,
            onStall = {
                if (active === attempt) {
                    active = null
                    attempt.job?.cancel()
                    onOutcome(UNAVAILABLE)
                }
            }
        )
        attempt.job = scope.launch {
            val raw = try {
                request()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                UNAVAILABLE
            }
            if (active !== attempt) return@launch
            active = null
            attempt.watchdog.finish()
            onOutcome(classify(raw, attempt.watchdog.sawCover))
        }
        return true
    }

    private fun classify(raw: GoogleSignIn.Result, sawCover: Boolean): GoogleSignIn.Result =
        if (raw is GoogleSignIn.Result.Cancelled && !sawCover) UNAVAILABLE else raw

    private companion object {
        val UNAVAILABLE = GoogleSignIn.Result.Failure(GoogleSignIn.Code.UNAVAILABLE)
    }
}

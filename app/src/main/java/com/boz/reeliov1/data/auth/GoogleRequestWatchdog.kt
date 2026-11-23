package com.boz.reeliov1.data.auth

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * How long Reelio may be the focused, resumed window with no Google interface shown before the request
 * is declared stalled. Observed request-to-chooser time was 1.0 s (emulator) and 2.5 s (phone).
 */
val LAUNCH_DEADLINE: Duration = 30.seconds

/**
 * How long the request may stay unanswered once Reelio is interactive again after a Google interface
 * covered it. A genuine dismissal delivers its cancellation within a fraction of this (design D5).
 */
val RETURN_GRACE: Duration = 5.seconds

/**
 * Stall detector for one Credential Manager request (design D4). Time only runs while Reelio is the
 * resumed, focused window, so no deadline can elapse while the user is choosing an account.
 *
 * AWAITING_UI -> (not interactive) -> COVERED -> (interactive) -> RETURNED -> (not interactive) -> COVERED.
 * AWAITING_UI runs the launch deadline, RETURNED the return grace, COVERED no timer. Either deadline
 * elapsing calls [onStall] exactly once. [finish] ends the machine in any state.
 *
 * Callers use it from one thread (the main dispatcher); it is deliberately not thread-safe.
 */
class GoogleRequestWatchdog(
    private val scope: CoroutineScope,
    initialInteractive: Boolean,
    private val launchDeadline: Duration = LAUNCH_DEADLINE,
    private val returnGrace: Duration = RETURN_GRACE,
    private val onStall: () -> Unit
) {
    private enum class State { AWAITING_UI, COVERED, RETURNED, DONE }

    private var state: State
    private var timer: Job? = null

    /** True once the host lost interactivity during this request, i.e. a Google interface covered it. */
    var sawCover: Boolean = false
        private set

    init {
        if (initialInteractive) {
            state = State.AWAITING_UI
            arm(launchDeadline)
        } else {
            state = State.COVERED
            sawCover = true
        }
    }

    fun onHostInteractive(interactive: Boolean) {
        when (state) {
            State.DONE -> Unit
            State.AWAITING_UI, State.RETURNED -> if (!interactive) cover()
            State.COVERED -> if (interactive) {
                state = State.RETURNED
                arm(returnGrace)
            }
        }
    }

    fun finish() {
        state = State.DONE
        timer?.cancel()
        timer = null
    }

    private fun cover() {
        timer?.cancel()
        timer = null
        sawCover = true
        state = State.COVERED
    }

    private fun arm(after: Duration) {
        timer?.cancel()
        timer = scope.launch {
            delay(after)
            if (state == State.DONE) return@launch
            state = State.DONE
            onStall()
        }
    }
}

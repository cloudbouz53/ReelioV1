package com.boz.reeliov1.data.auth

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.boz.reeliov1.data.local.LibraryRepositoryProvider
import com.google.firebase.auth.FirebaseAuthException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The account screen's state machine.
 *
 * It is a thin adapter over the existing [FirebaseAccount]: no auth call is reimplemented here and no
 * principal is ever created implicitly, so there is exactly one authentication engine in the app.
 *
 * Every action ends in one of three outcomes — signed in, a field error, or a reported failure — which
 * is why the screen never has to guess whether to clear the form or keep the user's typing.
 *
 * The local-data disclosure is evaluated *before* a session is established. Afterwards the decision has
 * already been made by the provider, and asking is theatre.
 */
class AccountViewModel(application: Application) : AndroidViewModel(application) {

    data class Fields(
        val email: String = "",
        val password: String = "",
        val emailError: String? = null,
        val passwordError: String? = null
    )

    enum class Mode { SIGN_IN, REGISTER, RESET }

    data class UiState(
        val mode: Mode = Mode.SIGN_IN,
        val fields: Fields = Fields(),
        val busy: Boolean = false,
        /** Stable code for the last failure; the screen localises it. Never a raw SDK message. */
        val failure: String? = null,
        val notice: String? = null,
        val signedInUid: String? = null,
        val signedInEmail: String? = null,
        /** True when this build has no Firebase project: the screen then explains why instead of failing. */
        val unavailable: Boolean = false,
        /** True when a Web OAuth client id is embedded, i.e. the Google provider is provisioned. */
        val googleAvailable: Boolean = false,
        /** A Credential Manager/Google exchange is in flight (the chooser may be on screen). */
        val googleBusy: Boolean = false,
        /** What the user is agreeing to when local records exist. */
        val disclosure: AuthConsent.Reason? = null,
        val disclosureAccepted: Boolean = false,
        /** True once this account has been recorded as consenting, so the box is not asked twice. */
        val consentRecorded: Boolean = false
    ) {
        /** Sign-in/registration is refused until an existing library has been explicitly acknowledged. */
        val canSubmit: Boolean get() = !busy && (disclosure == null || disclosureAccepted)
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val account: FirebaseAccount? = FirebaseAccount.of(application)

    private val googleCoordinator = GoogleSignInCoordinator(viewModelScope)

    init {
        refreshSession()
    }

    /**
     * Session restoration plus the local-data disclosure.
     *
     * Both halves are computed off the main thread: the disclosure opens Room (and reads any legacy files) and
     * a database open on the main thread is a real ANR risk, not a theoretical one.
     */
    fun refreshSession() {
        viewModelScope.launch { restore() }
    }

    private suspend fun restore() = withContext(Dispatchers.IO) {
        val auth = account
        val uid = auth?.currentUid()
        val consent = uid != null && AuthConsent.hasConsent(ConsentPreferences(getApplication()), uid)
        _state.value = _state.value.copy(
            signedInUid = uid,
            signedInEmail = auth?.email(),
            unavailable = auth == null,
            googleAvailable = GoogleSignIn.isConfigured(),
            // Re-asked after every session change, so an account added later cannot inherit an earlier
            // account's answer.
            disclosure = if (uid == null) LocalDataDisclosure.pending(getApplication()) else null,
            consentRecorded = consent
        )
    }

    fun setMode(mode: Mode) {
        _state.value = _state.value.copy(mode = mode, failure = null, notice = null)
    }

    fun setEmail(value: String) {
        _state.value = _state.value.copy(
            fields = _state.value.fields.copy(email = value, emailError = null),
            failure = null
        )
    }

    fun setPassword(value: String) {
        _state.value = _state.value.copy(
            fields = _state.value.fields.copy(password = value, passwordError = null),
            failure = null
        )
    }

    fun acceptDisclosure(accepted: Boolean) {
        _state.value = _state.value.copy(disclosureAccepted = accepted)
    }

    fun submit() {
        val current = _state.value
        if (!current.canSubmit) return
        val emailError = AccountValidation.emailError(current.fields.email)
        val passwordError = if (current.mode == Mode.RESET) null else AccountValidation.passwordError(current.fields.password)
        if (emailError != null || passwordError != null) {
            _state.value = current.copy(
                fields = current.fields.copy(emailError = emailError, passwordError = passwordError)
            )
            return
        }
        val auth = account
        if (auth == null) {
            _state.value = current.copy(unavailable = true)
            return
        }

        _state.value = current.copy(busy = true, failure = null, notice = null)
        viewModelScope.launch {
            try {
                val email = AccountValidation.normalizeEmail(current.fields.email)
                when (current.mode) {
                    Mode.REGISTER -> auth.signUp(email, current.fields.password)
                    Mode.SIGN_IN -> auth.signIn(email, current.fields.password)
                    Mode.RESET -> {
                        auth.sendPasswordReset(email)
                        _state.value = _state.value.copy(busy = false, notice = "RESET_SENT")
                        return@launch
                    }
                }
                val uid = auth.currentUid()
                if (uid != null) AuthConsent.record(ConsentPreferences(getApplication()), uid)
                _state.value = _state.value.copy(busy = false, fields = Fields(), disclosureAccepted = false)
                restore()
            } catch (failure: Throwable) {
                _state.value = _state.value.copy(busy = false, failure = code(failure))
            }
        }
    }

    /**
     * Google sign-in/sign-up: Credential Manager returns an ID token, Firebase exchanges it for the
     * one principal type every other path produces.
     *
     * The form's own gating is reused unchanged (busy, and the local-data disclosure before a session
     * is established). Cancellation is silent; every other outcome is a stable code the screen
     * localises. The token never leaves this call.
     */
    fun signInWithGoogle(context: Context) {
        val current = _state.value
        if (!current.canSubmit) return
        val auth = account
        if (auth == null) {
            _state.value = current.copy(unavailable = true)
            return
        }
        val accepted = googleCoordinator.start(
            request = { GoogleSignIn.requestIdToken(context) },
            onOutcome = { result -> onGoogleOutcome(auth, result) }
        )
        if (!accepted) return
        _state.value = current.copy(busy = true, googleBusy = true, failure = null, notice = null)
    }

    /**
     * Whether the account screen is the resumed, focused window. The stall detector runs only while it
     * is, so no deadline can elapse while a Google interface covers the app.
     */
    fun onHostInteractive(interactive: Boolean) {
        googleCoordinator.onHostInteractive(interactive)
    }

    private fun onGoogleOutcome(auth: FirebaseAccount, result: GoogleSignIn.Result) {
        when (result) {
            is GoogleSignIn.Result.Cancelled ->
                _state.value = _state.value.copy(busy = false, googleBusy = false)
            is GoogleSignIn.Result.Failure ->
                _state.value = _state.value.copy(busy = false, googleBusy = false, failure = result.code)
            is GoogleSignIn.Result.Token -> viewModelScope.launch {
                try {
                    auth.signInWithGoogle(result.idToken)
                    val uid = auth.currentUid()
                    if (uid != null) AuthConsent.record(ConsentPreferences(getApplication()), uid)
                    _state.value = _state.value.copy(
                        busy = false, googleBusy = false, fields = Fields(), disclosureAccepted = false
                    )
                    restore()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    _state.value = _state.value.copy(
                        busy = false, googleBusy = false,
                        failure = GoogleSignIn.firebaseFailureCode((error as? FirebaseAuthException)?.errorCode)
                    )
                }
            }
        }
    }

    /**
     * Sign-out closes the cloud gate first and only then drops the principal.
     *
     * Order matters: if the principal disappeared first, an in-flight write from the previous session
     * would still be admissible and could land under whichever account signs in next.
     */
    fun signOut() {
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true, failure = null, notice = null)
        viewModelScope.launch {
            try {
                LibraryRepositoryProvider.deactivateRoom()
                account?.signOut()
                _state.value = UiState()
                refreshSession()
            } catch (failure: Throwable) {
                _state.value = _state.value.copy(busy = false, failure = code(failure))
            }
        }
    }

    /** Provider codes are mapped to a closed set so the UI never renders a raw SDK message. */
    private fun code(failure: Throwable): String {
        val authCode = (failure as? FirebaseAuthException)?.errorCode ?: return "SIGN_IN_FAILED"
        return when (authCode) {
            "ERROR_INVALID_EMAIL", "ERROR_WRONG_PASSWORD", "ERROR_INVALID_CREDENTIAL" -> "INVALID_CREDENTIALS"
            "ERROR_EMAIL_ALREADY_IN_USE" -> "EMAIL_IN_USE"
            "ERROR_USER_NOT_FOUND" -> "USER_NOT_FOUND"
            "ERROR_USER_DISABLED" -> "USER_DISABLED"
            "ERROR_TOO_MANY_REQUESTS" -> "TOO_MANY_REQUESTS"
            "ERROR_NETWORK_REQUEST_FAILED" -> "NETWORK_UNAVAILABLE"
            "ERROR_WEAK_PASSWORD" -> "PASSWORD_TOO_SHORT"
            else -> "SIGN_IN_FAILED"
        }
    }
}

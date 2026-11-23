package com.boz.reeliov1.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.boz.reeliov1.R
import com.boz.reeliov1.data.auth.AccountViewModel
import com.boz.reeliov1.ui.components.ReelioInfoCallout
import com.boz.reeliov1.ui.components.ReelioPasswordField
import com.boz.reeliov1.ui.components.ReelioPrimaryButton
import com.boz.reeliov1.ui.components.ReelioSecondaryButton
import com.boz.reeliov1.ui.components.ReelioSectionLabel
import com.boz.reeliov1.ui.components.ReelioSettingsGroup
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.components.ReelioTextField
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

/**
 * Sign-in, registration, password reset and sign-out, in the app's own visual language.
 *
 * Everything here is presentation: the rules live in `AccountValidation`, the consent decision in
 * `AuthConsent`, and the provider calls in the existing `FirebaseAccount`. That split is why the screen
 * can be translated without touching a rule, and why the rules are tested without a device.
 *
 * RTL comes from the existing window locals — no `start`/`end` padding is hand-computed here — and every
 * colour and text style is taken from the theme, so light and dark both follow automatically.
 */
@Composable
fun AccountScreen(
    onBackClick: () -> Unit,
    viewModel: AccountViewModel = viewModel(),
    /**
     * First-run framing shown above the form. The start-up gate needs it because it presents this
     * screen as the root of the app, where "Account" alone would not say why sign-in is required.
     */
    intro: String? = null
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // Credential Manager presents its own chooser UI, so it needs the Activity window. Unwrapping
    // here keeps the ViewModel free of Android UI types while still failing closed in previews/tests.
    val context = LocalContext.current
    val chromeContext = remember(context) { context.findActivity() ?: context }
    ReportHostInteractivity(viewModel)

    ReelioSettingsScaffold(
        title = stringResource(R.string.account_title),
        onBackClick = onBackClick
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (intro != null) {
                ReelioInfoCallout(icon = ReelioIcons.Shield, text = intro)
            }
            if (state.unavailable) {
                ReelioInfoCallout(
                    icon = ReelioIcons.Shield,
                    text = stringResource(R.string.account_unavailable_title) + "\n\n" +
                        stringResource(R.string.account_unavailable_body)
                )
            }

            if (state.signedInUid != null) {
                SignedInCard(
                    email = state.signedInEmail.orEmpty(),
                    busy = state.busy,
                    consentRecorded = state.consentRecorded,
                    onSignOut = viewModel::signOut
                )
            } else {
                if (state.disclosure != null && !state.disclosureAccepted) {
                    DisclosureCard(onAccept = viewModel::acceptDisclosure)
                }
                CredentialsForm(
                    state = state,
                    viewModel = viewModel,
                    onGoogleClick = { viewModel.signInWithGoogle(chromeContext) }
                )
            }

            state.failure?.let { code -> ErrorText(code) }
            if (state.notice == "RESET_SENT") {
                Text(
                    text = stringResource(R.string.account_notice_reset_sent),
                    style = ReelioTheme.typography.supportingText,
                    color = ReelioTheme.colors.foreground,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun SignedInCard(
    email: String,
    busy: Boolean,
    consentRecorded: Boolean,
    onSignOut: () -> Unit
) {
    ReelioSettingsGroup {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ReelioIcon(imageVector = ReelioIcons.UserCircle, contentDescription = null, size = 20.dp)
                Text(
                    text = stringResource(R.string.account_signed_in_as, email.ifBlank { "—" }),
                    style = ReelioTheme.typography.settingRowTitle,
                    color = ReelioTheme.colors.foreground
                )
            }
            if (consentRecorded) {
                Text(
                    text = stringResource(R.string.account_consent_recorded),
                    style = ReelioTheme.typography.supportingText,
                    color = ReelioTheme.colors.mutedForeground
                )
            }
            ReelioPrimaryButton(
                text = stringResource(R.string.account_action_sign_out),
                onClick = onSignOut,
                enabled = !busy
            )
        }
    }
}

@Composable
private fun DisclosureCard(onAccept: (Boolean) -> Unit) {
    var accepted by remember { mutableStateOf(false) }
    ReelioInfoCallout(
        icon = ReelioIcons.Shield,
        text = stringResource(R.string.account_disclosure_title) + "\n\n" +
            stringResource(R.string.account_disclosure_body)
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            // The whole row is the target, so the label is part of the control for accessibility and RTL.
            .toggleable(value = accepted, role = Role.Checkbox, onValueChange = { onAccept(it) })
            .padding(vertical = 4.dp)
    ) {
        Checkbox(checked = accepted, onCheckedChange = null)
        Text(
            text = stringResource(R.string.account_disclosure_accept),
            style = ReelioTheme.typography.supportingText,
            color = ReelioTheme.colors.foreground
        )
    }
}

@Composable
private fun CredentialsForm(
    state: AccountViewModel.UiState,
    viewModel: AccountViewModel,
    onGoogleClick: () -> Unit
) {
    var passwordVisible by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ReelioSectionLabel(
            text = when (state.mode) {
                AccountViewModel.Mode.SIGN_IN -> stringResource(R.string.account_mode_sign_in)
                AccountViewModel.Mode.REGISTER -> stringResource(R.string.account_mode_register)
                AccountViewModel.Mode.RESET -> stringResource(R.string.account_mode_reset)
            }
        )
        ReelioTextField(
            value = state.fields.email,
            onValueChange = viewModel::setEmail,
            label = stringResource(R.string.account_email_label),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            leadingIcon = ReelioIcons.UserCircle
        )
        state.fields.emailError?.let { FieldErrorText(it) }

        if (state.mode != AccountViewModel.Mode.RESET) {
            ReelioPasswordField(
                value = state.fields.password,
                onValueChange = viewModel::setPassword,
                isVisible = passwordVisible,
                onToggleVisibility = { passwordVisible = !passwordVisible },
                label = stringResource(R.string.account_password_label),
                statusText = state.fields.passwordError?.let { stringResource(errorText(it)) }
            )
        }

        ReelioPrimaryButton(
            text = when (state.mode) {
                AccountViewModel.Mode.SIGN_IN -> stringResource(R.string.account_action_sign_in)
                AccountViewModel.Mode.REGISTER -> stringResource(R.string.account_action_register)
                AccountViewModel.Mode.RESET -> stringResource(R.string.account_action_reset)
            },
            onClick = viewModel::submit,
            enabled = state.canSubmit
        )

        // One Google flow serves both sign-in and sign-up: the provider creates the account on first
        // use and signs in to it afterwards. It sits below the email action so the existing design
        // and the single primary button are unchanged. A password reset is not a session, so the
        // provider is not offered there.
        if (state.mode != AccountViewModel.Mode.RESET) {
            ReelioSecondaryButton(
                text = stringResource(R.string.account_google_continue),
                onClick = onGoogleClick,
                enabled = state.canSubmit && !state.googleBusy,
                modifier = Modifier.testTag("account_google_button")
            )
        }

        // Mode switches are plain text buttons so the screen keeps exactly one primary action.
        when (state.mode) {
            AccountViewModel.Mode.SIGN_IN -> {
                TextButton(onClick = { viewModel.setMode(AccountViewModel.Mode.RESET) }) {
                    Text(stringResource(R.string.account_forgot_password))
                }
                TextButton(onClick = { viewModel.setMode(AccountViewModel.Mode.REGISTER) }) {
                    Text(stringResource(R.string.account_switch_to_register))
                }
            }
            AccountViewModel.Mode.REGISTER -> TextButton(onClick = { viewModel.setMode(AccountViewModel.Mode.SIGN_IN) }) {
                Text(stringResource(R.string.account_switch_to_sign_in))
            }
            AccountViewModel.Mode.RESET -> TextButton(onClick = { viewModel.setMode(AccountViewModel.Mode.SIGN_IN) }) {
                Text(stringResource(R.string.account_switch_to_sign_in))
            }
        }
    }
}

@Composable
private fun FieldErrorText(code: String) {
    Text(
        text = stringResource(errorText(code)),
        style = ReelioTheme.typography.supportingText,
        color = ReelioTheme.colors.destructive,
        modifier = Modifier.padding(horizontal = 4.dp)
    )
}

@Composable
private fun ErrorText(code: String) {
    Text(
        text = stringResource(errorText(code)),
        style = ReelioTheme.typography.supportingText,
        color = ReelioTheme.colors.destructive,
        modifier = Modifier.padding(horizontal = 4.dp)
    )
}

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

/** One mapping from a stable code to a localised sentence. Unknown codes fall back, never crash. */
@StringRes
private fun errorText(code: String): Int = when (code) {
    "EMAIL_REQUIRED" -> R.string.account_error_email_required
    "EMAIL_INVALID" -> R.string.account_error_email_invalid
    "PASSWORD_REQUIRED" -> R.string.account_error_password_required
    "PASSWORD_TOO_SHORT" -> R.string.account_error_password_too_short
    "PASSWORD_TOO_LONG" -> R.string.account_error_password_too_long
    "INVALID_CREDENTIALS" -> R.string.account_error_invalid_credentials
    "EMAIL_IN_USE" -> R.string.account_error_email_in_use
    "USER_NOT_FOUND" -> R.string.account_error_user_not_found
    "USER_DISABLED" -> R.string.account_error_user_disabled
    "TOO_MANY_REQUESTS" -> R.string.account_error_too_many_requests
    "NETWORK_UNAVAILABLE" -> R.string.account_error_network_unavailable
    "GOOGLE_NOT_CONFIGURED" -> R.string.account_error_google_not_configured
    "GOOGLE_NO_ACCOUNT" -> R.string.account_error_google_no_account
    "GOOGLE_UNAVAILABLE" -> R.string.account_error_google_unavailable
    "GOOGLE_ACCOUNT_CONFLICT" -> R.string.account_error_google_conflict
    else -> R.string.account_error_sign_in_failed
}

/**
 * Reports whether this screen is the resumed, focused window. A Google interface covering the app pauses
 * it or takes window focus, which is what suspends the stall deadlines.
 *
 * Lifecycle changes arrive through a synchronous observer rather than a Compose effect, because effects
 * can be delayed while the activity is stopped. Leaving the composition reports "not interactive", so a
 * screen that is gone can never trigger recovery.
 */
@Composable
private fun ReportHostInteractivity(viewModel: AccountViewModel) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val windowInfo = LocalWindowInfo.current
    val tracker = remember(viewModel) { InteractivityTracker(viewModel::onHostInteractive) }
    DisposableEffect(lifecycleOwner, tracker) {
        tracker.setResumed(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ ->
            tracker.setResumed(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            tracker.reportGone()
        }
    }
    LaunchedEffect(windowInfo, tracker) {
        snapshotFlow { windowInfo.isWindowFocused }.collect { tracker.setFocused(it) }
    }
}

/** Combines "resumed" and "window focused" into the single interactivity signal. */
private class InteractivityTracker(private val report: (Boolean) -> Unit) {
    private var resumed = false
    private var focused = true

    fun setResumed(value: Boolean) { resumed = value; report(resumed && focused) }
    fun setFocused(value: Boolean) { focused = value; report(resumed && focused) }
    fun reportGone() { resumed = false; report(false) }
}

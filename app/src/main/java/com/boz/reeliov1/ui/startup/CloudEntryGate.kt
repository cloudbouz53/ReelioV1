package com.boz.reeliov1.ui.startup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.boz.reeliov1.R
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import com.boz.reeliov1.data.startup.CloudStartupState
import com.boz.reeliov1.ui.components.ReelioInfoCallout
import com.boz.reeliov1.ui.components.ReelioPrimaryButton
import com.boz.reeliov1.ui.components.ReelioSettingsScaffold
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.screens.AccountScreen
import com.boz.reeliov1.ui.theme.ReelioTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * The start-up gate for a ROOM build, and the replacement for the legacy "Backend Setup" screen.
 *
 * That screen asked for a FastAPI base URL and access token — configuration a ROOM build never reads.
 * Gating on it therefore deadlocked the isolated staging app: it demanded a backend that not only does
 * not exist but is *never contacted* in this mode. The correct gate is the one the migration already
 * defined: [CloudStartupState]. Authentication is not skipped or softened here; it is the gate.
 *
 * Every branch is a state the coordinator actually produces, and none of them is "partially signed in":
 *  - nothing installed or `Inert`  -> this build has no cloud binding; say so and stay local
 *  - still evaluating              -> progress, never a wrong message
 *  - `SignedOut`/`LocalDataNeedsAccount` -> the existing sign-in surface, unmodified
 *  - `LocalDataNeedsConfirmation`  -> explicit per-uid consent before anything is uploaded
 *  - `Ready`                       -> the app, whose repositories now read the real project
 *  - `Blocked`                     -> fail closed, with the code, and a retry that re-evaluates
 */
@Composable
fun CloudEntryGate(content: @Composable () -> Unit) {
    val boot = AndroidCloudStartup.state()
    val state by (boot ?: NOTHING).collectAsState()
    val scope = rememberCoroutineScope()

    when (val current = state) {
        null ->
            if (boot == null) {
                GateMessage(
                    title = stringResource(R.string.startup_not_configured_title),
                    body = stringResource(R.string.startup_not_configured_body)
                )
            } else {
                Box(Modifier.fillMaxSize().background(ReelioTheme.colors.background), Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(36.dp), color = ReelioTheme.colors.primary)
                }
            }

        CloudStartupState.Inert -> GateMessage(
            title = stringResource(R.string.startup_not_configured_title),
            body = stringResource(R.string.startup_not_configured_body)
        )

        CloudStartupState.SignedOut -> AccountScreen(
            onBackClick = { /* the gate is the root: there is nothing behind it */ },
            intro = stringResource(R.string.startup_sign_in_body)
        )

        is CloudStartupState.LocalDataNeedsAccount -> AccountScreen(
            onBackClick = { },
            intro = stringResource(R.string.startup_local_data_body)
        )

        is CloudStartupState.LocalDataNeedsConfirmation -> ReelioSettingsScaffold(
            title = stringResource(R.string.startup_consent_title)
        ) {
            ReelioInfoCallout(
                icon = ReelioIcons.Shield,
                text = stringResource(
                    if (current.records == 1) R.string.startup_consent_body
                    else R.string.startup_consent_body_plural,
                    current.records
                )
            )
            ReelioPrimaryButton(
                text = stringResource(R.string.startup_consent_action),
                onClick = { scope.launch { AndroidCloudStartup.confirmLocalData(current.uid) } }
            )
        }

        is CloudStartupState.Ready -> content()

        is CloudStartupState.Blocked -> ReelioSettingsScaffold(
            title = stringResource(R.string.startup_blocked_title)
        ) {
            ReelioInfoCallout(
                icon = ReelioIcons.Shield,
                text = stringResource(R.string.startup_blocked_body, current.code)
            )
            ReelioPrimaryButton(
                text = stringResource(R.string.startup_retry),
                onClick = { scope.launch { AndroidCloudStartup.current()?.start() } }
            )
        }
    }
}

@Composable
private fun GateMessage(title: String, body: String) = ReelioSettingsScaffold(title = title) {
    ReelioInfoCallout(icon = ReelioIcons.Shield, text = body)
}

/** Stands in for a not-installed coordinator so the composable has one stable flow to collect. */
private val NOTHING = MutableStateFlow<CloudStartupState?>(null)

package com.boz.reeliov1.ui.screens

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.R
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.auth.FirebaseIdentity
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The authentication screen must be usable through the real application path, in both languages and both
 * themes. These assertions are about what a user can do — type, submit, switch mode — rather than about
 * internal state, because the point of Phase A is that this is not a test-only surface.
 *
 * The build under test binds no Firebase project, so the screen must also prove it fails closed: it says
 * so in a sentence rather than showing a form that pretends to work.
 */
@RunWith(AndroidJUnit4::class)
class AccountScreenInstrumentationTest {

    @get:Rule val compose = createComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun string(@StringRes id: Int, locale: String? = null): String {
        if (locale == null) return context.getString(id)
        val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale(locale)) }
        return context.createConfigurationContext(configuration).getString(id)
    }

    /**
     * Clicks by semantics rather than by touch coordinates.
     *
     * The form scrolls, and on a phone viewport the primary action can sit below the fold; injecting a
     * touch at an off-screen coordinate fails for reasons that have nothing to do with the behaviour under
     * test. The OnClick action is the same action a real tap dispatches.
     */
    private fun click(text: String) = compose.onAllNodes(hasText(text) and hasClickAction())[0]
        .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)

    private fun setContent(language: AppLanguage = AppLanguage.ENGLISH, theme: ThemeMode = ThemeMode.LIGHT) {
        compose.setContent {
            ReelioTheme(themeMode = theme, language = language) {
                AccountScreen(onBackClick = {})
            }
        }
    }

    /**
     * The real sign-in state, which is what decides whether this screen shows a form at all.
     *
     * This used to be implicit. The class asserts the *form*, and it assumed a build with no Firebase
     * project; the staging configuration binds `reelio-staging`, and a device left signed in by an earlier
     * run legitimately renders the "signed in as …" card instead — so five assertions looked for inputs
     * that the screen was correct not to render. Resetting the session first makes the state under test
     * explicit instead of inherited from whatever the last run left behind.
     */
    private fun resetSession() {
        FirebaseIdentity.auth(context)?.signOut()
        compose.waitForIdle()
    }

    private fun projectBound(): Boolean = FirebaseIdentity.auth(context) != null

    /** The label is its own Text node, so inputs are addressed by their edit action, in layout order. */
    private fun typeEmail(value: String) = compose.onAllNodes(hasSetTextAction())[0].performTextInput(value)
    private fun typePassword(value: String) = compose.onAllNodes(hasSetTextAction())[1].performTextInput(value)

    @Test
    fun englishLightRendersTheSignInFormAndFailsClosedWithoutAProject() {
        resetSession()
        setContent()
        compose.onNodeWithText(string(R.string.account_title)).assertIsDisplayed()
        compose.onNodeWithText(string(R.string.account_email_label)).assertIsDisplayed()
        compose.onNodeWithText(string(R.string.account_password_label)).assertIsDisplayed()
        val notice = compose.onAllNodesWithText(string(R.string.account_unavailable_title), substring = true)
            .fetchSemanticsNodes().isNotEmpty()
        if (projectBound()) {
            assertTrue(
                "a bound project must not apologise for being unusable",
                !notice
            )
        } else {
            assertTrue(
                "the unavailable notice must be visible when no project is bound",
                notice
            )
        }
    }

    @Test
    fun arabicAndDarkRenderTheSameControlsFromArabicResources() {
        resetSession()
        setContent(language = AppLanguage.ARABIC, theme = ThemeMode.DARK)
        // Asserted against the Arabic resource table, so a missing translation fails here rather than
        // silently rendering English text inside an RTL layout.
        compose.onNodeWithText(string(R.string.account_email_label, locale = "ar")).assertIsDisplayed()
        // The section label and the primary action share this wording in Arabic, so both are accepted.
        assertTrue(
            "the Arabic sign-in action must be rendered",
            compose.onAllNodesWithText(string(R.string.account_action_sign_in, locale = "ar"))
                .fetchSemanticsNodes().isNotEmpty()
        )
        assertTrue(
            "the Arabic register prompt must be rendered",
            compose.onAllNodesWithText(string(R.string.account_switch_to_register, locale = "ar"))
                .fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun aMalformedEmailIsRejectedWithALocalisedFieldError() {
        resetSession()
        setContent()
        typeEmail("not-an-email")
        typePassword("correct horse battery")
        click(string(R.string.account_action_sign_in))

        compose.onNodeWithText(string(R.string.account_error_email_invalid)).assertIsDisplayed()
    }

    @Test
    fun aShortPasswordIsRejectedBeforeAnyCall() {
        resetSession()
        setContent()
        typeEmail("person@example.com")
        typePassword("short")
        click(string(R.string.account_action_sign_in))

        assertTrue(
            "a short password must be refused locally",
            compose.onAllNodesWithText(string(R.string.account_error_password_too_short)).fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun googleIsOfferedForSignInAndRegistrationButNotForPasswordReset() {
        resetSession()
        setContent()
        val label = string(R.string.account_google_continue)
        assertTrue(
            "Google sign-in must be offered on the sign-in form",
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        )

        click(string(R.string.account_switch_to_register))
        assertTrue(
            "the same Google flow must serve registration",
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        )

        compose.onNode(hasText(string(R.string.account_switch_to_sign_in))).performClick()
        compose.onNode(hasText(string(R.string.account_forgot_password))).performClick()
        assertTrue(
            "a password reset is not a session, so the provider must not be offered",
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty()
        )
    }

    @Test
    fun switchingToResetHidesThePasswordField() {
        resetSession()
        setContent()
        compose.onNode(hasText(string(R.string.account_forgot_password))).performClick()

        assertTrue(
            "a reset must not ask for a password",
            compose.onAllNodesWithText(string(R.string.account_password_label)).fetchSemanticsNodes().isEmpty()
        )
        compose.onNodeWithText(string(R.string.account_action_reset)).assertIsDisplayed()
    }
}

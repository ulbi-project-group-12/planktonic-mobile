package app.mobile

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import app.mobile.api.apis.PasswordResetApi
import app.mobile.api.models.AuthConfirmPasswordReset200Response
import app.mobile.api.models.AuthConfirmPasswordResetRequest
import app.mobile.api.models.AuthRequestPasswordReset202Response
import app.mobile.api.models.AuthRequestPasswordResetRequest
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.PasswordResetRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.ui.AppRoot
import app.mobile.ui.AppState
import app.mobile.ui.auth.FormState
import app.mobile.ui.auth.NewPasswordProblem
import app.mobile.ui.auth.PasswordResetViewModel
import app.mobile.ui.auth.ResetLinkInBrowser
import app.mobile.ui.auth.ResetStep
import app.mobile.ui.auth.SessionRoot
import app.mobile.ui.auth.newPasswordProblem
import app.mobile.ui.theme.AppTheme
import app.mobile.version.AppVersion
import app.mobile.version.UpdateRequirement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog

private const val PASSWORD = "correct horse battery"
private val NEWER_TOKEN = "n".repeat(43)

private val UPDATE = AppState.UpdateRequired(UpdateRequirement(AppVersion(9, 0, 0), null))

/** What a browser declares. */
private val WEB_PAGES = IntentFilter(Intent.ACTION_VIEW).apply {
    addCategory(Intent.CATEGORY_DEFAULT)
    addCategory(Intent.CATEGORY_BROWSABLE)
    addDataScheme("http")
    addDataScheme("https")
}

/** "Forgot password?" and the reset link's screen (UL-813), from the intent to the request. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class PasswordResetTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private class FakePasswordResetApi : PasswordResetApi {
        val confirmed = mutableListOf<AuthConfirmPasswordResetRequest>()
        val requested = mutableListOf<String>()
        var confirmAnswer: suspend (AuthConfirmPasswordResetRequest) -> Unit = {}
        var requestAnswer: suspend () -> Unit = {}

        override suspend fun authConfirmPasswordReset(authConfirmPasswordResetRequest: AuthConfirmPasswordResetRequest): AuthConfirmPasswordReset200Response {
            confirmed += authConfirmPasswordResetRequest
            confirmAnswer(authConfirmPasswordResetRequest)
            return AuthConfirmPasswordReset200Response("password_reset")
        }

        override suspend fun authRequestPasswordReset(authRequestPasswordResetRequest: AuthRequestPasswordResetRequest): AuthRequestPasswordReset202Response {
            requested += authRequestPasswordResetRequest.email
            requestAnswer()
            return AuthRequestPasswordReset202Response(30)
        }
    }

    private val store = MemoryTokenStore()
    private val api = FakePasswordResetApi()
    private val meApi = FakeMeApi { me() }
    private val emailLinkSignIn = FakeEmailLinkSignInApi()
    private val appLinks = appLinksFor()
    private val auth = AuthRepository(
        store, FakeCurrentUserDao(), FakeLoginApi { error("not used") }, FakeRegisterApi(), SessionApi(FakeMeApi { me() }), FakeEmailVerificationApi(),
        SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), emailLinkSignIn,
        SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
    )
    private fun newViewModel() = PasswordResetViewModel(appLinks, PasswordResetRepository(api, SessionApi(meApi), store.signIns))
    private val viewModel by lazy { newViewModel() }
    private val restoration = StateRestorationTester(compose)

    private fun link(token: String = LINK_TOKEN) = "https://app.example.com/reset-password#$token"

    private fun signIn() = runBlocking { auth.beginSession(Tokens("a1", "r1")) }

    /** The app below the root gate; signed in it shows one field whose text is saved state. */
    private fun show() {
        val authViewModel = authViewModel(auth, store, appLinks)
        restoration.setContent {
            AppTheme {
                SessionRoot(authViewModel, viewModel) { _, _ ->
                    var draft by rememberSaveable { mutableStateOf("") }
                    Text("Home")
                    TextField(draft, { draft = it }, label = { Text("Draft") })
                }
            }
        }
        compose.waitForIdle()
    }

    private fun open(token: String = LINK_TOKEN) = compose.runOnIdle { assertTrue(appLinks.offer(link(token))) }

    private fun type(field: String, text: String) =
        compose.onNode(hasText(field) and hasSetTextAction()).performScrollTo().performTextInput(text)

    private fun typePasswords(confirmation: String = PASSWORD) {
        type("New password", PASSWORD)
        type("Repeat the new password", confirmation)
    }

    private fun tap(button: String) {
        compose.onNodeWithText(button).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun sees(text: String) = compose.onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()

    private fun seesNo(text: String) = compose.onNodeWithText(text, substring = true).assertDoesNotExist()

    // The request.

    @Test
    fun aRequestGetsTheSameAnswerForEveryAddress() {
        show()
        tap("Forgot password?")
        compose.onNodeWithText("Forgot your password?").assertIsFocused()
        compose.onNodeWithText("Send reset link").assertIsNotEnabled()
        type("Email", " nobody@example.com ")
        tap("Send reset link")

        assertEquals(listOf("nobody@example.com"), api.requested)
        compose.onNodeWithText("Check your email").assertIsFocused()
        sees("If nobody@example.com belongs to an account, an email with a password reset link will arrive there soon. The link works once, for 30 min.")
        tap("Back to sign-in")
        compose.onNodeWithText("Forgot password?").assertExists()
        assertNull("nothing of it is left", viewModel.requested.value)
    }

    @Test
    fun aRefusedRequestKeepsTheAddressAndSaysWhy() {
        show()
        tap("Forgot password?")
        type("Email", "ada@example.com")
        for ((error, text) in listOf(
            httpError(429, """{"code":"auth.too_many_password_reset_requests","retryAfterSeconds":890}""") to "Try again in 15 min.",
            httpError(429, """{"code":"request.rate_limited","retryAfterMs":29500}""") to "Try again in 30 s.",
            httpError(429, """{"code":"request.rate_limited","retryAfterMs":1e18}""") to "Too many attempts. Try again later.",
            httpError(503, """{"code":"auth.password_reset_unavailable"}""") to "Password reset isn’t available right now.",
            httpError(400, """{"code":"validation.failed","issues":[{"path":"email","code":"invalid_format"}]}""") to "Enter a valid email.",
        )) {
            api.requestAnswer = { throw error }
            tap("Send reset link")
            sees(text)
            compose.onNode(hasText("ada@example.com") and hasSetTextAction()).assertExists()
            compose.onNodeWithText("Send reset link").assertIsEnabled()
        }
    }

    @Test
    fun aRequestLeftBehindNeverComesBack() {
        val answer = CompletableDeferred<Unit>()
        api.requestAnswer = { answer.await() }
        show()
        tap("Forgot password?")
        type("Email", "ada@example.com")
        tap("Send reset link")
        compose.onNodeWithText("Send reset link").assertIsNotEnabled()
        tap("Back to sign-in")
        answer.complete(Unit)
        compose.waitForIdle()

        tap("Forgot password?")
        compose.onNodeWithText("Forgot your password?").assertExists()
        assertEquals(FormState(), viewModel.request.value)
    }

    @Test
    fun aFailedSignInLinkExplainsItselfOverTheRequest() {
        emailLinkSignIn.answer = { throw httpError(400, """{"code":"auth.email_link_invalid"}""") }
        show()
        tap("Forgot password?")
        compose.runOnIdle { appLinks.offer("https://app.example.com/login/link#$LINK_TOKEN") }

        compose.onNodeWithText("Forgot password?").assertExists()
        assertEquals(1, emailLinkSignIn.tokens.size)
    }

    // The new password.

    @Test
    fun theLinkChangesThePasswordAndThePersonSignsInAgain() {
        appLinks.offer(link())
        show()
        compose.onNodeWithText("Choose a new password").assertIsFocused()
        seesNo("You’re signed in here.")
        typePasswords()
        tap("Reset password")

        assertEquals(listOf(AuthConfirmPasswordResetRequest(PASSWORD, PASSWORD, LINK_TOKEN)), api.confirmed)
        compose.onNodeWithText("Password changed").assertIsFocused()
        sees("Sign in with the new password.")
        assertNull("the token is forgotten", appLinks.resetLink.value?.token)
        assertEquals("", viewModel.password + viewModel.confirmation)
        assertNull("nobody is signed in by it", store.tokens.value)
        tap("Sign in")
        compose.onNodeWithText("Forgot password?").assertExists()
        assertNull(appLinks.resetLink.value)
    }

    @Test
    fun theRulesAreTheContracts() {
        assertEquals(NewPasswordProblem.TOO_SHORT, newPasswordProblem("a".repeat(14), "a".repeat(14)))
        assertNull(newPasswordProblem("a".repeat(15), "a".repeat(15)))
        // An emoji is one code point and two UTF-16 units.
        assertEquals(NewPasswordProblem.TOO_SHORT, newPasswordProblem("😀".repeat(14), "😀".repeat(14)))
        assertNull(newPasswordProblem("😀".repeat(64), "😀".repeat(64)))
        assertEquals(NewPasswordProblem.TOO_LONG, newPasswordProblem("😀".repeat(65), "😀".repeat(65)))
        assertEquals(NewPasswordProblem.TOO_LONG, newPasswordProblem("a".repeat(129), "a".repeat(129)))
        // Composed and decomposed é look alike and differ.
        assertEquals(NewPasswordProblem.MISMATCH, newPasswordProblem("é".repeat(15), "e\u0301".repeat(15)))
    }

    @Test
    fun aMismatchIsShownAndNotSent() {
        appLinks.offer(link())
        show()
        typePasswords(confirmation = "something else entirely")

        sees("The passwords do not match.")
        compose.onNodeWithText("Reset password").assertIsNotEnabled()
        compose.runOnIdle(viewModel::submit)
        assertTrue(api.confirmed.isEmpty())
    }

    @Test
    fun aPasswordTooLongInEmojiIsExplained() {
        appLinks.offer(link())
        show()
        type("New password", "😀".repeat(65))
        sees("The password must be at most 128 characters long. Most emoji count as two or more.")
    }

    @Test
    fun aRefusedPasswordKeepsTheFormAndTheLink() {
        appLinks.offer(link())
        show()
        typePasswords()
        for ((error, text) in listOf(
            httpError(400, """{"code":"validation.failed","issues":[{"path":"password","code":"auth.password_compromised"}]}""") to "data breach",
            httpError(429, """{"code":"auth.too_many_password_reset_attempts","retryAfterSeconds":45}""") to "Try again in 45 s.",
            httpError(503, """{"code":"auth.password_reset_unavailable"}""") to "Password reset isn’t available right now.",
            java.io.IOException("offline") to "No connection to the server.",
            kotlinx.serialization.SerializationException("a page, not JSON") to "The server cannot do this right now.",
        )) {
            api.confirmAnswer = { throw error }
            tap("Reset password")
            sees(text)
        }
        api.confirmAnswer = {}
        tap("Reset password")
        sees("Password changed")
        assertEquals(setOf(AuthConfirmPasswordResetRequest(PASSWORD, PASSWORD, LINK_TOKEN)), api.confirmed.toSet())
    }

    @Test
    fun aDeadLinkOffersANewOne() {
        api.confirmAnswer = { throw httpError(410, """{"code":"auth.password_reset_invalid"}""") }
        appLinks.offer(link())
        show()
        typePasswords()
        tap("Reset password")

        compose.onNodeWithText("This reset link doesn’t work").assertIsFocused()
        assertNull(appLinks.resetLink.value?.token)
        tap("Request a new link")
        type("Email", "ada@example.com")
        tap("Send reset link")
        assertEquals(listOf("ada@example.com"), api.requested)
        tap("Back to sign-in")
        assertNull(appLinks.resetLink.value)
    }

    @Test
    fun aMalformedLinkIsADeadOne() {
        show()
        for (url in listOf("https://app.example.com/reset-password", link("short"), link("%zz ^"), link("$LINK_TOKEN="))) {
            compose.runOnIdle { assertTrue(url, appLinks.offer(url)) }
            compose.waitForIdle()
            compose.onNodeWithText("This reset link doesn’t work").assertIsDisplayed()
            compose.runOnIdle(viewModel::close)
            compose.waitForIdle()
        }
        for (url in listOf("https://evil.example.org/reset-password#$LINK_TOKEN", "http://app.example.com/reset-password#$LINK_TOKEN", "https://app.example.com/reset-password/x#$LINK_TOKEN")) {
            compose.runOnIdle { assertFalse(url, appLinks.offer(url)) }
        }
        assertNull(viewModel.open.value)
    }

    // Signed in.

    @Test
    fun aLinkOfAnotherAccountLeavesThisOneSignedIn() {
        signIn()
        show()
        compose.onNode(hasText("Draft") and hasSetTextAction()).performTextInput("half a message")
        open()
        seesNo("Home")
        sees("You’re signed in here. If this link is for the same account, you’ll be signed out here too, and messages not sent yet will be deleted.")
        typePasswords()
        tap("Reset password")

        sees("The account of this link was signed out on all its devices.")
        sees("You’re still signed in here as ada@example.com: that is another account.")
        assertEquals(Tokens("a1", "r1"), store.tokens.value)
        tap("Close")
        compose.onNodeWithText("Home").assertExists()
        compose.onNodeWithText("half a message").assertExists()
    }

    @Test
    fun aLinkOfThisAccountEndsItsSessionAndLeavesNothingToTheNext() {
        signIn()
        // What the rejected refresh does (see overTheAppsOwnClients…).
        meApi.answer = {
            store.rotate("r1", null)
            throw httpError(401)
        }
        show()
        compose.onNode(hasText("Draft") and hasSetTextAction()).performTextInput("half a message")
        open()
        typePasswords()
        tap("Reset password")

        sees("Your password was reset and you were signed out on all your devices.")
        seesNo("still signed in")
        tap("Sign in")
        compose.onNodeWithText("Forgot password?").assertExists()
        signIn()
        compose.waitForIdle()
        compose.onNodeWithText("Home").assertExists()
        compose.onNodeWithText("half a message").assertDoesNotExist()
    }

    @Test
    fun withoutAnAnswerAboutTheSessionNothingIsGuessed() {
        signIn()
        val answer = CompletableDeferred<Unit>()
        meApi.answer = {
            answer.await()
            throw java.io.IOException("offline")
        }
        show()
        open()
        typePasswords()
        tap("Reset password")

        sees("Password changed")
        answer.complete(Unit)
        compose.waitForIdle()
        sees("The account of this link was signed out on all its devices.")
        seesNo("still signed in")
        assertNotNull(store.tokens.value)
    }

    @Test
    fun aSignInThatChangesDuringTheResetNeitherStopsNorNamesIt() {
        signIn()
        val answer = CompletableDeferred<Unit>()
        val me = CompletableDeferred<Unit>()
        api.confirmAnswer = { answer.await() }
        meApi.answer = {
            me.await()
            me()
        }
        show()
        open()
        typePasswords()
        tap("Reset password")
        compose.runOnIdle { store.save(Tokens("a2", "r2")) }
        answer.complete(Unit)
        compose.waitForIdle()
        sees("Password changed")

        // Asked for the second sign-in, answered in the third: nobody's answer any more.
        compose.runOnIdle { store.save(Tokens("a3", "r3")) }
        me.complete(Unit)
        compose.waitForIdle()
        assertEquals(ResetStep.Done(), viewModel.open.value?.step)
        assertEquals(Tokens("a3", "r3"), store.tokens.value)
    }

    @Test
    fun aSignInBegunDuringTheResetIsNotCalledAnotherAccount() {
        for (before in listOf(false, true)) {
            if (before) signIn()
            val answer = CompletableDeferred<Unit>()
            api.confirmAnswer = { answer.await() }
            if (!before) show()
            open()
            compose.waitForIdle()
            typePasswords()
            tap("Reset password")
            compose.runOnIdle { store.save(Tokens("new", "new-refresh")) }
            answer.complete(Unit)
            compose.waitForIdle()
            assertEquals("signed in before: $before", ResetStep.Done(), viewModel.open.value?.step)
            compose.runOnIdle(viewModel::close)
            compose.waitForIdle()
        }
    }

    @Test
    fun aResetThatPassedUnderANewerLinkStillEndsTheSession() {
        signIn()
        meApi.answer = {
            store.rotate("r1", null)
            throw httpError(401)
        }
        val answer = CompletableDeferred<Unit>()
        api.confirmAnswer = { answer.await() }
        show()
        open()
        typePasswords()
        tap("Reset password")
        open(NEWER_TOKEN)
        compose.waitForIdle()
        answer.complete(Unit)
        compose.waitForIdle()

        assertNull(store.tokens.value)
        assertEquals(ResetStep.NewPassword, viewModel.open.value?.step)
        assertEquals(NEWER_TOKEN, appLinks.resetLink.value?.token)
    }

    // Links over links, taps, rotation.

    @Test
    fun aResetLinkDropsTheSignInLinkThatWaits() {
        appLinks.offer("https://app.example.com/login/link#$LINK_TOKEN")
        appLinks.offer(link(NEWER_TOKEN))
        assertNull(appLinks.emailLinkToken.value)
        appLinks.offer("https://app.example.com/login/link#$LINK_TOKEN")
        assertEquals(LINK_TOKEN, appLinks.emailLinkToken.value)
    }

    @Test
    fun aLinkStartsWithoutTheRequestMadeBeforeIt() {
        show()
        tap("Forgot password?")
        type("Email", "ada@example.com")
        tap("Send reset link")
        sees("Check your email")
        open("short")
        compose.waitForIdle()
        tap("Request a new link")
        sees("Forgot your password?")
        seesNo("Check your email")
    }

    @Test
    fun lineBreaksPastedWithAPasswordAreDropped() {
        show()
        open()
        type("New password", "correct horse\r\n battery\n")
        assertEquals(PASSWORD, viewModel.password)
        type("New password", "\n")
        type("New password", "!")
        assertEquals("$PASSWORD!", viewModel.password)
        type("Repeat the new password", "$PASSWORD!\n")
        compose.onNodeWithText("Reset password").performScrollTo().assertIsEnabled()
    }

    @Test
    fun aRotationKeepsThePasswordsOfSignInAndRegistration() {
        val authViewModel = authViewModel(auth, store, appLinks)
        fun rotate(first: Boolean = false) {
            if (!first) compose.activityRule.scenario.recreate()
            compose.activityRule.scenario.onActivity {
                it.setContent { AppTheme { SessionRoot(authViewModel, viewModel) { _, _ -> } } }
            }
            compose.waitForIdle()
        }
        rotate(first = true)
        type("Email", "ada@example.com")
        type("Password", PASSWORD)
        rotate()
        compose.onNode(hasText("Sign in") and hasClickAction()).performScrollTo().assertIsEnabled()

        tap("No account yet? Register")
        type("Name", "Ada")
        type("Email", "ada@example.com")
        type("Password", PASSWORD)
        type("Repeat the password", PASSWORD)
        rotate()
        compose.onNode(hasText("Register") and hasClickAction()).performScrollTo().assertIsEnabled()
    }

    @Test
    fun signInAndRegistrationKeepPasswordsOutOfSavedState() {
        val authViewModel = authViewModel(auth, store, appLinks)
        compose.setContent { AppTheme { SessionRoot(authViewModel, viewModel) { _, _ -> } } }
        type("Email", "ada@example.com")
        type("Password", PASSWORD)
        savedState().let {
            assertTrue("the probe sees saved state", "ada@example.com" in it)
            assertFalse(PASSWORD in it)
        }
        tap("No account yet? Register")
        type("Email", "grace@example.com")
        type("Password", PASSWORD)
        type("Repeat the password", "$PASSWORD again")
        savedState().let {
            assertTrue("the probe sees saved state", "grace@example.com" in it)
            assertFalse(PASSWORD in it)
        }
    }

    @Test
    fun aNewerLinkReplacesTheOpenOneAndItsLateAnswerChangesNothing() {
        for (late in listOf(null, httpError(410), httpError(429))) {
            val answer = CompletableDeferred<Unit>()
            api.confirmed.clear()
            api.confirmAnswer = { asked ->
                if (asked.token == LINK_TOKEN) {
                    answer.await()
                    late?.let { throw it }
                }
            }
            if (late == null) show()
            open()
            compose.waitForIdle()
            typePasswords()
            tap("Reset password")
            open(NEWER_TOKEN)
            compose.waitForIdle()
            assertEquals("typed for the other link", "", viewModel.password)
            compose.onNodeWithText("Choose a new password").assertIsFocused()
            typePasswords()
            answer.complete(Unit)
            compose.waitForIdle()

            assertEquals(ResetStep.NewPassword, viewModel.open.value?.step)
            assertEquals(FormState(), viewModel.form.value)
            assertEquals(PASSWORD, viewModel.password)
            tap("Reset password")
            assertEquals(listOf(LINK_TOKEN, NEWER_TOKEN), api.confirmed.map { it.token })
            sees("Password changed")
        }
    }

    @Test
    fun theSameLinkAgainKeepsWhatWasTyped() {
        show()
        open()
        typePasswords()
        open()
        compose.waitForIdle()
        assertEquals(PASSWORD, viewModel.password)
    }

    @Test
    fun aDoubleTapSendsOnce() {
        val answer = CompletableDeferred<Unit>()
        api.confirmAnswer = { answer.await() }
        show()
        open()
        typePasswords()
        compose.runOnIdle {
            viewModel.submit()
            viewModel.submit()
            viewModel.requestLetter("ada@example.com")
        }
        compose.onNodeWithText("Reset password").assertIsNotEnabled()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertNotNull("back waits for the answer", viewModel.open.value)
        answer.complete(Unit)
        compose.waitForIdle()
        assertEquals(1, api.confirmed.size)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertNull(viewModel.open.value)
    }

    @Test
    fun aSignInLinkClosesTheResetScreen() {
        show()
        open()
        compose.runOnIdle { appLinks.offer("https://app.example.com/login/link#$LINK_TOKEN") }
        compose.waitForIdle()
        assertNull(viewModel.open.value)
        compose.onNodeWithText("Home").assertExists()
    }

    /** What the system would keep of the activity, as text. */
    private fun savedState(): String {
        val saved = Bundle()
        val scenario = compose.activityRule.scenario
        // Stopped first, as the system does: saving a resumed activity would leave Compose stopped in it.
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(it, saved) }
        scenario.moveToState(Lifecycle.State.RESUMED)
        val parcel = Parcel.obtain()
        parcel.writeBundle(saved)
        val bytes = parcel.marshall()
        parcel.recycle()
        // Strings lie in a parcel as UTF-16 or as single bytes; without the zeros both read the same.
        return bytes.filter { it != 0.toByte() }.toByteArray().toString(Charsets.ISO_8859_1)
    }

    @Test
    fun savedStateAndLogsHoldNeitherTheTokenNorThePassword() {
        val authViewModel = authViewModel(auth, store, appLinks)
        compose.setContent { AppTheme { SessionRoot(authViewModel, viewModel) { _, _ -> } } }
        tap("Forgot password?")
        type("Email", "ada@example.com")
        assertTrue("the probe sees saved state", "ada@example.com" in savedState())

        open()
        typePasswords()
        val saved = savedState()
        assertFalse(LINK_TOKEN in saved)
        assertFalse(PASSWORD in saved)
        tap("Reset password")
        assertFalse(ShadowLog.getLogs().any { LINK_TOKEN in it.msg.orEmpty() || PASSWORD in it.msg.orEmpty() })
    }

    @Test
    fun aRotationKeepsTheFormUsable() {
        show()
        open()
        typePasswords()
        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("Reset password").performScrollTo().assertIsEnabled()
        tap("Reset password")
        sees("Password changed")
        restoration.emulateSavedInstanceStateRestore()
        sees("Password changed")
    }

    @Test
    fun aFinishedActivityNeverClosesTheLinkOfTheNextOne() {
        val models = ViewModelStore()
        compose.runOnIdle {
            models.put("reset", viewModel)
            // The next activity is created before the last one is destroyed.
            appLinks.offer(link())
            val next = newViewModel()
            models.clear()
            assertEquals(ResetStep.NewPassword, next.open.value?.step)
            assertEquals(LINK_TOKEN, appLinks.resetLink.value?.token)
        }
    }

    @Test
    fun aResultIsNotShownAsADeadLinkByTheNextActivity() {
        show()
        open()
        typePasswords()
        tap("Reset password")
        compose.runOnIdle { assertNull(newViewModel().open.value) }
    }

    @Test
    fun aReplacedLinkIsForgottenAndCannotCloseTheNewerOne() {
        appLinks.offer(link())
        val old = checkNotNull(appLinks.resetLink.value)
        appLinks.offer(link(NEWER_TOKEN))
        assertNull(old.token)
        appLinks.closeReset(old)
        assertEquals(NEWER_TOKEN, appLinks.resetLink.value?.token)
    }

    // A version that must be updated first.

    private val packages get() = shadowOf(compose.activity.packageManager)

    /** Installs an app that opens every web page; with [tabs], in Custom Tabs too. */
    private fun installBrowser(name: String, tabs: Boolean = false) {
        ComponentName(name, "$name.Main").let { packages.addActivityIfNotPresent(it); packages.addIntentFilterForActivity(it, WEB_PAGES) }
        if (!tabs) return
        val service = IntentFilter("android.support.customtabs.action.CustomTabsService")
        ComponentName(name, "$name.Tabs").let { packages.addServiceIfNotPresent(it); packages.addIntentFilterForService(it, service) }
    }

    private fun started(): Intent? = shadowOf(compose.activity).nextStartedActivity

    private fun comeBack() {
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
    }

    @Test
    fun aVersionThatMustBeUpdatedHandsTheLinkToTheBrowser() {
        appLinks.offer(link())
        var shown by mutableStateOf(0)
        compose.setContent { key(shown) { ResetLinkInBrowser(appLinks) } }
        compose.waitForIdle()
        assertNull("no browser: the link waits", started())
        assertNotNull(appLinks.resetLink.value)

        installBrowser("org.browser", tabs = true)
        shown = 1
        compose.waitForIdle()
        val started = checkNotNull(started())
        assertEquals(link(), started.dataString)
        assertEquals("never back to this app", "org.browser", started.`package`)
        assertNull(appLinks.resetLink.value)
    }

    @Test
    fun aBrowserWithoutCustomTabsTakesTheLinkWhenTheAppComesBack() {
        appLinks.offer(link())
        compose.setContent { ResetLinkInBrowser(appLinks) }
        compose.waitForIdle()
        assertNull(started())

        installBrowser("org.plain")
        comeBack()
        val started = checkNotNull(started())
        assertEquals(link(), started.dataString)
        assertEquals("org.plain", started.`package`)
        assertNull(appLinks.resetLink.value)
        comeBack()
        assertNull("opened once", started())
    }

    @Test
    fun onlyTheNewestLinkIsHandedOverOnTheWayBack() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        appLinks.offer(link("short"))
        compose.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) { ResetLinkInBrowser(appLinks) } }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertNull("no browser yet", started())
        installBrowser("org.plain")
        compose.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            appLinks.offer(link())
            // In one go, with no frame in between.
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        assertEquals(link(), started()?.dataString)
        assertNull(started())
    }

    /** The update screen as [MainActivity] shows it, on a device that asks when there is no default browser. */
    private fun showUpdateScreen(refuses: (String?) -> RuntimeException? = { null }): List<String?> {
        packages.setShouldShowActivityChooser(true)
        val asked = mutableListOf<String?>()
        val context = object : ContextWrapper(compose.activity) {
            override fun startActivity(intent: Intent, options: Bundle?) {
                asked += intent.`package`
                refuses(intent.`package`)?.let { throw it }
                super.startActivity(intent, options)
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                AppTheme { AppRoot(UPDATE) { ResetLinkInBrowser(appLinks) } }
            }
        }
        compose.waitForIdle()
        return asked
    }

    private fun makeDefault(browser: String) {
        @Suppress("DEPRECATION")
        compose.activity.packageManager.addPreferredActivity(WEB_PAGES, IntentFilter.MATCH_CATEGORY_SCHEME, null, ComponentName(browser, "$browser.Main"))
    }

    private fun preinstall(browser: String) {
        installBrowser(browser)
        packages.getInternalMutablePackageInfo(browser).applicationInfo!!.apply { flags = flags or ApplicationInfo.FLAG_SYSTEM }
    }

    /** Not a browser, but it claims every host. */
    private fun installAppForEveryHost(name: String) {
        val filter = IntentFilter(WEB_PAGES).apply { addDataAuthority("*", null) }
        ComponentName(name, "$name.Main").let { packages.addActivityIfNotPresent(it); packages.addIntentFilterForActivity(it, filter) }
    }

    @Test
    fun aBrowserThatDoesNotOpenIsTriedAgainAndNoOtherGetsTheLinkUnasked() {
        installBrowser("org.default")
        installBrowser("org.other")
        makeDefault("org.default")
        appLinks.offer(link())
        val failures = ArrayDeque(listOf(ActivityNotFoundException(), SecurityException()))
        val asked = showUpdateScreen { failures.removeFirstOrNull() }
        assertEquals(listOf<String?>("org.default"), asked)
        sees("Open in org.default")
        assertEquals("the link waits", LINK_TOKEN, appLinks.resetLink.value?.token)

        comeBack()
        assertEquals(listOf<String?>("org.default", "org.default"), asked)
        tap("Open in org.other")
        assertEquals("org.other", asked.last())
        assertNull(appLinks.resetLink.value)
        seesNo("Open in")
    }

    @Test
    fun withoutADefaultBrowserThePersonPicksOne() {
        installBrowser("org.one")
        installBrowser("org.two")
        installBrowser(compose.activity.packageName)
        appLinks.offer(link())
        val asked = showUpdateScreen()
        comeBack()
        assertEquals("nobody gets it unasked", emptyList<String?>(), asked)
        seesNo("Open in ${compose.activity.packageName}")

        sees("To reset your password, open the link from the email in a browser.")
        tap("Open in org.two")
        val started = checkNotNull(started())
        assertEquals("org.two" to link(), started.`package` to started.dataString)
        assertNull(appLinks.resetLink.value)
        seesNo("Open in")
        comeBack()
        assertEquals(1, asked.size)
    }

    @Test
    fun withoutADefaultTheOnlyPreinstalledBrowserIsTrusted() {
        installBrowser("org.another")
        preinstall("org.preinstalled")
        appLinks.offer(link())
        val asked = showUpdateScreen()
        assertEquals(listOf<String?>("org.preinstalled"), asked)

        preinstall("org.second")
        open(NEWER_TOKEN)
        compose.waitForIdle()
        assertEquals("two of them: the person picks", 1, asked.size)
        sees("Open in org.second")
    }

    @Test
    fun anAppForEveryHostIsNoBrowser() {
        installAppForEveryHost("org.claims.all")
        installBrowser("org.plain")
        appLinks.offer(link())
        val asked = showUpdateScreen()
        assertEquals(listOf<String?>("org.plain"), asked)
    }

    @Test
    fun anAppForEveryHostIsNotOfferedBesideTheDefaultBrowser() {
        installAppForEveryHost("org.claims.all")
        installBrowser("org.plain")
        makeDefault("org.plain")
        appLinks.offer(link())
        val asked = showUpdateScreen { SecurityException() }
        assertEquals(listOf<String?>("org.plain"), asked)
        sees("Open in org.plain")
        seesNo("Open in org.claims.all")
    }

    @Test
    fun aPasswordOnItsWayIsWaitedForAndASpentLinkIsNotOpened() {
        installBrowser("org.plain")
        var updateRequired by mutableStateOf(false)
        val authViewModel = authViewModel(auth, store, appLinks)
        compose.setContent {
            AppTheme { if (updateRequired) ResetLinkInBrowser(appLinks) else SessionRoot(authViewModel, viewModel) { _, _ -> } }
        }
        for ((error, opens) in listOf(null to false, httpError(410) to false, httpError(429) to true)) {
            val answer = CompletableDeferred<Unit>()
            api.confirmAnswer = {
                answer.await()
                error?.let { throw it }
            }
            open()
            compose.waitForIdle()
            typePasswords()
            tap("Reset password")
            updateRequired = true
            compose.waitForIdle()
            assertNull("$error: not before the answer", started())
            answer.complete(Unit)
            compose.waitForIdle()
            assertEquals("$error", if (opens) link() else null, started()?.dataString)
            updateRequired = false
            compose.runOnIdle(viewModel::close)
            compose.waitForIdle()
        }
    }

    @Test
    fun theDefaultBrowserIsAskedFirstAndThisAppNever() {
        installBrowser(compose.activity.packageName)
        installBrowser("org.one", tabs = true)
        installBrowser("org.two", tabs = true)
        val system = compose.activity.packageManager
        val page = Intent(Intent.ACTION_VIEW, Uri.parse("https://")).addCategory(Intent.CATEGORY_BROWSABLE)
        val default = system.queryIntentActivities(page, 0).map { it.activityInfo.packageName }.last { it != compose.activity.packageName }
        @Suppress("DEPRECATION")
        system.addPreferredActivity(WEB_PAGES, IntentFilter.MATCH_CATEGORY_SCHEME, null, ComponentName(default, "$default.Main"))
        assertEquals(default, system.resolveActivity(page, 0)?.activityInfo?.packageName)
        compose.setContent { ResetLinkInBrowser(appLinks) }
        open()
        compose.waitForIdle()
        assertEquals(default, started()?.`package`)
    }

    @Test
    fun withThisAppAloneForWebPagesTheLinkWaits() {
        installBrowser(compose.activity.packageName)
        compose.setContent { ResetLinkInBrowser(appLinks) }
        open()
        compose.waitForIdle()
        assertNull(started())
        assertEquals(LINK_TOKEN, appLinks.resetLink.value?.token)
    }

    @Test
    fun aMalformedLinkReachesTheBrowserWithoutItsTextAndASpentOneDoesNot() {
        installBrowser("org.plain")
        compose.setContent { ResetLinkInBrowser(appLinks) }
        compose.runOnIdle { appLinks.offer(link("short")) }
        compose.waitForIdle()
        assertEquals("https://app.example.com/reset-password", started()?.dataString)
        assertNull(appLinks.resetLink.value)

        compose.runOnIdle {
            appLinks.offer(link())
            appLinks.resetLink.value?.forgetToken()
        }
        compose.waitForIdle()
        assertNull(started())
    }

    @Test
    fun anUpdateNeededAfterTheLinkWasOpenedHandsItOverToo() {
        installBrowser("org.plain")
        var updateRequired by mutableStateOf(false)
        val authViewModel = authViewModel(auth, store, appLinks)
        compose.setContent {
            AppTheme { if (updateRequired) ResetLinkInBrowser(appLinks) else SessionRoot(authViewModel, viewModel) { _, _ -> } }
        }
        open()
        typePasswords()
        assertNull(started())
        updateRequired = true
        compose.waitForIdle()
        assertEquals(link(), started()?.dataString)
        assertNull(viewModel.open.value)
        assertEquals("", viewModel.password)
    }

    // The intent.

    private fun intent(url: String, flags: Int = 0) = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(flags)

    @Test
    fun theLinkIsTakenFromTheIntentOnce() {
        for (url in listOf(link(), "https://app.example.com/login/link#$LINK_TOKEN")) {
            val intent = intent(url)
            appLinks.takeFrom(intent)
            assertNull(intent.data)
            assertFalse(intent.toUri(0).contains(LINK_TOKEN))
        }
        assertEquals(LINK_TOKEN, appLinks.emailLinkToken.value)

        appLinks.takeFrom(intent(link()))
        val opened = checkNotNull(appLinks.resetLink.value)
        assertEquals(LINK_TOKEN, opened.token)
        appLinks.closeReset(opened)
        appLinks.takeFrom(intent(link(), Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertNull("from Recents", appLinks.resetLink.value)
        val invite = intent("https://app.example.com/invite/abc")
        appLinks.takeFrom(invite)
        assertNotNull("not this one's link", invite.data)
    }

    @Test
    fun theSystemBringsExactlyTheLetterPathsToTheActivity() {
        val packages = compose.activity.packageManager
        fun opens(path: String) = packages.queryIntentActivities(
            intent("https://app-links.invalid$path#$LINK_TOKEN").addCategory(Intent.CATEGORY_BROWSABLE), 0,
        ).any { it.activityInfo.name == "app.mobile.MainActivity" }

        assertTrue(opens("/reset-password"))
        assertTrue(opens("/login/link"))
        for (other in listOf("/reset-password/", "/reset-password/x", "/reset-passwords", "/forgot-password", "/")) assertFalse(other, opens(other))
    }
}

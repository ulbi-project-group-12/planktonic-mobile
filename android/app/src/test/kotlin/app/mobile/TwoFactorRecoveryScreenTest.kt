package app.mobile

import android.app.Application
import android.view.WindowManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import app.mobile.api.apis.PasswordResetApi
import app.mobile.api.models.AuthConfirmPasswordResetRequest
import app.mobile.api.models.AuthRequestPasswordReset202Response
import app.mobile.api.models.AuthRequestPasswordResetRequest
import app.mobile.api.models.PasswordResetConfirmResponse
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.PasswordResetRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.auth.User
import app.mobile.ui.auth.EmailLinkScreen
import app.mobile.ui.auth.FormState
import app.mobile.ui.auth.PasswordResetViewModel
import app.mobile.ui.auth.RecoverySent
import app.mobile.ui.auth.RecoveryState
import app.mobile.ui.auth.SessionRoot
import app.mobile.ui.auth.TwoFactorScreen
import app.mobile.ui.auth.recoveryTime
import app.mobile.ui.profile.ProfileMainScreen
import app.mobile.ui.theme.AppTheme
import app.mobile.ui.workspace.JoinDialog
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import retrofit2.Retrofit

/** The second step's screens (UL-723): recovery, and what typing leaves behind. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class TwoFactorRecoveryScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var recovery by mutableStateOf(RecoveryState())
    private var requests = 0
    private val submitted = mutableListOf<String>()
    private val registry = SaveableStateRegistry(restoredValues = null) { true }

    private fun show() = compose.setContent {
        CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
            AppTheme {
                TwoFactorScreen(
                    FormState(),
                    onSubmit = { submitted += it },
                    onBack = {},
                    access = recovery,
                    onOpenRecovery = { recovery = recovery.copy(open = true) },
                    onRequestRecovery = { requests += 1 },
                    onCloseRecovery = { recovery = recovery.copy(open = false) },
                )
            }
        }
    }

    private val link = "No access to the app or recovery codes?"
    private val send = "Send recovery email"

    private fun failed(result: AuthResult) {
        recovery = RecoveryState(open = true, form = FormState(result = result))
        compose.waitForIdle()
    }

    @Test
    fun theLinkExplainsRecoveryAndTheCodeEntryIsThereAgainAfterIt() {
        show()
        compose.onNodeWithText("Authentication code").performTextInput("123456")
        compose.onNodeWithText(link).performScrollTo().performClick()
        compose.onNodeWithText("Recover account access").assertIsFocused()
        compose.onNodeWithText("every session of the account will end", substring = true).assertExists()
        assertEquals(0, requests)
        compose.onNodeWithText(send).performScrollTo().performClick()
        assertEquals(1, requests)

        val at = Instant.parse("2026-12-24T10:00:00Z")
        recovery = RecoveryState(open = true, sent = RecoverySent(at))
        compose.onNodeWithText("Recovery email sent").assertIsFocused()
        compose.onNodeWithText("disabled at ${recoveryTime(at, Locale.US)}.", substring = true).assertExists()
        compose.onNodeWithText(send).assertDoesNotExist()
        recovery = RecoveryState(open = true, sent = RecoverySent(null))
        compose.onNodeWithText("disabled after a safety delay. Check your email", substring = true).assertExists()

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Verify and sign in").performScrollTo().performClick()
        assertEquals("what was typed is kept", listOf("123456"), submitted)
    }

    @Test
    fun theSignInScreensStartRecoveryAndAnExpiredSignInGoesBackToThePassword() {
        val store = MemoryTokenStore()
        val twoFactor = FakeTwoFactorApi()
        val repository = AuthRepository(
            store, FakeCurrentUserDao(), FakeLoginApi { throw twoFactorRequired() }, FakeRegisterApi(), SessionApi(FakeMeApi { me() }),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), twoFactor, FakeEmailLinkApi(),
            FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        val viewModel = authViewModel(repository, store)
        val unused = Retrofit.Builder().baseUrl("http://localhost/").build().create(PasswordResetApi::class.java)
        val reset = PasswordResetViewModel(appLinksFor(), PasswordResetRepository(unused, SessionApi(FakeMeApi { me() }), store.signIns))
        compose.setContent { AppTheme { SessionRoot(viewModel, reset) { _, _ -> } } }
        fun startRecovery() {
            viewModel.signIn("ada@example.com", "pw")
            compose.onNodeWithText(link).performScrollTo().performClick()
            compose.onNodeWithText(send).performScrollTo().performClick()
        }

        startRecovery()
        compose.onNodeWithText("Recovery email sent").assertExists()
        assertEquals(listOf(TICKET), twoFactor.recoveryTickets)
        compose.onNodeWithText("Back to the code").performScrollTo().performClick()
        compose.onNodeWithText("Back to password").performScrollTo().performClick()

        twoFactor.recoveryAnswer = { throw httpError(401, """{"code":"auth.two_factor_challenge_invalid"}""") }
        startRecovery()
        compose.onNodeWithText("This sign-in attempt expired. Enter your password again.").assertExists()
        compose.onNodeWithText("Password").assertExists()
    }

    @Test
    fun aFinishedPasswordResetEndsTheOldSecondStep() {
        val store = MemoryTokenStore()
        val appLinks = appLinksFor()
        val repository = AuthRepository(
            store, FakeCurrentUserDao(), FakeLoginApi { throw twoFactorRequired() }, FakeRegisterApi(), SessionApi(FakeMeApi { me() }),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(),
            FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        val viewModel = authViewModel(repository, store, appLinks)
        val resetApi = object : PasswordResetApi {
            override suspend fun authConfirmPasswordReset(authConfirmPasswordResetRequest: AuthConfirmPasswordResetRequest) =
                PasswordResetConfirmResponse("password_reset")

            override suspend fun authRequestPasswordReset(authRequestPasswordResetRequest: AuthRequestPasswordResetRequest) =
                AuthRequestPasswordReset202Response(30)
        }
        val reset = PasswordResetViewModel(appLinks, PasswordResetRepository(resetApi, SessionApi(FakeMeApi { me() }), store.signIns))
        compose.setContent { AppTheme { SessionRoot(viewModel, reset) { _, _ -> } } }
        viewModel.signIn("ada@example.com", "pw")
        viewModel.openRecovery()
        viewModel.requestRecovery()
        compose.onNodeWithText("Recovery email sent").assertExists()

        // Only a finished reset ends it: a link that was opened and left does not.
        fun openLink() {
            compose.runOnIdle { assertTrue(appLinks.offer("https://app.example.com/reset-password#$LINK_TOKEN")) }
            compose.onNodeWithText("Choose a new password").assertExists()
        }
        openLink()
        compose.runOnIdle { reset.close() }
        compose.onNodeWithText("Recovery email sent").assertExists()

        openLink()
        compose.runOnIdle {
            reset.password = "correct horse battery"
            reset.confirmation = "correct horse battery"
            reset.submit()
        }
        compose.onNodeWithText("Password changed").assertExists()
        compose.onNodeWithText("Sign in").performScrollTo().performClick()

        compose.onNodeWithText("Recovery email sent").assertDoesNotExist()
        compose.onNodeWithText("Forgot password?").assertExists()
        assertFalse(viewModel.twoFactorPending.value)
    }

    @Test
    fun aRequestOnItsWayHoldsTheButtonButNotTheWayBack() {
        recovery = RecoveryState(open = true, form = FormState(busy = true))
        show()
        compose.onNodeWithText(send).assertIsNotEnabled()
        compose.onNodeWithText("Back to the code").performScrollTo().performClick()
        compose.onNodeWithText("Verify and sign in").assertExists()
    }

    /** The clock of the deadline and the one of the screen's delays together. */
    private fun pass(seconds: Int) = repeat(seconds) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        compose.mainClock.advanceTimeBy(1_000)
    }

    private fun limited(seconds: Int?) {
        recovery = RecoveryState(open = true, form = FormState(result = AuthResult.RateLimited(seconds)), retryAt = seconds?.let { SystemClock.elapsedRealtime() + it * 1_000L })
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100)
    }

    @Test
    fun aShortWaitIsCountedDownAndALongOneIsNot() {
        show()
        compose.mainClock.autoAdvance = false
        val spoken = "Too many attempts. Try again in 20 s."
        limited(20)
        // Spoken once with the whole wait, whatever the eye sees.
        compose.onNodeWithContentDescription(spoken).assertIsDisplayed()
        compose.onNodeWithText(send).assertIsNotEnabled()
        pass(5)
        compose.onNodeWithContentDescription(spoken).assertIsDisplayed()
        pass(16)
        compose.onNodeWithText("You can try again now.").assertExists()
        compose.onNodeWithText(send).assertIsEnabled()

        for (wait in listOf(61, 21_600, null)) {
            limited(wait)
            compose.onNodeWithText("Too many recovery requests. Try again later.").assertExists()
            compose.onNodeWithContentDescription("Try again in", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Try again in", substring = true).assertDoesNotExist()
            // Without a believable wait there is nothing to hold it for.
            if (wait == null) compose.onNodeWithText(send).assertIsEnabled() else compose.onNodeWithText(send).assertIsNotEnabled()
        }
    }

    @Test
    fun aRecreatedScreenDoesNotStartTheWaitAgain() {
        var generation by mutableStateOf(0)
        recovery = RecoveryState(open = true, form = FormState(result = AuthResult.RateLimited(20)), retryAt = SystemClock.elapsedRealtime() + 20_000)
        compose.setContent { AppTheme { key(generation) { TwoFactorScreen(FormState(), onSubmit = {}, onBack = {}, access = recovery) } } }
        compose.mainClock.autoAdvance = false
        pass(12)
        generation += 1
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithContentDescription("Too many attempts. Try again in 8 s.").assertExists()
        pass(9)
        generation += 1
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithText("You can try again now.").assertExists()
        compose.onNodeWithText(send).assertIsEnabled()
    }

    @Test
    fun everyRefusalHasItsOwnText() {
        show()
        for ((result, text) in listOf(
            AuthResult.RecoveryUnavailable to "Account recovery is not available for this account. Contact support.",
            AuthResult.RecoveryFailed to "Couldn’t request recovery. Try again a little later.",
        )) {
            failed(result)
            compose.onNodeWithText(text).assertExists()
            compose.onNodeWithText(send).assertIsEnabled()
        }
        for ((warning, text) in listOf(AuthResult.RecoveryMailUnavailable to mailDown, AuthResult.RecoveryUnconfirmed to mayBeOut)) {
            recovery = RecoveryState(open = true, warning = warning)
            compose.onNodeWithText(text).assertExists()
            compose.onNodeWithText(send).assertIsEnabled()
        }
    }

    /** All of it on screen, not only there to be scrolled to. */
    private fun assertWholeOnScreen(text: Int) {
        compose.waitForIdle()
        val node = compose.onNodeWithText(compose.activity.getString(text)).fetchSemanticsNode()
        assertEquals(node.size.height.toFloat(), node.boundsInRoot.height, 1f)
    }

    @Test
    @Config(qualifiers = "ru-w640dp-h360dp-land")
    fun aTextThatComesWithAnAnswerIsScrolledIntoViewOnAShortScreen() {
        recovery = RecoveryState(open = true, form = FormState(busy = true))
        show()
        recovery = RecoveryState(open = true, warning = AuthResult.RecoveryUnconfirmed)
        assertWholeOnScreen(R.string.error_two_factor_recovery_unconfirmed)

        // A refusal beside it, which comes below.
        recovery = RecoveryState(open = true, form = FormState(result = AuthResult.RecoveryFailed), warning = AuthResult.RecoveryUnconfirmed)
        assertWholeOnScreen(R.string.error_two_factor_recovery_failed)
    }

    @Test
    @Config(qualifiers = "ru-w640dp-h360dp-land")
    fun aWarningIsInViewWhenRecoveryIsOpenedAgainOnAShortScreen() {
        recovery = RecoveryState(warning = AuthResult.RecoveryMailUnavailable)
        show()
        recovery = recovery.copy(open = true)
        assertWholeOnScreen(R.string.error_two_factor_recovery_mail_unavailable)
    }

    @Test
    @Config(qualifiers = "ru-w640dp-h360dp-land")
    fun theSameWarningAgainIsScrolledIntoViewWithTheAnswer() {
        val warned = RecoveryState(open = true, warning = AuthResult.RecoveryUnconfirmed)
        recovery = warned.copy(form = FormState(busy = true), warning = null)
        show()
        recovery = warned
        assertWholeOnScreen(R.string.error_two_factor_recovery_unconfirmed)
        // Back to the top by hand, then Send.
        repeat(3) { compose.onRoot().performTouchInput { swipeDown() } }
        compose.waitForIdle()
        recovery = warned.copy(form = FormState(busy = true))
        compose.waitForIdle()
        recovery = warned
        assertWholeOnScreen(R.string.error_two_factor_recovery_unconfirmed)
    }

    private val mayBeOut = "Couldn’t get the server’s answer. The letter may already be on its way: check your email before you try again."
    private val mailDown = "Recovery by email isn’t available on this server right now. If a letter arrives, it is valid."

    @Test
    fun theWarningShowsBesideARefusalAndAfterTheWayBack() {
        recovery = RecoveryState(open = true, form = FormState(result = AuthResult.RecoveryFailed), warning = AuthResult.RecoveryUnconfirmed)
        show()
        compose.onNodeWithText(mayBeOut).assertExists()
        compose.onNodeWithText("Couldn’t request recovery. Try again a little later.").assertExists()
        compose.onNodeWithText("Back to the code").performScrollTo().performClick()
        compose.onNodeWithText(mayBeOut).assertDoesNotExist()
        compose.onNodeWithText(link).performScrollTo().performClick()
        compose.onNodeWithText(mayBeOut).assertExists()

        recovery = RecoveryState(open = true, warning = AuthResult.RecoveryMailUnavailable)
        compose.onNodeWithText(mailDown).assertExists()
        compose.onNodeWithText(send).assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun aWarningOrARefusalMovesNoButton() {
        recovery = RecoveryState(open = true, form = FormState(busy = true))
        show()
        fun places() = listOf(send, "Back to the code").map { compose.onNodeWithText(it).fetchSemanticsNode().boundsInRoot }
        val before = places()

        recovery = RecoveryState(open = true, warning = AuthResult.RecoveryUnconfirmed)
        compose.onNodeWithText(mayBeOut).assertIsDisplayed()
        assertEquals(before, places())
        recovery = RecoveryState(open = true, form = FormState(result = AuthResult.RecoveryFailed), warning = AuthResult.RecoveryMailUnavailable)
        compose.onNodeWithText(mailDown).assertIsDisplayed()
        assertEquals(before, places())
    }

    @Test
    fun theTimeIsThePhonesOwn() {
        val at = Instant.parse("2026-12-24T23:30:00Z")
        val berlin = ZoneId.of("Europe/Berlin")
        val english = recoveryTime(at, Locale.UK, berlin)
        assertTrue(english, "25 Dec 2026" in english && "00:30" in english)
        val russian = recoveryTime(at, Locale.forLanguageTag("ru"), berlin)
        assertTrue(russian, "25 дек" in russian && "00:30" in russian)
    }

    /** Every value the screen would save. */
    private fun saved(): List<Any?> = flat(compose.runOnUiThread { registry.performSave() })

    /** The maps of the registry and of a SaveableStateProvider print nothing of what they hold. */
    private fun flat(saved: Any?): List<Any?> = when (saved) {
        is Map<*, *> -> saved.values.flatMap(::flat)
        is List<*> -> saved.flatMap(::flat)
        is State<*> -> flat(saved.value)
        else -> listOf(saved)
    }

    @Test
    fun theWindowIsSecureWhileACodeCanBeTypedAndOnlyThen() {
        var shown by mutableStateOf(true)
        fun secure(): Boolean {
            compose.waitForIdle()
            return compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        compose.setContent { AppTheme { if (shown) TwoFactorScreen(FormState(), onSubmit = {}, onBack = {}, access = recovery) } }
        assertTrue(secure())
        recovery = RecoveryState(open = true)
        assertFalse("nothing is typed there", secure())
        recovery = RecoveryState()
        assertTrue(secure())
        shown = false
        assertFalse(secure())
    }

    @Test
    fun aTypedSecondFactorIsNotInSavedState() {
        show()
        compose.onNodeWithText("Authentication code").performTextInput("135790")
        compose.waitForIdle()
        assertFalse("135790" in saved())

        compose.onNodeWithText("Enter a recovery code").performScrollTo().performClick()
        compose.onNodeWithText("Recovery code").performTextInput("abcd-ef23")
        compose.waitForIdle()
        assertTrue("the switch itself is saved", true in saved())
        assertFalse("ABCD-EF23" in saved())
    }

    @Test
    fun aTypedCodeOfTheSignInLetterIsNotInSavedState() {
        compose.setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                AppTheme { EmailLinkScreen(FormState(), "ada@example.com", onRequest = {}, onCode = { submitted += it }, onChangeAddress = {}, onPassword = {}) }
            }
        }
        compose.onNodeWithText("Code from the letter").performTextInput("135790")
        compose.onNodeWithText("Sign in").performScrollTo().performClick()
        assertEquals(listOf("135790"), submitted)
        assertTrue("the address field is saved", "" in saved())
        assertFalse("135790" in saved())
    }

    @Test
    fun aPastedInviteLinkIsNotInSavedState() {
        compose.setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                AppTheme { JoinDialog(onJoin = { submitted += it; false }, onDismiss = {}) }
            }
        }
        val pasted = "https://app.example.com/invite/secret"
        compose.onNodeWithText("Invitation link").performTextInput(pasted)
        compose.onNodeWithText("Open").performClick()
        compose.waitForIdle()
        assertEquals(listOf(pasted), submitted)
        assertFalse("what is said of it goes with it", saved().any { it == pasted || it == true })
    }

    @Test
    fun aPastedConfirmationLinkOutlivesAResetLinkButIsNotInSavedState() {
        val store = MemoryTokenStore()
        val repository = AuthRepository(
            store, FakeCurrentUserDao(), FakeLoginApi { throw twoFactorRequired() }, FakeRegisterApi(), SessionApi(FakeMeApi { me() }),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(),
            FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        val user = User("ada", "ada@example.com", "Ada", emailVerified = false, locale = "en", timeZone = "UTC")
        val appLinks = appLinksFor()
        val viewModel = authViewModel(repository, store, appLinks)
        val unused = Retrofit.Builder().baseUrl("http://localhost/").build().create(PasswordResetApi::class.java)
        val reset = PasswordResetViewModel(appLinks, PasswordResetRepository(unused, SessionApi(FakeMeApi { me() }), store.signIns))
        runBlocking { repository.beginSession(Tokens("a1", "r1")) }
        compose.setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                AppTheme {
                    SessionRoot(viewModel, reset) { _, _ ->
                        ProfileMainScreen(user, "en", viewModel, onSignOut = {}, onEdit = {}, onSettings = {}, onLinkedAccounts = {}, onSecurity = {}, onDevices = {})
                    }
                }
            }
        }
        val pasted = "https://app.example.com/verify-email?token=secret"
        compose.onNodeWithText("Link or code from the letter").performScrollTo().performTextInput(pasted)
        compose.onNodeWithText(pasted).assertExists()
        assertTrue("the registry prints what the page saves", false in saved())
        assertFalse(pasted in saved())

        compose.runOnIdle { appLinks.offer("https://app.example.com/reset-password#$LINK_TOKEN") }
        compose.onNodeWithText("Choose a new password").assertExists()
        compose.runOnIdle { reset.close() }
        compose.onNodeWithText(pasted).assertExists()

        // Never for the next account.
        runBlocking { repository.beginSession(Tokens("a2", "r2")) }
        compose.waitForIdle()
        compose.onNodeWithText(pasted).assertDoesNotExist()
        assertEquals("", viewModel.confirmationLink)
    }
}

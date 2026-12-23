package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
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
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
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
    fun aRequestOnItsWayHoldsBothButtons() {
        recovery = RecoveryState(open = true, form = FormState(busy = true))
        show()
        compose.onNodeWithText(send).assertIsNotEnabled()
        compose.onNodeWithText("Back to the code").assertIsNotEnabled()
    }

    @Test
    fun aShortWaitIsCountedDownAndALongOneIsNot() {
        show()
        compose.mainClock.autoAdvance = false
        failed(AuthResult.RateLimited(20))
        compose.mainClock.advanceTimeBy(500)
        // Spoken once with the whole wait, whatever the eye sees.
        compose.onNodeWithContentDescription("Too many attempts. Try again in 20 s.").assertIsDisplayed()
        compose.onNodeWithText(send).assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(5_000)
        compose.onNodeWithContentDescription("Too many attempts. Try again in 20 s.").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(20_000)
        compose.onNodeWithText("You can try again now.").assertExists()
        compose.onNodeWithText(send).assertIsEnabled()

        for (wait in listOf(21_600, 61, null)) {
            failed(AuthResult.RateLimited(wait))
            compose.mainClock.advanceTimeBy(500)
            compose.onNodeWithText("Too many recovery requests. Try again later.").assertExists()
            compose.onNodeWithContentDescription("Try again in", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Try again in", substring = true).assertDoesNotExist()
            compose.onNodeWithText(send).assertIsNotEnabled()
        }
    }

    @Test
    fun everyRefusalHasItsOwnText() {
        show()
        for ((result, text) in listOf(
            AuthResult.RecoveryUnavailable to "Account recovery is not available for this account. Contact support.",
            AuthResult.RecoveryMailUnavailable to "Recovery by email isn’t available on this server right now.",
            AuthResult.RecoveryFailed to "Couldn’t request recovery. Try again a little later.",
        )) {
            failed(result)
            compose.onNodeWithText(text).assertExists()
            compose.onNodeWithText(send).assertIsEnabled()
        }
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
    private fun saved(): List<Any?> = compose.runOnUiThread { registry.performSave() }.values.flatten().map { if (it is State<*>) it.value else it }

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
    fun aPastedConfirmationLinkIsNotInSavedState() {
        val store = MemoryTokenStore()
        val repository = AuthRepository(
            store, FakeCurrentUserDao(), FakeLoginApi { throw twoFactorRequired() }, FakeRegisterApi(), SessionApi(FakeMeApi { me() }),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(),
            FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        val user = User("ada", "ada@example.com", "Ada", emailVerified = false, locale = "en", timeZone = "UTC")
        compose.setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                AppTheme {
                    ProfileMainScreen(user, "en", authViewModel(repository, store), onSignOut = {}, onEdit = {}, onSettings = {}, onLinkedAccounts = {})
                }
            }
        }
        val pasted = "https://app.example.com/verify-email?token=secret"
        compose.onNodeWithText("Link or code from the letter").performScrollTo().performTextInput(pasted)
        compose.onNodeWithText(pasted).assertExists()
        assertTrue("the passkey card's state is saved", false in saved())
        assertFalse(pasted in saved())
    }
}

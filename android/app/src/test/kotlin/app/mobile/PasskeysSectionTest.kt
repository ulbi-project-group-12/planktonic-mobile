package app.mobile

import android.app.Application
import android.content.Context
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import app.mobile.auth.AuthRepository
import app.mobile.auth.PasskeyFlags
import app.mobile.auth.PasskeyOutcome
import app.mobile.auth.PasskeyRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.ui.auth.AuthViewModel
import app.mobile.ui.profile.PasskeysSection
import app.mobile.ui.profile.SecurityScreen
import app.mobile.ui.theme.AppTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** Passkeys on the Security screen (UL-719): the list, removing one and adding one. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class PasskeysSectionTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val security = FakeSecurityServer()
    private val server = FakePasskeysServer()
    private val clock = ElapsedClock()
    private val two = twoFactorSettings(store, security, clock)
    private val settings = passkeySettings(store, server, clock)
    private val auth: AuthViewModel by lazy {
        val repository = AuthRepository(
            store, FakeCurrentUserDao(), FakeLoginApi { error("unused") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(),
            FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        authViewModel(repository, store, passkeys = PasskeyRepository(FakePasskeyApi(), SessionApi(server), store.signIns, store, repository, settings))
    }
    private var registry = SaveableStateRegistry(restoredValues = null) { true }
    private var shown by mutableStateOf(true)

    @Composable
    private fun Screen() = CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
        AppTheme { if (shown) SecurityScreen(two, onBack = { shown = false }) { PasskeysSection(settings, auth, it) } }
    }

    private fun show() {
        compose.setContent { Screen() }
        compose.waitForIdle()
    }

    private fun rotate() {
        compose.activityRule.scenario.recreate()
        compose.runOnUiThread { compose.activity.setContent { Screen() } }
        compose.waitForIdle()
    }

    private fun text(text: String) = compose.onNode(hasText(text) and !hasAnyAncestor(isDialog()))

    private fun button(text: String) = compose.onNode(hasText(text) and hasClickAction() and !hasSetTextAction() and !hasAnyAncestor(isDialog()))

    private fun removeButton(name: String) = compose.onNode(hasContentDescription("Remove the passkey $name"))

    private fun tap(text: String) {
        button(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun open(name: String) {
        removeButton(name).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun inDialog(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private val confirm get() = compose.onNode(hasText("Remove") and hasClickAction() and hasAnyAncestor(isDialog()))

    private fun confirm() {
        confirm.performClick()
        compose.waitForIdle()
    }

    @Test
    fun theListShowsNameAddedLastUsedAndSynced() {
        show()
        text("Passkeys").assertExists()
        compose.onNode(hasText("Laptop") and hasText("Added Nov 2, 2026") and hasText("Last used Dec 1, 2026") and hasText("Synced")).assertExists()
        compose.onNode(hasText("Phone") and hasText("Not used yet")).assertExists()
        removeButton("Phone").assertExists()
    }

    @Test
    fun removingAsksOnlyForTheProofTheServerNames() {
        show()
        open("Laptop")
        compose.onNodeWithText("Remove this passkey?").assertExists()
        inDialog("Password").assertExists()
        inDialog("Two-factor or recovery code").assertDoesNotExist()
        confirm.assertIsNotEnabled()
        inDialog("Password").performTextInput(ACCOUNT_PASSWORD)
        confirm()
        compose.onNodeWithText("Remove this passkey?").assertDoesNotExist()
        removeButton("Laptop").assertDoesNotExist()
        compose.onNodeWithText("Passkey “Laptop” removed.", substring = true).assertExists()
    }

    @Test
    fun anAccountWithNeitherIsToldOfTheRecentSignIn() {
        server.flags = PasskeyFlags(password = false, code = false)
        server.rows = listOf(passkey("only", "Only"))
        show()
        open("Only")
        inDialog("Password").assertDoesNotExist()
        compose.onNode(hasText("within 10 minutes of signing in", substring = true) and hasAnyAncestor(isDialog())).assertExists()
        confirm()
        compose.onNodeWithText("Sign out and sign in again, then remove it within ten minutes.").assertExists()
        server.recent = true
        confirm()
        compose.onNodeWithText("No passkeys yet.").assertExists()
    }

    @Test
    fun theDialogIsSecureAndItsPasswordIsNotRestored() {
        show()
        open("Laptop")
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        inDialog("Password").performTextInput("my password")
        assertFalse("my password" in compose.runOnUiThread { registry.performSave() }.toString())
        rotate()
        compose.onNodeWithText("Remove this passkey?").assertExists()
        confirm.assertIsNotEnabled()
    }

    @Test
    fun thePasswordGoesWithTheDialog() {
        show()
        open("Laptop")
        inDialog("Password").performTextInput("typed")
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
        open("Laptop")
        confirm.assertIsNotEnabled()
    }

    @Test
    fun aRateLimitLocksTheButtonAlsoAfterTheDialogWasClosed() {
        server.before = { if (it == "delete") throw refusal(429, "auth.too_many_two_factor_attempts", 7_200) }
        show()
        compose.runOnUiThread { clock.elapsed = android.os.SystemClock.elapsedRealtime() }
        open("Laptop")
        inDialog("Password").performTextInput(ACCOUNT_PASSWORD)
        confirm()
        compose.onNode(hasContentDescription("Too many attempts. Try again in 2 h.") and hasAnyAncestor(isDialog())).assertExists()
        confirm.assertIsNotEnabled()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        open("Phone")
        compose.onNode(hasContentDescription("Too many attempts. Try again in 2 h.") and hasAnyAncestor(isDialog())).assertExists()
        inDialog("Password").performTextInput(ACCOUNT_PASSWORD)
        confirm.assertIsNotEnabled()
    }

    @Test
    fun theAddFieldsAreTheOnesAskedForAndAWrongPasswordShowsThere() {
        show()
        tap("Add a passkey")
        text("Password").assertExists()
        text("Two-factor or recovery code").assertDoesNotExist()
        button("Add a passkey").assertIsNotEnabled()
        text("Password").performTextInput("wrong")
        tap("Add a passkey")
        compose.onNodeWithText("Wrong password or code", substring = true).assertExists()
    }

    @Test
    fun theTypedPasswordOfAddingIsNotRestoredAfterTheActivityIsRecreated() {
        show()
        // The rule's own content has other keys than the one set after a rotation.
        rotate()
        tap("Add a passkey")
        text("Password").performTextInput("my password")
        registry = SaveableStateRegistry(compose.runOnUiThread { registry.performSave() }) { true }
        rotate()
        // The card is open again, and empty.
        button("Add a passkey").assertIsNotEnabled()
        compose.onNodeWithText("my password").assertDoesNotExist()
        text("Password").assertExists()
    }

    @Test
    fun turningTwoFactorOffOrOnReadsWhatIsAskedForAgain() {
        security.turnOn()
        server.flags = PasskeyFlags(password = true, code = true)
        show()
        tap("Add a passkey")
        text("Two-factor or recovery code").assertExists()
        server.flags = PasskeyFlags(password = true, code = false)
        security.enabled = false
        two.reload()
        compose.waitForIdle()
        text("Two-factor or recovery code").assertDoesNotExist()
    }

    @Test
    fun anAccountWithoutAPasswordOrTwoFactorAddsWithoutFields() {
        server.flags = PasskeyFlags(password = false, code = false)
        server.recent = true
        show()
        tap("Add a passkey")
        text("Password").assertDoesNotExist()
        text("Two-factor or recovery code").assertDoesNotExist()
        compose.onNodeWithText("within 10 minutes of signing in", substring = true).assertExists()
        button("Add a passkey").assertIsEnabled()
    }

    @Test
    fun whileTheListCannotBeReadAddingStillAsksForBoth() {
        server.before = { if (it == "list") throw java.io.IOException() }
        show()
        compose.onNodeWithText("Couldn’t load passkeys.", substring = true).assertExists()
        tap("Add a passkey")
        text("Password").assertExists()
        text("Two-factor or recovery code").assertExists()
        server.before = {}
        tap("Try again")
        compose.onNodeWithText("Laptop").assertExists()
    }

    @Test
    fun theAddedNoticeAndTheNewPasskeyShowOnTheScreen() {
        server.flags = PasskeyFlags(password = false, code = false)
        server.recent = true
        show()
        compose.runOnUiThread {
            auth.addPasskey("", "")
            auth.onPasskeyAnswered(PasskeyOutcome.Answered("""{"id":"a"}"""))
        }
        compose.waitForIdle()
        compose.onNodeWithText("The passkey was added.").assertExists()
        removeButton("new1").assertExists()
        compose.runOnUiThread { shown = false }
        compose.waitForIdle()
        compose.runOnUiThread { shown = true }
        compose.waitForIdle()
        compose.onNodeWithText("The passkey was added.").assertDoesNotExist()
    }

    @Test
    fun atTheLimitNoPasskeyCanBeAdded() {
        server.rows = List(20) { passkey("k$it") }
        show()
        button("Add a passkey").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("This account has the maximum number of passkeys. Remove one to add another.").assertExists()
    }

    @Test
    fun aLostAnswerToTheTwentiethPasskeyIsStillSaidAtTheLimit() {
        server.flags = PasskeyFlags(password = false, code = false)
        server.recent = true
        server.rows = List(19) { passkey("k$it") }
        server.after = { if (it == "register") throw java.net.SocketTimeoutException() }
        show()
        compose.runOnUiThread {
            auth.addPasskey("", "")
            auth.onPasskeyAnswered(PasskeyOutcome.Answered("""{"id":"a"}"""))
        }
        compose.waitForIdle()
        compose.onNodeWithText("This account has the maximum number of passkeys. Remove one to add another.").assertExists()
        compose.onNodeWithText("may or may not have been added", substring = true).assertExists()
    }

    private fun secure() = compose.runOnUiThread { compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }

    @Test
    fun aTypedCodeOfAddingIsNotInAScreenshot() {
        server.flags = PasskeyFlags(password = true, code = true)
        show()
        assertFalse(secure())
        tap("Add a passkey")
        text("Two-factor or recovery code").performTextInput("ABCD-1234")
        compose.onNodeWithText("ABCD-1234").assertExists()
        assertTrue("a recovery code must not be in a screenshot", secure())
        compose.runOnUiThread { shown = false }
        compose.waitForIdle()
        assertFalse("the flag goes with the card", secure())
    }

    @Test
    fun theSetupSecretStaysProtectedWhenItTakesThePlaceOfTheCard() {
        security.recent = true
        server.flags = PasskeyFlags(password = true, code = true)
        show()
        tap("Add a passkey")
        tap("Enable two-factor authentication")
        tap("I have an app")
        compose.onNodeWithText("Two-factor or recovery code").assertDoesNotExist()
        compose.onNodeWithText(security.pending!!.chunked(4).joinToString(" ")).assertExists()
        assertTrue(secure())
    }

    @Test
    fun aCardThatAsksNoCodeLeavesScreenshotsAlone() {
        server.flags = PasskeyFlags(password = true, code = false)
        show()
        tap("Add a passkey")
        assertFalse(secure())
    }

    @Test
    fun aCodeSpentOnAClosedPromptIsNotLeftInTheField() {
        server.flags = PasskeyFlags(password = true, code = true)
        show()
        tap("Add a passkey")
        text("Password").performTextInput(ACCOUNT_PASSWORD)
        text("Two-factor or recovery code").performTextInput(APP_CODE)
        compose.runOnUiThread {
            auth.addPasskey(ACCOUNT_PASSWORD, APP_CODE)
            auth.onPasskeyAnswered(PasskeyOutcome.Cancelled)
        }
        compose.waitForIdle()
        compose.onNodeWithText(APP_CODE).assertDoesNotExist()
    }

    @Test
    fun talkBacksFocusGoesToTheHeadingAfterARemoval() {
        show()
        shadowOf(compose.activity.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager).setTouchExplorationEnabled(true)
        open("Laptop")
        inDialog("Password").performTextInput(ACCOUNT_PASSWORD)
        confirm()
        text("Passkeys").assertIsFocused()
    }

    @Test
    fun leavingTheScreenForgetsTheList() {
        show()
        compose.runOnUiThread { shown = false }
        compose.waitForIdle()
        assertEquals(null, settings.state.value.passkeys)
        runBlocking { store.signIns.change { settings.onSignOut() } }
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h2000dp-night")
    fun russianAtTheLargestFont() {
        RuntimeEnvironment.setFontScale(2f)
        show()
        text("Ключи доступа").performScrollTo().assertExists()
        compose.onNodeWithText("Ещё не использовался").performScrollTo().assertExists()
        compose.onNode(hasContentDescription("Удалить ключ доступа Laptop")).performScrollTo().assertExists()
    }
}

package app.mobile

import android.app.Application
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.mobile.auth.AuthRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.auth.TwoFactorQuestion
import app.mobile.auth.User
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.settings.StoredThemeStore
import app.mobile.ui.profile.PasskeysViewModel
import app.mobile.ui.profile.ProfileHome
import app.mobile.ui.profile.ProfileViewModel
import app.mobile.ui.profile.QuietTimeViewModel
import app.mobile.ui.profile.SecurityScreen
import app.mobile.ui.profile.SecurityViewModel
import app.mobile.ui.profile.qrMatrix
import app.mobile.ui.theme.AppTheme
import app.mobile.version.AppVersion
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.decoder.Decoder
import java.io.IOException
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** The "Security" screen (UL-717): the setup, the codes, the two questions and "Confirm it's you". */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class SecurityScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val server = FakeSecurityServer()
    private val clock = ElapsedClock()
    private var two = twoFactorSettings(store, server, clock)
    private var registry = SaveableStateRegistry(restoredValues = null) { true }
    private var shown by mutableStateOf(true)
    private var dark = false

    @Composable
    private fun Screen() = CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
        AppTheme(darkTheme = dark) { if (shown) SecurityScreen(two, onBack = { shown = false }) }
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

    private fun button(text: String) = compose.onNode(hasText(text) and hasClickAction() and !hasSetTextAction() and !hasAnyAncestor(isDialog()))

    private fun tap(text: String) {
        button(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun inDialog(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun tapInDialog(text: String) {
        compose.onNode(hasText(text) and hasClickAction() and !hasSetTextAction() and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
    }

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun toKey() {
        server.recent = true
        show()
        tap("Enable two-factor authentication")
        tap("I have an app")
    }

    private fun toCodes() {
        toKey()
        tap("Continue")
        compose.onNodeWithText("Authentication code").performTextInput(APP_CODE)
        tap("Confirm")
    }

    private val secure get() = compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    private val saved get() = printed(compose.runOnUiThread { registry.performSave() })

    /** A MutableState and the maps of a registry print little of what they hold. */
    private fun printed(value: Any?): String = when (value) {
        is Map<*, *> -> value.entries.joinToString { "${it.key}=${printed(it.value)}" }
        is Iterable<*> -> value.joinToString { printed(it) }
        is androidx.compose.runtime.State<*> -> printed(value.value)
        else -> value.toString()
    }

    @Test
    fun theSetupFromTheStatusToTheSavedCodes() {
        show()
        compose.onNodeWithText("Disabled").assertExists()
        tap("Enable two-factor authentication")
        compose.onNodeWithText("Step 1 of 4").assertExists()
        tap("I have an app")

        compose.onNodeWithText("Confirm it’s you").assertExists()
        inDialog("Password").performTextInput(ACCOUNT_PASSWORD)
        tapInDialog("Confirm")

        compose.onNodeWithText("Step 2 of 4").assertExists()
        compose.onNodeWithText(server.pending!!.chunked(4).joinToString(" ")).assertExists()
        tap("Continue")
        button("Confirm").assertIsNotEnabled()
        compose.onNodeWithText("Authentication code").performTextInput("12a34 56")
        tap("Confirm")

        compose.onNodeWithText("Step 4 of 4").assertExists()
        for (code in server.codes) compose.onNodeWithText(code).assertExists()
        compose.onNodeWithContentDescription("Code 1: " + server.codes[0].replace("-", "").toList().joinToString(" ")).assertExists()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        tap("Done")
        compose.onNodeWithText("Enabled").assertExists()
        compose.onNodeWithText("Recovery codes left: 10").assertExists()
        assertNull(two.state.value.codes)
    }

    @Test
    fun recoveryCodesNeedTheSavedCheckboxBeforeDone() {
        toCodes()
        button("Done").performScrollTo().assertIsNotEnabled()
        compose.onNode(isToggleable()).assertIsOff()
        back()
        compose.onNodeWithText("Save the codes first").assertExists()
        tapInDialog("Back to the codes")
        compose.onNodeWithText(server.codes[0]).assertExists()
        back()
        tapInDialog("Close without saving")
        compose.onNodeWithText("Enabled").assertExists()
        compose.onNodeWithText("Save the codes first").assertDoesNotExist()
    }

    @Test
    fun theSecretIsNotInSavedInstanceState() {
        toKey()
        val secret = server.pending!!
        tap("Show QR for another device")
        assertTrue("the switch itself is saved", "true" in saved)
        assertFalse(secret in saved)
        tap("Continue")
        compose.onNodeWithText("Authentication code").performTextInput("135790")
        assertFalse("135790" in saved)
        two.confirm(APP_CODE)
        compose.waitForIdle()
        assertFalse(server.codes[0] in saved)
        compose.onNode(isToggleable()).performScrollTo().performClick()
        tap("Done")
        tap("Disable")
        inDialog("Password").performTextInput("my password")
        inDialog("Authentication code").performTextInput("ABCD-EF23")
        assertFalse("my password" in saved)
        assertFalse("ABCD-EF23" in saved)
    }

    @Test
    fun flagSecureIsSetWhileTheSecretIsShownAndClearedAfter() {
        show()
        assertFalse(secure)
        server.recent = true
        tap("Enable two-factor authentication")
        assertFalse(secure)
        tap("I have an app")
        assertTrue(secure)
        rotate()
        assertTrue("the new window too", secure)
        back()
        assertFalse(secure)
        tap("I have an app")
        assertTrue(secure)
        tap("Continue")
        assertFalse(secure)
        compose.onNodeWithText("Authentication code").performTextInput(APP_CODE)
        tap("Confirm")
        assertTrue(secure)
        runBlocking {
            store.signIns.change {
                two.onSignOut()
                store.save(Tokens("b1", "s1"))
            }
        }
        compose.waitForIdle()
        assertFalse("after a sign-out", secure)
    }

    /** A dialog has a window of its own, and what is typed there can be read. */
    @Test
    fun theDialogsWithACodeAreSecureToo() {
        fun secureDialog() = ShadowDialog.getLatestDialog().run { isShowing && window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }
        server.turnOn()
        show()
        tap("New recovery codes")
        assertTrue(secureDialog())
        assertFalse(secure)
        tapInDialog("Cancel")
        server.enabled = false
        two.reload()
        compose.waitForIdle()
        tap("Enable two-factor authentication")
        tap("I have an app")
        compose.onNodeWithText("Confirm it’s you").assertExists()
        assertTrue(secureDialog())
    }

    @Test
    fun aTickRestoredAfterTheProcessEndedDoesNotCountForNewCodes() {
        toCodes()
        // The rule's own content has other keys than the one set after a rotation.
        rotate()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        button("Done").assertIsEnabled()
        rotate()
        button("Done").assertIsEnabled()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        back()
        compose.onNodeWithText("Save the codes first").assertExists()
        rotate()
        compose.onNodeWithText("Save the codes first").assertExists()
        tapInDialog("Back to the codes")
        compose.onNode(isToggleable()).performScrollTo().performClick()

        registry = SaveableStateRegistry(compose.runOnUiThread { registry.performSave() }) { true }
        two = twoFactorSettings(store, server, clock)
        compose.runOnUiThread { compose.activity.setContent { Screen() } }
        compose.waitForIdle()
        tap("New recovery codes")
        two.answer(TwoFactorQuestion.NEW_CODES, ACCOUNT_PASSWORD, APP_CODE)
        compose.waitForIdle()
        compose.onNodeWithText(server.codes[0]).assertExists()
        compose.onNodeWithText("Save the codes first").assertDoesNotExist()
        compose.onNode(isToggleable()).assertIsOff()
        button("Done").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun theFlagGoesWithTheScreen() {
        toKey()
        compose.runOnUiThread { shown = false }
        compose.waitForIdle()
        assertFalse(secure)
        assertNull(two.state.value.key)
    }

    @Test
    fun backWhileTheSetupIsOutBringsNoDialogOverTheStatus() {
        val gate = CompletableDeferred<Unit>()
        server.before = { if (it == "setup") gate.await() }
        show()
        tap("Enable two-factor authentication")
        tap("I have an app")
        back()
        gate.complete(Unit)
        compose.waitForIdle()
        compose.onNodeWithText("Disabled").assertExists()
        compose.onNodeWithText("Confirm it’s you").assertDoesNotExist()
    }

    @Test
    fun aRotationKeepsTheStepAndWhatWasTyped() {
        toKey()
        val secret = server.pending
        rotate()
        assertEquals(secret, two.state.value.key!!.secret)
        compose.onNodeWithText("Step 2 of 4").assertExists()
        assertEquals(1, server.sent("setup"))
        tap("Continue")
        compose.onNodeWithText("Authentication code").performTextInput(APP_CODE)
        rotate()
        compose.onNodeWithText("Step 3 of 4").assertExists()
        tap("Confirm")
        compose.onNodeWithText(server.codes[0]).assertExists()
        rotate()
        compose.onNodeWithText(server.codes[0]).assertExists()
    }

    @Test
    fun theReturnFromAnotherAppReadsTheStatusAgain() {
        show()
        server.turnOn()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithText("Enabled").assertExists()
    }

    @Test
    fun aNewProcessStartsFromTheStatus() {
        toKey()
        val next = twoFactorSettings(store, server)
        compose.runOnUiThread { compose.activity.setContent { AppTheme { SecurityScreen(next, onBack = {}) } } }
        compose.waitForIdle()
        compose.onNodeWithText("Disabled").assertExists()
        compose.onNodeWithText("Step 2 of 4").assertDoesNotExist()
        assertFalse(secure)
    }

    @Test
    fun theKeyIsCopiedAsSensitive() {
        toKey()
        tap("Copy key")
        val clip = compose.activity.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertEquals(server.pending, clip.getItemAt(0).text)
        assertTrue(clip.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertNull(clip.description.label)
        compose.onNodeWithText("Copied").assertExists()
    }

    @Test
    fun theLinkOpensTheAuthenticatorAndTheCodesCanBeShared() {
        toKey()
        tap("Open in app")
        val opened = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals(two.state.value.key!!.address, opened.dataString)
        compose.onNodeWithText("If nothing opened", substring = true).assertExists()
        tap("Continue")
        compose.onNodeWithText("Authentication code").performTextInput(APP_CODE)
        tap("Confirm")
        tap("Share")
        val sent = shadowOf(compose.activity).nextStartedActivity.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(server.codes.joinToString("\n"), sent.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun theQrHoldsTheAddressAndItsDescriptionDoesNotReadTheKey() {
        val address = "otpauth://totp/Chat:ada%40example.com?secret=JBSWY3DPEHPK3PXP&issuer=Chat&algorithm=SHA1&digits=6&period=30"
        val matrix = qrMatrix(address)!!
        for (i in 0 until matrix.width) for (edge in 0 until 4) assertFalse("a white edge of four modules", matrix[i, edge] || matrix[edge, i])
        assertTrue(matrix[4, 4])
        val inner = BitMatrix(matrix.width - 8)
        for (x in 0 until inner.width) for (y in 0 until inner.width) if (matrix[x + 4, y + 4]) inner.set(x, y)
        assertEquals(address, Decoder().decode(inner).text)
        assertNull(qrMatrix("x".repeat(5_000)))

        toKey()
        compose.onNodeWithContentDescription("QR code for an authenticator app").assertDoesNotExist()
        tap("Show QR for another device")
        compose.onNodeWithContentDescription("QR code for an authenticator app").performScrollTo().assertIsDisplayed()
        compose.onNode(SemanticsMatcher("reads the address") { node ->
            node.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null }.orEmpty().any { server.pending!! in it }
        }).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w840dp-h1200dp")
    fun aTabletShowsTheQrAtOnce() {
        toKey()
        compose.onNodeWithContentDescription("QR code for an authenticator app").assertExists()
    }

    @Test
    fun aWrongCodeIsSaidToTalkBack() {
        toKey()
        tap("Continue")
        compose.onNodeWithText("Authentication code").performTextInput("000000")
        tap("Confirm")
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        compose.onNode(hasText("code", substring = true, ignoreCase = true) and polite).assertExists()
        assertTrue(SemanticsActions.SetText in compose.onNodeWithText("Authentication code").fetchSemanticsNode().config)
    }

    @Test
    fun talkBacksFocusGoesToTheHeadingOfTheNextPage() {
        show()
        shadowOf(compose.activity.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager).setTouchExplorationEnabled(true)
        compose.onNodeWithText("Two-factor authentication").assertIsNotFocused()
        tap("Enable two-factor authentication")
        compose.onNodeWithText("Protect your account").assertIsFocused()
        server.recent = true
        tap("I have an app")
        compose.onNodeWithText("Connect the authenticator").assertIsFocused()
    }

    @Test
    fun turningItOffNeedsBothAndSaysSo() {
        server.turnOn()
        show()
        tap("Disable")
        inDialog("Disable").assertIsNotEnabled()
        inDialog("Password").performTextInput(ACCOUNT_PASSWORD)
        inDialog("Disable").assertIsNotEnabled()
        inDialog("Authentication code").performTextInput(server.codes[0].replace("-", ""))
        inDialog("Disable").assertIsEnabled()
        val gate = CompletableDeferred<Unit>()
        server.after = { gate.await() }
        tapInDialog("Disable")
        compose.onNode(hasText("Disable") and hasStateDescription("Waiting for the server") and hasAnyAncestor(isDialog())).assertIsNotEnabled()
        gate.complete(Unit)
        compose.waitForIdle()
        compose.onNodeWithText("Disabled").assertExists()
        compose.onNodeWithText("Two-factor authentication is disabled").assertExists()
    }

    @Test
    fun aRateLimitNamesItsWaitAndLocksTheButton() {
        server.turnOn()
        show()
        server.before = { throw refusal(429, "auth.too_many_two_factor_attempts", 7_200) }
        tap("New recovery codes")
        inDialog("Password").performTextInput(ACCOUNT_PASSWORD)
        inDialog("Authentication code").performTextInput(APP_CODE)
        // The screen counts by the system's clock.
        compose.runOnUiThread { clock.elapsed = android.os.SystemClock.elapsedRealtime() }
        tapInDialog("Generate")
        compose.onNodeWithContentDescription("Too many attempts. Try again in 2 h.").assertExists()
        inDialog("Generate").assertIsNotEnabled()
    }

    @Test
    fun lostCodesAreSaidAndLeadToNewOnes() {
        toKey()
        tap("Continue")
        server.after = { if (it == "confirm") throw IOException() }
        compose.onNodeWithText("Authentication code").performTextInput(APP_CODE)
        tap("Confirm")
        compose.onNodeWithText("this app has no recovery codes to show you", substring = true).assertExists()
        assertFalse(secure)
        tap("New recovery codes")
        compose.onNodeWithText("Generate new recovery codes?").assertExists()
    }

    @Test
    fun aStatusThatCannotBeReadIsNotCalledOff() {
        server.before = { throw IOException() }
        show()
        compose.onNodeWithText("Couldn’t load security settings.", substring = true).assertExists()
        compose.onNodeWithText("Disabled").assertDoesNotExist()
        server.before = {}
        tap("Try again")
        compose.onNodeWithText("Disabled").assertExists()
    }

    @Test
    fun withoutAPasswordTheProofIsACodeByEmail() {
        server.hasPassword = false
        server.enabled = true
        show()
        val work = Thread { runBlocking { store.signIns.boundOr(null) { two.reauthentication.confirmed(this) { if (server.recent) "ok" else throw refusal(403, "auth.reauth_required") } } } }
        work.start()
        compose.waitUntil(5_000) { two.reauthentication.state.value?.method != null }
        compose.waitForIdle()
        inDialog("Code from the email").assertDoesNotExist()
        tapInDialog("Email me a code")
        inDialog("Code from the email").performTextInput(LETTER_CODE)
        tapInDialog("Confirm")
        work.join(5_000)
        assertFalse(work.isAlive)
        assertTrue(server.recent)
        compose.onNodeWithText("Confirm it’s you").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h740dp-night")
    fun russianAtTheLargestFontInTheDarkTheme() {
        RuntimeEnvironment.setFontScale(2f)
        dark = true
        server.recent = true
        show()
        compose.onNodeWithText("Безопасность").assertIsDisplayed()
        tap("Включить двухфакторную аутентификацию")
        tap("У меня есть приложение")
        button("Продолжить").performScrollTo().assertIsDisplayed()
        tap("Продолжить")
        compose.onNodeWithText("Код подтверждения").performScrollTo().performTextInput(APP_CODE)
        tap("Подтвердить")
        compose.onNodeWithText(server.codes.last()).performScrollTo().assertIsDisplayed()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        button("Готово").performScrollTo().assertIsDisplayed()
        tap("Готово")
        compose.onNodeWithText("Осталось резервных кодов: 10").assertExists()
    }

    @Test
    fun theProfileOpensTheScreenAndBackReturns() {
        val auth = AuthRepository(
            store, FakeCurrentUserDao(), FakeLoginApi { error("unused") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(),
            FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        val owner = object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
            override val viewModelStore = ViewModelStore()
            override val defaultViewModelProviderFactory = viewModelFactory {
                initializer { SecurityViewModel(two) }
                initializer { PasskeysViewModel(passkeySettings(store, FakePasskeysServer())) }
                initializer { QuietTimeViewModel(quietTime(store)) }
                initializer {
                    ProfileViewModel(
                        auth, StoredThemeStore({ null }, {}), FakeAppLanguage(),
                        AppConfiguration.Ready(AppEnvironment.DEV, "https://app.example.com"), AppVersion(1, 0, 0),
                    )
                }
            }
        }
        val user = User("ada", "ada@example.com", "Ada", emailVerified = true, locale = "en", timeZone = "UTC")
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { AppTheme { ProfileHome(user, authViewModel(auth, store), onSignOut = {}) } }
        }
        tap("Security")
        compose.onNodeWithText("Disabled").assertExists()
        assertNotNull(two.state.value.status)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Edit").assertExists()
    }
}

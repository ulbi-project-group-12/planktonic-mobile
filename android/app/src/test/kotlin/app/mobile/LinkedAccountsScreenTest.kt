package app.mobile

import android.app.Application
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.mobile.auth.AuthRepository
import app.mobile.auth.LinkStep
import app.mobile.auth.OAuthRedirects
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.auth.User
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.settings.StoredThemeStore
import app.mobile.ui.profile.LinkedAccountsScreen
import app.mobile.ui.profile.LinkedAccountsViewModel
import app.mobile.ui.profile.ProfileHome
import app.mobile.ui.profile.ProfileViewModel
import app.mobile.ui.profile.QuietTimeViewModel
import app.mobile.ui.theme.AppTheme
import app.mobile.version.AppVersion
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The "Linked accounts" screen (UL-721): what it shows, asks and opens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class LinkedAccountsScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val server = FakeLinkedAccountsApi()
    private val api = FakeGitHubNativeApi().apply {
        linkStartAnswer = { startResponse(LINK_PAGE, LINK_STATE, "app.example.dev:/oauth/github") }
        linkCompleteAnswer = { githubAccount().also { server.account = it } }
    }
    private val redirects = OAuthRedirects()
    private val accounts = linkedAccounts(store, redirects, api, server)
    private var shown by mutableStateOf(true)
    private var dark = false

    @Composable
    private fun Screen() = AppTheme(darkTheme = dark) { if (shown) LinkedAccountsScreen(accounts, onBack = { shown = false }) }

    private fun show() {
        compose.setContent { Screen() }
        compose.waitForIdle()
    }

    private fun tap(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun tapInDialog(text: String) {
        compose.onNode(hasText(text) and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
    }

    private fun openedPage(): Intent? = shadowOf(compose.activity).nextStartedActivity

    @Test
    fun linkingOpensGitHubOnceAndShowsTheAccountAfterTheReturn() {
        show()
        compose.onNodeWithText("Not linked").assertIsDisplayed()

        tap("Link account")

        assertEquals(LINK_PAGE, openedPage()?.dataString)
        assertNull("opened once", openedPage())
        compose.onNodeWithText("Link account").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Linking GitHub account").assertExists()

        accounts.onRedirect("app.example.dev:/oauth/github?code=abc&state=$LINK_STATE")
        compose.waitForIdle()
        compose.onNodeWithText("@octocat").assertExists()
        compose.onNodeWithText("octocat@example.com").assertExists()
        compose.onNodeWithText("Link another account").assertExists()
    }

    @Test
    fun comingBackWithoutARedirectSaysCancelledAndNoError() {
        show()
        tap("Link account")

        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()

        compose.onNodeWithText("GitHub linking was cancelled.").assertExists()
        compose.onNodeWithText("The action failed").assertDoesNotExist()
        assertEquals(LinkStep.IDLE, accounts.state.value.step)
    }

    /** The activity goes with its composition, and a new one shows the screen again. */
    private fun rotate() {
        compose.activityRule.scenario.recreate()
        compose.runOnUiThread { compose.activity.setContent { Screen() } }
        compose.waitForIdle()
    }

    @Test
    fun aRotationKeepsThePageThatIsNotOpenYet() {
        val gate = CompletableDeferred<Unit>()
        api.linkStartAnswer = {
            gate.await()
            startResponse(LINK_PAGE, LINK_STATE, "app.example.dev:/oauth/github")
        }
        show()
        tap("Link account")
        rotate()
        assertNull(openedPage())

        gate.complete(Unit)
        compose.waitForIdle()

        assertEquals(LINK_PAGE, openedPage()?.dataString)
    }

    @Test
    fun aRotationKeepsWhatTheScreenSaysAndBackClearsIt() {
        server.account = githubAccount()
        server.onUnlink = { throw httpError(409, """{"code":"auth.github_unlink_locked_out"}""") }
        show()
        compose.onNodeWithContentDescription("Unlink GitHub account @octocat").performScrollTo().performClick()
        compose.waitForIdle()
        rotate()
        tapInDialog("Unlink")
        rotate()
        compose.onNodeWithText("The action failed").assertExists()

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertFalse(shown)
        assertNull(accounts.state.value.actionFailure)
    }

    @Test
    fun unlinkingAsksAndCancelKeepsTheLink() {
        server.account = githubAccount()
        show()
        val unlink = compose.onNodeWithContentDescription("Unlink GitHub account @octocat")

        unlink.performScrollTo().performClick()
        compose.onNodeWithText("Unlink the GitHub account?").assertExists()
        tapInDialog("Cancel")
        assertEquals(0, server.unlinks)

        unlink.performScrollTo().performClick()
        tapInDialog("Unlink")
        assertEquals(1, server.unlinks)
        compose.onNodeWithText("Not linked").assertExists()
    }

    @Test
    fun anotherAccountIsLinkedOnlyAfterTheWarning() {
        server.account = githubAccount()
        show()

        tap("Link another account")
        compose.onNodeWithText("The current GitHub account will be replaced when the new one is linked.").assertExists()
        assertNull(openedPage())

        tapInDialog("Link another account")
        assertEquals(LINK_PAGE, openedPage()?.dataString)
    }

    @Test
    fun offlineTheListCanBeReadAgain() {
        server.onList = { throw IOException("offline") }
        show()
        compose.onNodeWithText("Couldn’t load linked accounts").assertExists()
        compose.onNodeWithText("Check your internet connection and try again.").assertExists()

        server.onList = {}
        tap("Try again")

        compose.onNodeWithText("Not linked").assertExists()
        compose.onNodeWithText("Couldn’t load linked accounts").assertDoesNotExist()
    }

    @Test
    fun talkBackHearsTheStatusAndTheFailure() {
        server.account = githubAccount()
        server.onUnlink = { throw httpError(500) }
        show()
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        compose.onNode(hasText("GitHub") and hasText("@octocat") and polite).assertExists()

        compose.onNodeWithContentDescription("Unlink GitHub account @octocat").performScrollTo().performClick()
        tapInDialog("Unlink")

        compose.onNode(hasText("The request failed. Try again a little later.") and hasAnyAncestor(polite)).assertExists()
    }

    @Test
    fun theLinkButtonSaysWhatItOpens() {
        show()
        val action = compose.onNodeWithText("Link account").fetchSemanticsNode().config[SemanticsActions.OnClick]
        assertEquals("open GitHub", action.label)
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h740dp-night")
    fun russianAtTheLargestFontInTheDarkTheme() {
        RuntimeEnvironment.setFontScale(2f)
        dark = true
        server.account = githubAccount()
        show()

        compose.onNodeWithText("Связанные аккаунты").assertIsDisplayed()
        compose.onNodeWithText("Привязать другой аккаунт").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Отвязать аккаунт GitHub @octocat").performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        tapInDialog("Отвязать")
        assertEquals(1, server.unlinks)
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
                initializer { LinkedAccountsViewModel(accounts) }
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

        tap("Linked accounts")
        compose.onNodeWithText("Not linked").assertExists()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Edit").assertExists()
    }
}

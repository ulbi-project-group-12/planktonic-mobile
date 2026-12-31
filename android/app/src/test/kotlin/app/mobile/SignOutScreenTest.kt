package app.mobile

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.mobile.auth.AuthRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.ui.auth.ResetLinkInBrowser
import app.mobile.ui.profile.ProfileMainScreen
import app.mobile.ui.theme.AppTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The sign-out button, and a reset link on the update screen (UL-1017). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class SignOutScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    @Test
    fun theButtonWaitsUntilTheSignOutIsOver() {
        val store = MemoryTokenStore()
        val answer = CompletableDeferred<Unit>()
        val logout = FakeLogoutApi { answer.await() }
        val repository = AuthRepository(
            store, FakeCurrentUserDao(), FakeLoginApi { error("not used") }, FakeRegisterApi(), SessionApi(FakeMeApi { me() }),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(logout), FakeTwoFactorApi(), FakeEmailLinkApi(),
            FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        runBlocking { repository.beginSession(Tokens("a1", "r1")) }
        val viewModel = authViewModel(repository, store)
        compose.setContent {
            AppTheme { ProfileMainScreen(null, "en", viewModel, onSignOut = viewModel::signOut, onEdit = {}, onSettings = {}, onLinkedAccounts = {}, onSecurity = {}, onDevices = {}) }
        }

        compose.onNodeWithText("Sign out").performScrollTo().assert(polite).assertIsEnabled().performClick()
        compose.onNodeWithText("Signing out…").assert(polite).assertIsNotEnabled().performClick()
        assertEquals(1, logout.sent.size)

        answer.complete(Unit)
        compose.onNodeWithText("Signing out…").assertDoesNotExist()
        assertNull(store.session.value)
    }

    /** An app that opens any web page. */
    private fun browser(name: String) {
        val component = ComponentName(name, "$name.Main")
        val packages = shadowOf(compose.activity.packageManager)
        packages.addActivityIfNotPresent(component)
        packages.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("https")
            },
        )
    }

    private val appLinks = appLinksFor()

    private fun showLink() {
        // No default browser: the person picks one.
        shadowOf(compose.activity.packageManager).setShouldShowActivityChooser(true)
        compose.setContent { AppTheme { ResetLinkInBrowser(appLinks) } }
        compose.runOnIdle { appLinks.offer("https://app.example.com/reset-password#$LINK_TOKEN") }
    }

    private fun openIn(name: String) = compose.onNodeWithText("Open in $name")

    @Test
    fun aBrowserThatDoesNotOpenLosesItsButton() {
        browser("one")
        browser("two")
        showLink()
        openIn("one").assert(hasAnyAncestor(polite))
        openIn("two").assertExists()

        // Removed since it was listed.
        shadowOf(compose.activity.application).checkActivities(true)
        shadowOf(compose.activity.packageManager).removePackage("one")
        shadowOf(compose.activity.packageManager).removeActivity(ComponentName("one", "one.Main"))
        openIn("one").performClick()
        openIn("one").assertDoesNotExist()
        assertNotNull("the link waits for another one", appLinks.resetLink.value)

        openIn("two").performClick()
        assertNull(appLinks.resetLink.value)
        assertEquals("two", shadowOf(compose.activity.application).nextStartedActivity.`package`)
        openIn("two").assertDoesNotExist()
    }

    @Test
    fun theScreenSaysThatItWaitsForTheAnswer() {
        browser("one")
        browser("two")
        val waiting = "Your new password was sent. Waiting for the server’s answer…"
        showLink()
        compose.onNodeWithText(waiting).assertDoesNotExist()

        compose.runOnIdle { checkNotNull(appLinks.resetLink.value).busy.value = true }
        compose.onNodeWithText(waiting).assert(hasAnyAncestor(polite))
        openIn("one").assertDoesNotExist()

        // Refused: the link still works, and a browser may take it.
        compose.runOnIdle { checkNotNull(appLinks.resetLink.value).busy.value = false }
        compose.onNodeWithText(waiting).assertDoesNotExist()
        openIn("one").assertExists()
    }
}

package app.mobile

import android.app.Application
import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.auth.User
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.settings.StoredThemeStore
import app.mobile.ui.profile.DevicesScreen
import app.mobile.ui.profile.DevicesViewModel
import app.mobile.ui.profile.ProfileHome
import app.mobile.ui.profile.ProfileViewModel
import app.mobile.ui.profile.QuietTimeViewModel
import app.mobile.ui.theme.AppTheme
import app.mobile.version.AppVersion
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

private const val LAPTOP_NAME = "Chrome 130 · Windows 11"
private const val END_LAPTOP = "End session: $LAPTOP_NAME"

/** The "Devices" screen (UL-715): what it shows, asks and says. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class DevicesScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val server = FakeSessionsApi(THIS_PHONE, OTHER_LAPTOP)
    private val devices = deviceSessions(store, server)
    private var shown by mutableStateOf(true)
    private var dark = false

    @Composable
    private fun Screen() = AppTheme(darkTheme = dark) { if (shown) DevicesScreen(devices, onBack = { shown = false }) }

    private fun show() {
        compose.setContent { Screen() }
        compose.waitForIdle()
    }

    private fun rotate() {
        compose.activityRule.scenario.recreate()
        compose.runOnUiThread { compose.activity.setContent { Screen() } }
        compose.waitForIdle()
    }

    private fun tapEnd(label: String = END_LAPTOP) {
        compose.onNodeWithContentDescription(label).performScrollTo().performClick()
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

    private fun talkBack() = shadowOf(compose.activity.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager).setTouchExplorationEnabled(true)

    @Test
    fun thisDeviceIsMarkedAndHasNoEndButton() {
        show()
        compose.onNode(hasText("Android 16") and hasText("This device")).assertExists()
        compose.onNodeWithContentDescription("End session: Android 16").assertDoesNotExist()
        compose.onNodeWithContentDescription(END_LAPTOP).assertExists()
        compose.onAllNodesWithText("This device").assertCountEquals(1)
    }

    @Test
    fun withOnlyThisDeviceThereIsNothingToEnd() {
        server.sessions = listOf(THIS_PHONE)
        show()
        compose.onNodeWithText("This device", substring = true).assertExists()
        compose.onNodeWithText("End all other sessions").assertDoesNotExist()
        compose.onNodeWithText("End").assertDoesNotExist()
    }

    @Test
    fun aDeviceTheServerCouldNotReadIsUnknown() {
        server.sessions = listOf(THIS_PHONE, serverSession("old", browser = null, os = null), serverSession("half", browser = "Firefox 133", os = null))
        show()
        compose.onNodeWithContentDescription("End session: Unknown device").assertExists()
        compose.onNodeWithContentDescription("End session: Firefox 133").assertExists()
    }

    @Test
    fun endingOneAsksFirstAndCancelKeepsIt() {
        show()
        tapEnd()
        compose.onNodeWithText("End this session?").assertExists()
        compose.onNodeWithText("“$LAPTOP_NAME” will be signed out. You can sign in on it again at any time.").assertExists()
        tapInDialog("Cancel")
        assertTrue(server.ends.isEmpty())
        compose.onNodeWithText("End this session?").assertDoesNotExist()

        tapEnd()
        tapInDialog("End")
        assertEquals(listOf(OTHER_LAPTOP.id), server.ends)
        compose.onNodeWithContentDescription(END_LAPTOP).assertDoesNotExist()
        compose.onNodeWithText("Session ended").assertExists()
    }

    @Test
    fun endingTheOthersAsksFirst() {
        show()
        tap("End all other sessions")
        compose.onNodeWithText("Every device except this one will be signed out. You can sign in again at any time.").assertExists()
        assertTrue(server.ends.isEmpty())
        tapInDialog("End")
        assertEquals(listOf(null), server.ends)
        compose.onNodeWithText("End all other sessions").assertDoesNotExist()
        compose.onNodeWithText("Other sessions ended").assertExists()
    }

    @Test
    fun nothingMovesWhileTheRequestRuns() {
        // Here the text, not the smallest height, makes the button's size.
        RuntimeEnvironment.setFontScale(2f)
        show()
        val label = compose.onNodeWithContentDescription(END_LAPTOP)
        label.performScrollTo()
        val others = compose.onNodeWithText("End all other sessions")
        val before = label.getUnclippedBoundsInRoot() to others.getUnclippedBoundsInRoot()
        val gate = CompletableDeferred<Unit>()
        server.onEnd = { gate.await() }

        tapEnd()
        tapInDialog("End")

        assertEquals(before, label.getUnclippedBoundsInRoot() to others.getUnclippedBoundsInRoot())
        label.assertIsNotEnabled().assert(hasStateDescription("Ending sessions"))
        others.assertIsNotEnabled()
        gate.complete(Unit)
        compose.waitForIdle()
        label.assertDoesNotExist()
    }

    @Test
    fun aFailureIsSaidToTalkBackAndTheSessionStays() {
        show()
        server.onEnd = { throw httpError(500) }
        tapEnd()
        tapInDialog("End")
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        compose.onNode(hasText("Couldn’t end the session") and hasText("The request failed. Try again a little later.") and hasAnyAncestor(polite)).assertExists()
        compose.onNodeWithContentDescription(END_LAPTOP).assertIsEnabled()
        compose.onNodeWithText("Session ended").assertDoesNotExist()
    }

    @Test
    fun anUnclearEndIsNotCalledAFailure() {
        show()
        server.onEnd = { throw IOException() }
        server.onList = { throw IOException() }
        tapEnd()
        tapInDialog("End")
        compose.onNodeWithText("It’s not clear whether the session ended").assertExists()
        compose.onNodeWithText("Couldn’t end the session").assertDoesNotExist()
        compose.onNodeWithContentDescription(END_LAPTOP).assertExists()

        server.onList = {}
        tap("Try again")
        compose.onNodeWithText("It’s not clear whether the session ended").assertDoesNotExist()
    }

    @Test
    fun loadingThenOfflineThenTheList() {
        val gate = CompletableDeferred<Unit>()
        server.onList = {
            gate.await()
            throw IOException()
        }
        show()
        compose.onNodeWithContentDescription("Loading sessions").assertExists()
        gate.complete(Unit)
        compose.waitForIdle()
        compose.onNodeWithText("Couldn’t load your devices").assertExists()
        compose.onNodeWithText("Check your internet connection and try again.").assertExists()

        server.onList = {}
        tap("Try again")
        compose.onNodeWithContentDescription(END_LAPTOP).assertExists()
        compose.onNodeWithText("Couldn’t load your devices").assertDoesNotExist()
    }

    @Test
    fun talkBacksFocusGoesToTheHeadingWhenTheRowIsGone() {
        show()
        talkBack()
        compose.onNodeWithText("Active sessions").assertIsNotFocused()
        tapEnd()
        tapInDialog("End")
        compose.onNodeWithText("Active sessions").assertIsFocused()
    }

    @Test
    fun anEndWhoseListIsThenRefusedDoesNotLookForTheHeading() {
        show()
        talkBack()
        server.afterEnd = { server.onList = { throw httpError(403) } }
        tapEnd()
        tapInDialog("End")
        compose.onNodeWithText("Couldn’t load your devices").assertExists()
        compose.onNodeWithText("Active sessions").assertDoesNotExist()
    }

    @Test
    fun aRotationKeepsTheQuestionAndLeavingDropsIt() {
        show()
        tapEnd()
        rotate()
        compose.onNodeWithText("End this session?").assertExists()
        assertTrue(server.ends.isEmpty())
        tapInDialog("Cancel")

        tapEnd()
        compose.runOnUiThread { shown = false }
        compose.waitForIdle()
        assertNull(devices.state.value.question)
        assertNull(devices.state.value.sessions)
    }

    @Test
    fun theReturnToTheAppReadsTheListAgain() {
        show()
        server.sessions = listOf(THIS_PHONE)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithContentDescription(END_LAPTOP).assertDoesNotExist()
    }

    @Test
    fun anotherSignInUnderTheOpenScreenGetsItsOwnList() {
        show()
        server.sessions = listOf(serverSession("bobs", current = true, os = "Android 14", browser = null))
        runBlocking {
            store.signIns.change {
                devices.onSignOut()
                store.save(Tokens("b1", "s1"))
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Android 14", substring = true).assertExists()
        compose.onNodeWithContentDescription(END_LAPTOP).assertDoesNotExist()
    }

    private fun ago(amount: Long, unit: ChronoUnit) = Instant.now().minus(amount, unit).toString()

    @Test
    fun timesAreShownAsOnTheWeb() {
        val year = Instant.now().atZone(ZoneId.systemDefault()).year
        server.sessions = listOf(
            serverSession("now", current = true, signedInAt = "2020-11-20T12:30:00Z", lastActiveAt = Instant.now().plusSeconds(30).toString()),
            serverSession("minutes", os = "a", lastActiveAt = ago(330, ChronoUnit.SECONDS)),
            serverSession("hours", os = "b", lastActiveAt = ago(3 * 60 + 50, ChronoUnit.MINUTES)),
            serverSession("days", os = "c", lastActiveAt = "2019-02-03T12:30:00Z"),
            serverSession("thisYear", os = "d", signedInAt = Instant.now().toString()),
        )
        show()
        compose.onNode(hasText("This device") and hasText("Last active: just now")).assertExists()
        compose.onNodeWithText("Last active: 5 minutes ago").assertExists()
        compose.onNodeWithText("Last active: 3 hours ago").assertExists()
        compose.onNodeWithText("Signed in: November 20, 2020", substring = true).assertExists()
        compose.onNodeWithText("Last active: February 3, 2019", substring = true).assertExists()
        val texts = compose.onNode(hasText("Chrome 130 · d")).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertFalse("the year only when it is another one", texts.first { it.startsWith("Signed in") }.contains("$year"))
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h740dp-night")
    fun russianAtTheLargestFontInTheDarkTheme() {
        RuntimeEnvironment.setFontScale(2f)
        dark = true
        show()
        compose.onNodeWithText("Устройства").assertIsDisplayed()
        compose.onNodeWithText("Это устройство").assertExists()
        compose.onNodeWithText("Завершить все, кроме текущего").performScrollTo().assertIsDisplayed()
        tapEnd("Завершить сессию: $LAPTOP_NAME")
        compose.onNodeWithText("Завершить сессию?").assertIsDisplayed()
        tapInDialog("Завершить")
        compose.onNodeWithText("Сессия завершена").assertExists()
        assertEquals(listOf(OTHER_LAPTOP.id), server.ends)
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
                initializer { DevicesViewModel(devices) }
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

        tap("Devices")
        compose.onNodeWithContentDescription(END_LAPTOP).assertExists()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Edit").assertExists()
    }
}

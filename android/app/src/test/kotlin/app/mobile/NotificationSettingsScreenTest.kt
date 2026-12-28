package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.HasDefaultViewModelProviderFactory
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
import app.mobile.ui.profile.ProfileHome
import app.mobile.ui.profile.ProfileViewModel
import app.mobile.ui.profile.QuietTimeViewModel
import app.mobile.ui.theme.AppTheme
import app.mobile.version.AppVersion
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The "Notifications" screen and its row in the profile (UL-675). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class NotificationSettingsScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val dnd = FakeDndApi()
    private val hours = FakeWorkHoursApi(serverHours(listOf(1, 2)))
    private val quiet = quietTime(store, dnd, hours)
    private val auth = AuthRepository(
        store, FakeCurrentUserDao(), FakeLoginApi { error("unused") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
        FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(),
        FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
    )
    private val owner = object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
        override val viewModelStore = ViewModelStore()
        override val defaultViewModelProviderFactory = viewModelFactory {
            initializer { QuietTimeViewModel(quiet) }
            initializer {
                ProfileViewModel(
                    auth, StoredThemeStore({ null }, {}), FakeAppLanguage(),
                    AppConfiguration.Ready(AppEnvironment.DEV, "https://app.example.com"), AppVersion(1, 0, 0),
                )
            }
        }
    }
    private val viewModel by lazy { authViewModel(auth, store) }

    @Composable
    private fun Screen() = CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
        AppTheme { ProfileHome(User("ada", "ada@example.com", "Ada", emailVerified = true, locale = "en", timeZone = "Europe/Berlin"), viewModel, onSignOut = {}) }
    }

    /** Set by this one call also after a rotation: saved state is found by the place it was saved from. */
    private fun show() {
        compose.runOnUiThread { compose.activity.setContent { Screen() } }
        compose.waitForIdle()
    }

    private fun tap(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun day(name: String) = compose.onNodeWithContentDescription(name)

    private fun back() {
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
    }

    @Test
    fun theRowSaysNotificationsWhileNothingIsPaused() {
        show()

        compose.onNodeWithText("Notifications").assertExists()
    }

    @Test
    fun theRowSaysUntilWhenAndTurningOffPutsItBack() {
        dnd.until = Instant.now().plus(3, ChronoUnit.DAYS)
        show()
        compose.onNodeWithText("Do not disturb until", substring = true).performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Do not disturb until", substring = true).assertExists()
        tap("Turn off")

        compose.onNodeWithText("Do not disturb is off").assertExists()
        assertEquals(1, dnd.clears)
        back()
        compose.onNodeWithText("Notifications").assertExists()
    }

    @Test
    fun theDayChipsAreNamedInFullAndSayWhetherTheyAreChosen() {
        show()
        tap("Notifications")

        day("Monday").performScrollTo().assertIsSelected()
        day("Sunday").assertIsNotSelected()
        day("Sunday").performScrollTo().performClick()
        compose.waitForIdle()
        day("Sunday").assertIsSelected()
        tap("Save")

        assertEquals(listOf(1, 2, 7), hours.sets.single().workHours.value!!.days)
        compose.onNodeWithText("Working hours saved").assertExists()
    }

    @Test
    fun switchingTheHoursOffSavesNull() {
        show()
        tap("Notifications")

        tap("Use working hours")
        tap("Save")

        assertEquals(null, hours.sets.single().workHours.value)
    }

    @Test
    fun aRotationKeepsUnsavedHoursAndLeavingDropsThem() {
        show()
        tap("Notifications")
        day("Sunday").performScrollTo().performClick()
        compose.waitForIdle()

        compose.activityRule.scenario.recreate()
        show()
        day("Sunday").performScrollTo().assertIsSelected()

        back()
        tap("Notifications")
        day("Sunday").performScrollTo().assertIsNotSelected()
    }

    @Test
    fun eachSectionShowsItsOwnFailure() {
        dnd.onGet = { throw IOException() }
        show()
        tap("Notifications")

        compose.onNodeWithText("Could not load notifications.").assertExists()
        day("Monday").performScrollTo().assertIsDisplayed()

        dnd.onGet = {}
        tap("Try again")
        compose.onNodeWithText("For 1 hour").assertExists()
    }

    private fun top(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y

    @Test
    fun theChoicesStayUnderTheFingerWhileAndAfterTheyAreTaken() {
        val gate = CompletableDeferred<Unit>()
        dnd.onWrite = { gate.await() }
        show()
        tap("Notifications")
        compose.onNodeWithText("For 30 minutes").performScrollTo()
        compose.waitForIdle()
        val before = top("For 30 minutes")

        compose.onNodeWithText("For 30 minutes").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Changing do not disturb").assertExists()
        assertEquals("while it is out", before, top("For 30 minutes"), 0f)
        gate.complete(Unit)
        compose.waitForIdle()

        compose.onNodeWithText("Turn off").assertExists()
        assertEquals("after it", before, top("For 30 minutes"), 0f)
    }

    @Test
    fun turningOffLeavesTheChoicesWhereTheyWere() {
        dnd.until = Instant.now().plus(3, ChronoUnit.DAYS)
        val gate = CompletableDeferred<Unit>()
        dnd.onWrite = { gate.await() }
        show()
        compose.onNodeWithText("Do not disturb until", substring = true).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Turn off").performScrollTo()
        compose.waitForIdle()
        val choice = top("For 30 minutes")
        val off = top("Turn off")

        compose.onNodeWithText("Turn off").performClick()
        compose.waitForIdle()

        assertEquals(choice, top("For 30 minutes"), 0f)
        assertEquals(off, top("Turn off"), 0f)
        gate.complete(Unit)
    }

    @Test
    fun saveStaysWhereItWasWhileAndAfterSaving() {
        val gate = CompletableDeferred<Unit>()
        hours.onWrite = { gate.await() }
        show()
        tap("Notifications")
        compose.onNodeWithText("Save").performScrollTo()
        compose.waitForIdle()
        val before = top("Save")

        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Saving working hours").assertExists()
        assertEquals("while it is out", before, top("Save"), 0f)
        gate.complete(Unit)
        compose.waitForIdle()

        compose.onNodeWithText("Working hours saved").assertExists()
        assertEquals("after it", before, top("Save"), 0f)
    }

    private val form get() = quiet.state.value.form!!.form

    /** Taps a number on the clock face of the open time dialog. */
    private fun onTheClock(description: String) {
        compose.onNodeWithContentDescription(description).performClick()
        compose.waitForIdle()
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun theStartDialogSetsTheStartAndTheEndDialogTheEnd() {
        show()
        tap("Notifications")

        compose.onNodeWithText("Start: ", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("Start").assertExists()
        onTheClock("8 o'clock")
        compose.onNodeWithText("Done").performClick()
        compose.waitForIdle()
        assertEquals(480 to 960, form.start to form.end)

        compose.onNodeWithText("End: ", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("End").assertExists()
        onTheClock("7 o'clock")
        compose.onNodeWithText("Done").performClick()
        compose.waitForIdle()
        assertEquals(480 to 1140, form.start to form.end)
    }

    @Test
    fun thePickedDndTimeIsTheOneSent() {
        show()
        tap("Notifications")
        val opened = Instant.now()

        tap("Until a time…")
        compose.onNodeWithText("Choose time").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Turn on").performClick()
        compose.waitForIdle()

        // The dialogs start an hour from now, to the minute.
        val sent = dnd.sets.single().until!!.toInstant()
        val expected = opened.plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES)
        assertEquals("a picked time has no seconds", sent.truncatedTo(ChronoUnit.MINUTES), sent)
        assertTrue("$sent", Duration.between(expected, sent).toMinutes() in 0..1)
    }

    private fun rotate() {
        compose.activityRule.scenario.recreate()
        show()
    }

    private fun letTheMessageTimeOut(text: String) {
        compose.mainClock.advanceTimeBy(15_000)
        compose.waitForIdle()
        compose.onNodeWithText(text).assertDoesNotExist()
    }

    @Test
    fun dndNewsThatWasShownIsNotSaidAgainAfterARotation() {
        show()
        tap("Notifications")
        tap("For 1 hour")
        letTheMessageTimeOut("Do not disturb is on")

        rotate()

        compose.onNodeWithText("Do not disturb is on").assertDoesNotExist()
    }

    @Test
    fun savedHoursThatWereShownAreNotSaidAgainAfterARotation() {
        show()
        tap("Notifications")
        tap("Save")
        letTheMessageTimeOut("Working hours saved")

        rotate()

        compose.onNodeWithText("Working hours saved").assertDoesNotExist()

        // The next save is news again. Held, as a real one is: the screen sees "saved" go before it comes back.
        val gate = CompletableDeferred<Unit>()
        hours.onWrite = { gate.await() }
        tap("Save")
        gate.complete(Unit)
        compose.waitForIdle()
        compose.onNodeWithText("Working hours saved").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h480dp")
    fun whatWasDoneIsSeenOnASmallScreenAtALargeFont() {
        RuntimeEnvironment.setFontScale(2f)
        show()
        tap("Notifications")

        compose.onNodeWithText("For 1 hour").performScrollTo()
        compose.waitForIdle()
        var before = top("For 1 hour")
        compose.onNodeWithText("For 1 hour").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Do not disturb is on").assertIsDisplayed()
        assertEquals(before, top("For 1 hour"), 0f)
        // The message lies over the bottom of the page until it times out.
        compose.mainClock.advanceTimeBy(15_000)
        compose.waitForIdle()
        compose.onNodeWithText("Do not disturb is on").assertDoesNotExist()

        compose.onNodeWithText("Save").performScrollTo()
        compose.waitForIdle()
        before = top("Save")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Working hours saved").assertIsDisplayed()
        assertEquals(before, top("Save"), 0f)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun newerNewsDoesNotWaitForTheOlder() {
        show()
        tap("Notifications")
        // Save first: the message lies over the bottom of the page, where Save is, and takes its taps.
        tap("Save")

        tap("For 1 hour")

        compose.onNodeWithText("Do not disturb is on").assertIsDisplayed()
        compose.onNodeWithText("Working hours saved").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w320dp-h480dp")
    fun aChangeFromElsewhereIsSaidAboveSaveWithoutMovingIt() {
        RuntimeEnvironment.setFontScale(2f)
        show()
        tap("Notifications")
        day("Sunday").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Save").performScrollTo()
        compose.waitForIdle()
        val before = top("Save")

        hours.hours = serverHours(listOf(3))
        compose.runOnUiThread { quiet.loadHours() }
        compose.waitForIdle()

        val warning = compose.onNodeWithText("changed elsewhere", substring = true).assertIsDisplayed().fetchSemanticsNode()
        assertTrue(warning.positionInRoot.y + warning.size.height <= before)
        assertEquals(before, top("Save"), 0f)
    }

    @Test
    @Config(qualifiers = "ru-w320dp")
    fun aHeadingThatChangesKeepsTheChoicesInPlaceAtALargeFont() {
        RuntimeEnvironment.setFontScale(1.5f)
        dnd.presetEnd = Instant.now().plus(1, ChronoUnit.HOURS)
        show()
        tap("Уведомления")
        compose.onNodeWithText("На 1 час").performScrollTo()
        compose.waitForIdle()
        val before = top("На 1 час")

        compose.onNodeWithText("На 1 час").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Выключить").assertExists()
        assertEquals(before, top("На 1 час"), 0f)
    }
}

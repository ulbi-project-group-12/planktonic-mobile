package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.mobile.ui.profile.CustomDnd
import app.mobile.ui.theme.AppTheme
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val PAST = "The end must be in the future."
private const val FAR = "Choose a time at most 7 days ahead."

/** The "until a time" dialogs (UL-675). Now is 11:30 in Berlin the day before the clocks go forward. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class CustomDndDialogTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val now = Instant.parse("2027-03-27T10:30:00Z")
    private val days = mutableListOf<LocalDate>()
    private val picked = mutableListOf<Instant>()

    private fun millis(date: String) = LocalDate.parse(date).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun show(step: Int, day: String = "2027-03-27") {
        compose.setContent {
            AppTheme {
                CustomDnd(
                    ZoneId.of("Europe/Berlin"), step, millis(day),
                    onDay = { days += Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate() },
                    onClose = {},
                    onPick = { picked += it },
                    now = { now },
                )
            }
        }
        compose.waitForIdle()
    }

    private fun tap(text: String) {
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    @Test
    fun theDateDialogStartsAtTheDayAnHourFromNow() {
        show(step = 1)

        tap("Choose time")

        assertEquals(listOf(LocalDate.parse("2027-03-27")), days)
    }

    @Test
    fun theTimeIsReadInTheProfileZoneOfThePickedDay() {
        show(step = 2, day = "2027-03-28")

        tap("Turn on")

        // 12:30 in Berlin, by then two hours ahead of UTC.
        assertEquals(listOf(Instant.parse("2027-03-28T10:30:00Z")), picked)
    }

    @Test
    fun aTimeThatHasPassedIsRefused() {
        show(step = 2, day = "2027-03-26")

        tap("Turn on")

        compose.onNodeWithText(PAST).assertExists()
        assertEquals(emptyList<Instant>(), picked)
    }

    @Test
    fun moreThanSevenDaysAheadIsRefused() {
        show(step = 2, day = "2027-04-04")

        tap("Turn on")

        compose.onNodeWithText(FAR).assertExists()
        assertEquals(emptyList<Instant>(), picked)
    }

    @Test
    fun theSameRefusalAgainIsANewMessage() {
        show(step = 2, day = "2027-03-26")
        tap("Turn on")
        val first = compose.onNodeWithText(PAST).fetchSemanticsNode().id

        tap("Turn on")

        // A live region is read when it appears, not while it stays.
        assertNotEquals(first, compose.onNodeWithText(PAST).fetchSemanticsNode().id)
    }
}

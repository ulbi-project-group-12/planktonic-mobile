package app.mobile

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.espresso.Espresso
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskState
import app.mobile.ui.tasks.NewTaskSheet
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the "New task" sheet says, and when it can be put away (UL-635). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
class NewTaskSheetUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val state = mutableStateOf(NewTaskState(title = "typed"))
    private var dismissed = 0

    private fun show() {
        compose.setContent { AppTheme { NewTaskSheet(state.value, {}, {}, {}, { dismissed++ }) } }
        compose.waitForIdle()
    }

    private fun swipe() {
        compose.onNodeWithText("New task").performTouchInput { swipeDown(startY = 0f, endY = 2_000f, durationMillis = 100) }
        compose.waitForIdle()
    }

    private fun top() = compose.onNodeWithText("New task").fetchSemanticsNode().boundsInRoot.top

    @Test
    fun aSwipePutsTheSheetAway() {
        show()
        swipe()
        assertEquals(1, dismissed)
    }

    @Test
    fun aSwipeDoesNotMoveTheSheetWhileItsRequestIsOut() {
        show()
        state.value = state.value.copy(submitting = true)
        compose.waitForIdle()
        val top = top()
        compose.onNodeWithText("New task").performTouchInput {
            down(center)
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(0f, 30f)) }
        }
        compose.waitForIdle()
        assertEquals(top, top(), 1f)
        compose.onNodeWithText("New task").performTouchInput { up() }
        swipe()
        assertEquals(0, dismissed)
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)).fetchSemanticsNodes().let { assertEquals(0, it.size) }
    }

    @Test
    fun backPutsTheSheetAwayOnlyWhileNoRequestIsOut() {
        show()
        state.value = state.value.copy(submitting = true)
        compose.waitForIdle()
        Espresso.pressBack()
        compose.waitForIdle()
        assertEquals(0, dismissed)
        state.value = state.value.copy(submitting = false)
        compose.waitForIdle()
        Espresso.pressBack()
        compose.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun aRefusalDoesNotHideThatTheTaskMayExist() {
        state.value = state.value.copy(failure = NewTaskFailure.OFFLINE, mayExist = true)
        show()
        compose.onNodeWithText("The task may have been created. Check the list.").assertExists()
        state.value = state.value.copy(failure = NewTaskFailure.MAY_HAVE_BEEN_CREATED)
        // Said once.
        compose.onNodeWithText("The task may have been created. Check the list.").assertExists()
    }

    @Test
    fun aTextThatIsNotKeptIsTold() {
        show()
        compose.onNodeWithText("This text is too long to be kept in full if the app closes.").assertDoesNotExist()
        state.value = state.value.copy(keptInFull = false)
        compose.onNodeWithText("This text is too long to be kept in full if the app closes.").assertExists()
        state.value = state.value.copy(keptInFull = true, cut = true)
        compose.onNodeWithText("Only the beginning of your text was kept when the app closed.").assertExists()
    }

    @Test
    fun aPressThatWaitsForTheListCannotBeRepeated() {
        show()
        compose.onNodeWithText("Create task").assertIsEnabled()
        state.value = state.value.copy(waiting = true)
        compose.onNodeWithText("Creating…").assertIsNotEnabled()
    }

    @Test
    fun aTaskThatLooksTheSameIsNamedBesideTheDoubt() {
        state.value = state.value.copy(failure = NewTaskFailure.MAY_HAVE_BEEN_CREATED, mayExist = true, lookalike = "WEB-7")
        show()
        compose.onNodeWithText("The task may have been created. Check the list.").assertExists()
        compose.onNodeWithText("WEB-7 has the same text and may be this task.").assertExists()
    }
}

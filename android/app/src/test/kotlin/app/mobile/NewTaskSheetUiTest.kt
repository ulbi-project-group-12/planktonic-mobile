package app.mobile

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.espresso.Espresso
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskNotice
import app.mobile.tasks.NewTaskState
import app.mobile.tasks.TaskSourceState
import app.mobile.ui.MORE_BELOW
import app.mobile.ui.tasks.NewTaskSheet
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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

    private fun show(title: String = "New task") {
        compose.setContent { AppTheme { NewTaskSheet(state.value, {}, {}, {}, { dismissed++ }) } }
        compose.waitForIdle()
        compose.onNodeWithText(title).assertExists()
    }

    private fun text(id: Int, vararg values: Any): String = RuntimeEnvironment.getApplication().getString(id, *values)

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
        compose.onNodeWithText(text(R.string.task_create_unknown)).assertExists()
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
    fun whatIsKnownOfAnEarlierTaskIsSaid() {
        var opened = 0
        compose.setContent { AppTheme { NewTaskSheet(state.value, {}, {}, {}, {}, onOpenEarlier = { opened++ }) } }
        val texts = mapOf(
            NewTaskNotice.MayExist to R.string.task_create_may_exist,
            NewTaskNotice.EarlierMayExist to R.string.task_create_earlier_may_exist,
            NewTaskNotice.EarlierExists("WEB-7") to R.string.task_create_earlier_exists,
            NewTaskNotice.SameExists("WEB-7") to R.string.task_create_same_exists,
            NewTaskNotice.EarlierHidden to R.string.task_create_earlier_hidden,
        )
        for ((notice, id) in texts) {
            state.value = NewTaskState(title = "typed", notice = notice, hasDoubt = notice == NewTaskNotice.MayExist || notice == NewTaskNotice.EarlierMayExist)
            compose.waitForIdle()
            for ((other, text) in texts) {
                compose.onAllNodesWithText(text(text, "WEB-7")).assertCountEquals(if (other == notice) 1 else 0)
            }
            compose.onAllNodesWithText("Open WEB-7").assertCountEquals(if (state.value.earlierKey == null) 0 else 1)
            compose.onNodeWithText("Create task").assertIsEnabled()
        }
        state.value = NewTaskState(title = "typed", notice = NewTaskNotice.EarlierExists("WEB-7"))
        compose.onNodeWithText("Open WEB-7").performScrollTo().performClick()
        assertEquals(1, opened)
        state.value = state.value.copy(finding = true)
        compose.onNodeWithText("Open WEB-7").assertIsNotEnabled()
        compose.onNodeWithText("Create task").assertIsNotEnabled()
        state.value = NewTaskState(title = "typed", isTaken = true)
        compose.onNodeWithText("Creating…").assertIsNotEnabled()
    }

    @Test
    fun aMessageThatIsGoneStopsAFirstPressAndNoRepeat() {
        val gone = NewTaskState(title = "typed", projectKey = "WEB", source = TaskSourceState.GONE)
        state.value = gone
        show(title = "Task from message")
        compose.onNodeWithText("This message is not available.").assertExists()
        compose.onNodeWithText("Create task").assertIsNotEnabled()
        state.value = gone.copy(hasDoubt = true, notice = NewTaskNotice.MayExist)
        compose.waitForIdle()
        compose.onNodeWithText("This message is not available.").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.task_create_may_exist)).assertExists()
        compose.onNodeWithText("Create task").assertIsEnabled()
        state.value = state.value.copy(source = TaskSourceState.LOST)
        compose.waitForIdle()
        compose.onNodeWithText("typed").assertDoesNotExist()
        compose.onNodeWithText("Create task").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.task_create_may_exist)).assertDoesNotExist()
        // Of a hidden text no earlier task is told or offered, and no room is kept for the words.
        val top = compose.onNodeWithText("Task from message").fetchSemanticsNode().boundsInRoot.top
        state.value = gone.copy(source = TaskSourceState.LOST, notice = NewTaskNotice.EarlierExists("WEB-7"))
        compose.waitForIdle()
        assertEquals(top, compose.onNodeWithText("Task from message").fetchSemanticsNode().boundsInRoot.top, 0.5f)
        compose.onNodeWithText("This message is not available.").assertExists()
        compose.onNodeWithText(text(R.string.task_create_earlier_exists, "WEB-7")).assertDoesNotExist()
        compose.onNodeWithText("Open WEB-7").assertDoesNotExist()
    }

    /** Typing goes from one text to the other and back, and a repeat hides both. */
    @Test @Config(qualifiers = "w450dp-h891dp")
    fun theFieldsStayWhereTheyAreWhileTheDoubtChangesItsWords() {
        val doubt = state.value.copy(hasDoubt = true, notice = NewTaskNotice.MayExist)
        state.value = doubt
        show()
        fun field() = compose.onNodeWithText("typed").fetchSemanticsNode().boundsInRoot
        val before = field()
        for (next in listOf(doubt.copy(notice = NewTaskNotice.EarlierMayExist), doubt.copy(notice = null, submitting = true))) {
            state.value = next
            compose.waitForIdle()
            assertEquals("${next.notice}", before, field())
        }
    }

    /** The finger is on its way to the button when a text comes. */
    private fun everythingFits(fontScale: Float) {
        val plain = NewTaskState(title = "typed", details = "words\n".repeat(12), projectKey = "WEB", source = TaskSourceState.HERE)
        state.value = plain
        var opened = 0
        // A sheet is a window of its own: it takes the size of the text from the configuration only.
        RuntimeEnvironment.setFontScale(fontScale)
        compose.setContent { AppTheme { NewTaskSheet(state.value, {}, {}, {}, {}, projects = emptyList(), onOpenEarlier = { opened++ }) } }
        compose.waitForIdle()
        val density = compose.density.density
        val window = RuntimeEnvironment.getApplication().resources.configuration.screenHeightDp
        fun button() = compose.onNodeWithText("Create task").fetchSemanticsNode().let { it.boundsInRoot to it.size.height / density }
        val (bounds, height) = button()
        val title = compose.onNodeWithText("Task from message").fetchSemanticsNode().size.height / density
        assertEquals("the size of the text is used: $title", fontScale > 1f, title > 40f)
        assertEquals("nothing of it is cut", height, bounds.height / density, 0.5f)
        assertTrue("$height", height >= 40f)
        val earlier = NewTaskNotice.EarlierExists("WEB-7")
        val cases = listOf(
            plain.copy(hasDoubt = true, notice = NewTaskNotice.MayExist) to text(R.string.task_create_may_exist),
            plain.copy(hasDoubt = true, notice = NewTaskNotice.EarlierMayExist) to text(R.string.task_create_earlier_may_exist),
            plain.copy(hasDoubt = true, notice = NewTaskNotice.MayExist, failure = NewTaskFailure.OFFLINE) to text(R.string.error_offline),
            plain.copy(notice = earlier) to "Open WEB-7",
            plain.copy(notice = earlier, failure = NewTaskFailure.NOT_OPENED) to "Open WEB-7",
            plain.copy(notice = NewTaskNotice.EarlierHidden, mayExist = true, cut = true, keptInFull = false) to text(R.string.task_create_text_not_kept),
            plain.copy(source = TaskSourceState.ARCHIVED) to text(R.string.task_from_message_archived),
        )
        for ((next, last) in cases) {
            state.value = next
            compose.waitForIdle()
            val where = "$window dp x $fontScale, ${next.notice} ${next.failure}"
            assertEquals(where, bounds, button().first)
            val body = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange).and(hasAnyDescendant(hasText("typed"))))
            val seen = body.fetchSemanticsNode().boundsInRoot.height / density
            assertTrue("$where: fields $seen", seen >= if (fontScale > 1f && window == 360) 40f else 60f)
            next.failure?.let {
                val error = compose.onNodeWithText(text(if (it == NewTaskFailure.OFFLINE) R.string.error_offline else R.string.task_create_not_opened))
                assertTrue("$where: a line of the error is seen at once", error.fetchSemanticsNode().boundsInRoot.height / density >= if (fontScale > 1f) 33f else 19.5f)
            }
            fun arrows() = compose.onAllNodesWithTag(MORE_BELOW).fetchSemanticsNodes().size
            val scroll = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange).and(hasAnyDescendant(hasText(last))))
            fun rest() = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].let { it.maxValue() - it.value() }
            assertEquals("$where: ${rest()}", if (rest() > 0f) 1 else 0, arrows())
            val words = compose.onNodeWithText(last).performScrollTo()
            compose.waitForIdle()
            assertTrue(where, words.fetchSemanticsNode().boundsInRoot.let { it.height > 0 && it.bottom <= bounds.top + 0.5f })
            assertEquals("$where: the button stays", bounds, button().first)
            if (last == "Open WEB-7") {
                val before = opened
                words.performClick()
                assertEquals(where, before + 1, opened)
            }
            // The last field can still be reached.
            compose.onNodeWithText("Description").performScrollTo()
            compose.waitForIdle()
            assertEquals("$where: the button stays", bounds, button().first)
        }
    }

    @Test @Config(qualifiers = "w640dp-h360dp-land") fun everythingFitsAt360() = everythingFits(1f)

    @Test @Config(qualifiers = "w640dp-h360dp-land") fun everythingFitsAt360WithLargeText() = everythingFits(2f)

    @Test @Config(qualifiers = "w800dp-h387dp-land") fun everythingFitsAt387() = everythingFits(1f)

    @Test @Config(qualifiers = "w800dp-h387dp-land") fun everythingFitsAt387WithLargeText() = everythingFits(2f)

    @Test @Config(qualifiers = "w891dp-h411dp-land") fun everythingFitsAt411() = everythingFits(1f)

    @Test @Config(qualifiers = "w891dp-h411dp-land") fun everythingFitsAt411WithLargeText() = everythingFits(2f)

    @Test @Config(qualifiers = "w360dp-h360dp") fun everythingFitsInASplitScreen() = everythingFits(1f)

    @Test @Config(qualifiers = "w360dp-h360dp") fun everythingFitsInASplitScreenWithLargeText() = everythingFits(2f)

    @Test @Config(qualifiers = "w411dp-h891dp") fun everythingFitsInATallWindow() = everythingFits(1f)

    @Test @Config(qualifiers = "w411dp-h891dp") fun everythingFitsInATallWindowWithLargeText() = everythingFits(2f)

}

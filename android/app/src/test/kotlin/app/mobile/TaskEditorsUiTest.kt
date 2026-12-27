package app.mobile

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.toSize
import app.mobile.tasks.TaskBase
import app.mobile.tasks.TaskChoices
import app.mobile.tasks.TaskColumn
import app.mobile.tasks.TaskEdit
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldSave
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskPerson
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSaveFailure
import app.mobile.tasks.TaskTrouble
import app.mobile.ui.tasks.TaskCard
import app.mobile.ui.tasks.TaskEditActions
import app.mobile.ui.tasks.TaskEditing
import app.mobile.ui.theme.AppTheme
import java.time.OffsetDateTime
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val PHONE = "w320dp-h740dp-mdpi"
private const val TABLET = "w1000dp-h800dp-mdpi"

/** The changeable rows of the card (UL-637). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = PHONE)
class TaskEditorsUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val zone = TimeZone.getDefault()
    private val calls = mutableListOf<Any>()
    private val actions = object : TaskEditActions {
        override fun save(value: TaskFieldValue, base: TaskBase) { calls += value to base.version }
        override fun retry(field: TaskField, seen: TaskBase) { calls += "retry $field ${seen.version}" }
        override fun dismiss(field: TaskField) { calls += "dismiss $field" }
        override fun readChoices() { calls += "choices" }
        override fun beginTyping(field: TaskField, seen: TaskBase) = Unit
        override fun type(field: TaskField, text: String) = Unit
        override fun cancelTyping(field: TaskField) = Unit
        override fun saveTyped(field: TaskField) = Unit
    }
    private val toDo = TaskColumn(idOf("column:WEB:To do").toString(), "To do", "TODO")
    private val done = TaskColumn("done", "Done", "DONE")
    private val custom = TaskColumn("later", "Someday", "DONE")
    private val ada = TaskPerson("ada", "Ada")
    private val item = mutableStateOf(TaskItem(task(version = 3, dueAt = OffsetDateTime.parse("2027-07-01T14:30:00Z"))))
    private val editing = mutableStateOf(editing())

    private fun editing(vararg edits: TaskEdit, columns: TaskChoices<TaskColumn> = TaskChoices(listOf(toDo, done, custom))) =
        TaskEditing(actions, edits.associateBy { it.value.field }, columns = columns, people = TaskChoices(listOf(ada)))

    private fun edit(value: TaskFieldValue, trouble: TaskTrouble? = null, isSaving: Boolean = false, mayBeSaved: Boolean = false) =
        TaskEdit(TaskFieldSave(value, TaskBase(3, value)), isSaving = isSaving, trouble = trouble, mayBeSaved = mayBeSaved)

    private fun failed(value: TaskFieldValue, failure: TaskSaveFailure, isSaving: Boolean = false, mayBeSaved: Boolean = false) =
        edit(value, TaskTrouble.Failed(failure), isSaving, mayBeSaved)

    private val high = TaskFieldValue.Priority("HIGH")

    @Before
    fun setZone() = TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))

    @After
    fun resetZone() = TimeZone.setDefault(zone)

    private val content = @Composable {
        AppTheme {
            TaskCard(TaskRoute("WEB", "WEB-1"), item.value, OffsetDateTime.parse("2026-12-26T10:00:00Z"), null, null, true, {}, {}, {}, editing.value)
        }
    }

    private fun show(scale: Float = 1f) {
        // Also for the dialogs, which LocalDensity does not reach.
        RuntimeEnvironment.setFontScale(scale)
        compose.setContent { content() }
        compose.waitForIdle()
    }

    private fun row(label: String) = compose.onNode(hasText(label) and hasClickAction())
    private fun option(text: String) = compose.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(isPopup()))
    private fun button(text: String) = compose.onNode(hasText(text) and hasClickAction())

    private fun pickEveryField(scale: Float) {
        show(scale)
        row("Status").performScrollTo().performClick()
        option("To do").assertIsSelected()
        option("Someday").performClick()
        row("Assignee").performScrollTo().performClick()
        option("Unassigned").assertIsSelected()
        option("Ada").performClick()
        row("Priority").performScrollTo().performClick()
        option("Medium").assertIsSelected()
        option("High").performClick()
        row("Due").performScrollTo().performClick()
        button("Remove").performClick()
        assertEquals(
            listOf(TaskFieldValue.Status(custom), TaskFieldValue.Assignee(ada), high, TaskFieldValue.Due(null)).map { it to 3 },
            calls,
        )
    }

    @Test
    fun everyFieldIsPickedOnAPhone() = pickEveryField(1f)

    @Test
    fun everyFieldIsPickedOnAPhoneWithLargeText() = pickEveryField(2f)

    @Test
    @Config(qualifiers = TABLET)
    fun everyFieldIsPickedOnATablet() = pickEveryField(1f)

    private fun troubleHasRoom(scale: Float) {
        editing.value = editing(edit(high, TaskTrouble.Conflict), failed(TaskFieldValue.Assignee(ada), TaskSaveFailure.OFFLINE))
        show(scale)
        val screen = compose.onRoot().fetchSemanticsNode().size.width
        val texts = listOf("Status", "Assignee", "Priority", "Due")
        val nodes = texts.map(::row) + (0..1).flatMap { n -> listOf("Retry", "Dismiss").map { compose.onAllNodes(hasText(it) and hasClickAction())[n] } }
        for (node in nodes) {
            val shown = node.performScrollTo().assertIsDisplayed().fetchSemanticsNode()
            val bounds = shown.boundsInRoot
            assertTrue("$bounds at $scale", bounds.left >= 0 && bounds.right <= screen && shown.touchBoundsInRoot.height >= 48)
        }
        compose.onNodeWithText("Someone else changed the task").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aTroubleHasRoomOnAPhoneWithLargeText() = troubleHasRoom(2f)

    @Test
    @Config(qualifiers = TABLET)
    fun aTroubleHasRoomOnATablet() = troubleHasRoom(1f)

    @Test
    fun withoutActionsTheCardOnlyShows() {
        editing.value = TaskEditing()
        show()
        for (label in listOf("Status", "Assignee", "Priority", "Due")) {
            compose.onNodeWithText(label).assertExists()
            row(label).assertDoesNotExist()
        }
    }

    @Test
    fun aSaveLocksItsFieldAndSaysSo() {
        editing.value = editing(edit(high, isSaving = true))
        show()
        compose.onNode(hasText("Priority") and hasStateDescription("Saving…")).assertIsNotEnabled()
        row("Status").assertIsEnabled()
    }

    @Test
    fun aConflictIsSpokenAndRetrySavesOverWhatIsShownNow() {
        editing.value = editing(edit(high, TaskTrouble.Conflict))
        show()
        val text = "Showing the current value. Your version: “High”. Retry saves it over."
        val box = compose.onNode(hasText(text)).fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, box.config[SemanticsProperties.LiveRegion])
        assertEquals(listOf("Retry", "Dismiss"), box.config[SemanticsActions.CustomActions].map { it.label })
        compose.runOnIdle { item.value = item.value.copy(version = 5) }
        button("Retry").performScrollTo().performClick()
        button("Dismiss").performScrollTo().performClick()
        assertEquals(listOf<Any>("retry PRIORITY 5", "dismiss PRIORITY"), calls)
        // It stays readable while the retry is out.
        compose.runOnIdle { editing.value = editing(edit(high, TaskTrouble.Conflict, isSaving = true)) }
        button("Retry").assertIsNotEnabled()
        button("Dismiss").assertIsNotEnabled()
        assertNull(compose.onNode(hasText(text)).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions))
    }

    @Test
    fun aFailureSaysWhyAndWhatTheReaderPicked() {
        val hint = "Showing the saved value. Your version: “High”."
        val expected = mapOf(
            failed(high, TaskSaveFailure.NO_ANSWER, mayBeSaved = true) to "The server did not answer. The change may have been saved. $hint",
            failed(high, TaskSaveFailure.NO_ANSWER) to "The server did not answer. $hint",
            failed(high, TaskSaveFailure.FORBIDDEN) to "You cannot create or edit tasks in this project. $hint",
            failed(high, TaskSaveFailure.TASK_CHANGED) to "The task changed while this was being saved, so it was not saved. Try again. $hint",
        )
        show()
        for ((edit, text) in expected) {
            compose.runOnIdle { editing.value = editing(edit) }
            compose.onNodeWithText("Couldn’t save the priority").assertExists()
            compose.onNodeWithText(text, substring = true).assertExists()
            if (edit.canRetry) button("Retry").assertExists() else button("Retry").assertDoesNotExist()
        }
        compose.runOnIdle { editing.value = editing(failed(TaskFieldValue.Assignee(null), TaskSaveFailure.OFFLINE), failed(TaskFieldValue.Status(custom), TaskSaveFailure.OFFLINE)) }
        compose.onNodeWithText("“Unassigned”", substring = true).assertExists()
        compose.onNodeWithText("“Someday”", substring = true).assertExists()
    }

    @Test
    fun choicesThatDidNotLoadLeaveTheValueAndCanBeAskedAgain() {
        editing.value = editing(columns = TaskChoices(null, TaskFailure.UNAVAILABLE))
        show()
        row("Status").assertIsNotEnabled()
        button("Try again").performScrollTo().performClick()
        assertEquals(listOf<Any>("choices"), calls)
    }

    @Test
    fun aValueThatIsNotAmongTheChoicesIsStillOffered() {
        val former = TaskPerson("left", "Left the project")
        item.value = item.value.copy(assignee = former, priority = "SOMEDAY")
        editing.value = editing(columns = TaskChoices(listOf(done)))
        show()
        row("Assignee").performClick()
        option("Left the project").assertIsSelected().performClick()
        row("Priority").performClick()
        option("SOMEDAY").assertIsSelected().performClick()
        row("Status").performClick()
        option("To do").assertIsSelected().performClick()
        assertEquals(3, calls.size)
    }

    @Test
    @Config(qualifiers = "ru-$PHONE")
    fun onlyAColumnWithItsSeededNameIsTranslated() {
        show()
        row("Статус").performClick()
        option("Готово").assertExists()
        option("Someday").assertExists()
    }

    // What was on screen when the picker opened

    @Test
    fun aChangeWhileThePickerIsOpenDoesNotMoveTheBase() {
        show()
        row("Priority").performClick()
        compose.runOnIdle { item.value = item.value.copy(version = 4, priority = "URGENT") }
        option("High").performClick()
        assertEquals(listOf<Any>(high to 3), calls)
    }

    /** Every button of both steps is inside the window and none covers another. */
    private fun dueDialogHasRoom(scale: Float) {
        show(scale)
        val screen = compose.onRoot().fetchSemanticsNode().size
        row("Due").performScrollTo().performClick()
        fun check(vararg texts: String) {
            compose.waitForIdle()
            val bounds = texts.map { button(it).assertIsDisplayed().fetchSemanticsNode().let { node -> node.positionOnScreen to node.size } }
                .map { (at, size) -> Rect(at, size.toSize()) }
            for (one in bounds) {
                assertTrue("$one of $screen", one.left >= 0 && one.top >= 0 && one.right <= screen.width && one.bottom <= screen.height)
                assertTrue("$bounds", bounds.none { it != one && it.overlaps(one) })
            }
            compose.onAllNodes(isDialog()).fetchSemanticsNodes().forEach { assertTrue("${it.size} of $screen", it.size.width <= screen.width) }
            compose.onAllNodes(hasClickAction() and hasAnyAncestor(isDialog())).fetchSemanticsNodes().forEach {
                val left = it.positionOnScreen.x
                assertTrue("$left ${it.size} of $screen", left >= 0 && left + it.size.width <= screen.width)
            }
        }
        check("Remove", "Cancel", "Choose the time")
        button("Choose the time").performClick()
        check("Cancel", "Back", "Save")
        button("Save").performClick()
        assertEquals(1, calls.size)
    }

    @Test
    fun theDueDateDialogHasRoomOnAPhone() = dueDialogHasRoom(1f)

    @Test
    fun theDueDateDialogHasRoomOnAPhoneWithLargeText() = dueDialogHasRoom(2f)

    @Test
    @Config(qualifiers = "w360dp-h740dp-mdpi")
    fun theDueDateDialogHasRoomOnACommonPhoneWithLargeText() = dueDialogHasRoom(2f)

    @Test
    @Config(qualifiers = TABLET)
    fun theDueDateDialogHasRoomOnATablet() = dueDialogHasRoom(1f)

    /** Material's calendar is wider than such a window. */
    @Test
    fun onANarrowPhoneTheDateIsTyped() {
        show()
        row("Due").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("12312027")
        button("Choose the time").performClick()
        button("Save").performClick()
        assertEquals(listOf<Any>(TaskFieldValue.Due(OffsetDateTime.parse("2027-12-31T09:30:00-06:00")) to 3), calls)
    }

    private fun changeTheDueDateThroughARestart() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { content() }
        row("Due").performScrollTo().performClick()
        compose.runOnIdle { item.value = item.value.copy(version = 4, dueAt = null) }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Remove").assertExists()
        button("Choose the time").performClick()
        restoration.emulateSavedInstanceStateRestore()
        button("Save").performClick()
        // The same day and minute: the stored instant.
        assertEquals(listOf<Any>(TaskFieldValue.Due(OffsetDateTime.parse("2027-07-01T14:30:00Z")) to 3), calls)
        button("Save").assertDoesNotExist()
    }

    @Test
    fun theDueDateDialogSurvivesARestartWithItsBaseOnAPhone() = changeTheDueDateThroughARestart()

    @Test
    @Config(qualifiers = TABLET)
    fun theDueDateDialogSurvivesARestartWithItsBaseOnATablet() = changeTheDueDateThroughARestart()

    @Test
    @Config(qualifiers = "w360dp-h740dp-mdpi")
    fun aTimeThatTheClockSkipsIsNotSaved() {
        // 02:30 on the day before; the reader moves it to the night in which the clock skips that hour.
        item.value = item.value.copy(dueAt = OffsetDateTime.parse("2027-03-13T08:30:00Z"))
        show()
        row("Due").performClick()
        compose.onNode(hasText("March 14, 2027", substring = true) and hasClickAction()).performScrollTo().performClick()
        button("Choose the time").performClick()
        button("Save").performClick()
        compose.onNodeWithText("This date and time can’t be saved. Check it and try again.").assertExists()
        assertTrue(calls.isEmpty())
        button("Cancel").performClick()
        button("Save").assertDoesNotExist()
    }
}

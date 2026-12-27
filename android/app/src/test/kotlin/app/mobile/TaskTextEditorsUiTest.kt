package app.mobile

import android.app.Application
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import app.mobile.tasks.TaskBase
import app.mobile.tasks.TaskChoices
import app.mobile.tasks.TaskDraft
import app.mobile.tasks.TaskDraftProblem
import app.mobile.tasks.TaskEdit
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldSave
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskTrouble
import app.mobile.ui.tasks.TaskCard
import app.mobile.ui.tasks.TaskEditActions
import app.mobile.ui.tasks.TaskEditing
import app.mobile.ui.theme.AppTheme
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val PHONE = "w320dp-h740dp-mdpi"

/** The title and the description on the card (UL-1048). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = PHONE)
class TaskTextEditorsUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val calls = mutableListOf<Any>()
    private var item by mutableStateOf(TaskItem(task(version = 3, title = "Old title", description = "Old words")))
    private var drafts by mutableStateOf(emptyMap<TaskField, TaskDraft>())
    private var edits by mutableStateOf(emptyMap<TaskField, TaskEdit>())
    private var notKept by mutableStateOf(emptySet<TaskField>())
    private var failure by mutableStateOf<TaskFailure?>(null)
    private val actions = object : TaskEditActions {
        override fun save(value: TaskFieldValue, base: TaskBase) = Unit
        override fun retry(field: TaskField, seen: TaskBase) { calls += "retry $field ${seen.version}" }
        override fun dismiss(field: TaskField) { calls += "dismiss $field" }
        override fun readChoices() = Unit
        override fun beginTyping(field: TaskField, seen: TaskBase) {
            calls += "begin $field ${seen.version}"
            drafts = drafts + (field to TaskDraft(field, seen.value.typed!!, seen))
        }
        override fun type(field: TaskField, text: String) { drafts = drafts + (field to drafts.getValue(field).copy(text = text, problem = null)) }
        override fun cancelTyping(field: TaskField) { drafts = drafts - field }
        override fun saveTyped(field: TaskField) { calls += "save $field ${drafts.getValue(field).text}" }
    }

    private fun show(scale: Float = 1f) {
        RuntimeEnvironment.setFontScale(scale)
        compose.setContent {
            AppTheme(isSystemInDarkTheme()) { Surface {
                val shown = item.takeIf { failure == null }
                TaskCard(
                    TaskRoute("WEB", item.key), shown, OffsetDateTime.parse("2026-12-26T10:00:00Z"), null, failure, true, {}, {}, {},
                    TaskEditing(actions, edits, drafts, TaskChoices(emptyList()), TaskChoices(emptyList()), notKept), hasUnsavedText = drafts.values.any { it.isChanged },
                )
            } }
        }
        compose.waitForIdle()
    }

    private fun edit(field: TaskField, text: String, trouble: TaskTrouble? = null, isSaving: Boolean = false) =
        mapOf(field to TaskEdit(TaskFieldSave(TaskFieldValue.typed(field, text), TaskBase(3, TaskFieldValue.typed(field, "x"))), isSaving = isSaving, trouble = trouble))

    private fun pencil(label: String) = compose.onNode(hasContentDescription(label) and hasClickAction())
    private fun button(text: String) = compose.onNode(hasText(text) and hasClickAction() and !hasSetTextAction())
    private val editor get() = compose.onNode(hasSetTextAction())

    @Test
    fun theTitleIsTypedSavedAndCancelled() {
        show()
        pencil("Edit title").performClick()
        editor.assertIsFocused().assertTextContains("Old title")
        editor.performTextReplacement("One\nline")
        editor.performImeAction()
        button("Save").performClick()
        assertEquals(listOf<Any>("begin TITLE 3", "save TITLE One line", "save TITLE One line"), calls)
        button("Cancel").performClick()
        editor.assertDoesNotExist()
        pencil("Edit title").assertIsEnabled()
    }

    @Test
    fun theDescriptionKeepsItsLines() {
        show()
        pencil("Edit description").performScrollTo().performClick()
        editor.performTextReplacement("One\nline")
        button("Save").performScrollTo().performClick()
        assertEquals("save DESCRIPTION One\nline", calls.last())
    }

    /** Beside a list the card goes from one task to the next without leaving the screen. */
    @Test
    fun anEditorBelongsToItsTask() {
        val first = TaskItem(task(number = 1, title = "first"))
        val second = TaskItem(task(number = 2, title = "second"))
        fun draft(item: TaskItem) = mapOf(TaskField.TITLE to TaskDraft(TaskField.TITLE, "typed in ${item.title}", TaskBase(1, TaskFieldValue.Title(item.title))))
        item = first
        drafts = draft(first)
        show()
        editor.assertTextContains("typed in first").assertIsNotFocused()
        compose.runOnIdle { item = second; drafts = draft(second) }
        editor.assertTextContains("typed in second")
    }

    @Test
    fun aProblemIsSpokenAndTheLengthIsCounted() {
        val base = TaskBase(3, TaskFieldValue.Title("A"))
        drafts = mapOf(TaskField.TITLE to TaskDraft(TaskField.TITLE, "x".repeat(81), base, TaskDraftProblem.TITLE_TOO_LONG, cut = true))
        notKept = setOf(TaskField.TITLE)
        show()
        val problem = compose.onNodeWithText("Title must be 80 characters or fewer", useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, problem.config[SemanticsProperties.LiveRegion])
        for (text in listOf("81 of 80 characters", "Only the beginning of your text was kept when the app closed.", "There is no room to keep all of this text if the app closes.")) {
            compose.onNodeWithText(text, useUnmergedTree = true).assertExists()
        }
        compose.runOnIdle { drafts = mapOf(TaskField.DESCRIPTION to TaskDraft(TaskField.DESCRIPTION, "x", TaskBase(3, TaskFieldValue.Description("A")), TaskDraftProblem.DESCRIPTION_TOO_LONG)) }
        compose.onNodeWithText("Description must be 1000 characters or fewer", useUnmergedTree = true).assertExists()
        compose.runOnIdle { drafts = mapOf(TaskField.TITLE to TaskDraft(TaskField.TITLE, "", base, TaskDraftProblem.TITLE_REQUIRED)) }
        compose.onNodeWithText("Enter a task title", useUnmergedTree = true).assertExists()
    }

    @Test
    fun aSaveLocksItsFieldAndSaysSo() {
        edits = edit(TaskField.TITLE, "mine", isSaving = true)
        show()
        compose.onNode(hasContentDescription("Edit title") and hasStateDescription("Saving…")).assertIsNotEnabled()
        pencil("Edit description").assertIsEnabled()
        // An old save can be out while a text waits in the editor.
        compose.runOnIdle { drafts = mapOf(TaskField.TITLE to TaskDraft(TaskField.TITLE, "mine", TaskBase(3, TaskFieldValue.Title("A")))) }
        button("Save").assertIsNotEnabled()
        button("Cancel").assertIsEnabled()
    }

    @Test
    fun aConflictQuotesMyTextAndOffersBoth() {
        edits = edit(TaskField.DESCRIPTION, "long  word\n".repeat(30), TaskTrouble.Conflict)
        show()
        val quoted = "long word ".repeat(12)
        compose.onNodeWithText("Showing the current value. Your version: “$quoted…”. Retry saves it over.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Old words").assertExists()
        button("Retry").performScrollTo().performClick()
        button("Dismiss").performScrollTo().performClick()
        assertEquals(listOf<Any>("retry DESCRIPTION 3", "dismiss DESCRIPTION"), calls)
        compose.runOnIdle { edits = edit(TaskField.DESCRIPTION, "", TaskTrouble.Conflict) }
        compose.onNodeWithText("“empty”", substring = true).assertExists()
        compose.runOnIdle { notKept = setOf(TaskField.DESCRIPTION) }
        compose.onNodeWithText("There is no room to keep all of this text if the app closes.", substring = true).assertExists()
    }

    @Test
    fun aRefusedTaskSaysOnlyThatATextWaits() {
        failure = TaskFailure.FORBIDDEN
        show()
        val waits = "Your unsaved text is kept until you sign out. It is back when the task opens again."
        compose.onNodeWithText(waits).assertDoesNotExist()
        compose.runOnIdle { drafts = mapOf(TaskField.TITLE to TaskDraft(TaskField.TITLE, "secret", TaskBase(3, TaskFieldValue.Title("A")))) }
        compose.onNodeWithText(waits).assertIsDisplayed()
        compose.onNodeWithText("secret", substring = true).assertDoesNotExist()
        compose.onNodeWithText("There is no room", substring = true).assertDoesNotExist()
        compose.runOnIdle { notKept = setOf(TaskField.TITLE) }
        compose.onNodeWithText("There is no room", substring = true).assertExists()
    }

    @Test
    fun withoutActionsTheTextsAreOnlyShown() {
        compose.setContent { AppTheme { TaskCard(TaskRoute("WEB", "WEB-1"), item, OffsetDateTime.now(), null, null, true, {}, {}, {}) } }
        pencil("Edit title").assertDoesNotExist()
        compose.onNodeWithText("Old words").assertExists()
    }

    /** Everything is reachable, inside the window and large enough for a finger. */
    private fun hasRoom(scale: Float, vararg buttons: String) {
        item = item.copy(title = "A title of eighty characters, which is as long as it can be on every client of it", description = "Words and words. ".repeat(20))
        show(scale)
        val width = compose.onRoot().fetchSemanticsNode().size.width
        fun check(node: SemanticsNodeInteraction) {
            val shown = node.performScrollTo().assertIsDisplayed().fetchSemanticsNode()
            assertTrue("${shown.boundsInRoot} of $width", shown.boundsInRoot.left >= 0 && shown.boundsInRoot.right <= width)
            assertTrue("${shown.touchBoundsInRoot}", shown.touchBoundsInRoot.height >= 48 && shown.touchBoundsInRoot.width >= 48)
        }
        buttons.take(2).forEach {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(it))
            check(pencil(it))
        }
        compose.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
        compose.runOnIdle { drafts = mapOf(TaskField.TITLE to TaskDraft(TaskField.TITLE, "x".repeat(90), TaskBase(3, TaskFieldValue.Title("A")), TaskDraftProblem.TITLE_TOO_LONG)) }
        check(editor)
        buttons.drop(2).forEach { check(button(it)) }
        compose.runOnIdle { drafts = mapOf(TaskField.DESCRIPTION to TaskDraft(TaskField.DESCRIPTION, "Line\n".repeat(30), TaskBase(3, TaskFieldValue.Description("A")))) }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasSetTextAction())
        check(editor)
        buttons.drop(2).forEach { check(button(it)) }
    }

    @Test
    fun thereIsRoomOnAPhone() = hasRoom(1f, "Edit title", "Edit description", "Save", "Cancel")

    @Test
    fun thereIsRoomOnAPhoneWithLargeText() = hasRoom(2f, "Edit title", "Edit description", "Save", "Cancel")

    @Test
    @Config(qualifiers = "ru-w320dp-h740dp-night-mdpi")
    fun thereIsRoomInRussianInTheDark() = hasRoom(1f, "Изменить название", "Изменить описание", "Сохранить", "Отмена")

    @Test
    @Config(qualifiers = "ru-$PHONE")
    fun thereIsRoomInRussianWithLargeText() = hasRoom(2f, "Изменить название", "Изменить описание", "Сохранить", "Отмена")
}

package app.mobile

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import app.mobile.projects.FoundProject
import app.mobile.projects.NewProjectFailure
import app.mobile.projects.NewProjectField
import app.mobile.projects.NewProjectForm
import app.mobile.projects.NewProjectState
import app.mobile.projects.ProjectConflict
import app.mobile.projects.ProjectDetails
import app.mobile.projects.ProjectDoubt
import app.mobile.projects.ProjectDraft
import app.mobile.projects.ProjectEdit
import app.mobile.projects.ProjectField
import app.mobile.projects.ProjectPage
import app.mobile.projects.ProjectPageFailure
import app.mobile.projects.ProjectSaveFailure
import app.mobile.projects.ProjectTextProblem
import app.mobile.projects.ProjectTexts
import app.mobile.ui.projects.EditActions
import app.mobile.ui.projects.NewProjectActions
import app.mobile.ui.projects.NewProjectScreen
import app.mobile.ui.projects.ProjectEditScreen
import app.mobile.ui.projects.ProjectScreen
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the screens of projects show and offer (UL-631). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
class ProjectScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private val details = ProjectDetails("CORE", ProjectTexts("Core", "About core"), canEdit = true, canReadTasks = true)
    private val page = mutableStateOf(ProjectPage(details))
    private val new = mutableStateOf(NewProjectState(canCreate = true))
    private val done = mutableListOf<String>()
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    private fun show(isDark: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent { AppTheme(darkTheme = isDark, content = content) }
        compose.waitForIdle()
    }

    private fun overview() = show { ProjectScreen(page.value, "CORE", "Team", { done += "back" }, { done += "edit" }, { done += "tasks" }, { done += "retry" }) }

    @Composable
    private fun Edit() = ProjectEditScreen(
        page.value, "CORE",
        EditActions(
            onType = { field, text ->
                done += "$field $text"
                page.value = editing(*page.value.edit.drafts.toList().toTypedArray(), field to ProjectDraft(text, listOf("seen")))
            }, onSave = { done += "save" }, onDrop = { done += "drop" }, onRetry = { done += "retry" },
            onKeepMine = { done += "mine" }, onKeepTheirs = { done += "theirs" }, onCloseQuestion = { done += "close" },
        ),
    ) { done += "back" }

    @Composable
    private fun New() = NewProjectScreen(
        new.value, "Team",
        NewProjectActions({ done += "name $it" }, { done += "key $it" }, { done += "description $it" }, { done += "create" }, { done += "drop" }, { done += "open" }),
    ) { done += "back" }

    private fun node(text: String) = compose.onNodeWithText(text)
    private fun SemanticsNodeInteraction.top() = fetchSemanticsNode().boundsInRoot.top
    private fun <T> change(state: androidx.compose.runtime.MutableState<T>, next: T) {
        state.value = next
        compose.waitForIdle()
    }

    private fun editing(vararg drafts: Pair<ProjectField, ProjectDraft>, more: ProjectEdit.() -> ProjectEdit = { this }) = ProjectPage(details, edit = ProjectEdit(drafts = mapOf(*drafts)).more())
    private val typed = ProjectField.NAME to ProjectDraft("Mine", listOf("Core"))

    @Test
    fun theOverviewShowsTheProjectAndLeadsToItsTasksAndEdit() {
        overview()
        compose.onNode(isHeading()).assert(hasText("Core"))
        node("About core").assertIsDisplayed()
        node("In workspace Team · Key CORE").assertIsDisplayed()
        node("Tasks").performClick()
        node("Edit").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf("tasks", "edit", "back"), done)
        for (missing in listOf("Members", "Decisions", "Standup")) node(missing).assertDoesNotExist()
    }

    @Test
    fun theOverviewOffersOnlyWhatIsAllowed() {
        page.value = ProjectPage(details.copy(canEdit = false, canReadTasks = false, texts = ProjectTexts("Core", "")))
        overview()
        node("Edit").assertDoesNotExist()
        node("Tasks").assertDoesNotExist()
        node("No description").assertIsDisplayed()
    }

    @Test
    fun aNewDescriptionMovesNoButton() {
        overview()
        val tasks = node("Tasks").top()
        change(page, ProjectPage(details.copy(texts = ProjectTexts("Another ".repeat(9).trim(), "long ".repeat(190)))))
        assertEquals(tasks, node("Tasks").top(), 0f)
    }

    @Test
    fun whatIsNotThereIsSaidOnceAndTriedAgain() {
        page.value = ProjectPage()
        overview()
        compose.onNodeWithContentDescription("Loading the project").assertExists()
        val texts = mapOf(ProjectPageFailure.FAILED to "Couldn’t load the project", ProjectPageFailure.NOT_FOUND to "Project not found", ProjectPageFailure.WORKSPACE_GONE to RuntimeEnvironment.getApplication().getString(R.string.task_workspace_not_found))
        for ((failure, text) in texts) {
            change(page, ProjectPage(failure = failure))
            node(text).assertIsDisplayed().assert(polite)
            node("Core").assertDoesNotExist()
            node("Edit").assertDoesNotExist()
            node("Try again").performClick()
        }
        assertEquals(List(3) { "retry" }, done)
    }

    @Test
    fun theEditTypesSavesAndDrops() {
        page.value = editing(typed)
        show { Edit() }
        node("Mine").performTextReplacement("More")
        node("About core").performTextReplacement("words")
        node("CORE").assertIsNotEnabled()
        node("Save").performClick()
        node("Discard text").performClick()
        assertEquals(listOf("NAME More", "DESCRIPTION words", "save", "drop"), done)
    }

    @Test
    fun errorsStandAtTheirFieldsAndMoveNothing() {
        page.value = editing(typed)
        show { Edit() }
        val (save, discard) = node("Save").top() to node("Discard text").top()
        change(page, editing(typed) { copy(problems = mapOf(ProjectField.NAME to ProjectTextProblem.REQUIRED, ProjectField.DESCRIPTION to ProjectTextProblem.TOO_LONG)) })
        compose.onNodeWithText("Enter a project name", useUnmergedTree = true).assertExists().assert(polite)
        compose.onNodeWithText("Description must be 1000 characters or fewer", useUnmergedTree = true).assertExists().assert(polite)
        assertEquals(save, node("Save").top(), 0f)
        assertEquals(discard, node("Discard text").top(), 0f)
    }

    @Test
    fun everyFailureOfASaveIsToldAndMovesNoButton() {
        page.value = editing(typed)
        show { Edit() }
        val places = { listOf("Save", "Mine", "Discard text").map { node(it).top() } }
        val before = places()
        val texts = mapOf(
            ProjectSaveFailure.OFFLINE to R.string.error_offline, ProjectSaveFailure.UNKNOWN to R.string.project_save_unknown,
            ProjectSaveFailure.RATE_LIMITED to R.string.new_channel_rate_limited, ProjectSaveFailure.REFUSED to R.string.project_save_failed,
        )
        for ((failure, text) in texts) {
            change(page, editing(typed) { copy(failure = failure) })
            node(RuntimeEnvironment.getApplication().getString(text)).assertExists().assert(polite)
            node("Save").assertIsEnabled()
            assertEquals(before, places())
        }
    }

    @Test
    fun aSaveLocksTheForm() {
        page.value = editing(typed) { copy(sending = mapOf(ProjectField.NAME to "Mine")) }
        show { Edit() }
        for (text in listOf("Mine", "About core", "Save", "Discard text")) node(text).assertIsNotEnabled()
    }

    @Test
    fun whileThePageIsHiddenOnlyTheTypedTextShows() {
        page.value = editing(typed)
        show { Edit() }
        val save = node("Save").top()
        change(page, editing(typed).copy(details = null))
        node("Mine").assertIsEnabled()
        node("About core").assertDoesNotExist()
        node("Save").assertIsNotEnabled()
        node("You can save once the page has loaded again").assertExists()
        change(page, editing(typed).copy(details = null, failure = ProjectPageFailure.FAILED))
        node("Couldn’t load the project").assertExists()
        node("Try again").performClick()
        assertEquals(listOf("retry"), done)
        assertEquals(save, node("Save").top(), 0f)
    }

    @Test
    fun whoMayNotEditHasNoForm() {
        page.value = editing(typed).copy(details = details.copy(canEdit = false))
        show { Edit() }
        node("You can’t edit this project").assertIsDisplayed().assert(polite)
        node("Save").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        change(page, editing(typed).copy(details = null, failure = ProjectPageFailure.NOT_FOUND))
        node("Project not found").assertIsDisplayed()
        node("Mine").assertDoesNotExist()
    }

    @Test
    fun theQuestionShowsBothTextsAndHidesTheirsWithThePage() {
        val asked = editing(typed) { copy(conflicts = listOf(ProjectConflict(ProjectField.NAME, "Mine", "Theirs"), ProjectConflict(ProjectField.DESCRIPTION, "words", ""))) }
        page.value = asked
        show { Edit() }
        node("Someone else has changed the project").assert(isHeading())
        for (text in listOf("Theirs", "words", "Empty")) compose.onNodeWithText(text, useUnmergedTree = true).assertExists()
        node("Save mine").performClick()
        node("Keep theirs").performClick()
        assertEquals(listOf("mine", "theirs"), done)
        val mine = node("Save mine").top()
        change(page, asked.copy(details = null))
        compose.onNodeWithText("Theirs", useUnmergedTree = true).assertDoesNotExist()
        node("Save mine").assertIsNotEnabled()
        node("Keep theirs").assertIsNotEnabled()
        assertEquals("nothing moved", mine, node("Save mine").top(), 0f)
    }

    @Test
    fun theFormForANewProjectSaysWhatIsWrong() {
        new.value = NewProjectState(NewProjectForm("Web App", "WA"), canCreate = true)
        show { New() }
        node("In workspace Team").assertExists()
        val create = node("Create").top()
        node("WA").performTextReplacement("WEB")
        node("Create").performClick()
        assertEquals(listOf("key WEB", "create"), done)
        change(new, new.value.copy(problems = mapOf(NewProjectField.KEY to ProjectTextProblem.KEY_TAKEN)))
        compose.onNodeWithText("This key is already taken. Choose another one.", useUnmergedTree = true).assertExists().assert(polite)
        change(new, new.value.copy(isSending = true))
        for (text in listOf("Web App", "WA", "Create", "Discard text")) node(text).assertIsNotEnabled()
        assertEquals(create, node("Create").top(), 0f)
    }

    @Test
    fun anUnclearOutcomeIsSaidAndAProjectFoundIsOffered() {
        val form = NewProjectForm("Web App", "WA", doubt = ProjectDoubt("WA", listOf("Web App"), wasThere = false))
        new.value = NewProjectState(form, canCreate = true, failure = NewProjectFailure.UNKNOWN)
        show { New() }
        val discard = node("Discard text").top()
        compose.onNodeWithText("No clear answer", substring = true).assertExists().assert(polite)
        change(new, NewProjectState(form, canCreate = true, failure = NewProjectFailure.UNCHECKED))
        compose.onNodeWithText("Couldn’t check", substring = true).assertExists()
        change(new, NewProjectState(form, canCreate = true, found = FoundProject("WA", "Web App")))
        compose.onNodeWithText("No clear answer", substring = true).assertDoesNotExist()
        compose.onNodeWithText("The project “Web App” (WA)", substring = true).assertExists()
        assertEquals(discard, node("Discard text").top(), 0f)
        node("Open it").performClick()
        assertEquals(listOf("open"), done)
    }

    @Test
    fun aRefusedRightIsSaidAndTheTextStays() {
        new.value = NewProjectState(NewProjectForm("Web App", "WA"), canCreate = false)
        show { New() }
        node("You can’t create projects").assertExists().assert(polite)
        node("Create").assertIsNotEnabled()
        node("Web App").assertExists()
    }

    @Test
    @Config(qualifiers = "ru-w640dp-h320dp-land-night-mdpi")
    fun aLowScreenWithTheLargestTextReachesEverythingInRussian() {
        RuntimeEnvironment.setFontScale(2f)
        new.value = NewProjectState(NewProjectForm("Web App", "WA"), canCreate = true, failure = NewProjectFailure.REFUSED)
        show(isDark = true) { New() }
        node("Создать").assertIsDisplayed()
        node("Новый проект").assert(isHeading())
        node("WA").performScrollTo().assertIsDisplayed()
        node("Отменить ввод").performScrollTo().assertIsDisplayed()
        node("Не удалось создать проект").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ru-w640dp-h320dp-land-night-mdpi")
    fun theEditAndItsQuestionFitALowScreen() {
        RuntimeEnvironment.setFontScale(2f)
        page.value = editing(typed)
        show(isDark = true) { Edit() }
        node("Сохранить").assertIsDisplayed()
        node("Отменить ввод").performScrollTo().assertIsDisplayed()
        change(page, editing(typed) { copy(conflicts = listOf(ProjectConflict(ProjectField.NAME, "Mine", "Theirs"))) })
        node("Сохранить мой").assertIsDisplayed()
        node("Взять чужой").assertIsDisplayed()
    }
}

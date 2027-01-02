package app.mobile

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.espresso.Espresso
import app.mobile.projects.ProjectField
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.ProjectScreens
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.projects.NewProjectRoute
import app.mobile.ui.projects.ProjectDrafts
import app.mobile.ui.projects.ProjectEditRoute
import app.mobile.ui.projects.ProjectRoute
import app.mobile.ui.projects.ProjectsViewModel
import app.mobile.ui.theme.AppTheme
import app.mobile.ui.workspace.WorkspaceSwitcher
import app.mobile.ui.workspace.WorkspacesState
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.Workspace
import app.mobile.workspace.WorkspaceRepository
import app.mobile.auth.SessionApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The screens of projects in the shell, and their texts over the end of the process (UL-631). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class ProjectShellTest {
    @get:Rule
    val compose = createComposeRule()

    private val picked = mutableListOf<String>()

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** One process of the app. The next one has the sign-in and what was saved. */
    private inner class Process(tokens: MemoryTokenStore = signedInStore(), saved: Map<String, Any?> = emptyMap()) {
        val world = ProjectWorld(CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()), tokens)
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(world.api), SessionApi(FakeInviteApi()), tokens.signIns)
        val state = SavedStateHandle(saved)
        val viewModel by lazy {
            runBlocking { workspaces.refresh() }
            ProjectsViewModel(workspaces, world.pages, world.new, tokens.signIns, state, SavedTexts())
        }

        fun saved(): Map<String, Any?> = state.keys().associateWith { state.get<Any?>(it) }
    }

    private fun shell(process: Process = Process()): Pair<Process, StateRestorationTester> {
        val tester = StateRestorationTester(compose)
        val viewModel = process.viewModel
        val chats = ChatsUi(
            listOf(
                ChannelSection("project:CORE", SectionTitle.Project("The core"), listOf(ChannelRow("c1", "general", "")), newChannelIn = "CORE"),
                ChannelSection("direct", SectionTitle.Direct, emptyList()),
            ),
        )
        tester.setContent {
            val workspace by process.workspaces.current.collectAsState(null)
            val wish by viewModel.newWish.collectAsState()
            val slug = workspace?.slug
            AppTheme {
                MainScaffold(
                    chats = chats,
                    profile = { Text("the profile") },
                    workspaceSlug = slug,
                    conversation = { id, _ -> Text("feed of $id") },
                    tasks = { _, _, _ -> Text("the tasks") },
                    projects = ProjectScreens(
                        slug,
                        overview = { key, onBack, onEdit, onTasks -> ProjectRoute(viewModel, slug.orEmpty(), key, onBack, onEdit, onTasks) },
                        edit = { key, onBack -> ProjectEditRoute(viewModel, slug.orEmpty(), key, onBack) },
                        new = { onBack, onOpen -> NewProjectRoute(viewModel, onBack, onOpen) },
                    ),
                    onPickProject = { picked += it },
                    newProject = wish,
                    takeNewProject = viewModel::takeNewWish,
                )
            }
        }
        compose.waitForIdle()
        return process to tester
    }

    private fun node(text: String) = compose.onNodeWithText(text)
    private fun back() = compose.onNodeWithContentDescription("Back").performClick()

    @Test
    fun theHeaderOfAProjectOpensItsOverview() {
        shell()
        node("The core").assertHeightIsAtLeast(48.dp).performClick()
        node("About core").assertIsDisplayed()
        back()
        node("general").assertIsDisplayed()
        assertEquals("the others open nothing", null, ChannelSection("direct", SectionTitle.Direct, emptyList()).projectKey)
    }

    @Test
    fun anEditGoesBackToTheOverviewOnceItIsSaved() {
        val (process) = shell()
        node("The core").performClick()
        node("Edit").performClick()
        compose.onNode(hasSetTextAction() and hasText("Core")).performTextReplacement("Core 2")
        node("Save").performClick()
        compose.waitForIdle()
        assertEquals("Core 2", process.world.server[0].name)
        node("About core").assertIsDisplayed()
        node("Edit").performClick()
        node("Save").assertExists()
    }

    @Test
    fun typedTextOutlivesBackAndARotation() {
        val (_, tester) = shell()
        node("The core").performClick()
        node("Edit").performClick()
        compose.onNode(hasSetTextAction() and hasText("Core")).performTextReplacement("Mine")
        tester.emulateSavedInstanceStateRestore()
        node("Mine").assertExists()
        back()
        node("Edit").performClick()
        node("Mine").assertExists()
        node("Discard text").performClick()
        node("Edit").performClick()
        node("Mine").assertDoesNotExist()
    }

    @Test
    fun theTasksOfTheProjectOpenInTheirTab() {
        shell()
        node("The core").performClick()
        // The tab at the bottom has the same name.
        compose.onNode(hasText("Tasks") and androidx.compose.ui.test.hasClickAction() and !androidx.compose.ui.test.isSelectable()).performClick()
        assertEquals(listOf("CORE"), picked)
        node("the tasks").assertIsDisplayed()
    }

    @Test
    fun aNewProjectIsOpenedOnceItIsCreated() {
        val (process) = shell()
        node("Profile").performClick()
        compose.runOnIdle { process.viewModel.wishNew() }
        compose.onNode(hasSetTextAction() and hasText("Name")).performTextInput("Web App")
        node("WA").assertExists()
        node("Create").performClick()
        compose.waitForIdle()
        node("In workspace Team · Key WA").assertIsDisplayed()
        back()
        node("general").assertIsDisplayed()
    }

    @Test
    fun whoMayNotCreateHasNoWish() {
        val process = Process().apply { world.canCreate = false }
        shell(process)
        assertEquals(false, process.viewModel.newProject.value.canCreate)
        compose.runOnIdle { process.viewModel.wishNew() }
        assertFalse(process.viewModel.newWish.value)
    }

    @Test
    fun anotherWorkspaceClosesTheProject() {
        val (process) = shell()
        node("The core").performClick()
        node("Edit").performClick()
        compose.onNode(hasSetTextAction() and hasText("Core")).performTextReplacement("Mine")
        runBlocking { process.workspaces.select("other") }
        compose.waitForIdle()
        node("Mine").assertDoesNotExist()
        node("general").assertIsDisplayed()
        runBlocking { process.workspaces.select("team") }
        compose.waitForIdle()
        node("general").assertIsDisplayed()
    }

    @Test
    fun theMenuOfTheWorkspacesOffersIt() {
        var wishes = 0
        var onNew by mutableStateOf<(() -> Unit)?>(null)
        val team = Workspace("team", "Team")
        compose.setContent { AppTheme { WorkspaceSwitcher(WorkspacesState(listOf(team), team, synced = true, syncFailed = false), {}, {}, {}, onNewProject = onNew) } }
        node("Team").performClick()
        node("New project").assertDoesNotExist()
        compose.runOnIdle { onNew = { wishes++ } }
        compose.waitForIdle()
        node("New project").assertDoesNotExist()
        Espresso.pressBack()
        node("Team").performClick()
        node("New project").performClick()
        assertEquals(1, wishes)
        node("New project").assertDoesNotExist()
    }

    @Test
    fun aSaveThatEndsDuringARotationClosesTheForm() {
        val process = Process()
        val viewModel = process.viewModel
        var isThere by mutableStateOf(true)
        var backs = 0
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            AppTheme { if (isThere) holder.SaveableStateProvider("edit") { ProjectEditRoute(viewModel, "team", "CORE") { backs++ } } }
        }
        compose.onNode(hasSetTextAction() and hasText("Core")).performTextReplacement("Mine")
        val gate = CompletableDeferred<Unit>()
        process.world.around = { if (it == "save") ProjectWorld.Call(it, after = { gate.await() }) else ProjectWorld.Call(it) }
        node("Save").performClick()
        compose.runOnIdle { isThere = false }
        compose.runOnIdle { gate.complete(Unit) }
        assertEquals(0, backs)
        compose.runOnIdle { isThere = true }
        compose.waitForIdle()
        assertEquals(1, backs)
    }

    @Test
    fun aFormOpenedAfterItsSaveEndedUnseenStaysOpen() {
        val (process) = shell()
        node("The core").performClick()
        node("Edit").performClick()
        compose.onNode(hasSetTextAction() and hasText("Core")).performTextReplacement("Mine")
        val gate = CompletableDeferred<Unit>()
        process.world.around = { if (it == "save") ProjectWorld.Call(it, after = { gate.await() }) else ProjectWorld.Call(it) }
        node("Save").performClick()
        back()
        compose.runOnIdle { gate.complete(Unit) }
        node("Edit").performClick()
        compose.waitForIdle()
        node("Save").assertExists()
    }

    @Test
    fun aPageOfAnotherWorkspaceThanTheOpenOneIsEmpty() {
        val process = Process()
        process.viewModel.show("team", "CORE")
        runBlocking {
            assertEquals("Core", process.viewModel.page("team", "CORE").first().details?.texts?.name)
            assertNull(process.viewModel.page("other", "CORE").first().details)
        }
    }

    // The end of the process

    @Test
    fun typedTextsComeBackInTheNextProcess() {
        val tokens = signedInStore()
        val first = Process(tokens)
        first.viewModel.show("team", "CORE")
        first.viewModel.type("team", "CORE", ProjectField.NAME, "Mine")
        first.viewModel.typeNewName("Web App")
        first.viewModel.typeNewDescription("words")
        val next = Process(tokens, first.saved())
        next.viewModel.show("team", "CORE")
        assertEquals("Mine", next.world.page.textOf(ProjectField.NAME))
        assertEquals(listOf("Core"), next.world.page.edit.drafts.getValue(ProjectField.NAME).known)
        assertEquals(listOf("Web App", "WA", "words"), next.world.form.form.let { listOf(it.name, it.key, it.description) })
        next.viewModel.dropNew()
        next.viewModel.dropEdit("team", "CORE")
        assertTrue("nothing stays behind", next.saved().values.all { it == null })
    }

    @Test
    fun aSaveThatTheProcessDidNotSeeTheEndOfIsNoColleague() {
        val tokens = signedInStore()
        val first = Process(tokens)
        first.viewModel.show("team", "CORE")
        first.viewModel.type("team", "CORE", ProjectField.NAME, "Mine")
        first.world.around = { ProjectWorld.Call(it, after = { kotlinx.coroutines.awaitCancellation() }) }
        first.viewModel.save("team", "CORE")
        val next = Process(tokens, first.saved())
        next.world.server[0].name = "Mine"
        next.viewModel.show("team", "CORE")
        next.viewModel.type("team", "CORE", ProjectField.NAME, "Mine 2")
        next.viewModel.save("team", "CORE")
        assertEquals("Mine 2", next.world.server[0].name)
        assertTrue(next.world.page.edit.conflicts.isEmpty())
    }

    @Test
    fun aLostCreationIsStillInDoubtInTheNextProcess() {
        val tokens = signedInStore()
        val first = Process(tokens)
        first.viewModel.typeNewName("Web App")
        first.world.around = { ProjectWorld.Call(it, after = { kotlinx.coroutines.awaitCancellation() }) }
        first.viewModel.submitNew()
        val next = Process(tokens, first.saved())
        next.world.server += ServerProject("WA", "Web App")
        next.viewModel.submitNew()
        assertEquals("WA", next.world.form.found?.key)
    }

    @Test
    fun anotherAccountSeesNoText() {
        val first = Process()
        first.viewModel.show("team", "CORE")
        first.viewModel.type("team", "CORE", ProjectField.NAME, "Mine")
        val other = Process(MemoryTokenStore(app.mobile.auth.Tokens("b", "b")), first.saved())
        other.viewModel.show("team", "CORE")
        assertEquals("Core", other.world.page.textOf(ProjectField.NAME))
        assertNull("and it is gone", other.saved()[ProjectDrafts.SAVED])
    }

    @Test
    fun aTooLongTextIsSavedWithItsBeginningAndSaysSo() {
        val tokens = signedInStore()
        val first = Process(tokens)
        first.viewModel.show("team", "CORE")
        first.viewModel.type("team", "CORE", ProjectField.DESCRIPTION, "a".repeat(5_000))
        val next = Process(tokens, first.saved())
        next.viewModel.show("team", "CORE")
        val draft = next.world.page.edit.drafts.getValue(ProjectField.DESCRIPTION)
        assertEquals(ProjectDrafts.room(ProjectField.DESCRIPTION) to true, draft.text.length to draft.isCut)
    }

    @Test
    fun aCutTextIsToldUntilItIsChangedItself() {
        val tokens = signedInStore()
        val first = Process(tokens)
        first.viewModel.typeNewName("Web App")
        first.viewModel.typeNewDescription("a".repeat(1_001))
        val next = Process(tokens, first.saved())
        next.viewModel.typeNewKey("WEB")
        next.viewModel.typeNewName("Web")
        assertTrue(next.world.form.form.isCut)
        val third = Process(tokens, next.saved())
        assertTrue("also in the process after it", third.viewModel.newProject.value.form.isCut)
        third.viewModel.typeNewDescription("words")
        assertFalse(third.world.form.form.isCut)
    }

    @Test
    fun aTextThatTheServerTakesIsSavedWhole() {
        val tokens = signedInStore()
        val long = "a".repeat(1_000)
        val first = Process(tokens)
        first.viewModel.show("team", "CORE")
        first.viewModel.type("team", "CORE", ProjectField.DESCRIPTION, "  $long\n")
        first.viewModel.typeNewDescription(" $long")
        val next = Process(tokens, first.saved())
        next.viewModel.show("team", "CORE")
        val draft = next.world.page.edit.drafts.getValue(ProjectField.DESCRIPTION)
        assertEquals(long to false, draft.sent to draft.isCut)
        assertEquals(long to false, next.world.form.form.let { it.description to it.isCut })
    }

    @Test
    fun brokenSavedTextIsNoCrash() {
        val process = Process(saved = mapOf(ProjectDrafts.SAVED to "{no"))
        process.viewModel.show("team", "CORE")
        assertEquals("Core", process.world.page.textOf(ProjectField.NAME))
    }

    @Test
    fun onlyTheLastFormsAreSaved() {
        val process = Process()
        for (n in 0..ProjectDrafts.MAX_FORMS) {
            process.world.server += ServerProject("P$n", "P$n")
            process.viewModel.show("team", "P$n")
            process.viewModel.type("team", "P$n", ProjectField.NAME, "typed $n")
        }
        val saved = process.saved()[ProjectDrafts.SAVED] as String
        assertFalse(saved.contains("typed 0"))
        assertTrue((1..ProjectDrafts.MAX_FORMS).all { saved.contains("typed $it") })
    }

    @Test
    fun anOlderFormTakesNoPlaceOfALaterOne() {
        val process = Process()
        val last = ProjectDrafts.MAX_FORMS + 3
        fun saved() = Regex("typed (\\d+)").findAll(process.saved()[ProjectDrafts.SAVED] as String).map { it.groupValues[1].toInt() }.toList()
        for (n in 0..last) {
            process.world.server += ServerProject("P$n", "P$n")
            process.viewModel.show("team", "P$n")
            process.viewModel.type("team", "P$n", ProjectField.NAME, "typed $n")
            assertEquals((0..n).toList().takeLast(ProjectDrafts.MAX_FORMS), saved())
        }
        process.viewModel.dropEdit("team", "P$last")
        assertEquals("there is room for an older one again", (0 until last).toList().takeLast(ProjectDrafts.MAX_FORMS), saved())
        process.viewModel.type("team", "P0", ProjectField.NAME, "typed 0 again")
        assertEquals(0, saved().last())
    }
}

package app.mobile

import androidx.lifecycle.SavedStateHandle
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.auth.Tokens
import app.mobile.tasks.Place
import app.mobile.tasks.TaskBase
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.UnsavedTasks
import app.mobile.tasks.UnsavedText
import app.mobile.tasks.base
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.tasks.NewTaskDrafts
import app.mobile.ui.tasks.NewTaskKey
import app.mobile.ui.tasks.TaskEditTexts
import app.mobile.ui.tasks.TaskTextRoom
import app.mobile.ui.tasks.fieldsOf
import app.mobile.tasks.NewTaskState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The typed titles and descriptions of cards in the saved state (UL-1048). */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskTextsTest {
    private val route = TaskRoute("WEB", "WEB-1")
    private var server: TaskList200ResponseInner = task(version = 3, title = "A", description = "words")

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun TestScope.ready(process: TasksProcess): TasksProcess {
        process.taskApi.byKey = { _, _, _ -> server }
        process.taskApi.list = { _, _ -> listOf(server) }
        process.signedInto("team", "other")
        process.currentWorkspace.set("team")
        process.loadProjects("team", "WEB")
        advanceUntilIdle()
        process.viewModel.showCard(route)
        advanceUntilIdle()
        return process
    }

    private val TasksProcess.state get() = tasks.current(signIn, "team")
    private val TasksProcess.mine: UnsavedTasks get() = viewModel.unsaved(Place(signIn, "team"))!!
    private val TasksProcess.kept get() = saved.get<String>(TaskEditTexts.SAVED)
    private fun TasksProcess.type(text: String, field: TaskField = TaskField.TITLE) {
        mine.beginTyping(route, field, state.item(route)!!.base(field))
        mine.type(route, field, text)
    }

    @Test
    fun aTypedTextComesBackAfterTheProcessEnded() = runTest {
        val first = ready(TasksProcess(testScheduler))
        first.type("mine")
        first.type("more", TaskField.DESCRIPTION)
        first.end()
        val next = ready(first.reborn())
        assertEquals("mine" to "more", next.state.drafts["WEB-1"]?.let { it[TaskField.TITLE]?.text to it[TaskField.DESCRIPTION]?.text })
        assertTrue(next.taskApi.updates.isEmpty())
        // And once more, untouched.
        next.end()
        val third = ready(next.reborn())
        assertEquals("mine", third.state.drafts["WEB-1"]?.get(TaskField.TITLE)?.text)
        third.mine.cancelTyping(route, TaskField.TITLE)
        third.mine.cancelTyping(route, TaskField.DESCRIPTION)
        advanceUntilIdle()
        assertNull(third.kept)
    }

    @Test
    fun aSignOutAndAnotherAccountDropTheSavedText() = runTest {
        val first = ready(TasksProcess(testScheduler))
        first.type("mine")
        advanceUntilIdle()
        val left = first.savedNow()
        first.tokens.signIns.change {
            first.tasks.onSignOut()
            first.tokens.save(Tokens("other", "other"))
        }
        advanceUntilIdle()
        assertNull(first.kept)
        // Saved state that outlived the sign-in.
        val next = TasksProcess(testScheduler, first.tokens, left)
        advanceUntilIdle()
        assertNull(next.kept)
        assertTrue(next.tasks.unsavedTexts.value.isEmpty())
    }

    /** The next account is there before the tasks are told: nothing of the last one is saved as its own. */
    @Test
    fun aTextIsNeverSavedForAnotherAccount() = runTest {
        val process = ready(TasksProcess(testScheduler))
        process.type("mine")
        advanceUntilIdle()
        process.tokens.signIns.change { process.tokens.save(Tokens("other", "other")) }
        advanceUntilIdle()
        assertFalse("the tasks still have it", process.tasks.unsavedTexts.value.isEmpty())
        assertNull(process.kept)
    }

    /** The screen was destroyed but not the process: what it saved then is older than what the process knows. */
    @Test
    fun aTextOfThisProcessIsNotTakenFromTheSavedState() = runTest {
        val process = ready(TasksProcess(testScheduler))
        process.type("mine")
        advanceUntilIdle()
        val left = process.savedNow()
        val here = TaskEditTexts(left, TaskTextRoom(SavedTexts()), process.tasks.process)
        assertTrue(here.former(process.tokens.signIns.currentId).isEmpty())
        val other = TaskEditTexts(left, TaskTextRoom(SavedTexts()), "another")
        assertEquals("mine", other.former(process.tokens.signIns.currentId).single().text)
    }

    @Test
    fun aBrokenSavedStateIsDropped() {
        val saved = SavedStateHandle(mapOf(TaskEditTexts.SAVED to "{broken"))
        val texts = TaskEditTexts(saved, TaskTextRoom(SavedTexts()), "p")
        assertTrue(texts.former("owner").isEmpty())
        texts.keep("owner", emptyList())
        assertNull(saved.get<String>(TaskEditTexts.SAVED))
    }

    // The room

    private fun text(number: Int, text: String, base: String = "") = UnsavedText(
        "team", "WEB-$number", TaskField.DESCRIPTION, text, TaskBase(3, TaskFieldValue.Description(base)),
    )
    private fun key(number: Int) = TaskEditTexts.Key("team", "WEB-$number", TaskField.DESCRIPTION)
    private fun former(saved: SavedStateHandle) = TaskEditTexts(saved, TaskTextRoom(SavedTexts()), "next").former("owner")

    @Test
    fun aLongTextWithoutRoomIsSavedByItsBeginningAndSaysSo() {
        val saved = SavedStateHandle()
        val room = SavedTexts()
        val texts = TaskEditTexts(saved, TaskTextRoom(room), "p")
        val long = text(1, "x".repeat(5_000))
        texts.keep("owner", listOf(long))
        assertEquals(listOf(long), former(saved))
        assertTrue(texts.notKept.value.isEmpty())
        room.put("composer", "message", SavedTexts.MAX_LENGTH - 2_000) {}
        assertEquals(setOf(key(1)), texts.notKept.value)
        assertEquals("x".repeat(1_000) to true, former(saved).single().let { it.text to it.cut })
        room.remove("composer")
        assertEquals(listOf(long), former(saved))
    }

    @Test
    fun aTextThatCanBeSentIsKeptInFullWithoutRoom() {
        val saved = SavedStateHandle()
        val room = SavedTexts()
        val texts = TaskEditTexts(saved, TaskTextRoom(room), "p")
        val full = text(1, "x".repeat(1_000), "b".repeat(1_000))
        room.put("composer", "message", SavedTexts.MAX_LENGTH - 2_000) {}
        texts.keep("owner", listOf(full))
        room.put("other", "message", 1_000) {}
        assertEquals(listOf(full), former(saved))
        assertTrue(texts.notKept.value.isEmpty())
    }

    @Test
    fun allTextsOfTasksTogetherKeepToTheirShareAndTheOldestIsTold() {
        val saved = SavedStateHandle()
        val room = SavedTexts()
        var message = true
        room.put("composer", "message", SavedTexts.MAX_LENGTH - NewTaskDrafts.MAX_TOTAL) { message = it }
        val shared = TaskTextRoom(room)
        val drafts = NewTaskDrafts(saved, shared)
        val texts = TaskEditTexts(saved, shared, "p")
        val typed = mutableListOf<UnsavedText>()
        for (number in 1..6) {
            typed += text(number, "$number".repeat(1_000), "b".repeat(1_000))
            texts.keep("owner", typed)
        }
        repeat(NewTaskDrafts.MAX_DRAFTS) { drafts.put(NewTaskKey("owner", "team", "P$it"), NewTaskState("t".repeat(200), "d".repeat(5_000)), open = false) }
        assertEquals("the two changed longest ago", setOf(key(1), key(2)), texts.notKept.value)
        assertEquals(typed.drop(2), former(saved))
        val lengths = Regex(""""title":"([^"]*)","details":"([^"]*)"""").findAll(saved.get<String>(NewTaskDrafts.SAVED)!!).sumOf { it.groupValues[1].length + it.groupValues[2].length }
        assertTrue("$lengths", lengths + former(saved).sumOf { it.text.length + 1_000 } <= NewTaskDrafts.MAX_TOTAL)
        assertTrue("a message keeps its room", message)

        // One is sent: the next has room again.
        texts.keep("owner", typed.drop(1).filterNot { it.taskKey == "WEB-6" })
        assertTrue(texts.notKept.value.isEmpty())
        texts.keep(null, typed)
        assertNull(saved.get<String>(TaskEditTexts.SAVED))
    }

    @Test
    fun aTextChangedAgainIsTheNewestAndOneThatWentGivesItsRoomBack() {
        val saved = SavedStateHandle()
        val room = SavedTexts()
        val texts = TaskEditTexts(saved, TaskTextRoom(room), "p")
        val typed = (1..5).map { text(it, "$it".repeat(1_000), "b".repeat(1_000)) }
        texts.keep("owner", typed)
        assertEquals(setOf(key(1)), texts.notKept.value)
        texts.keep("owner", listOf(text(1, "again", "b".repeat(1_000))) + typed.drop(1))
        assertEquals(setOf(key(2)), texts.notKept.value)
        texts.keep("owner", emptyList())
        var fits = false
        room.put("composer", "message", SavedTexts.MAX_LENGTH) { fits = it }
        assertTrue(fits)
    }

    /** Only what is typed makes a text the newest, not a sheet that opens or closes over it. */
    @Test
    fun theSameTextPutAgainKeepsItsTurn() {
        val room = TaskTextRoom(SavedTexts())
        val fits = mutableMapOf<String, Boolean>()
        for (slot in listOf("a", "b", "c", "a")) room.put(slot, slot, 9_000, 0) { fits[slot] = it }
        assertEquals(mapOf("a" to false, "b" to true, "c" to true), fits)
        room.put("a", "typed", 9_000, 0) { fits["a"] = it }
        assertEquals(mapOf("a" to true, "b" to false, "c" to true), fits)
    }

    @Test
    fun aTaskOfAnotherWorkspaceWithTheSameKeyIsNotNamed() {
        val keys = setOf(key(1), key(2), key(1).copy(slug = "other", field = TaskField.TITLE))
        assertEquals(setOf(TaskField.DESCRIPTION), keys.fieldsOf("team", "WEB-1"))
    }

    /** XVMP: the sheet on screen hears when the edits of cards take its room, and when they give it back. */
    @Test
    fun anOpenNewTaskSheetHearsWhetherItsTextFits() = runTest {
        val process = ready(TasksProcess(testScheduler))
        process.viewModel.pickProject("WEB")
        advanceUntilIdle()
        process.viewModel.startNewTask()
        process.viewModel.updateNewTaskTitle("new")
        process.viewModel.updateNewTaskDetails("x".repeat(9_000))
        process.type("a".repeat(9_000), TaskField.TITLE)
        advanceUntilIdle()
        assertEquals(true, process.sheet?.keptInFull)
        process.type("b".repeat(9_000), TaskField.DESCRIPTION)
        advanceUntilIdle()
        assertEquals(false, process.sheet?.keptInFull)
        process.mine.cancelTyping(route, TaskField.TITLE)
        advanceUntilIdle()
        assertEquals(true, process.sheet?.keptInFull)
        assertEquals("x".repeat(9_000), process.sheet?.details)
    }

    @Test
    fun aParkedTextWithoutRoomIsNotTheOpenSheets() = runTest {
        val process = ready(TasksProcess(testScheduler))
        process.loadProjects("team", "WEB", "CORE")
        for (project in listOf("CORE", "WEB")) {
            process.viewModel.pickProject(project)
            advanceUntilIdle()
            process.viewModel.startNewTask()
            process.viewModel.updateNewTaskDetails(project.repeat(9_000 / project.length))
            advanceUntilIdle()
            if (project == "CORE") {
                process.currentWorkspace.set("other")
                advanceUntilIdle()
                process.currentWorkspace.set("team")
                advanceUntilIdle()
                process.viewModel.showCard(route)
                advanceUntilIdle()
            }
        }
        process.type("a".repeat(5_000))
        advanceUntilIdle()
        assertFalse("the older one lost its room", "CORE".repeat(2_250) in process.savedText())
        assertEquals(true, process.sheet?.keptInFull)
    }

    @Test
    fun aViewModelThatIsGoneGivesItsRoomBackAndSavesNoMore() = runTest {
        val process = ready(TasksProcess(testScheduler))
        process.type("x".repeat(9_000), TaskField.DESCRIPTION)
        advanceUntilIdle()
        var fits = true
        process.savedTexts.put("composer", "message", SavedTexts.MAX_LENGTH - 5_000) { fits = it }
        process.savedTexts.put("other", "message", 4_500) { fits = it }
        assertFalse("the beginnings are counted first", fits)
        val before = process.kept
        val clear = androidx.lifecycle.ViewModel::class.java.declaredMethods.first { it.name.startsWith("clear") && it.parameterCount == 0 }
        clear.isAccessible = true
        clear.invoke(process.viewModel)
        assertTrue(fits)
        process.mine.type(route, TaskField.DESCRIPTION, "later")
        advanceUntilIdle()
        assertEquals("what is saved stays for the next process", before, process.kept)
    }
}

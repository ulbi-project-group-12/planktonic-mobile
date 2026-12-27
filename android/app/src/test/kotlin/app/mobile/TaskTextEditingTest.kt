package app.mobile

import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.api.models.TaskUpdateRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.tasks.Place
import app.mobile.tasks.TaskBase
import app.mobile.tasks.TaskDraft
import app.mobile.tasks.TaskDraftProblem
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSaveFailure
import app.mobile.tasks.TaskTrouble
import app.mobile.tasks.UnsavedTasks
import app.mobile.tasks.UnsavedText
import app.mobile.tasks.WorkspaceTasks
import app.mobile.tasks.base
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The typed fields of a card (UL-1048): what a draft adds to the saves of [TaskEditingTest]. "A" is the base. */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskTextEditingTest {
    private val api = FakeTasksApi()
    private val tokens = signedInStore()
    private val signIn = tokens.current.signIn
    private val route = TaskRoute("WEB", "WEB-1")
    private var server = on(3)
    private var answers = ArrayDeque<suspend (TaskUpdateRequest) -> TaskList200ResponseInner>()

    private fun on(version: Int, title: String = "A", description: String = "words") = task(version = version, title = title, description = description)
    private fun answer(vararg next: suspend (TaskUpdateRequest) -> TaskList200ResponseInner) { answers = ArrayDeque(next.toList()) }
    private fun conflict(task: TaskList200ResponseInner): Nothing = throw httpError(409, conflictBody(task))
    private fun refuse(status: Int, code: String): Nothing = throw httpError(status, """{"code":"$code"}""")

    private val TaskRepository.state: WorkspaceTasks get() = current(signIn, "team")
    private val TaskRepository.mine: UnsavedTasks get() = unsaved(Place(signIn, "team"))!!
    private val TaskRepository.item: TaskItem? get() = state.item(route)
    private val TaskRepository.texts: List<UnsavedText> get() = unsavedTexts.value[Place(signIn, "team")].orEmpty()
    private fun TaskRepository.edit(field: TaskField = TaskField.TITLE) = state.edits["WEB-1"]?.get(field)
    private fun TaskRepository.draft(field: TaskField = TaskField.TITLE): TaskDraft? = state.drafts["WEB-1"]?.get(field)
    private fun TaskRepository.failure() = (edit()?.trouble as? TaskTrouble.Failed)?.failure
    private fun TaskRepository.open(field: TaskField = TaskField.TITLE) = mine.beginTyping(route, field, item!!.base(field))
    private fun TaskRepository.type(text: String, field: TaskField = TaskField.TITLE) = mine.type(route, field, text)
    private fun TaskRepository.save(field: TaskField = TaskField.TITLE) = mine.saveTyped(route, field)
    private fun TaskRepository.submit(text: String, field: TaskField = TaskField.TITLE) { open(field); type(text, field); save(field) }

    /** What runs in the process of the last [repository]. */
    private var running = CoroutineScope(SupervisorJob())

    private fun TestScope.repository(): TaskRepository {
        running = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        return TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, running)
    }

    private fun test(body: suspend TestScope.(TaskRepository) -> Unit) = runTest {
        server = on(3)
        readable()
        api.update = { _, _, request -> (if (answers.size > 1) answers.removeFirst() else answers.first())(request) }
        val tasks = repository()
        tasks.activate(signIn, "team")
        show(tasks)
        body(tasks)
        runCurrent()
        assertFalse(tasks.store(signIn, "team").isReading)
    }

    private fun TestScope.show(tasks: TaskRepository) {
        tasks.show("team", route)
        tasks.readList("team", "WEB")
        tasks.readCard("team", route)
        runCurrent()
    }

    private fun readable() {
        api.list = { _, _ -> listOf(server) }
        api.byKey = { _, _, _ -> server }
    }

    private fun refused() {
        api.list = { _, _ -> refuse(403, "task.read_forbidden") }
        api.byKey = { _, _, _ -> refuse(403, "task.read_forbidden") }
    }

    private fun hold(): CompletableDeferred<suspend () -> TaskList200ResponseInner> {
        val held = CompletableDeferred<suspend () -> TaskList200ResponseInner>()
        answer({ held.await()() })
        return held
    }

    // Typing and saving

    @Test
    fun aSavedTextIsTrimmedShownAtOnceAndLeavesTheEditor() = test { tasks ->
        val held = hold()
        tasks.open()
        assertEquals("A", tasks.draft()?.text)
        assertFalse("nothing is typed yet", tasks.state.hasUnsaved("WEB-1"))
        tasks.type("  mine ")
        assertTrue(tasks.state.hasUnsavedText("WEB-1"))
        assertEquals("typing shows nowhere else", "A", tasks.item?.title)
        tasks.save()
        runCurrent()
        assertNull(tasks.draft())
        assertEquals("mine" to "mine", tasks.item?.title to tasks.state.rows("WEB")!!.single().title)
        assertEquals("A", tasks.state.server(route)?.title)
        assertEquals(listOf(TaskUpdateRequest(3, title = "mine")), api.updates.toList())
        tasks.open()
        assertNull("one save at a time", tasks.draft())
        server = on(4, "mine")
        held.complete { server }
        runCurrent()
        assertTrue(tasks.state.edits.isEmpty())
        assertTrue(tasks.texts.isEmpty())
    }

    @Test
    fun aDescriptionIsClearedWithAnEmptyText() = test { tasks ->
        answer({ on(4, description = "").also { server = it } })
        tasks.submit(" \n ", TaskField.DESCRIPTION)
        runCurrent()
        assertEquals(listOf(TaskUpdateRequest(3, description = "")), api.updates.toList())
        assertEquals("", tasks.item?.description)
    }

    /** `TaskTitleSchema` and `TaskDescriptionSchema`: trimmed as JavaScript does, then counted in UTF-16 units. */
    @Test
    fun textsAreCheckedAsTheApiChecksThem() {
        val base = TaskBase(3, TaskFieldValue.Title("A"))
        fun title(text: String) = TaskDraft(TaskField.TITLE, text, base)
        fun description(text: String) = TaskDraft(TaskField.DESCRIPTION, text, TaskBase(3, TaskFieldValue.Description("A")))
        for (empty in listOf("", " \n\t", "\u00A0\u2003\uFEFF\u2028")) assertEquals(TaskDraftProblem.TITLE_REQUIRED, title(empty).check())
        assertNull("JavaScript does not trim it", title("\u001F").check())
        assertNull(title(" " + "x".repeat(80) + "\uFEFF").check())
        assertEquals(TaskDraftProblem.TITLE_TOO_LONG, title("x".repeat(81)).check())
        assertEquals("two units each", TaskDraftProblem.TITLE_TOO_LONG, title("😀".repeat(41)).check())
        assertNull(description("").check())
        assertNull(description("x".repeat(1000) + "\n").check())
        assertEquals(TaskDraftProblem.DESCRIPTION_TOO_LONG, description("x".repeat(1001)).check())
    }

    @Test
    fun aTextThatCannotBeSavedStaysInItsEditorWithTheReason() = test { tasks ->
        tasks.submit(" ")
        assertEquals(" " to TaskDraftProblem.TITLE_REQUIRED, tasks.draft()?.let { it.text to it.problem })
        tasks.type("x".repeat(81))
        assertNull("not while it is typed", tasks.draft()?.problem)
        tasks.save()
        assertEquals(TaskDraftProblem.TITLE_TOO_LONG, tasks.draft()?.problem)
        runCurrent()
        assertTrue(api.updates.isEmpty())
    }

    @Test
    fun anUnchangedTextSendsNothingAndSettlesAFailure() = test { tasks ->
        server = on(3, " A ")
        tasks.readCard("team", route)
        runCurrent()
        answer({ throw UnknownHostException() })
        tasks.submit("mine")
        runCurrent()
        assertEquals(TaskSaveFailure.OFFLINE, tasks.failure())
        tasks.submit("A")
        runCurrent()
        assertNull(tasks.edit())
        assertNull(tasks.draft())
        assertEquals(1, api.updates.size)
    }

    // A failure and a conflict

    @Test
    fun aConflictKeepsMyTextAndEditOpensOnIt() = test { tasks ->
        server = on(5, "theirs")
        answer({ conflict(on(5, "theirs")) }, { on(6, "mine too").also { server = it } })
        tasks.submit("mine")
        runCurrent()
        assertEquals(TaskTrouble.Conflict, tasks.edit()?.trouble)
        assertEquals("theirs", tasks.item?.title)
        tasks.open()
        assertEquals("mine", tasks.draft()?.text)
        tasks.type("mine, longer")
        tasks.mine.cancelTyping(route, TaskField.TITLE)
        assertEquals("Cancel brings the conflict back", TaskFieldValue.Title("mine"), tasks.edit()?.value)
        tasks.submit("mine too")
        runCurrent()
        assertEquals("over what was shown", listOf(3, 5), api.updates.map { it.version })
        assertNull(tasks.edit())
        assertEquals("mine too", tasks.item?.title)
    }

    @Test
    fun aChangeByOthersLeavesTheTypedTextAndShowsAsAConflictOnSave() = test { tasks ->
        tasks.open()
        tasks.type("mine")
        server = on(4, "theirs")
        tasks.taskUpdated("team", "WEB", "WEB-1")
        runCurrent()
        assertEquals("theirs", tasks.item?.title)
        assertEquals("mine", tasks.draft()?.text)
        answer({ conflict(server) })
        tasks.save()
        runCurrent()
        assertEquals(listOf(3), api.updates.map { it.version })
        assertEquals(TaskTrouble.Conflict, tasks.edit()?.trouble)
        assertEquals(TaskFieldValue.Title("mine"), tasks.edit()?.value)
    }

    @Test
    fun aChangeOfAnotherFieldIsNoConflict() = test { tasks ->
        tasks.open()
        tasks.type("mine")
        server = on(4, description = "theirs")
        answer({ conflict(server) }, { on(5, "mine", "theirs").also { server = it } })
        tasks.save()
        runCurrent()
        assertEquals(listOf(3, 4), api.updates.map { it.version })
        assertEquals("mine" to "theirs", tasks.item?.let { it.title to it.description })
        assertNull(tasks.edit())
    }

    /** A read that shows what is typed closes nothing under the reader's fingers. */
    @Test
    fun anEditorInUseStaysAlsoWhenTheServerHasItsText() = test { tasks ->
        tasks.open()
        tasks.type("same")
        server = on(4, "same")
        tasks.taskUpdated("team", "WEB", "WEB-1")
        runCurrent()
        assertEquals("same", tasks.draft()?.text)
    }

    @Test
    fun editPressedAgainKeepsWhatIsTyped() = test { tasks ->
        tasks.open()
        tasks.type("mine")
        tasks.open()
        assertEquals("mine", tasks.draft()?.text)
    }

    @Test
    fun anUntouchedEditorIsNoUnsavedText() = test { tasks ->
        tasks.open()
        assertTrue(tasks.texts.isEmpty())
        answer({ throw UnknownHostException() })
        tasks.type("mine")
        tasks.save()
        runCurrent()
        server = on(4, "theirs")
        tasks.readCard("team", route)
        runCurrent()
        // Edit opens on the kept text over what is shown now; with nothing typed the kept save counts, with its own base.
        tasks.open()
        tasks.type("theirs")
        assertEquals("mine" to 3, tasks.texts.single().let { it.text to it.base.version })
    }

    // Closing the card, another workspace

    @Test
    fun aClosedCardKeepsATypedTextAndClosesAnUntouchedEditor() = test { tasks ->
        tasks.open()
        tasks.open(TaskField.DESCRIPTION)
        tasks.type("mine")
        tasks.hide("team", route)
        assertEquals("mine", tasks.draft()?.text)
        assertNull(tasks.draft(TaskField.DESCRIPTION))
        assertTrue(tasks.state.hasUnsaved("WEB-1"))
    }

    @Test
    fun aTypedTextWaitsForItsWorkspace() = test { tasks ->
        tasks.open()
        tasks.type("mine")
        tasks.open(TaskField.DESCRIPTION)
        tasks.activate(signIn, "other")
        assertTrue(tasks.current(signIn, "other").drafts.isEmpty())
        val away = tasks.mine
        away.saveTyped(route, TaskField.TITLE)
        away.beginTyping(route, TaskField.DESCRIPTION, TaskItem(server).base(TaskField.DESCRIPTION))
        runCurrent()
        assertTrue("nothing is sent from another workspace", api.updates.isEmpty())
        tasks.activate(signIn, "team")
        assertNull(tasks.item)
        show(tasks)
        assertEquals("mine", tasks.draft()?.text)
        assertNull("untouched", tasks.draft(TaskField.DESCRIPTION))
    }

    // The task is taken away

    @Test
    fun aRefusedTaskHidesWhatWasTypedAndItIsBackWithTheTask() {
        for (kind in listOf("typed", "failed", "saving")) test { tasks ->
            val held = hold()
            if (kind == "failed") answer({ throw UnknownHostException() })
            tasks.open()
            tasks.type("mine")
            tasks.open(TaskField.DESCRIPTION)
            if (kind != "typed") tasks.save()
            runCurrent()
            refused()
            tasks.readCard("team", route)
            runCurrent()
            assertNull(kind, tasks.item)
            assertNull(kind, tasks.state.rows("WEB"))
            assertTrue("$kind: the screen can say that a text waits", tasks.state.hasUnsavedText("WEB-1"))
            assertNull("$kind: an untouched editor holds only the task's own text", tasks.draft(TaskField.DESCRIPTION))
            readable()
            show(tasks)
            assertEquals(kind, "A", tasks.item?.title)
            assertEquals(kind, "mine", tasks.draft()?.text)
            if (kind == "saving") {
                tasks.save()
                assertNotNull("the old save has not answered", tasks.draft())
                held.complete { throw UnknownHostException() }
                runCurrent()
            }
            assertNull(tasks.edit())
            answer({ on(4, "mine").also { server = it } })
            tasks.save()
            runCurrent()
            assertEquals(kind, "mine", tasks.item?.title)
            assertTrue(tasks.texts.isEmpty())
        }
    }

    /** Save pressed on the old card before the screen follows: nothing new goes out until a later read has the task. */
    @Test
    fun nothingIsSavedForATaskThatWasTakenAway() {
        for (isProject in listOf(false, true)) test { tasks ->
            tasks.open()
            tasks.type("mine")
            val seen = tasks.item!!
            api.updates.clear()
            answer({ on(4, "mine").also { server = it } })
            if (isProject) refused() else api.byKey = { _, _, _ -> refuse(404, "task.not_found") }
            tasks.readCard("team", route)
            runCurrent()
            tasks.save()
            assertFalse(tasks.mine.save(route, TaskFieldValue.Priority("HIGH"), seen.base(TaskField.PRIORITY)))
            runCurrent()
            assertTrue("project $isProject", api.updates.isEmpty())
            assertEquals("mine", tasks.draft()?.text)
            readable()
            show(tasks)
            tasks.save()
            runCurrent()
            assertEquals("mine", tasks.item?.title)
        }
    }

    @Test
    fun aTaskGoneByItsOwnSaveKeepsTheText() = test { tasks ->
        answer({ refuse(404, "task.not_found") })
        api.byKey = { _, _, _ -> refuse(404, "task.not_found") }
        api.list = { _, _ -> emptyList() }
        tasks.submit("mine")
        runCurrent()
        assertNull(tasks.item)
        assertNull(tasks.edit())
        assertEquals("mine", tasks.draft()?.text)
        assertEquals("mine", tasks.texts.single().text)
    }

    /** The save was stored, though its answer came after the refusal: a later read tells. */
    @Test
    fun aRefusedSaveThatWasStoredClosesItsEditor() = test { tasks ->
        val held = hold()
        tasks.submit("mine")
        runCurrent()
        tasks.projectRemoved("team", "WEB")
        runCurrent()
        assertEquals("mine", tasks.draft()?.text)
        server = on(4, "mine")
        held.complete { server }
        runCurrent()
        assertNull(tasks.draft())
        assertEquals("mine", tasks.item?.title)
    }

    @Test
    fun aRefusedSaveBringsADroppedTextBackNeitherByItsAnswerNorByAnotherRefusal() = test { tasks ->
        val held = hold()
        tasks.submit("mine")
        runCurrent()
        tasks.projectRemoved("team", "WEB")
        runCurrent()
        tasks.mine.cancelTyping(route, TaskField.TITLE)
        assertTrue("nor is it saved for a new process", tasks.texts.isEmpty())
        tasks.projectRemoved("team", "WEB")
        assertNull(tasks.draft())
        runCurrent()
        held.complete { conflict(on(4, "theirs")) }
        runCurrent()
        assertNull(tasks.draft())
        assertNull(tasks.edit())
    }

    /** The reader went on from the refused text: that is newer than the text that failed. */
    @Test
    fun aRefusalKeepsTheNewerOfTwoTexts() {
        for ((typed, expected) in mapOf("newer" to "newer", "A" to "mine")) test { tasks ->
            answer({ throw UnknownHostException() })
            tasks.submit("mine")
            runCurrent()
            tasks.open()
            tasks.type(typed)
            tasks.projectRemoved("team", "WEB")
            assertEquals(expected, tasks.draft()?.text)
            runCurrent()
        }
    }

    // Sign-out, another process

    @Test
    fun aSignOutDropsEveryText() = test { tasks ->
        val held = hold()
        tasks.submit("mine")
        tasks.open(TaskField.DESCRIPTION)
        tasks.type("more", TaskField.DESCRIPTION)
        runCurrent()
        assertEquals(setOf("mine", "more"), tasks.texts.map { it.text }.toSet())
        val former = tasks.mine
        val texts = tasks.texts
        tokens.signIns.change {
            tasks.onSignOut()
            tokens.save(Tokens("other", "other"))
        }
        assertTrue(tasks.unsavedTexts.value.isEmpty())
        held.complete { throw SocketTimeoutException() }
        runCurrent()
        former.type(route, TaskField.DESCRIPTION, "late")
        tasks.restoreTexts(signIn, texts)
        assertTrue(former.drafts.isEmpty())
        assertTrue(former.edits.isEmpty())
        assertTrue(tasks.unsavedTexts.value.isEmpty())
    }

    /** The process ends, with whatever it was doing, and the next one of the same sign-in starts. */
    private fun TestScope.next(former: TaskRepository): TaskRepository {
        running.cancel()
        runCurrent()
        return repository().also {
            it.restoreTexts(signIn, former.texts)
            it.activate(signIn, "team")
            api.updates.clear()
            show(it)
        }
    }

    @Test
    fun aTextOfTheFormerProcessIsADraftOverTheSameBase() = test { tasks ->
        tasks.open()
        tasks.type("mine")
        server = on(4, "theirs")
        val next = next(tasks)
        assertEquals("mine", next.draft()?.text)
        assertTrue("nothing is sent by itself", api.updates.isEmpty())
        answer({ conflict(server) })
        next.save()
        runCurrent()
        assertEquals(listOf(3), api.updates.map { it.version })
        assertEquals(TaskTrouble.Conflict, next.edit()?.trouble)
    }

    @Test
    fun aSaveThatWasOutWhenTheProcessEndedIsSettledByARead() {
        for (isStored in listOf(true, false)) test { tasks ->
            hold()
            tasks.submit("mine")
            runCurrent()
            if (isStored) server = on(4, "mine")
            val next = next(tasks)
            assertEquals(if (isStored) null else "mine", next.draft()?.text)
            assertEquals(if (isStored) 0 else 1, next.texts.size)
        }
    }

    // What a process does not know of the former one: any conflict asks

    /** Saves the restored text while the server has [there]: it asks, and nothing goes out by itself. */
    private fun TestScope.asks(tasks: TaskRepository, there: TaskList200ResponseInner) {
        api.updates.clear()
        server = there
        answer({ conflict(there) }, { on(9, "overwritten") })
        tasks.save()
        runCurrent()
        assertEquals("only the reader's own try", listOf(3), api.updates.map { it.version })
        assertEquals(TaskTrouble.Conflict, tasks.edit()?.trouble)
        assertEquals(there.title, tasks.item?.title)
    }

    /** XVMJ: what the former process sent was shown not to be stored, before this one ended too. */
    @Test
    fun aTryOfAnEarlierProcessIsNoEvidence() = test { tasks ->
        answer({ throw SocketTimeoutException() })
        tasks.submit("first")
        runCurrent()
        tasks.open()
        tasks.type("second")
        val next = next(tasks)
        server = on(5, "theirs")
        next.readCard("team", route)
        runCurrent()
        server = on(6, "first")
        asks(next(next), server)
    }

    @Test
    fun aSaveThatNeverLeftIsNoEvidence() = test { tasks ->
        tasks.submit("first")
        val next = next(tasks)
        next.type("second")
        asks(next, on(4, "first"))
    }

    @Test
    fun aBaseThatWentAndCameBackBeforeTheProcessEndedIsAConflict() = test { tasks ->
        tasks.open()
        tasks.type("mine")
        server = on(4, "theirs")
        tasks.readCard("team", route)
        runCurrent()
        server = on(5)
        asks(next(tasks), server)
    }

    /** The price: here only another field changed, or the text is the reader's own. It cannot be told from the above. */
    @Test
    fun aRestoredTextAsksOnceMoreThanNeeded() {
        for (there in listOf(on(4), on(4, "first"))) test { tasks ->
            hold()
            tasks.submit("first")
            runCurrent()
            val next = next(tasks)
            next.type("second")
            asks(next, there)
            // The answer begins a usual save: what happens from now on is known.
            api.updates.clear()
            answer({ conflict(on(5, there.title)) }, { on(6, "second").also { server = it } })
            next.mine.retry(route, TaskField.TITLE, next.item!!.base(TaskField.TITLE))
            runCurrent()
            assertEquals(listOf(4, 5), api.updates.map { it.version })
            assertNull(next.edit())
        }
    }

    @Test
    fun aRestoredTextThatTheServerHasIsSavedWithoutAQuestion() = test { tasks ->
        hold()
        tasks.submit("mine")
        runCurrent()
        val next = next(tasks)
        answer({ conflict(on(4, "mine").also { server = it }) })
        next.save()
        runCurrent()
        assertNull(next.edit())
        assertNull(next.draft())
        assertEquals("mine", next.item?.title)
    }

    @Test
    fun aRetryOfARestoredTextAsksToo() = test { tasks ->
        tasks.open()
        tasks.type("mine")
        val next = next(tasks)
        answer({ throw UnknownHostException() })
        next.save()
        runCurrent()
        assertEquals(TaskSaveFailure.OFFLINE, next.failure())
        api.updates.clear()
        server = on(4)
        answer({ conflict(server) }, { on(5, "overwritten") })
        next.mine.retry(route, TaskField.TITLE, next.item!!.base(TaskField.TITLE))
        runCurrent()
        assertEquals(listOf(3), api.updates.map { it.version })
        assertEquals(TaskTrouble.Conflict, next.edit()?.trouble)
    }

    /** A failure or a refusal in between does not make the old base a known one. */
    @Test
    fun aRestoredTextAsksAlsoAfterAFailureAndARefusal() = test { tasks ->
        tasks.open()
        tasks.type("mine")
        val next = next(tasks)
        answer({ throw UnknownHostException() })
        next.save()
        runCurrent()
        assertEquals(TaskSaveFailure.OFFLINE, next.failure())
        refused()
        next.readCard("team", route)
        runCurrent()
        readable()
        show(next)
        assertEquals("mine", next.draft()?.text)
        asks(next, on(4))
    }

    /** The list alone can tell; once the reader types in it again it is in use and stays. */
    @Test
    fun aListThatHasTheTextClosesOnlyAnEditorNotInUse() = test { tasks ->
        for (isInUse in listOf(false, true)) {
            val base = TaskItem(on(3)).base(TaskField.TITLE)
            val next = repository()
            next.restoreTexts(signIn, listOf(UnsavedText("team", "WEB-1", TaskField.TITLE, "mine", base)))
            next.activate(signIn, "team")
            if (isInUse) next.type("mine")
            server = on(4, "mine")
            next.readList("team", "WEB")
            runCurrent()
            assertEquals(if (isInUse) "mine" else null, next.draft()?.text)
        }
    }

    /** Its beginning can be what the server has: closing it would hide that the end was lost. */
    @Test
    fun aCutTextStaysUntilTheReaderDecides() = test { tasks ->
        val base = TaskItem(server).base(TaskField.DESCRIPTION)
        val next = repository()
        next.restoreTexts(signIn, listOf(UnsavedText("team", "WEB-1", TaskField.DESCRIPTION, "words", base, cut = true)))
        next.activate(signIn, "team")
        show(next)
        next.hide("team", route)
        assertTrue(next.draft(TaskField.DESCRIPTION)!!.cut)
        assertTrue(next.state.hasUnsaved("WEB-1"))
        next.type("words, again", TaskField.DESCRIPTION)
        assertFalse(next.draft(TaskField.DESCRIPTION)!!.cut)
        next.mine.cancelTyping(route, TaskField.DESCRIPTION)
        assertTrue(next.texts.isEmpty())
    }
}

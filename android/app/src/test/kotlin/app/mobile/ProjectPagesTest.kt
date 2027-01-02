package app.mobile

import app.mobile.ProjectWorld.Call
import app.mobile.projects.ProjectConflict
import app.mobile.projects.ProjectDraft
import app.mobile.projects.ProjectField
import app.mobile.projects.ProjectField.DESCRIPTION
import app.mobile.projects.ProjectField.NAME
import app.mobile.projects.ProjectPageFailure
import app.mobile.projects.ProjectSaveFailure
import app.mobile.projects.ProjectTextProblem
import app.mobile.projects.ProjectTexts
import app.mobile.tasks.TaskFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

/** The overview of a project and its edit (UL-631): the table of their states against what reaches them. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectPagesTest {
    private fun test(isShown: Boolean = true, block: suspend TestScope.(ProjectWorld) -> Unit) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val world = ProjectWorld(scope)
            if (isShown) world.pages.show(world.core)
            runCurrent()
            block(world)
        } finally {
            scope.cancel()
        }
    }

    private fun ProjectWorld.failing(name: String, error: () -> Exception) {
        around = { if (it == name) Call(it, before = { throw error() }) else Call(it) }
    }

    /** The next [name] waits until the result is completed: before the server has heard of it, or with [isDone] after. */
    private fun ProjectWorld.holding(name: String, isDone: Boolean = true): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        var isOver = false
        around = { if (it == name && !isOver) { isOver = true; if (isDone) Call(it, after = { gate.await() }) else Call(it, before = { gate.await() }) } else Call(it) }
        return gate
    }

    private val ProjectWorld.name get() = page.details?.texts?.name

    private fun TestScope.save(world: ProjectWorld) {
        world.pages.save(world.core)
        runCurrent()
    }

    // Reading

    @Test
    fun aScreenReadsTheProject() = test { world ->
        assertEquals(ProjectTexts("Core", "About core"), world.page.details?.texts)
        assertTrue(world.page.details!!.canEdit && world.page.details!!.canReadTasks)
        assertEquals(1, world.count("read"))
    }

    @Test
    fun nothingIsReadWithoutAScreen() = test(isShown = false) { world ->
        world.pages.connected()
        world.pages.changed("team")
        runCurrent()
        assertEquals(0, world.count("read"))
    }

    @Test
    fun aFailedReadIsToldAndTriedAgainByHand() = test(isShown = false) { world ->
        for (error in listOf(IOException(), httpError(500), refusal(404, null), refusal(403, null), refusal(403, "auth.account_blocked"))) {
            world.failing("read") { error }
            world.pages.show(world.core)
            runCurrent()
            assertEquals("$error", ProjectPageFailure.FAILED, world.page.failure)
            world.around = { Call(it) }
            world.pages.retry(world.core)
            runCurrent()
            assertNotNull("$error", world.name)
            world.pages.hide(world.core)
            world.pages.onSignOut()
        }
    }

    @Test
    fun aFailedReadInTheBackgroundKeepsThePage() = test { world ->
        for (error in listOf(IOException(), httpError(500), refusal(404, null), refusal(403, null))) {
            world.failing("read") { error }
            world.pages.changed("team", "CORE")
            runCurrent()
            assertEquals("Core", world.name)
            assertNull(world.page.failure)
        }
    }

    @Test
    fun aRefusedReadTakesThePageUntilALaterReadSucceeds() = test { world ->
        world.server[0].isReadable = false
        world.pages.changed("team", "CORE")
        runCurrent()
        assertNull(world.page.details)
        assertEquals(ProjectPageFailure.NOT_FOUND, world.page.failure)
        assertEquals("the tasks hear it", TaskFailure.PROJECT_GONE, world.tasks.current(world.team.signIn, "team").block("CORE"))
        world.server[0].isReadable = true
        world.pages.retry(world.core)
        runCurrent()
        assertEquals("Core", world.name)
    }

    @Test
    fun aRefusalIsNoLoopOfReads() = test { world ->
        world.server[0].isReadable = false
        repeat(5) { world.conversations.refresh("team"); runCurrent() }
        advanceTimeBy(600_000)
        assertTrue("${world.calls}", world.count("read") <= 3)
        assertEquals(ProjectPageFailure.NOT_FOUND, world.page.failure)
    }

    @Test
    fun aRefusalHeardElsewhereHidesThePageAtOnceAndItsOwnReadDecides() = test { world ->
        val gate = world.holding("read")
        world.tasks.projectRefused("team", "CORE", TaskFailure.PROJECT_GONE, world.tasks.asking())
        assertNull(world.page.details)
        runCurrent()
        assertNull("not before the answer", world.page.details)
        gate.complete(Unit)
        runCurrent()
        assertEquals("a workspace admin still sees it", "Core", world.name)
    }

    @Test
    fun aListThatLacksTheProjectHidesIt() = test { world ->
        world.server[0].isReadable = false
        world.conversations.refresh("team")
        assertNull(world.page.details)
        runCurrent()
        assertEquals(ProjectPageFailure.NOT_FOUND, world.page.failure)
        world.server[0].isReadable = true
        world.conversations.refresh("team")
        runCurrent()
        assertEquals("the list has it again", "Core", world.name)
    }

    @Test
    fun aListOfAnAdminWhoIsNotInTheProjectHidesNothing() = test { world ->
        world.conversations.refresh("team")
        world.server[0].canReadTasks = false
        world.conversations.refresh("team")
        runCurrent()
        assertEquals("the tasks are closed", TaskFailure.FORBIDDEN, world.tasks.current(world.team.signIn, "team").block("CORE"))
        assertEquals("Core", world.name)
    }

    @Test
    fun aReadFromBeforeTheRefusalBringsNothingBack() = test { world ->
        val gate = world.holding("read")
        world.pages.changed("team", "CORE")
        runCurrent()
        world.server[0].isReadable = false
        // Refused to a question asked before the page's own: the older word, but heard later.
        world.tasks.projectRemoved("team", "CORE")
        gate.complete(Unit)
        runCurrent()
        assertNull(world.page.details)
        assertEquals(ProjectPageFailure.NOT_FOUND, world.page.failure)
    }

    @Test
    fun aLateRefusalOfAnOldQuestionClosesNothingAndIsChecked() = test { world ->
        val old = world.tasks.asking()
        world.pages.changed("team", "CORE")
        runCurrent()
        val reads = world.count("read")
        world.tasks.projectRefused("team", "CORE", TaskFailure.PROJECT_GONE, old)
        assertEquals("Core", world.name)
        runCurrent()
        assertEquals(reads + 1, world.count("read"))
    }

    @Test
    fun aRefusedWorkspaceTakesThePageUntilItsListIsRead() = test { world ->
        world.isMember = false
        world.conversations.runCatching { refresh("team") }
        runCurrent()
        assertNull(world.page.details)
        assertEquals(ProjectPageFailure.WORKSPACE_GONE, world.page.failure)
        val reads = world.count("read")
        world.pages.changed("team")
        world.pages.connected()
        runCurrent()
        assertEquals("nothing is asked in it", reads, world.count("read"))
        world.isMember = true
        world.pages.retry(world.core)
        runCurrent()
        assertEquals("Core", world.name)
    }

    @Test
    fun aReadFromBeforeTheWorkspaceWasRefusedBringsNothingBack() = test { world ->
        val gate = world.holding("read")
        world.pages.changed("team", "CORE")
        runCurrent()
        world.refuseWorkspace()
        world.server[0].name = "New"
        world.admitWorkspace()
        world.around = { if (it == "read") Call(it, before = { throw httpError(500) }) else Call(it) }
        gate.complete(Unit)
        runCurrent()
        assertNull("neither the old text", world.page.details)
        world.around = { Call(it) }
        world.pages.retry(world.core)
        runCurrent()
        assertEquals("New", world.name)
    }

    @Test
    fun aProjectRefusalFromBeforeTheWorkspaceWasRefusedIsAskedAgain() = test { world ->
        val gate = CompletableDeferred<Unit>()
        world.server[0].isReadable = false
        world.around = { if (it == "read") Call(it, after = { gate.await() }) else Call(it) }
        world.pages.changed("team", "CORE")
        runCurrent()
        world.refuseWorkspace()
        world.server[0].isReadable = true
        world.admitWorkspace()
        world.around = { Call(it) }
        gate.complete(Unit)
        runCurrent()
        assertEquals("Core", world.name)
    }

    @Test
    fun aSavedAnswerFromBeforeTheWorkspaceWasRefusedBringsNoOldText() = test { world ->
        val gate = world.holding("save")
        world.type(NAME, "Mine")
        save(world)
        world.refuseWorkspace()
        world.server[0].name = "Theirs"
        world.around = { Call(it) }
        world.admitWorkspace()
        runCurrent()
        assertEquals("Theirs", world.name)
        world.failing("read") { httpError(500) }
        gate.complete(Unit)
        runCurrent()
        assertTrue("it was saved", world.page.edit.isDone)
        assertEquals("Theirs", world.name)
    }

    @Test
    fun aRateLimitIsWaitedOutButNotByThePerson() = test { world ->
        world.failing("read") { httpError(429, """{"retryAfterSeconds":20}""") }
        world.pages.changed("team")
        runCurrent()
        world.around = { Call(it) }
        val reads = world.count("read")
        repeat(4) { world.pages.changed("team") }
        runCurrent()
        assertEquals(reads, world.count("read"))
        advanceTimeBy(20_001)
        assertEquals("one for all", reads + 1, world.count("read"))
        world.failing("read") { httpError(429) }
        world.pages.changed("team")
        runCurrent()
        world.around = { Call(it) }
        world.pages.retry(world.core)
        runCurrent()
        assertEquals(reads + 3, world.count("read"))
    }

    @Test
    fun aReadFromBeforeALaterRefusalOfAClosedProjectIsAskedAgain() = test { world ->
        world.server[0].isReadable = false
        world.tasks.projectRemoved("team", "CORE")
        runCurrent()
        world.server[0].isReadable = true
        val gate = world.holding("read")
        world.pages.retry(world.core)
        runCurrent()
        val reads = world.count("read")
        world.tasks.projectRemoved("team", "CORE")
        runCurrent()
        assertEquals("one is out already", reads, world.count("read"))
        gate.complete(Unit)
        runCurrent()
        assertEquals(reads + 1, world.count("read"))
        assertEquals("Core", world.name)
    }

    @Test
    fun anAnswerThatOutrunsItsCancellationSaysNothing() = test { world ->
        val gate = CompletableDeferred<Unit>()
        world.around = { if (it == "read") Call(it, after = { withContext(NonCancellable) { gate.await() } }) else Call(it) }
        world.pages.changed("team")
        runCurrent()
        world.server[0].name = "New"
        world.around = { Call(it) }
        world.pages.changed("team")
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals("New", world.name)
    }

    @Test
    fun theOwnRefusalOfASaveCostsOneRead() = test { world ->
        world.type(NAME, "Mine")
        world.failing("save") { refusal(404, "project.not_found") }
        val reads = world.count("read")
        save(world)
        assertEquals("Core", world.name)
        assertEquals(reads + 1, world.count("read"))
    }

    // After a connect

    @Test
    fun aHealthyConnectSwapsThePageUnseen() = test { world ->
        val gate = world.holding("read")
        world.server[0].name = "New"
        world.pages.connected()
        runCurrent()
        assertEquals("Core", world.name)
        gate.complete(Unit)
        runCurrent()
        assertEquals("New", world.name)
        advanceTimeBy(20_000)
        assertEquals("New", world.name)
    }

    @Test
    fun aFailedReadAfterAConnectHidesThePageAtOnce() = test { world ->
        world.failing("read") { IOException() }
        world.pages.connected()
        runCurrent()
        assertNull(world.page.details)
        assertEquals(ProjectPageFailure.FAILED, world.page.failure)
    }

    @Test
    fun tenSecondsWithoutAnAnswerHideThePage() = test { world ->
        val gate = world.holding("read")
        world.pages.connected()
        advanceTimeBy(9_999)
        assertEquals("Core", world.name)
        advanceTimeBy(2)
        assertNull(world.page.details)
        assertNull("it is still waited for", world.page.failure)
        gate.complete(Unit)
        runCurrent()
        assertEquals("Core", world.name)
    }

    @Test
    fun oneConnectAfterAnotherShareTheTime() = test { world ->
        world.around = { Call(it, before = { awaitCancellation() }) }
        world.pages.connected()
        advanceTimeBy(6_000)
        world.pages.connected()
        advanceTimeBy(4_001)
        assertNull(world.page.details)
    }

    @Test
    fun anAnswerFromBeforeTheConnectSaysNothing() = test { world ->
        val gate = world.holding("read")
        world.pages.changed("team")
        runCurrent()
        world.server[0].name = "New"
        world.around = { Call(it, before = { awaitCancellation() }) }
        world.pages.connected()
        gate.complete(Unit)
        advanceTimeBy(10_001)
        assertNull(world.page.details)
    }

    @Test
    fun aPageThatNobodyLooksAtGoesAtTheConnect() = test { world ->
        world.pages.hide(world.core)
        world.pages.connected()
        assertNull(world.page.details)
        assertEquals(1, world.count("read"))
    }

    // Saving

    @Test
    fun onlyTheChangedTextGoesWithWhatWasSeen() = test { world ->
        world.type(NAME, " Core 2 ")
        world.type(DESCRIPTION, "About core")
        save(world)
        val request = world.updates.single()
        assertEquals("Core 2", request.name)
        assertNull(request.description)
        assertEquals(listOf("Core"), request.expected?.name)
        assertNull(request.expected?.description)
        assertTrue(world.page.edit.isDone)
        assertEquals("Core 2", world.name)
        assertTrue("the lists name the project", world.count("list") == 1)
        assertTrue("nothing is kept", world.pages.edits.value.isEmpty())
    }

    @Test
    fun nothingChangedClosesWithoutARequest() = test { world ->
        world.type(NAME, "Core ")
        save(world)
        assertTrue(world.page.edit.isDone)
        assertEquals(0, world.updates.size)
        world.pages.startEdit(world.core)
        assertFalse("the next edit is a new one", world.page.edit.isDone)
    }

    @Test
    fun aWrongTextIsNotSent() = test { world ->
        world.type(NAME, " ")
        world.type(DESCRIPTION, "a".repeat(1001))
        save(world)
        assertEquals(mapOf(NAME to ProjectTextProblem.REQUIRED, DESCRIPTION to ProjectTextProblem.TOO_LONG), world.page.edit.problems)
        assertEquals(0, world.updates.size)
        world.type(NAME, "a")
        assertEquals("the other one is still wrong", setOf(DESCRIPTION), world.page.edit.problems.keys)
    }

    @Test
    fun aSecondPressSendsNothingAndTypedTextIsLocked() = test { world ->
        world.type(NAME, "Mine")
        val gate = world.holding("save")
        save(world)
        save(world)
        world.type(NAME, "Later")
        world.pages.drop(world.core)
        assertEquals("Mine", world.page.textOf(NAME))
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, world.updates.size)
        assertEquals("Mine", world.server[0].name)
    }

    @Test
    fun aReadFromBeforeTheSaveBringsNoOldText() = test { world ->
        world.type(NAME, "Mine")
        val gate = CompletableDeferred<Unit>()
        world.around = { if (it == "read") Call(it, after = { gate.await() }) else Call(it) }
        world.pages.changed("team")
        runCurrent()
        world.around = { Call(it) }
        save(world)
        gate.complete(Unit)
        runCurrent()
        assertEquals("Mine", world.name)
    }

    @Test
    fun aColleaguesTextDoesNotTouchWhatIsTyped() = test { world ->
        world.type(NAME, "Mine")
        world.server[0].name = "Theirs"
        world.server[0].description = "New"
        world.pages.changed("team")
        runCurrent()
        assertEquals("Mine", world.page.textOf(NAME))
        assertEquals("one that nobody typed in follows", "New", world.page.textOf(DESCRIPTION))
    }

    private fun TestScope.inConflict(world: ProjectWorld) {
        world.type(NAME, "Mine")
        world.type(DESCRIPTION, "My words")
        world.server[0].name = "Theirs"
        save(world)
    }

    @Test
    fun aTextThatBothChangedIsAskedAbout() = test { world ->
        inConflict(world)
        assertEquals(listOf(ProjectConflict(NAME, "Mine", "Theirs")), world.page.edit.conflicts)
        assertEquals("nothing was saved", "About core", world.server[0].description)
        assertTrue("the rights are not in that answer, and stay", world.page.details!!.canEdit)
        save(world)
        world.type(NAME, "x")
        assertEquals("the question waits for its answer", 1, world.updates.size)
        assertEquals("Mine", world.page.textOf(NAME))
    }

    @Test
    fun saveMineReplacesWhatWasShown() = test { world ->
        inConflict(world)
        world.pages.keepMine(world.core)
        runCurrent()
        assertEquals(listOf("Core", "Theirs"), world.updates.last().expected?.name)
        assertEquals("Mine" to "My words", world.server[0].name to world.server[0].description)
        assertTrue(world.page.edit.isDone)
    }

    @Test
    fun saveMineAsksAgainAboutANewerText() = test { world ->
        inConflict(world)
        world.server[0].name = "Newer"
        world.pages.changed("team")
        runCurrent()
        assertEquals("as it was asked", "Theirs", world.page.edit.conflicts.single().theirs)
        world.pages.keepMine(world.core)
        runCurrent()
        assertEquals("Newer", world.server[0].name)
        assertEquals("Newer", world.page.edit.conflicts.single().theirs)
    }

    @Test
    fun keepTheirsDropsOnlyThatFieldAndSavesNothing() = test { world ->
        inConflict(world)
        world.pages.keepTheirs(world.core)
        runCurrent()
        assertEquals(1, world.updates.size)
        assertEquals("Theirs", world.page.textOf(NAME))
        assertEquals("My words", world.page.textOf(DESCRIPTION))
        assertFalse(world.page.edit.isDone)
    }

    @Test
    fun aClosedQuestionDecidesNothing() = test { world ->
        inConflict(world)
        world.pages.closeQuestion(world.core)
        assertEquals("Mine", world.page.textOf(NAME))
        save(world)
        assertEquals("the same is asked again", "Theirs", world.page.edit.conflicts.single().theirs)
    }

    @Test
    fun whileThePageIsHiddenTheAnswersWait() = test { world ->
        inConflict(world)
        world.failing("read") { IOException() }
        world.pages.connected()
        runCurrent()
        world.pages.keepMine(world.core)
        world.pages.keepTheirs(world.core)
        runCurrent()
        assertEquals(1, world.updates.size)
        assertEquals(1, world.page.edit.conflicts.size)
        assertEquals("Mine", world.page.textOf(NAME))
        world.around = { Call(it) }
        world.pages.retry(world.core)
        runCurrent()
        world.pages.keepMine(world.core)
        runCurrent()
        assertEquals("Mine", world.server[0].name)
    }

    @Test
    fun aLostAnswerIsNoColleague() = test { world ->
        for (error in listOf(IOException(), httpError(502), httpError(408), refusal(404, null))) {
            world.server[0].name = "Core"
            world.pages.drop(world.core)
            world.pages.changed("team")
            runCurrent()
            world.type(NAME, "Mine")
            world.around = { if (it == "save") Call(it, after = { throw error }) else Call(it) }
            save(world)
            assertEquals("$error", ProjectSaveFailure.UNKNOWN, world.page.edit.failure)
            assertEquals("Mine", world.page.textOf(NAME))
            world.around = { Call(it) }
            world.type(NAME, "Mine 2")
            assertNull("the failure was about what was sent", world.page.edit.failure)
            save(world)
            assertEquals("$error", "Mine 2", world.server[0].name)
            assertEquals(listOf("Core", "Mine"), world.updates.last().expected?.name)
        }
    }

    @Test
    fun aTextPutBackAfterALostAnswerIsSentAllTheSame() = test { world ->
        world.type(NAME, "Mine")
        world.around = { if (it == "save") Call(it, after = { throw IOException() }) else Call(it) }
        save(world)
        world.around = { Call(it) }
        world.type(NAME, "Core")
        save(world)
        assertEquals("Core", world.server[0].name)
    }

    @Test
    fun withoutAnAnswerTheSaveEndsAfterHalfAMinute() = test { world ->
        world.type(NAME, "Mine")
        world.around = { if (it == "save") Call(it, after = { awaitCancellation() }) else Call(it) }
        save(world)
        advanceTimeBy(30_001)
        assertEquals(ProjectSaveFailure.UNKNOWN, world.page.edit.failure)
        assertTrue(world.page.canSave)
    }

    @Test
    fun whatNeverLeftIsNotKnownToTheServer() = test { world ->
        world.type(NAME, "Mine")
        world.failing("save") { UnknownHostException() }
        save(world)
        assertEquals(ProjectSaveFailure.OFFLINE, world.page.edit.failure)
        assertEquals(listOf("Core"), world.page.edit.drafts.getValue(NAME).known)
    }

    @Test
    fun aRefusedFieldAndAnyOtherRefusalAreTold() = test { world ->
        world.type(NAME, "Mine")
        world.failing("save") { httpError(400, """{"code":"validation.failed","issues":[{"path":"name"}]}""") }
        save(world)
        assertEquals(mapOf(NAME to ProjectTextProblem.REFUSED), world.page.edit.problems)
        assertNull(world.page.edit.failure)
        for (error in listOf(httpError(400), httpError(409), refusal(403, "platform.maintenance"))) {
            world.type(NAME, "Mine")
            world.failing("save") { error }
            save(world)
            assertEquals("$error", ProjectSaveFailure.REFUSED, world.page.edit.failure)
            assertTrue(world.page.details!!.canEdit)
        }
    }

    @Test
    fun aRateLimitedSaveWaits() = test { world ->
        world.type(NAME, "Mine")
        world.failing("save") { httpError(429, """{"retryAfterSeconds":5}""") }
        save(world)
        world.around = { Call(it) }
        assertEquals(ProjectSaveFailure.RATE_LIMITED, world.page.edit.failure)
        save(world)
        assertEquals(1, world.updates.size)
        advanceTimeBy(5_001)
        save(world)
        assertEquals("Mine", world.server[0].name)
    }

    @Test
    fun aRefusedRightClosesTheFormAndNotTheProject() = test { world ->
        world.type(NAME, "Mine")
        world.server[0].canEdit = false
        world.around = { if (it == "read") Call(it, before = { awaitCancellation() }) else Call(it) }
        save(world)
        assertFalse("before any read says so", world.page.details!!.canEdit)
        world.around = { Call(it) }
        assertEquals("Core", world.name)
        assertNull("its tasks stay open", world.tasks.current(world.team.signIn, "team").block("CORE"))
        world.server[0].canEdit = true
        world.pages.changed("team", "CORE")
        runCurrent()
        assertTrue("the right is back, and so is the text", world.page.canSave)
        assertEquals("Mine", world.page.textOf(NAME))
    }

    @Test
    fun aSaveOfALostProjectHidesItAndKeepsTheText() = test { world ->
        world.type(NAME, "Mine")
        world.server[0].isReadable = false
        save(world)
        assertNull(world.page.details)
        assertEquals(ProjectPageFailure.NOT_FOUND, world.page.failure)
        world.server[0].isReadable = true
        world.pages.retry(world.core)
        runCurrent()
        assertEquals("Mine", world.page.textOf(NAME))
    }

    @Test
    fun aSavedAnswerDoesNotBringBackARefusedProject() = test { world ->
        world.type(NAME, "Mine")
        val gate = world.holding("save")
        save(world)
        world.server[0].isReadable = false
        world.tasks.projectRemoved("team", "CORE")
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertNull(world.page.details)
        assertEquals(ProjectPageFailure.NOT_FOUND, world.page.failure)
    }

    @Test
    fun aConflictOfARefusedProjectNamesNobodysText() = test { world ->
        world.type(NAME, "Mine")
        world.server[0].name = "Theirs"
        val gate = world.holding("save")
        save(world)
        world.server[0].isReadable = false
        world.around = { if (it == "read") Call(it, before = { awaitCancellation() }) else Call(it) }
        world.tasks.projectRemoved("team", "CORE")
        gate.complete(Unit)
        runCurrent()
        assertEquals(emptyList<ProjectConflict>(), world.page.edit.conflicts)
        assertEquals("Mine", world.page.edit.drafts.getValue(NAME).text)
    }

    @Test
    fun aRefusalClosesTheQuestion() = test { world ->
        inConflict(world)
        world.tasks.projectRemoved("team", "CORE")
        assertEquals(emptyList<ProjectConflict>(), world.page.edit.conflicts)
    }

    @Test
    fun aSaveIsNotSentOnceTheProjectIsRefused() = test { world ->
        world.type(NAME, "Mine")
        world.server[0].isReadable = false
        world.pages.save(world.core)
        world.tasks.projectRemoved("team", "CORE")
        runCurrent()
        assertEquals(0, world.updates.size)
        assertFalse(world.page.edit.isSaving)
    }

    @Test
    fun aSaveHeldBackByARefusalIsNotToldAsOffline() = test { world ->
        world.type(NAME, "Mine")
        world.pages.save(world.core)
        // Removed from the project, as a workspace admin: its own read brings it back.
        world.tasks.projectRemoved("team", "CORE")
        runCurrent()
        assertEquals("nothing went out", 0, world.updates.size)
        assertEquals("Core", world.page.details?.texts?.name)
        assertEquals(ProjectSaveFailure.REFUSED, world.page.edit.failure)
        save(world)
        assertEquals("the next press saves", "Mine", world.server[0].name)
    }

    @Test
    fun nothingIsSavedWhileThePageIsHidden() = test { world ->
        world.type(NAME, "Mine")
        world.failing("read") { IOException() }
        world.pages.connected()
        runCurrent()
        assertFalse(world.page.canSave)
        save(world)
        assertEquals(0, world.updates.size)
        world.type(NAME, "Mine too")
        world.type(DESCRIPTION, "unseen base")
        assertEquals("typing goes on", "Mine too", world.page.textOf(NAME))
        assertNull("not in a field whose text nobody sees", world.page.textOf(DESCRIPTION))
    }

    @Test
    fun aSaveGoesOnWithoutItsScreen() = test { world ->
        world.type(NAME, "Mine")
        val gate = world.holding("save", isDone = false)
        save(world)
        world.pages.hide(world.core)
        gate.complete(Unit)
        runCurrent()
        assertEquals("Mine", world.server[0].name)
        assertTrue(world.pages.edits.value.isEmpty())
    }

    @Test
    fun aSignOutEndsEverything() = test { world ->
        world.type(NAME, "Mine")
        val gate = world.holding("save")
        save(world)
        world.tokens.save(app.mobile.auth.Tokens("b", "b"))
        world.pages.onSignOut()
        gate.complete(Unit)
        runCurrent()
        assertTrue(world.pages.edits.value.isEmpty())
        assertNull(world.page.details)
        val reads = world.count("read")
        world.pages.show(world.core)
        world.pages.retry(world.core)
        world.pages.connected()
        runCurrent()
        assertEquals(reads, world.count("read"))
    }

    @Test
    fun whatAFormerProcessTypedComesBackOnce() = test { world ->
        val drafts = mapOf<ProjectField, ProjectDraft>(NAME to ProjectDraft("Mine", listOf("Older")))
        world.pages.restore(world.core, drafts)
        assertEquals("Mine", world.page.textOf(NAME))
        assertEquals("nothing is sent by itself", 0, world.updates.size)
        save(world)
        assertEquals("what changed meanwhile is asked about", "Core", world.page.edit.conflicts.single().theirs)
        world.pages.restore(world.core, mapOf(NAME to ProjectDraft("Old", listOf("Older"))))
        assertEquals("Mine", world.page.textOf(NAME))
    }
}

package app.mobile

import app.mobile.ProjectWorld.Call
import app.mobile.projects.FoundProject
import app.mobile.projects.NewProjectFailure
import app.mobile.projects.NewProjectField
import app.mobile.projects.NewProjectForm
import app.mobile.projects.ProjectTextProblem
import app.mobile.tasks.TaskFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

/** "New project" (UL-631): rights, the form, and what a lost answer leaves behind. */
@OptIn(ExperimentalCoroutinesApi::class)
class NewProjectsTest {
    private fun test(block: suspend TestScope.(ProjectWorld) -> Unit) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val world = ProjectWorld(scope)
            world.conversations.refresh("team")
            world.new.readRight(world.team)
            runCurrent()
            world.new.start(world.team)
            block(world)
        } finally {
            scope.cancel()
        }
    }

    private fun ProjectWorld.fill(name: String = "Web App", key: String? = null, description: String = "") {
        new.typeName(team, name)
        key?.let { new.typeKey(team, it) }
        new.typeDescription(team, description)
    }

    private fun TestScope.submit(world: ProjectWorld) {
        world.new.submit(world.team)
        runCurrent()
    }

    private fun ProjectWorld.losing(error: Exception = IOException(), isDone: Boolean = true) {
        around = { if (it == "create") (if (isDone) Call(it, after = { throw error }) else Call(it, before = { throw error })) else Call(it) }
    }

    @Test
    fun aProjectIsCreatedWithTrimmedTextsAndToldToTheLists() = test { world ->
        val lists = world.count("list")
        world.fill(" Web App ", description = " words ")
        submit(world)
        val request = world.creates.single()
        assertEquals(Triple("WA", "Web App", "words"), Triple(request.key, request.name, request.description))
        assertEquals("WA", world.form.created)
        assertEquals(lists + 1, world.count("list"))
        world.new.opened(world.team)
        assertEquals(NewProjectForm(), world.form.form)
        assertNull(world.form.created)
    }

    @Test
    fun theKeyFollowsTheNameUntilItIsTouched() = test { world ->
        world.fill("Web App")
        assertEquals("WA", world.form.form.key)
        world.new.typeKey(world.team, "web")
        assertEquals("WEB", world.form.form.key)
        world.new.typeKey(world.team, "")
        world.new.typeName(world.team, "Other Name")
        assertEquals("a cleared key stays so", "", world.form.form.key)
    }

    @Test
    fun wrongTextsAreNotSent() = test { world ->
        world.fill("", "1", "a".repeat(1001))
        submit(world)
        assertEquals(
            mapOf(NewProjectField.NAME to ProjectTextProblem.REQUIRED, NewProjectField.KEY to ProjectTextProblem.KEY_PATTERN, NewProjectField.DESCRIPTION to ProjectTextProblem.TOO_LONG),
            world.form.problems,
        )
        assertEquals(0, world.creates.size)
        assertFalse(world.form.isSending)
    }

    @Test
    fun aTakenKeyIsToldAtItsFieldUntilTheKeyChanges() = test { world ->
        world.fill("Core")
        submit(world)
        assertEquals(mapOf(NewProjectField.KEY to ProjectTextProblem.KEY_TAKEN), world.form.problems)
        assertNull("nothing was lost", world.form.form.doubt)
        world.new.typeDescription(world.team, "x")
        assertEquals(1, world.form.problems.size)
        world.new.typeName(world.team, "Core Two")
        assertTrue("the key followed the name", world.form.problems.isEmpty())
    }

    @Test
    fun whoMayNotCreateIsNotOfferedIt() = test { world ->
        assertEquals(true, world.form.canCreate)
        world.canCreate = false
        world.fill()
        submit(world)
        assertEquals(false, world.form.canCreate)
        assertFalse(world.form.canSubmit)
        assertEquals("the text stays", "Web App", world.form.form.name)
        submit(world)
        assertEquals(1, world.creates.size)
        world.canCreate = true
        world.new.readRight(world.team)
        runCurrent()
        assertTrue(world.form.canSubmit)
    }

    @Test
    fun anOlderRightDoesNotUndoARefusal() = test { world ->
        val gate = CompletableDeferred<Unit>()
        world.around = { if (it == "right") Call(it, after = { gate.await() }) else Call(it) }
        world.new.readRight(world.team)
        runCurrent()
        world.canCreate = false
        world.fill()
        submit(world)
        world.around = { if (it == "right") Call(it, after = { awaitCancellation() }) else Call(it) }
        gate.complete(Unit)
        runCurrent()
        assertEquals(false, world.form.canCreate)
    }

    @Test
    fun aFailedReadOfTheRightChangesNothing() = test { world ->
        for (error in listOf(IOException(), httpError(500), refusal(404, null), refusal(403, null))) {
            world.around = { if (it == "right") Call(it, before = { throw error }) else Call(it) }
            world.new.readRight(world.team)
            runCurrent()
            assertEquals("$error", true, world.form.canCreate)
        }
    }

    /** The first read of the right in "team" fails with [error]; [isShown]: a screen looks at the workspace. */
    private fun failingRight(error: () -> Exception, isShown: Boolean = true, block: suspend TestScope.(ProjectWorld) -> Unit) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val world = ProjectWorld(scope)
            world.around = { if (it == "right") Call(it, before = { throw error() }) else Call(it) }
            if (isShown) scope.launch { world.new.state(world.team).collect {} }
            world.new.readRight(world.team)
            runCurrent()
            assertNull(world.form.canCreate)
            assertEquals(1, world.count("right"))
            block(world)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aFailedReadOfTheRightIsRepeatedWithGrowingPauses() {
        // Each anew: the body of an answer is read once.
        for ((error, make) in listOf("500" to { httpError(500) }, "no answer" to { IOException() }, "a proxy" to { refusal(404, null) })) failingRight(make) { world ->
            advanceTimeBy(1_999)
            assertEquals("$error", 1, world.count("right"))
            advanceTimeBy(2)
            assertEquals("$error", 2, world.count("right"))
            advanceTimeBy(3_990)
            assertEquals(2, world.count("right"))
            advanceTimeBy(20)
            assertEquals(3, world.count("right"))
            // 8, 16, 32 and 60 seconds, and then each minute.
            advanceTimeBy(56_100)
            assertEquals(6, world.count("right"))
            advanceTimeBy(120_000)
            assertEquals(8, world.count("right"))
            world.around = { Call(it) }
            advanceTimeBy(60_000)
            assertEquals(true, world.form.canCreate)
            val reads = world.count("right")
            advanceTimeBy(600_000)
            assertEquals("it was read", reads, world.count("right"))
            world.around = { if (it == "right") Call(it, before = { throw httpError(500) }) else Call(it) }
            world.new.readRight(world.team)
            advanceTimeBy(2_001)
            assertEquals("the pause is short again", reads + 2, world.count("right"))
        }
    }

    @Test
    fun aRateLimitOfTheRightIsWaitedOut() = failingRight({ httpError(429, """{"retryAfterSeconds":30}""") }) { world ->
        advanceTimeBy(29_990)
        assertEquals(1, world.count("right"))
        advanceTimeBy(20)
        assertEquals(2, world.count("right"))
    }

    @Test
    fun theRightIsNotRepeatedWithoutAConnectionARightOrAScreen() {
        failingRight({ java.net.ConnectException() }) { world ->
            advanceTimeBy(600_000)
            assertEquals("the connect reads it", 1, world.count("right"))
        }
        failingRight({ refusal(404, "workspace.not_found") }) { world ->
            advanceTimeBy(600_000)
            assertEquals("the list brings it back", 1, world.count("right"))
        }
        failingRight({ httpError(500) }, isShown = false) { world ->
            advanceTimeBy(600_000)
            assertEquals("another workspace is open", 1, world.count("right"))
        }
        failingRight({ httpError(500) }) { world ->
            world.new.onSignOut()
            advanceTimeBy(600_000)
            assertEquals("signed out", 1, world.count("right"))
        }
    }

    @Test
    fun aReadOfTheRightThatFailsAfterTheSignOutIsNotRepeated() = failingRight({ httpError(500) }) { world ->
        val gate = CompletableDeferred<Unit>()
        world.around = { if (it == "right") Call(it, before = { gate.await(); throw httpError(500) }) else Call(it) }
        world.new.readRight(world.team)
        runCurrent()
        world.new.onSignOut()
        gate.complete(Unit)
        advanceTimeBy(600_000)
        assertEquals(2, world.count("right"))
    }

    @Test
    fun aConnectTakesThePlaceOfTheWaitingRead() = failingRight({ httpError(500) }) { world ->
        advanceTimeBy(1_000)
        world.around = { Call(it) }
        world.new.readRight(world.team)
        advanceTimeBy(600_000)
        assertEquals(true, world.form.canCreate)
        assertEquals(2, world.count("right"))
    }

    @Test
    fun aRefusedWorkspaceOffersNothingUntilItsListIsRead() = test { world ->
        world.fill()
        world.isMember = false
        submit(world)
        assertTrue(world.form.isWorkspaceGone)
        assertNull(world.form.canCreate)
        assertFalse(world.form.canSubmit)
        assertEquals("Web App", world.form.form.name)
        world.isMember = true
        world.conversations.refresh("team")
        runCurrent()
        assertFalse(world.form.isWorkspaceGone)
        assertEquals(true, world.form.canCreate)
    }

    @Test
    fun aLostAnswerIsLookedUpAndTheProjectOffered() = test { world ->
        for ((n, error) in listOf(IOException(), httpError(502), httpError(408), refusal(403, null)).withIndex()) {
            world.new.drop(world.team)
            world.losing(error)
            world.fill("App $n", "APP$n")
            submit(world)
            assertEquals("$error", FoundProject("APP$n", "App $n"), world.form.found)
            assertNull("it is not opened by itself", world.form.created)
        }
    }

    @Test
    fun aRequestThatWasLostOnItsWayCanBeRepeated() = test { world ->
        world.losing(isDone = false)
        world.fill()
        submit(world)
        assertEquals(NewProjectFailure.UNKNOWN, world.form.failure)
        assertNotNull(world.form.form.doubt)
        world.around = { Call(it) }
        submit(world)
        assertEquals("WA", world.form.created)
        assertEquals(1, world.server.count { it.key == "WA" })
    }

    @Test
    fun theSameKeyAgainFindsOwnProject() = test { world ->
        world.around = { if (it == "create") Call(it, after = { throw IOException() }) else if (it == "read") Call(it, before = { throw IOException() }) else Call(it) }
        world.fill()
        submit(world)
        assertNull(world.form.found)
        world.around = { Call(it) }
        world.new.typeName(world.team, "Web App 2")
        world.new.typeKey(world.team, "WA")
        submit(world)
        assertEquals("under the name that was sent", FoundProject("WA", "Web App"), world.form.found)
        assertTrue(world.form.problems.isEmpty())
    }

    @Test
    fun anotherKeyIsNotSentBeforeTheFirstIsKnown() = test { world ->
        world.around = { if (it == "create") Call(it, after = { throw IOException() }) else if (it == "read") Call(it, before = { throw IOException() }) else Call(it) }
        world.fill()
        submit(world)
        world.new.typeKey(world.team, "WEB")
        submit(world)
        assertEquals(NewProjectFailure.UNCHECKED, world.form.failure)
        assertEquals(1, world.creates.size)
        world.around = { Call(it) }
        submit(world)
        assertEquals(FoundProject("WA", "Web App"), world.form.found)
        assertEquals("the person is told first", 1, world.creates.size)
        submit(world)
        assertEquals("and may still want another", "WEB", world.form.created)
    }

    @Test
    fun anotherKeyGoesOutWhenTheFirstMadeNothing() = test { world ->
        world.losing(isDone = false)
        world.fill()
        submit(world)
        world.around = { Call(it) }
        world.new.typeKey(world.team, "WEB")
        submit(world)
        assertEquals("WEB", world.form.created)
        assertEquals(setOf("CORE", "WEB"), world.server.map { it.key }.toSet())
    }

    @Test
    fun somebodyElsesProjectIsNeverOffered() = test { world ->
        // It has the same name, and was there before.
        world.losing(isDone = false)
        world.fill("Core", "CORE")
        submit(world)
        assertNull(world.form.found)
        assertEquals(mapOf(NewProjectField.KEY to ProjectTextProblem.KEY_TAKEN), world.form.problems)
        // Made meanwhile under another name.
        world.new.drop(world.team)
        world.fill()
        world.server += ServerProject("WA", "Another")
        submit(world)
        assertNull(world.form.found)
        assertEquals(setOf(NewProjectField.KEY), world.form.problems.keys)
    }

    @Test
    fun withoutAnAnswerItEndsAfterHalfAMinute() = test { world ->
        world.around = { if (it == "create") Call(it, before = { awaitCancellation() }) else Call(it) }
        world.fill()
        submit(world)
        submit(world)
        world.new.drop(world.team)
        world.new.typeName(world.team, "x")
        assertEquals("Web App", world.form.form.name)
        advanceTimeBy(30_001)
        assertEquals(NewProjectFailure.UNKNOWN, world.form.failure)
        assertEquals(1, world.creates.size)
    }

    @Test
    fun otherRefusalsAreTold() = test { world ->
        val cases = listOf(
            UnknownHostException() to NewProjectFailure.OFFLINE,
            httpError(400) to NewProjectFailure.REFUSED,
            refusal(403, "platform.maintenance") to NewProjectFailure.REFUSED,
            httpError(429, """{"retryAfterSeconds":5}""") to NewProjectFailure.RATE_LIMITED,
        )
        for ((error, failure) in cases) {
            world.losing(error, isDone = false)
            world.fill()
            submit(world)
            assertEquals("$error", failure, world.form.failure)
            assertNull("nothing was made", world.form.form.doubt)
        }
        assertFalse(world.form.canSubmit)
        advanceTimeBy(5_001)
        assertTrue(world.form.canSubmit)
        world.losing(httpError(400, """{"issues":[{"path":"key"},{"path":"description"}]}"""), isDone = false)
        submit(world)
        assertEquals(setOf(NewProjectField.KEY, NewProjectField.DESCRIPTION), world.form.problems.keys)
    }

    @Test
    fun aRefusalAfterALostAnswerKeepsTheDoubt() = test { world ->
        world.losing(isDone = false)
        world.fill()
        submit(world)
        world.losing(UnknownHostException(), isDone = false)
        submit(world)
        assertEquals("WA", world.form.form.doubt?.key)
    }

    @Test
    fun anAnswerFromBeforeTheWorkspaceWasRefusedOpensNothing() = test { world ->
        val gate = CompletableDeferred<Unit>()
        world.around = { if (it == "create") Call(it, after = { gate.await() }) else Call(it) }
        world.fill()
        submit(world)
        world.isMember = false
        world.conversations.runCatching { refresh("team") }
        gate.complete(Unit)
        runCurrent()
        assertNull(world.form.created)
        assertNull(world.form.found)
        assertNotNull(world.form.form.doubt)
    }

    /** The creation was lost, and the look for its project is out. */
    private fun TestScope.looking(world: ProjectWorld, isDone: Boolean = true): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        world.around = {
            when (it) {
                "create" -> if (isDone) Call(it, after = { throw IOException() }) else Call(it, before = { throw IOException() })
                "read" -> Call(it, after = { gate.await() })
                else -> Call(it)
            }
        }
        world.fill()
        submit(world)
        assertTrue(world.form.isSending)
        return gate
    }

    @Test
    fun aLookFromBeforeTheWorkspaceWasRefusedOffersNothing() = test { world ->
        for (isBack in listOf(false, true)) {
            world.new.drop(world.team)
            world.server.removeAll { it.key == "WA" }
            world.conversations.refresh("team")
            val gate = looking(world)
            world.refuseWorkspace()
            if (isBack) world.admitWorkspace()
            gate.complete(Unit)
            runCurrent()
            assertFalse(world.form.isSending)
            assertNull("$isBack", world.form.found)
            assertEquals("the doubt stays", "WA", world.form.form.doubt?.key)
            if (!isBack) world.admitWorkspace()
        }
        // Asked later, it is offered.
        world.around = { Call(it) }
        submit(world)
        assertEquals("WA", world.form.found?.key)
    }

    @Test
    fun aLookOffersNothingWhileTheWorkspaceIsClosed() = test { world ->
        val gate = CompletableDeferred<Unit>()
        world.around = { if (it == "create") Call(it, after = { gate.await(); throw IOException() }) else Call(it) }
        world.fill()
        submit(world)
        world.refuseWorkspace()
        // The reader is back, and no list has said so yet.
        world.isMember = true
        gate.complete(Unit)
        runCurrent()
        assertFalse(world.form.isSending)
        assertNull(world.form.found)
    }

    @Test
    fun aLookBeforeAnotherKeyFromBeforeTheRefusalSendsAndOffersNothing() = test { world ->
        for (isMade in listOf(true, false)) {
            world.new.drop(world.team)
            world.server.removeAll { it.key == "WA" }
            world.around = { if (it == "create") (if (isMade) Call(it, after = { throw IOException() }) else Call(it, before = { throw IOException() })) else if (it == "read") Call(it, before = { throw IOException() }) else Call(it) }
            world.fill()
            submit(world)
            val creates = world.creates.size
            val gate = CompletableDeferred<Unit>()
            world.around = { if (it == "read") Call(it, after = { gate.await() }) else Call(it) }
            world.new.typeKey(world.team, "WEB")
            submit(world)
            world.refuseWorkspace()
            world.admitWorkspace()
            gate.complete(Unit)
            runCurrent()
            assertNull("$isMade", world.form.found)
            assertEquals(NewProjectFailure.UNCHECKED, world.form.failure)
            assertEquals(creates, world.creates.size)
        }
    }

    @Test
    fun aKeyThatIsTakenIsNotOfferedFromBeforeTheRefusal() = test { world ->
        world.around = { if (it == "create") Call(it, after = { throw IOException() }) else if (it == "read") Call(it, before = { throw IOException() }) else Call(it) }
        world.fill()
        submit(world)
        val gate = CompletableDeferred<Unit>()
        world.around = { if (it == "read") Call(it, after = { gate.await() }) else Call(it) }
        submit(world)
        world.refuseWorkspace()
        world.admitWorkspace()
        gate.complete(Unit)
        runCurrent()
        assertNull(world.form.found)
        assertEquals("WA", world.form.form.doubt?.key)
    }

    @Test
    fun aLookThatHearsOfTheLostWorkspaceClosesIt() = test { world ->
        for (isKeyNew in listOf(true, false)) {
            world.around = { if (it == "create") Call(it, after = { throw IOException() }) else if (it == "read") Call(it, before = { throw IOException() }) else Call(it) }
            world.new.drop(world.team)
            world.server.removeAll { it.key == "WA" }
            world.fill()
            submit(world)
            if (isKeyNew) {
                world.isMember = false
                world.around = { Call(it) }
                world.new.typeKey(world.team, "WEB")
            } else world.around = { if (it == "create") Call(it, after = { world.isMember = false; throw IOException() }) else Call(it) }
            submit(world)
            assertTrue("$isKeyNew", world.form.isWorkspaceGone)
            assertNull(world.form.canCreate)
            assertFalse(world.form.isSending)
            assertNull("the lost workspace is told, and nothing else", world.form.failure)
            assertNotNull(world.form.form.doubt)
            assertEquals(TaskFailure.WORKSPACE_GONE, world.tasks.current(world.team.signIn, "team").block("CORE"))
            world.admitWorkspace()
            runCurrent()
            assertFalse(world.form.isWorkspaceGone)
        }
    }

    @Test
    fun aLostProjectIsOfferedNoMore() = test { world ->
        world.losing()
        world.fill()
        submit(world)
        world.tasks.projectRemoved("team", "CORE")
        assertEquals("another one is lost", "WA", world.form.found?.key)
        world.server.removeAll { it.key == "WA" }
        world.tasks.projectRemoved("team", "WA")
        assertNull(world.form.found)
        // Nor by a look that was asked before.
        world.new.drop(world.team)
        val gate = looking(world)
        world.server.removeAll { it.key == "WA" }
        world.tasks.projectRemoved("team", "WA")
        gate.complete(Unit)
        runCurrent()
        assertNull(world.form.found)
        assertNotNull(world.form.form.doubt)
    }

    @Test
    fun aProjectMadeWhileTheFormWasAwayIsNotOpenedLater() = test { world ->
        world.fill()
        submit(world)
        world.new.start(world.team)
        assertNull(world.form.created)
        assertEquals(NewProjectForm(), world.form.form)
    }

    @Test
    fun theNextSignInHasNoTextAndNoLateAnswer() = test { world ->
        val gate = CompletableDeferred<Unit>()
        world.around = { if (it == "create") Call(it, after = { gate.await() }) else Call(it) }
        world.fill()
        submit(world)
        world.tokens.save(app.mobile.auth.Tokens("b", "b"))
        world.new.onSignOut()
        gate.complete(Unit)
        runCurrent()
        assertTrue(world.new.forms.value.isEmpty())
        assertEquals(NewProjectForm(), world.form.form)
        assertNull(world.form.created)
    }
}

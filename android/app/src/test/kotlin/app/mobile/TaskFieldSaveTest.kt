package app.mobile

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.api.models.TaskUpdateRequest
import app.mobile.auth.NotSentException
import app.mobile.di.apiJson
import app.mobile.tasks.SentValue
import app.mobile.tasks.TaskBase
import app.mobile.tasks.TaskColumn
import app.mobile.tasks.TaskDueInput
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldSave
import app.mobile.tasks.TaskFieldSave.Verdict
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskPerson
import app.mobile.tasks.TaskRefusal
import app.mobile.tasks.TaskSaveFailure
import app.mobile.tasks.TaskSightings
import app.mobile.tasks.base
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The JSON body of `task.version_conflict` with [task] in it. */
fun conflictBody(task: TaskList200ResponseInner): String =
    """{"statusCode":409,"code":"task.version_conflict","message":"No","error":"Conflict","task":${
        Serializer.kotlinxSerializationJson.encodeToString(TaskList200ResponseInner.serializer(), task)
    }}"""

/** The rule of a field's save without requests (UL-637). */
class TaskFieldSaveTest {
    private fun json(value: TaskFieldValue) = apiJson.encodeToString(TaskUpdateRequest.serializer(), value.request(3))

    private fun item(version: Int, priority: String) = TaskItem(task(version = version, priority = priority))
    private fun priority(name: String) = TaskFieldValue.Priority(name)
    private fun save(mine: String, base: String, version: Int) = TaskFieldSave(priority(mine), TaskBase(version, priority(base)))

    @Test
    fun onlyTheFieldAndTheVersionAreSent() {
        val ada = idOf("person:Ada").toString()
        val done = idOf("column:WEB:Done").toString()
        assertEquals("""{"version":3,"columnId":"$done"}""", json(TaskFieldValue.Status(TaskColumn(done, "Done", "DONE"))))
        assertEquals("""{"version":3,"assigneeId":"$ada"}""", json(TaskFieldValue.Assignee(TaskPerson(ada, "Ada"))))
        assertEquals("""{"version":3,"assigneeId":null}""", json(TaskFieldValue.Assignee(null)))
        assertEquals("""{"version":3,"priority":"HIGH"}""", json(priority("HIGH")))
        assertEquals("""{"version":3,"dueAt":"2026-12-26T15:30:00Z"}""", json(TaskFieldValue.Due(OffsetDateTime.parse("2026-12-26T09:30:00-06:00"))))
        assertEquals("""{"version":3,"dueAt":null}""", json(TaskFieldValue.Due(null)))
        assertEquals("""{"version":3,"title":"New"}""", json(TaskFieldValue.Title("New")))
        assertEquals("""{"version":3,"description":"Line\nline"}""", json(TaskFieldValue.Description("Line\nline")))
        assertEquals("the contract clears a description with an empty text", """{"version":3,"description":""}""", json(TaskFieldValue.Description("")))
    }

    @Test
    fun aRenamedColumnOrPersonAndTheSameInstantAreTheSameValue() {
        assertTrue(TaskFieldValue.Status(TaskColumn("A", "To do", "TODO")).isSame(TaskFieldValue.Status(TaskColumn("a", "Next", "REVIEW"))))
        assertTrue(TaskFieldValue.Assignee(TaskPerson("A", "Ada")).isSame(TaskFieldValue.Assignee(TaskPerson("a", "Ada L."))))
        assertFalse(TaskFieldValue.Assignee(TaskPerson("A", "Ada")).isSame(TaskFieldValue.Assignee(null)))
        val at = OffsetDateTime.parse("2026-12-26T09:30:00-06:00")
        assertTrue(TaskFieldValue.Due(at).isSame(TaskFieldValue.Due(OffsetDateTime.parse("2026-12-26T15:30:00.000Z"))))
        assertFalse(TaskFieldValue.Due(at).isSame(TaskFieldValue.Due(null)))
    }

    @Test
    fun aBaseColumnIsOneWithItsSeededName() {
        assertTrue(TaskColumn("1", "To do", "TODO").hasBaseName)
        assertFalse("renamed", TaskColumn("1", "Next up", "TODO").hasBaseName)
        assertFalse("the name of another category", TaskColumn("1", "Done", "REVIEW").hasBaseName)
        assertFalse("a category of a later version", TaskColumn("1", "To do", "LATER").hasBaseName)
    }

    // Conflicts

    private fun seen(vararg tasks: TaskItem) = TaskSightings().apply { tasks.forEach(::note) }

    @Test
    fun aConflictOfAnotherFieldIsSentAgainAtTheNewerVersionThreeTimesAtMost() {
        var save = save("HIGH", "LOW", 3)
        val sightings = seen(item(3, "LOW"))
        for (version in 4..6) {
            sightings.note(item(version, "LOW"))
            save = (save.refusedBy(item(version, "LOW"), sightings) as Verdict.Again).save
            assertEquals(version, save.version)
            assertEquals("the base stays, so a later change still shows", 3, save.base.version)
        }
        sightings.note(item(7, "LOW"))
        assertEquals(Verdict.TooOften, save.refusedBy(item(7, "LOW"), sightings))
    }

    @Test
    fun aConflictThatHasMyValueIsASuccessAndAnotherValueIsAConflict() {
        val sightings = seen(item(3, "LOW"), item(4, "HIGH"))
        assertEquals(Verdict.Saved, save("HIGH", "LOW", 3).refusedBy(item(4, "HIGH"), sightings))
        assertEquals(Verdict.Conflict, save("URGENT", "LOW", 3).refusedBy(item(4, "HIGH"), sightings))
    }

    @Test
    fun myOwnUnconfirmedValueIsNoConflictUntilItWasSeenReplaced() {
        val sightings = seen(item(3, "LOW"))
        sightings.mayHaveStored(SentValue(priority("HIGH"), 3))
        sightings.note(item(4, "HIGH"))
        assertTrue(save("URGENT", "LOW", 3).refusedBy(item(4, "HIGH"), sightings) is Verdict.Again)
        sightings.note(item(5, "MEDIUM"))
        sightings.note(item(6, "HIGH"))
        assertEquals("somebody put it back", Verdict.Conflict, save("URGENT", "LOW", 3).refusedBy(item(6, "HIGH"), sightings))
    }

    @Test
    fun aValueThatDidNotLandIsNotMine() {
        val sightings = seen(item(3, "LOW"))
        sightings.mayHaveStored(SentValue(priority("HIGH"), 3))
        assertTrue(sightings.mayHave(priority("HIGH")))
        sightings.note(item(4, "LOW"))
        assertFalse("version 4 was made without it", sightings.mayHave(priority("HIGH")))
        sightings.mayHaveStored(SentValue(priority("HIGH"), 3))
        assertFalse("also when the answer is lost only then", sightings.mayHave(priority("HIGH")))
    }

    @Test
    fun aBaseThatWentAndCameBackIsAConflict() {
        val sightings = seen(item(3, "LOW"), item(4, "MEDIUM"), item(5, "LOW"))
        assertEquals(Verdict.Conflict, save("HIGH", "LOW", 3).refusedBy(item(5, "LOW"), sightings))
        val late = seen(item(3, "LOW"), item(5, "LOW"), item(4, "MEDIUM"))
        assertEquals("an older answer counts too", Verdict.Conflict, save("HIGH", "LOW", 3).refusedBy(item(5, "LOW"), late))
        assertEquals("and does not replace the newer one", 5, late.newest?.version)
    }

    @Test
    fun anOlderAnswerIsJudgedByTheNewestVersionKnown() {
        val overwritten = seen(item(3, "LOW"), item(5, "URGENT"))
        assertEquals("mine was there and is not any more", Verdict.Conflict, save("HIGH", "LOW", 3).refusedBy(item(4, "HIGH"), overwritten))
        val there = seen(item(3, "LOW"), item(5, "HIGH"))
        assertEquals(Verdict.Saved, save("HIGH", "LOW", 3).refusedBy(item(4, "URGENT"), there))
        val other = seen(item(3, "LOW"), item(5, "LOW"))
        assertEquals(5, (save("HIGH", "LOW", 3).refusedBy(item(4, "LOW"), other) as Verdict.Again).save.version)
    }

    // Failures

    @Test
    fun aFailureSaysWhatIsKnown() {
        fun of(status: Int, code: String = "x") = TaskRefusal(httpError(status, """{"code":"$code"}"""))
        val expected = listOf(
            of(400) to TaskSaveFailure.INVALID, of(400, "task.assignee_not_member") to TaskSaveFailure.NOT_A_MEMBER,
            of(400, "task.column_not_in_project") to TaskSaveFailure.NO_SUCH_COLUMN, of(403) to TaskSaveFailure.FORBIDDEN,
            of(408) to TaskSaveFailure.NO_ANSWER, of(429) to TaskSaveFailure.TOO_MANY, of(500) to TaskSaveFailure.UNAVAILABLE,
            of(409, "other.conflict") to TaskSaveFailure.UNAVAILABLE,
            TaskRefusal(SocketTimeoutException()) to TaskSaveFailure.NO_ANSWER, TaskRefusal(IOException()) to TaskSaveFailure.NO_ANSWER,
            TaskRefusal(UnknownHostException()) to TaskSaveFailure.OFFLINE, TaskRefusal(ConnectException()) to TaskSaveFailure.OFFLINE,
            TaskRefusal(NotSentException()) to TaskSaveFailure.OFFLINE,
        )
        for ((refusal, failure) in expected) assertEquals(failure, refusal.failure)
        val open = setOf(TaskSaveFailure.NO_ANSWER, TaskSaveFailure.UNAVAILABLE)
        for ((refusal, failure) in expected.filter { it.first !== expected[7].first }) assertEquals("$failure", failure in open, refusal.mayHaveLanded)
        assertFalse(expected[7].first.mayHaveLanded)
        assertEquals(
            setOf(TaskSaveFailure.FORBIDDEN, TaskSaveFailure.NOT_A_MEMBER, TaskSaveFailure.NO_SUCH_COLUMN, TaskSaveFailure.INVALID),
            TaskSaveFailure.entries.filterNot { it.canRetry }.toSet(),
        )
        assertEquals(TaskFailure.TASK_GONE, of(404, "task.not_found").loss)
        assertEquals(TaskFailure.PROJECT_GONE, of(404, "project.not_found").loss)
        assertEquals("the reader is not in the project", TaskFailure.FORBIDDEN, of(403, "task.write_forbidden").loss)
        assertEquals(TaskFailure.FORBIDDEN, of(403).loss)
        for (code in listOf("auth.email_not_verified", "platform.blocked", "impersonation.forbidden")) assertNull(code, of(403, code).loss)
    }

    @Test
    fun aConflictWithAFullChecklistIsReadAndAnEndlessBodyIsNot() {
        fun body(length: Int) = conflictBody(task(version = 5, priority = "HIGH")).dropLast(1) + ""","rest":"${"ж".repeat(length / 2)}"}"""
        assertEquals(5, TaskRefusal(httpError(409, body(500 * 1024))).current?.version)
        assertNull(TaskRefusal(httpError(409, body(600 * 1024))).current)
        assertNull(TaskRefusal(httpError(409, "<html>")).current)
        assertNull(TaskRefusal(httpError(409, """{"code":"task.version_conflict","task":{"id":1}}""")).current)
        assertNull("only a conflict tells the task", TaskRefusal(httpError(400, body(2))).current)
    }

    // The due date

    @Test
    fun aPickedMinuteKeepsItsWallClockAndASkippedOneIsRefused() {
        for ((name, skipped) in listOf("America/Chicago" to "2027-03-14T02:30", "Europe/Berlin" to "2027-03-28T02:30")) {
            val zone = ZoneId.of(name)
            val picked = LocalDateTime.parse("2027-07-01T09:30")
            val due = TaskDueInput.due(picked, null, zone)
            assertEquals(picked, TaskDueInput.start(due, OffsetDateTime.now(), zone))
            assertNull(TaskDueInput.due(LocalDateTime.parse(skipped), null, zone))
        }
    }

    @Test
    fun theSameMinuteKeepsTheStoredInstant() {
        val zone = ZoneId.of("America/Chicago")
        // The second 01:30 of that night, and seconds that the pickers do not show.
        val stored = OffsetDateTime.parse("2026-11-01T07:30:42Z")
        val start = TaskDueInput.start(stored, OffsetDateTime.now(), zone)
        assertEquals(LocalDateTime.parse("2026-11-01T01:30"), start)
        assertEquals(stored, TaskDueInput.due(start, stored, zone))
        assertEquals(LocalDateTime.parse("2026-12-26T10:00"), TaskDueInput.start(null, OffsetDateTime.parse("2026-12-26T15:10:00Z"), zone))
    }

    // Any order

    /**
     * One reader and somebody else change one field in any order, answers and reads get lost or come late. The reader
     * never replaces a value of somebody else's that was made after what they saw, unless it cannot be told from it.
     */
    @Test
    fun inAnyOrderNobodysUnseenChangeIsReplaced() {
        var merged = 0
        var conflicts = 0
        for (seed in 1..3_000) {
            val random = Random(seed)
            var serverVersion = 1
            var server = "LOW"
            var theirsAt = 0
            var names = 0
            val sightings = TaskSightings()
            fun now() = item(serverVersion, server)
            val late = mutableListOf(now())
            sightings.note(now())
            repeat(12) {
                when (random.nextInt(6)) {
                    0 -> { server = "X${names++}"; serverVersion++; theirsAt = serverVersion }
                    1 -> serverVersion++
                    2 -> late += now()
                    3 -> sightings.note(late.random(random))
                    else -> {
                        val base = sightings.newest!!.base(TaskField.PRIORITY)
                        // Somebody writes while the reader picks.
                        if (random.nextBoolean()) { server = "X${names++}"; serverVersion++; theirsAt = serverVersion }
                        var save = TaskFieldSave(priority("M${names++}"), base)
                        var requests = 0
                        while (true) {
                            assertTrue("seed $seed: no end", ++requests <= 1 + TaskFieldSave.MAX_REPEATS)
                            if (random.nextInt(4) == 0) serverVersion++
                            if (save.version == serverVersion) {
                                assertTrue("seed $seed: replaced $server unseen", theirsAt <= base.version)
                                serverVersion++
                                server = (save.value as TaskFieldValue.Priority).name
                                sightings.mayHaveStored(SentValue(save.value, save.version))
                                // Half of the answers are lost.
                                if (random.nextBoolean()) sightings.note(now())
                                break
                            }
                            sightings.note(now())
                            when (val verdict = save.refusedBy(now(), sightings)) {
                                is Verdict.Again -> { save = verdict.save; merged++ }
                                Verdict.Conflict -> {
                                    conflicts++
                                    assertTrue("seed $seed: a conflict with myself", server.startsWith("X"))
                                    break
                                }
                                else -> break
                            }
                        }
                    }
                }
            }
        }
        assertTrue("$merged $conflicts", merged > 1_000 && conflicts > 1_000)
    }
}

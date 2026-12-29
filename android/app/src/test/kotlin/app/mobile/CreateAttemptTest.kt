package app.mobile

import app.mobile.auth.NotSentException
import app.mobile.data.CreateAttempt
import app.mobile.data.CreateFailure
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CreateAttemptTest {
    private var time = 0L
    private val attempt = CreateAttempt<String>({ time })
    private val form = attempt.open()

    private fun press(content: String, opening: Int = form) = checkNotNull(attempt.begin(content, opening))
    private fun CreateAttempt.Sending<String>.lost() = attempt.failed(CreateFailure.Lost, this, isShown = true)
    private fun CreateAttempt.Sending<String>.reused(id: String?, isShown: Boolean = true) = attempt.failed(CreateFailure.KeyUsed(id), this, isShown)
    private fun earlier(content: String, opening: Int = form) = attempt.state.value.earlier(opening, content)

    private fun of(error: Throwable) = CreateFailure.of(error, keyUsed = "task.client_request_id_reused", naming = "taskKey")

    @Test
    fun anAnswerIsAReusedKeyARefusalOrLost() {
        assertEquals(CreateFailure.KeyUsed("WEB-7"), of(httpError(409, """{"code":"task.client_request_id_reused","taskKey":"WEB-7"}""")))
        assertEquals(CreateFailure.KeyUsed(null), of(httpError(409, """{"code":"task.client_request_id_reused","taskKey":null}""")))
        assertEquals(CreateFailure.KeyUsed(null), of(httpError(409, """{"code":"task.client_request_id_reused"}""")))
        val refusals = listOf(
            httpError(409, """{"code":"channel.client_request_id_reused","taskKey":"WEB-7"}"""), httpError(409, "<html>"), httpError(409),
            httpError(400), httpError(401), httpError(403), httpError(404), httpError(413), httpError(422), httpError(429),
            httpError(400, """{"code":"task.client_request_id_reused","taskKey":"WEB-7"}"""),
            UnknownHostException(), ConnectException(), NotSentException(),
        )
        for (error in refusals) assertEquals("$error", CreateFailure.Refused, of(error))
        val lost = listOf(httpError(408), httpError(500), httpError(502), httpError(504), SocketTimeoutException(), IOException(), SerializationException("unreadable"))
        for (error in lost) assertEquals("$error", CreateFailure.Lost, of(error))
    }

    /** The caller may read the body after it. */
    @Test
    fun theBodyIsLeftForOthers() {
        val error = httpError(409, """{"code":"task.name","taskKey":"WEB-7"}""")
        of(error)
        assertTrue(error.response()?.errorBody()?.string().orEmpty().contains("WEB-7"))
    }

    @Test
    fun oneKeyServesUntilNothingIsInDoubt() {
        val first = press("a").also { it.lost() }
        val other = press("b").also { it.lost() }
        val again = press("a").also { it.lost() }
        assertEquals(setOf(first.key), setOf(other.key, again.key))
        assertEquals(listOf("a", "b"), attempt.state.value.unanswered)

        val refused = press("b").also { attempt.failed(CreateFailure.Refused, it, isShown = true) }
        assertEquals("a refusal of a repeat says nothing of the first try", first.key, refused.key)
        assertEquals(listOf("a", "b"), attempt.state.value.unanswered)

        attempt.made("1", press("b"), isShown = true)
        assertTrue(attempt.state.value.unanswered.isEmpty())
        time += 1_000
        assertNotEquals(first.key, press("b").key)
    }

    @Test
    fun aRefusalOfTheOnlyTryFreesTheKey() {
        val first = press("a").also { attempt.failed(CreateFailure.Refused, it, isShown = true) }
        assertNotEquals(first.key, press("a").key)
    }

    @Test
    fun aKeyIsAUuid7() = assertEquals(7, press("a").key.version())

    @Test
    fun aSecondPressSendsNothingWhileOneIsOut() {
        press("a")
        assertNull(attempt.begin("a", form))
        assertNull(attempt.begin("b", attempt.open()))
    }

    @Test
    fun anAnswerAfterClearOrAfterItWasGivenUpChangesNothing() {
        val old = press("a")
        attempt.clear()
        old.lost()
        assertEquals(CreateAttempt.State<String>(), attempt.state.value)

        val given = press("a").also { it.lost() }
        val next = press("b")
        attempt.made("1", given, isShown = true)
        given.reused("1")
        assertTrue(attempt.state.value.isSending)
        next.lost()
        assertEquals(listOf("a", "b"), attempt.state.value.unanswered)
        attempt.made("1", next, isShown = true)
        assertNull("an answer to a request that was given up", earlier("b"))
    }

    @Test
    fun clearForgetsTheKeyAndWhatExists() {
        val first = press("a").also { it.lost() }
        attempt.clear()
        assertNotEquals(first.key, press("a").key)
        attempt.clear()
        press("a").reused("1")
        assertNotNull(earlier("a"))
        attempt.clear()
        assertNull(earlier("a"))
    }

    @Test
    fun aSuccessNobodyWasToldOfIsInDoubt() {
        val first = press("a").also { attempt.made("1", it, isShown = false) }
        assertEquals(listOf("a"), attempt.state.value.unanswered)
        assertNull(earlier("a"))
        assertEquals(first.key, press("a").key)
    }

    @Test
    fun whatGotOnScreenIsInDoubtNoMore() {
        val first = press("a").also { attempt.made("1", it, isShown = false) }
        val other = attempt.open()
        attempt.shown("1", first)
        assertTrue(attempt.state.value.unanswered.isEmpty())
        assertEquals("another form with the same is told", "1", earlier("a", other)?.id)
        assertNull(earlier("b", other))
        time += 1_000
        assertNotEquals(first.key, press("a").key)
    }

    /** The word that something is on screen can come late: a repeat, another answer or a new key is newer. */
    @Test
    fun aLateWordOfTheScreenChangesNothingNewer() {
        fun unseen() = press("a").also { attempt.made("1", it, isShown = false) }
        fun nothingChanges(first: CreateAttempt.Sending<String>) {
            val before = attempt.state.value
            attempt.shown("1", first)
            assertEquals(before, attempt.state.value)
        }
        val repeated = unseen()
        val repeat = press("a")
        nothingChanges(repeated)
        repeat.reused("2")
        nothingChanges(repeated)
        time += 1_000
        press("b").lost()
        nothingChanges(repeated)
        attempt.clear()
        nothingChanges(repeated)
    }

    /** With several tries in doubt nobody knows which one exists. */
    @Test
    fun whatTheEarlierThingIsMadeOfIsSaidOnlyWhenKnown() {
        press("a").lost()
        press("b").reused("1")
        assertEquals("a", earlier("b")?.content)
        time += 1_000
        press("a").lost()
        press("b").lost()
        press("c").reused("1")
        assertNull(earlier("c")?.content)
        assertEquals("1", earlier("c")?.id)
    }

    /** Only a form that was on screen when the button changed its meaning ignores a press. */
    @Test
    fun aPressRightAfterTheAnswerIsIgnoredWhereTheAnswerCameUp() {
        press("a").lost()
        press("b").reused("1", isShown = false)
        time += CreateAttempt.PRESS_GUARD_MS - 1
        assertNull(attempt.begin("b", form))
        assertNotNull(attempt.begin("b", attempt.open()))
        attempt.clear()

        press("a").lost()
        press("b").reused("1")
        time += CreateAttempt.PRESS_GUARD_MS
        assertNotNull(attempt.begin("b", form))
        assertNull("what is said is about the last press", earlier("b"))
    }

    @Test
    fun whatOneFormToldStaysInTheOthersOnScreen() {
        val second = attempt.open()
        press("a").reused("1")
        attempt.close(form)
        assertNotNull(earlier("a", second))
        assertNull(earlier("a", attempt.open()))
    }

    /** An answer that came with its form gone is said by the next one, until that is put away. */
    @Test
    fun whatNobodySawIsToldOnce() {
        press("a").reused("1", isShown = false)
        val next = attempt.open()
        assertNotNull(earlier("a", next))
        attempt.close(next)
        assertNull(earlier("a", attempt.open()))
    }

    @Test
    fun aSuccessConcernsAnotherFormOnlyWithTheSameContent() {
        val second = attempt.open()
        attempt.made("1", press("a"), isShown = true)
        assertTrue(earlier("a", second)?.isJustMade == true)
        assertNull(earlier("b", second))
        assertNull(attempt.begin("a", second))
        assertNotNull(attempt.begin("b", second))
    }

    /** The form it was made from stays, since something else is typed there by now. */
    @Test
    fun theFormThatStaysIsToldOfWhatItMade() {
        val second = attempt.open()
        attempt.made("1", press("a"), isShown = true, keeper = form)
        assertEquals("a", earlier("b")?.content)
        assertNull(earlier("b", second))
        assertNull("the second tap of a double one", attempt.begin("b", form))
        time += 1_000
        assertNotNull(attempt.begin("b", form))
    }

    @Test
    fun onlyTheThingAskedForIsGone() {
        press("a").reused("1")
        attempt.earlierIsGone("2")
        assertEquals("1", earlier("a")?.id)
        attempt.earlierIsGone("1")
        assertNull(earlier("a")?.id)
        assertNotNull(earlier("a"))
        assertFalse(attempt.state.value.isSending)
    }
}

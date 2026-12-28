package app.mobile

import app.mobile.api.apis.DndApi
import app.mobile.api.apis.WorkHoursApi

import app.mobile.auth.Tokens
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.data.Clock
import app.mobile.di.AppModule
import app.mobile.notifications.DndChoice
import app.mobile.notifications.DndFailure
import app.mobile.notifications.QuietTime
import app.mobile.notifications.QuietTimeProblem
import app.mobile.notifications.QuietTimeState
import app.mobile.notifications.WorkHoursFailure
import app.mobile.notifications.WorkHoursForm
import app.mobile.notifications.nextMorning
import app.mobile.notifications.pickedMoment
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.create

private val NOW: Instant = Instant.parse("2026-12-10T12:00:00Z")
private val BERLIN: ZoneId = ZoneId.of("Europe/Berlin")

private fun issue(code: String) = """{"code":"validation.failed","issues":[{"path":"x","code":"$code"}]}"""

/** "Do not disturb" and working hours (UL-675): what is sent, and whose answer counts. */
@OptIn(ExperimentalCoroutinesApi::class)
class QuietTimeTest {
    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val dnd = FakeDndApi()
    private val hours = FakeWorkHoursApi()

    /** The device's clock ahead of the test's time. */
    private var ahead = 0L

    private fun test(body: suspend TestScope.(QuietTime) -> Unit) = runTest {
        val clock = Clock { NOW.toEpochMilli() + testScheduler.currentTime + ahead }
        body(quietTime(store, dnd, hours, clock, CoroutineScope(UnconfinedTestDispatcher(testScheduler))))
    }

    private val QuietTime.now: QuietTimeState get() = state.value
    private val QuietTime.form: WorkHoursForm get() = now.form!!.form

    private fun QuietTime.opened() {
        screenOpened("s")
        load()
    }

    @Test
    fun eachChoiceSendsItsBody() = test { quiet ->
        val picked = NOW.plusSeconds(3_000)
        listOf(DndChoice.HalfHour, DndChoice.Hour, DndChoice.Morning, DndChoice.Until(picked)).forEach { quiet.setDnd(it, BERLIN) }

        assertEquals(
            listOf("UNTIL 2026-12-10T12:30Z", "HOUR null", "MORNING null", "UNTIL 2026-12-10T12:50Z"),
            dnd.sets.map { "${it.preset} ${it.until}" },
        )
    }

    @Test
    fun aPickedWallTimeIsReadInTheProfileZone() {
        // The day Berlin moves its clocks forward: 12:00 there is 10:00 UTC, the day before 11:00.
        assertEquals(Instant.parse("2027-03-28T10:00:00Z"), pickedMoment(LocalDate.of(2027, 3, 28), 12, 0, BERLIN))
        assertEquals(Instant.parse("2027-03-27T11:00:00Z"), pickedMoment(LocalDate.of(2027, 3, 27), 12, 0, BERLIN))
        assertEquals(Instant.parse("2027-03-28T07:00:00Z"), nextMorning(Instant.parse("2027-03-27T09:00:00Z"), BERLIN))
        assertEquals(Instant.parse("2027-03-27T08:00:00Z"), nextMorning(Instant.parse("2027-03-27T07:59:00Z"), BERLIN))
    }

    @Test
    fun theEndPassesWithoutARequest() = test { quiet ->
        dnd.until = NOW.plusSeconds(60)
        quiet.loadDnd()
        assertEquals(NOW.plusSeconds(60), quiet.now.activeUntil)

        advanceTimeBy(59_000)
        assertEquals(NOW.plusSeconds(60), quiet.now.activeUntil)
        advanceTimeBy(1_001)

        assertNull(quiet.now.activeUntil)
        assertEquals(1, dnd.gets)
    }

    @Test
    fun aNewEndReplacesTheTimer() = test { quiet ->
        dnd.until = NOW.plusSeconds(60)
        quiet.loadDnd()
        dnd.until = NOW.plusSeconds(600)
        quiet.loadDnd()

        advanceTimeBy(61_000)

        assertEquals(NOW.plusSeconds(600), quiet.now.activeUntil)
    }

    @Test
    fun anEndPassedWhileTheDeviceSleptIsOffAtTheNextRead() = test { quiet ->
        dnd.until = NOW.plusSeconds(60)
        quiet.loadDnd()
        ahead = 3_600_000
        val gate = CompletableDeferred<Unit>()
        dnd.onGet = { gate.await() }

        quiet.loadDnd()

        assertNull("before the answer", quiet.now.activeUntil)
        gate.complete(Unit)
    }

    @Test
    fun aSlowSectionDoesNotHoldTheOtherBack() = test { quiet ->
        val gate = CompletableDeferred<Unit>()
        dnd.onGet = { gate.await() }
        hours.hours = serverHours()

        quiet.opened()

        assertEquals(setOf(1, 2), quiet.form.days)
        assertFalse(quiet.now.hoursLoading)
        assertTrue(quiet.now.dndLoading)
        gate.complete(Unit)
    }

    @Test
    fun anOlderReadNeverReplacesANewerOne() = test { quiet ->
        val gate = CompletableDeferred<Unit>()
        dnd.onGet = { gate.await() }
        hours.onGet = { gate.await() }
        hours.hours = serverHours(listOf(1))
        quiet.opened()
        dnd.until = NOW.plusSeconds(600)
        hours.hours = serverHours(listOf(5))
        dnd.onGet = {}
        hours.onGet = {}
        quiet.load()

        gate.complete(Unit)

        assertEquals(NOW.plusSeconds(600), quiet.now.activeUntil)
        assertEquals(setOf(5), quiet.form.days)
    }

    @Test
    fun aReadAskedBeforeAWriteIsDropped() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        val gate = CompletableDeferred<Unit>()
        dnd.onGet = { gate.await() }
        hours.onGet = { gate.await() }
        quiet.load()
        dnd.onGet = {}
        hours.onGet = {}

        quiet.setDnd(DndChoice.Until(NOW.plusSeconds(600)), BERLIN)
        quiet.editHours { it.copy(days = setOf(6)) }
        quiet.saveHours()
        gate.complete(Unit)

        assertEquals(NOW.plusSeconds(600), quiet.now.activeUntil)
        assertEquals(setOf(6), quiet.form.days)
        assertFalse(quiet.now.form!!.dirty)
        assertFalse(quiet.now.form!!.changedElsewhere)
    }

    @Test
    fun anOlderReadIsNotShownWhileTheWriteIsStillOut() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        val read = CompletableDeferred<Unit>()
        val write = CompletableDeferred<Unit>()
        dnd.onGet = { read.await() }
        hours.onGet = { read.await() }
        dnd.until = NOW.plusSeconds(60)
        hours.hours = serverHours(listOf(3))
        quiet.load()
        dnd.onGet = {}
        hours.onGet = {}
        dnd.onWrite = { write.await() }
        hours.onWrite = { write.await() }
        quiet.setDnd(DndChoice.Hour, BERLIN)
        quiet.saveHours()

        read.complete(Unit)

        assertNull(quiet.now.activeUntil)
        assertEquals(setOf(1, 2), quiet.form.days)
        write.complete(Unit)
    }

    /** The sign-in lock is held (another write, a push hook) while a read and then a write are asked. */
    @Test
    fun aReadAskedBeforeATapNeverCountsAsNewerThanItsWrite() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val quiet = quietTime(store, dnd, hours, Clock { NOW.toEpochMilli() + testScheduler.currentTime }, scope)
        quiet.opened()
        val lock = CompletableDeferred<Unit>()
        scope.launch { store.signIns.change { lock.await() } }
        dnd.presetEnd = NOW.plusSeconds(3600)
        val slow = CompletableDeferred<Unit>()
        dnd.onGet = { slow.await() }
        val answer = CompletableDeferred<Unit>()
        dnd.onWrite = { answer.await() }
        quiet.loadDnd()
        quiet.setDnd(DndChoice.Hour, BERLIN)
        lock.complete(Unit)
        answer.complete(Unit)
        dnd.onGet = {}

        slow.complete(Unit)

        assertEquals(dnd.until, quiet.now.dndUntil)
    }

    @Test
    fun anHoursReadAskedBeforeSaveNeverCountsAsNewerThanIt() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        hours.hours = serverHours()
        val quiet = quietTime(store, dnd, hours, Clock { NOW.toEpochMilli() + testScheduler.currentTime }, scope)
        quiet.opened()
        quiet.editHours { it.copy(days = setOf(6)) }
        val lock = CompletableDeferred<Unit>()
        scope.launch { store.signIns.change { lock.await() } }
        val slow = CompletableDeferred<Unit>()
        hours.onGet = { slow.await() }
        val answer = CompletableDeferred<Unit>()
        hours.onWrite = { answer.await() }
        quiet.loadHours()
        quiet.saveHours()
        lock.complete(Unit)
        answer.complete(Unit)
        hours.onGet = {}

        slow.complete(Unit)

        assertEquals(setOf(6), quiet.form.days)
        assertEquals(hours.hours!!.days.toSet(), quiet.form.days)
    }

    @Test
    fun aReadOvertakenByAWriteIsMadeAgain() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        val gate = CompletableDeferred<Unit>()
        dnd.onGet = { gate.await() }
        hours.onGet = { gate.await() }
        quiet.load()
        dnd.onGet = {}
        hours.onGet = {}

        quiet.setDnd(DndChoice.Hour, BERLIN)
        quiet.saveHours()

        assertEquals("one more read of each, after its write", 3 to 3, dnd.gets to hours.gets)
        gate.complete(Unit)
    }

    @Test
    fun newsNeedsAScreenAndGoesWithItsEnd() = test { quiet ->
        dnd.presetEnd = NOW.plusSeconds(3_600)
        quiet.setDnd(DndChoice.Hour, BERLIN)
        assertNull("no screen", quiet.now.dndNews)

        quiet.opened()
        quiet.setDnd(DndChoice.Hour, BERLIN)
        quiet.loadDnd()
        assertEquals("the same end", true, quiet.now.dndNews)
        dnd.until = NOW.plusSeconds(7_200)
        quiet.loadDnd()
        assertNull("another end", quiet.now.dndNews)

        dnd.presetEnd = NOW.plusSeconds(60)
        quiet.setDnd(DndChoice.Hour, BERLIN)
        assertEquals(true, quiet.now.dndNews)
        advanceTimeBy(61_000)
        assertNull("the end has passed", quiet.now.dndNews)
    }

    @Test
    fun aReadAskedDuringAWriteIsMadeAfterIt() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        val gate = CompletableDeferred<Unit>()
        dnd.afterWrite = { gate.await() }
        hours.afterWrite = { gate.await() }
        quiet.setDnd(DndChoice.Until(NOW.plusSeconds(600)), BERLIN)
        quiet.editHours { it.copy(days = setOf(6)) }
        quiet.saveHours()

        quiet.load()
        assertEquals("waits for the write", 1 to 1, dnd.gets to hours.gets)
        gate.complete(Unit)

        assertEquals(2 to 2, dnd.gets to hours.gets)
        assertFalse(quiet.now.changingDnd)
        assertFalse(quiet.now.saving)
    }

    @Test
    fun aRefreshDuringTheReadAfterALostAnswerWaitsForIt() = test { quiet ->
        quiet.opened()
        val gate = CompletableDeferred<Unit>()
        dnd.afterWrite = { throw SocketTimeoutException() }
        dnd.onGet = { gate.await() }
        quiet.setDnd(DndChoice.Until(NOW.plusSeconds(600)), BERLIN)

        quiet.loadDnd()
        assertEquals(2, dnd.gets)
        dnd.onGet = {}
        gate.complete(Unit)

        assertEquals(3, dnd.gets)
        assertFalse(quiet.now.changingDnd)
        assertNull(quiet.now.dndFailure)
    }

    @Test
    fun aWriteThatWorkedClearsItsOwnLoadErrorOnly() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        fun failBoth() {
            dnd.onGet = { throw UnknownHostException() }
            hours.onGet = { throw UnknownHostException() }
            quiet.load()
        }

        failBoth()
        quiet.setDnd(DndChoice.Hour, BERLIN)
        assertEquals(null to QuietTimeProblem.OFFLINE, quiet.now.dndProblem to quiet.now.hoursProblem)

        failBoth()
        quiet.saveHours()
        assertEquals(QuietTimeProblem.OFFLINE to null, quiet.now.dndProblem to quiet.now.hoursProblem)
    }

    @Test
    fun aLaterReadThatHidesTheSectionDoesNotConfirmALostClear() = test { quiet ->
        dnd.until = NOW.plusSeconds(600)
        quiet.opened()
        val gate = CompletableDeferred<Unit>()
        dnd.onWrite = { throw SocketTimeoutException() }
        dnd.onGet = { gate.await() }

        quiet.clearDnd()
        quiet.loadDnd()
        dnd.onGet = { throw httpError(403) }
        gate.complete(Unit)

        assertEquals(3, dnd.gets)
        assertFalse(quiet.now.dndLoaded)
        assertNull(quiet.now.dndNews)
        assertEquals(DndFailure.UNCONFIRMED, quiet.now.dndFailure)
    }

    @Test
    fun anEndThatCannotBeReadConfirmsNothingAfterALostChange() = test { quiet ->
        dnd.until = NOW.plusSeconds(600)
        quiet.opened()
        dnd.onWrite = { throw SocketTimeoutException() }
        dnd.onGet = { throw DateTimeException("next week") }

        quiet.clearDnd()
        assertEquals(DndFailure.UNCONFIRMED, quiet.now.dndFailure)
        assertNull(quiet.now.dndNews)

        quiet.setDnd(DndChoice.Hour, BERLIN)
        assertEquals(DndFailure.UNCONFIRMED, quiet.now.dndFailure)

        quiet.loadDnd()
        assertEquals("still nothing is known", DndFailure.UNCONFIRMED, quiet.now.dndFailure)

        dnd.onGet = {}
        quiet.loadDnd()
        assertNull(quiet.now.dndFailure)
    }

    @Test
    fun aSecondTapSendsNothing() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        val gate = CompletableDeferred<Unit>()
        dnd.onWrite = { gate.await() }
        hours.onWrite = { gate.await() }

        quiet.setDnd(DndChoice.Hour, BERLIN)
        quiet.setDnd(DndChoice.Morning, BERLIN)
        quiet.clearDnd()
        quiet.saveHours()
        quiet.saveHours()

        assertEquals(listOf(1, 0, 1), listOf(dnd.sets.size, dnd.clears, hours.sets.size))
        gate.complete(Unit)
    }

    @Test
    fun aFailedReloadKeepsWhatWasShown() = test { quiet ->
        dnd.until = NOW.plusSeconds(600)
        hours.hours = serverHours()
        quiet.opened()
        dnd.onGet = { throw UnknownHostException() }
        hours.onGet = { throw httpError(500) }

        quiet.load()

        assertEquals(NOW.plusSeconds(600), quiet.now.activeUntil)
        assertEquals(setOf(1, 2), quiet.form.days)
        assertEquals(QuietTimeProblem.OFFLINE, quiet.now.dndProblem)
        assertEquals(QuietTimeProblem.UNAVAILABLE, quiet.now.hoursProblem)
    }

    @Test
    fun forbiddenHidesOnlyItsSection() = test { quiet ->
        dnd.until = NOW.plusSeconds(600)
        hours.hours = serverHours()
        quiet.opened()
        hours.onGet = { throw httpError(403) }

        quiet.load()

        assertNull(quiet.now.form)
        assertEquals(QuietTimeProblem.GONE, quiet.now.hoursProblem)
        assertEquals(NOW.plusSeconds(600), quiet.now.activeUntil)

        hours.onGet = {}
        dnd.onGet = { throw httpError(404) }
        quiet.load()

        assertFalse(quiet.now.dndLoaded)
        assertNull(quiet.now.activeUntil)
        assertEquals(setOf(1, 2), quiet.form.days)
    }

    @Test
    fun aRefusedWriteHidesItsSectionUntilTheNextRead() = test { quiet ->
        dnd.until = NOW.plusSeconds(600)
        quiet.opened()
        dnd.onWrite = { throw httpError(403) }
        dnd.onGet = { throw UnknownHostException() }

        quiet.clearDnd()

        assertFalse(quiet.now.dndLoaded)
        assertEquals(DndFailure.GENERAL, quiet.now.dndFailure)

        hours.onWrite = { throw httpError(403) }
        hours.onGet = { throw UnknownHostException() }
        quiet.saveHours()

        assertNull(quiet.now.form)
    }

    @Test
    fun anAnswerWithTimesThatCannotBeReadIsNotTakenForSaved() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        val unreadable = object : app.mobile.api.apis.WorkHoursApi by hours {
            override suspend fun workHoursSet(workHoursSetRequest: app.mobile.api.models.WorkHoursSetRequest) =
                app.mobile.api.models.WorkHoursGet200Response(serverHours(start = "soon"))
        }
        val other = quietTime(store, dnd, unreadable, scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)))
        hours.hours = serverHours()
        other.screenOpened("s")
        other.loadHours()
        other.editHours { it.copy(days = setOf(6)) }

        other.saveHours()

        assertEquals(WorkHoursFailure.GENERAL, other.now.form!!.failure)
        assertEquals(setOf(6), other.form.days)
    }

    @Test
    fun theSignOutHookEmptiesTheValuesAtOnce() = test { quiet ->
        dnd.until = NOW.plusSeconds(600)
        hours.hours = serverHours()
        quiet.opened()

        store.signIns.change { quiet.onSignOut() }

        assertEquals(QuietTimeState(), quiet.now)
    }

    @Test
    fun theReadAfterALostDndChangeDecides() = test { quiet ->
        fun lose(choice: DndChoice?, stored: Instant?, before: Instant? = null): DndFailure? {
            dnd.until = before
            dnd.onWrite = {}
            dnd.afterWrite = {
                dnd.until = stored
                throw SocketTimeoutException()
            }
            quiet.loadDnd()
            if (choice == null) quiet.clearDnd() else quiet.setDnd(choice, BERLIN)
            return quiet.now.dndFailure
        }
        val half = NOW.plusSeconds(30 * 60)
        val hour = NOW.plusSeconds(60 * 60)
        val picked = NOW.plusSeconds(5_000)
        val before = NOW.plusSeconds(100)
        val other = NOW.plusSeconds(9_000)

        assertNull(lose(DndChoice.HalfHour, half.plusSeconds(90)))
        assertEquals(DndFailure.OFFLINE, lose(DndChoice.HalfHour, other))
        assertEquals(DndFailure.OFFLINE, lose(DndChoice.HalfHour, null))
        assertNull(lose(DndChoice.Until(picked), picked))
        assertEquals(DndFailure.OFFLINE, lose(DndChoice.Until(picked), before, before))
        assertEquals(DndFailure.UNCONFIRMED, lose(DndChoice.Until(NOW.minusSeconds(1)), null))
        assertNull(lose(DndChoice.Hour, hour.plusSeconds(90)))
        assertEquals(DndFailure.OFFLINE, lose(DndChoice.Hour, before, before))
        assertEquals(DndFailure.OFFLINE, lose(DndChoice.Hour, null))
        assertEquals(DndFailure.UNCONFIRMED, lose(DndChoice.Hour, other, before))
    }

    @Test
    fun morningIsOnlyExactlyNineOClock() = test { quiet ->
        quiet.opened()
        val nine = nextMorning(NOW, BERLIN)
        fun lose(stored: Instant, zone: ZoneId?): DndFailure? {
            dnd.until = null
            dnd.presetEnd = stored
            dnd.afterWrite = { throw SocketTimeoutException() }
            quiet.loadDnd()
            quiet.setDnd(DndChoice.Morning, zone)
            return quiet.now.dndFailure
        }

        assertEquals(Instant.parse("2026-12-11T08:00:00Z"), nine)
        assertNull(lose(nine, BERLIN))
        assertEquals("08:59 is not morning", DndFailure.UNCONFIRMED, lose(nine.minusSeconds(60), BERLIN))
        assertEquals(DndFailure.UNCONFIRMED, lose(nine, null))
    }

    @Test
    fun offIsDecidedByTheServersValue() = test { quiet ->
        dnd.until = NOW.plusSeconds(600)
        quiet.opened()
        // By this device's clock the end has passed; the server still has it.
        ahead = 3_600_000
        dnd.onWrite = { throw SocketTimeoutException() }

        quiet.clearDnd()

        assertEquals(DndFailure.OFFLINE, quiet.now.dndFailure)
        assertNull(quiet.now.dndNews)
    }

    @Test
    fun aLostAnswerThatCannotBeReadBackIsUnconfirmedUntilARead() = test { quiet ->
        quiet.opened()
        dnd.afterWrite = { throw httpError(502) }
        dnd.onGet = { throw httpError(500) }

        quiet.setDnd(DndChoice.Hour, BERLIN)
        assertEquals(DndFailure.UNCONFIRMED, quiet.now.dndFailure)

        dnd.onGet = {}
        quiet.loadDnd()
        assertNull(quiet.now.dndFailure)
    }

    @Test
    fun aRefusalAndARequestThatNeverLeftKeepTheirTexts() = test { quiet ->
        quiet.opened()
        fun fail(choice: DndChoice, error: Exception): DndFailure? {
            dnd.onWrite = { throw error }
            quiet.setDnd(choice, BERLIN)
            return quiet.now.dndFailure
        }
        dnd.onGet = { throw UnknownHostException() }

        assertEquals(DndFailure.UNTIL_IN_PAST, fail(DndChoice.Until(NOW), httpError(400, issue("dnd.until_in_past"))))
        assertEquals("the device's clock is wrong", DndFailure.GENERAL, fail(DndChoice.HalfHour, httpError(400, issue("dnd.until_in_past"))))
        assertEquals(DndFailure.UNTIL_TOO_FAR, fail(DndChoice.Until(NOW), httpError(400, issue("dnd.until_too_far"))))
        assertEquals(DndFailure.GENERAL, fail(DndChoice.Hour, httpError(429)))
        assertEquals(DndFailure.OFFLINE, fail(DndChoice.Hour, UnknownHostException()))
        assertEquals("a proxy gave up", DndFailure.UNCONFIRMED, fail(DndChoice.Hour, httpError(408)))
    }

    @Test
    fun whatIsDoneIsSaidOnceToTheVisitThatAsked() = test { quiet ->
        quiet.opened()
        dnd.presetEnd = NOW.plusSeconds(3_600)

        quiet.setDnd(DndChoice.Hour, BERLIN)
        assertEquals(true, quiet.now.dndNews)
        quiet.screenOpened("s")
        assertEquals("the same visit, after a rotation", true, quiet.now.dndNews)
        quiet.screenClosed("s")
        assertNull(quiet.now.dndNews)

        quiet.screenOpened("t")
        quiet.clearDnd()
        assertEquals(false, quiet.now.dndNews)
    }

    @Test
    fun aDndChangeOfAnOldVisitSettlesInSilence() = test { quiet ->
        quiet.opened()
        val gate = CompletableDeferred<Unit>()
        dnd.onWrite = {
            gate.await()
            throw httpError(500)
        }
        quiet.setDnd(DndChoice.Hour, BERLIN)
        quiet.screenClosed("s")
        quiet.screenOpened("t")

        gate.complete(Unit)

        assertNull(quiet.now.dndFailure)
        assertNull(quiet.now.dndNews)
        assertFalse(quiet.now.changingDnd)
    }

    @Test
    fun hoursAreSentSortedAndCheckedOnTheDevice() = test { quiet ->
        quiet.opened()
        assertEquals(WorkHoursForm(false, setOf(1, 2, 3, 4, 5), 540, 1080), quiet.form)

        quiet.editHours { it.copy(enabled = true, days = emptySet()) }
        quiet.saveHours()
        assertEquals(WorkHoursFailure.DAYS_REQUIRED, quiet.now.form!!.failure)
        quiet.editHours { it.copy(days = linkedSetOf(5, 1), end = 540) }
        quiet.saveHours()
        assertEquals(WorkHoursFailure.END_BEFORE_START, quiet.now.form!!.failure)
        assertTrue(hours.sets.isEmpty())

        quiet.editHours { it.copy(end = 600) }
        quiet.saveHours()

        val sent = hours.sets.single().workHours.value!!
        assertEquals(listOf(1, 5) to ("09:00" to "10:00"), sent.days to (sent.start to sent.end))
        assertTrue(quiet.now.form!!.saved)
    }

    @Test
    fun theTimesAreWrittenWithAsciiDigitsInAnyLanguage() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"))
            val sent = WorkHoursForm(true, setOf(1), 545, 1080).request().workHours.value!!
            assertEquals("09:05" to "18:00", sent.start to sent.end)
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun timesThatAreNotHHmmAreALoadFailureAndUnknownDaysAreDropped() = test { quiet ->
        listOf("9:00", "+9:00", "24:00", "09:60", "\u0660\u0669:00").forEach {
            hours.hours = serverHours(start = it)
            quiet.loadHours()
            assertNull(it, quiet.now.form)
            assertEquals(it, QuietTimeProblem.UNREADABLE, quiet.now.hoursProblem)
        }
        hours.hours = serverHours(listOf(9, 2, 0))

        quiet.loadHours()

        assertEquals(setOf(2), quiet.form.days)
        assertNull(quiet.now.hoursProblem)
    }

    @Test
    fun aSaveWithALostAnswerEndsWithARead() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        hours.afterWrite = { throw SocketTimeoutException() }
        quiet.editHours { it.copy(days = setOf(6)) }

        quiet.saveHours()

        assertTrue(quiet.now.form!!.saved)
        assertNull(quiet.now.form!!.failure)
        assertEquals(2, hours.gets)
    }

    @Test
    fun aSaveNobodyCanReadBackMayHaveBeenSaved() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        hours.onGet = { throw UnknownHostException() }
        fun save(error: Exception): WorkHoursFailure? {
            hours.onWrite = { throw error }
            quiet.editHours { it.copy(days = setOf(6)) }
            quiet.saveHours()
            return quiet.now.form!!.failure
        }

        assertEquals(WorkHoursFailure.UNCONFIRMED, save(SocketTimeoutException()))
        assertEquals(WorkHoursFailure.UNCONFIRMED, save(httpError(500)))
        assertEquals(WorkHoursFailure.UNCONFIRMED, save(IOException()))
        assertEquals(WorkHoursFailure.OFFLINE, save(UnknownHostException()))
        assertEquals(WorkHoursFailure.DAYS_REPEATED, save(httpError(400, issue("work_hours.days_repeated"))))
        assertEquals(WorkHoursFailure.END_BEFORE_START, save(httpError(400, issue("work_hours.end_before_start"))))
        assertEquals(WorkHoursFailure.GENERAL, save(httpError(429)))
    }

    @Test
    fun unsavedHoursStayUntilTheLastScreenCloses() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        quiet.editHours { it.copy(days = setOf(6)) }

        // A rotation: the same screen again, and it reads again.
        quiet.screenOpened("s")
        quiet.load()
        quiet.screenOpened("t")
        quiet.screenClosed("s")
        assertEquals(setOf(6), quiet.form.days)

        quiet.screenClosed("t")

        assertEquals(setOf(1, 2), quiet.form.days)
    }

    @Test
    fun aSaveThatOutlivesItsVisitIsSilent() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        val gate = CompletableDeferred<Unit>()
        hours.onWrite = { gate.await() }
        quiet.editHours { it.copy(days = setOf(6)) }
        quiet.saveHours()
        quiet.screenClosed("s")
        assertEquals("kept while the save is out", setOf(6), quiet.form.days)

        gate.complete(Unit)

        assertEquals(setOf(6), quiet.form.days)
        assertFalse(quiet.now.form!!.saved)
        assertFalse(quiet.now.saving)
    }

    @Test
    fun aFailureFoundWithoutAScreenIsSaidOnTheNextVisit() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        hours.onWrite = { throw SocketTimeoutException() }
        hours.onGet = { throw UnknownHostException() }
        quiet.editHours { it.copy(days = setOf(6)) }
        quiet.saveHours()
        quiet.screenClosed("s")
        hours.onGet = {}

        quiet.screenOpened("t")
        quiet.load()

        assertEquals(setOf(1, 2), quiet.form.days)
        assertNull("closing took the old failure with it", quiet.now.form!!.failure)
    }

    @Test
    fun anAnswerAfterSignOutChangesNothing() = test { quiet ->
        hours.hours = serverHours()
        quiet.opened()
        val gate = CompletableDeferred<Unit>()
        dnd.afterWrite = { gate.await() }
        hours.afterWrite = { gate.await() }
        dnd.onGet = { gate.await() }
        hours.onGet = { gate.await() }
        quiet.setDnd(DndChoice.Until(NOW.plusSeconds(600)), BERLIN)
        quiet.editHours { it.copy(days = setOf(6)) }
        quiet.saveHours()
        quiet.load()

        store.signIns.change {
            quiet.onSignOut()
            store.save(null)
        }
        store.save(Tokens("b1", "r2"))
        gate.complete(Unit)

        assertEquals(QuietTimeState(), quiet.now)
        assertEquals("nothing is read back for the old account", 1 to 1, dnd.gets to hours.gets)
    }

    @Test
    fun aSessionThatEndsByItselfTakesItsValuesAlong() = test { quiet ->
        dnd.until = NOW.plusSeconds(600)
        hours.hours = serverHours()
        quiet.opened()

        store.save(null)
        assertEquals(QuietTimeState(), quiet.now)
        store.save(Tokens("b1", "r2"))

        assertEquals(QuietTimeState(), quiet.now)
    }

    @Test
    fun signedOutNothingIsSent() = test { quiet ->
        store.save(null)

        quiet.load()
        quiet.setDnd(DndChoice.Hour, BERLIN)
        quiet.saveHours()

        assertEquals(listOf(0, 0, 0), listOf(dnd.gets, hours.gets, dnd.sets.size))
    }

    /** The app's own Retrofit and JSON, with canned answers: what is on the wire. */
    private class Wire(private val answer: (String) -> String) {
        val bodies = mutableListOf<String>()
        private val client = OkHttpClient.Builder().addInterceptor(
            Interceptor { chain ->
                val request = chain.request()
                request.body?.let { body -> bodies += Buffer().also(body::writeTo).readUtf8() }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(answer(request.url.encodedPath).toResponseBody("application/json".toMediaType())).build()
            },
        ).build()
        val retrofit = AppModule.publicRetrofit(AppConfiguration.Ready(AppEnvironment.DEV, "http://localhost"), client)
    }

    @Test
    fun theBodyCarriesALiteralNull() = runTest {
        val wire = Wire { """{"workHours":null}""" }

        wire.retrofit.create<WorkHoursApi>().workHoursSet(WorkHoursForm(false, setOf(1), 540, 600).request())

        assertEquals("""{"workHours":null}""", wire.bodies.single())
    }

    @Test
    fun anUnreadableEndIsOff() = runTest {
        var body = """{"until":"next week"}"""
        val wire = Wire { body }
        val api = wire.retrofit.create<DndApi>()
        val quiet = QuietTime(
            app.mobile.auth.SessionApi(api), app.mobile.auth.SessionApi(hours), store.signIns, Clock { 0 },
            CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        )
        quiet.loadDnd()
        quiet.state.first { it.dndLoaded }
        assertNull(quiet.state.value.dndUntil)
        assertNull(quiet.state.value.dndProblem)

        body = "<html>"
        quiet.loadDnd()
        assertEquals(QuietTimeProblem.UNREADABLE, quiet.state.first { it.dndProblem != null }.dndProblem)
    }
}

package app.mobile

import app.mobile.auth.Tokens
import app.mobile.data.Clock
import app.mobile.notifications.DndChoice
import app.mobile.notifications.QuietTime
import app.mobile.notifications.WorkHoursForm
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

private val NOW: Instant = Instant.parse("2026-12-10T12:00:00Z")

/** Reads, writes, edits and visits in any order, with answers held, lost and refused (UL-675). */
@OptIn(ExperimentalCoroutinesApi::class)
class QuietTimeRandomTest {
    @Test
    fun whateverTheOrderAFinalReadShowsWhatTheServerHas() = runTest {
        repeat(600) { seed ->
            val random = Random(seed)
            val store = MemoryTokenStore(Tokens("a1", "r1"))
            val dnd = FakeDndApi()
            val hours = FakeWorkHoursApi()
            val quiet = quietTime(store, dnd, hours, Clock { NOW.toEpochMilli() + testScheduler.currentTime }, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))
            val held = mutableListOf<CompletableDeferred<Unit>>()
            suspend fun hold() {
                if (random.nextInt(3) == 0) return
                CompletableDeferred<Unit>().also(held::add).await()
            }
            fun fail() {
                when (random.nextInt(8)) {
                    0 -> throw SocketTimeoutException()
                    1 -> throw httpError(500)
                }
            }
            val read: suspend () -> Unit = {
                hold()
                fail()
            }
            dnd.onGet = read
            hours.onGet = read
            val before: suspend () -> Unit = {
                hold()
                if (random.nextInt(8) == 0) throw httpError(listOf(400, 403, 500).random(random))
            }
            val after: suspend () -> Unit = {
                hold()
                fail()
            }
            dnd.onWrite = before
            dnd.afterWrite = after
            hours.onWrite = before
            hours.afterWrite = after
            quiet.screenOpened("s")
            // Edits and saves come from a screen that is up, as in the app.
            var up = true
            repeat(30) {
                when (random.nextInt(12)) {
                    0 -> quiet.load()
                    1 -> quiet.setDnd(DndChoice.Until(NOW.plusSeconds(600L + random.nextInt(100) * 300)), ZoneId.of("UTC"))
                    2 -> quiet.clearDnd()
                    3 -> if (up) quiet.editHours { it.copy(enabled = random.nextBoolean(), days = setOf(1 + random.nextInt(7))) }
                    4 -> if (up) quiet.saveHours()
                    5 -> quiet.screenClosed("s").also { up = false }
                    6 -> quiet.screenOpened("s").also { up = true }
                    7 -> dnd.until = NOW.plusSeconds(random.nextInt(1, 100) * 60L)
                    else -> if (held.isNotEmpty()) held.removeAt(random.nextInt(held.size)).complete(Unit)
                }
            }
            while (held.isNotEmpty()) held.removeAt(random.nextInt(held.size)).complete(Unit)
            dnd.onGet = {}
            hours.onGet = {}
            quiet.screenClosed("s")
            quiet.screenOpened("end")
            quiet.load()

            val state = quiet.state.value
            val say = "seed $seed"
            assertFalse(say, state.changingDnd || state.saving || state.dndLoading || state.hoursLoading)
            assertEquals(say, dnd.until, state.dndUntil)
            val stored = hours.hours?.let { WorkHoursForm(true, it.days.toSet(), app.mobile.notifications.minutesOf(it.start)!!, app.mobile.notifications.minutesOf(it.end)!!) }
            val form = state.form!!
            assertEquals(say, stored?.hours, form.form.hours)
            assertFalse(say, form.dirty || form.changedElsewhere)
        }
    }
}

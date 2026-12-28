package app.mobile

import app.mobile.auth.Tokens
import app.mobile.data.Clock
import app.mobile.notifications.DndChoice
import app.mobile.notifications.QuietTime
import app.mobile.notifications.WorkHoursForm
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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

    @Test
    fun whateverTheOrderWithABusySignInLockNothingIsLeftWrong() = runTest {
        var bad = 0
        val firsts = mutableListOf<String>()
        repeat(1500) { seed ->
            val r = Random(seed)
            val s = MemoryTokenStore(Tokens("a1", "r1"))
            val d = FakeDndApi(); val h = FakeWorkHoursApi(serverHours())
            val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
            val q = quietTime(s, d, h, Clock { NOW.toEpochMilli() + testScheduler.currentTime }, scope)
            val held = mutableListOf<CompletableDeferred<Unit>>()
            val base = testScheduler.currentTime
            d.presetEnd = NOW.plusMillis(base).plusSeconds(3600)
            suspend fun hook(errors: Boolean) {
                if (r.nextInt(3) > 0) CompletableDeferred<Unit>().also(held::add).await()
                if (errors) when (r.nextInt(9)) {
                    0 -> throw SocketTimeoutException(); 1 -> throw httpError(500); 2 -> throw httpError(429)
                    3 -> throw UnknownHostException(); 4 -> throw httpError(403)
                }
            }
            d.onGet = { hook(true) }; h.onGet = { hook(true) }
            d.onWrite = { hook(true) }; h.onWrite = { hook(true) }
            d.afterWrite = { hook(false); if (r.nextInt(3) == 0) throw SocketTimeoutException() }
            h.afterWrite = { hook(false); if (r.nextInt(3) == 0) throw httpError(502) }
            val log = StringBuilder()
            q.screenOpened("x"); q.load()
            repeat(25) {
                val e = r.nextInt(11); log.append(e).append(' ')
                when (e) {
                    0 -> q.load()
                    1 -> q.setDnd(DndChoice.Hour, ZoneId.of("Europe/Berlin"))
                    2 -> q.setDnd(DndChoice.Until(NOW.plusMillis(base).plusSeconds(600 + 600L * r.nextInt(9))), ZoneId.of("Europe/Berlin"))
                    3 -> q.clearDnd()
                    4 -> q.editHours { it.copy(enabled = true, days = setOf(1 + r.nextInt(7))) }
                    5 -> q.editHours { it.copy(enabled = !it.enabled) }
                    6 -> q.saveHours()
                    7, 8 -> if (held.isNotEmpty()) held.removeAt(r.nextInt(held.size)).complete(Unit)
                    9 -> { q.screenClosed("x"); q.screenOpened("x") }
                    10 -> { val g = CompletableDeferred<Unit>(); held += g; scope.launch { s.signIns.change { g.await() } } }
                }
            }
            var n = 0
            while (held.isNotEmpty()) { held.removeAt(r.nextInt(held.size)).complete(Unit); check(n++ < 500) { "loop" } }
            val st = q.state.value
            val errs = buildList {
                if (st.changingDnd || st.saving || st.dndLoading || st.hoursLoading) add("flag stuck $st")
                if (st.dndProblem == null && st.dndLoaded && st.dndFailure == null && st.dndUntil != d.until) add("dnd ${st.dndUntil} server ${d.until}")
                val f = st.form
                if (st.hoursProblem == null && f != null && f.failure == null && !f.dirty && !f.changedElsewhere && f.form.hours?.days != h.hours?.days?.toSet()) add("hours ${f.form} server ${h.hours} saved=${f.saved}")
                if (f != null && f.saved && f.form.hours?.days != h.hours?.days?.toSet()) add("SAVED lie")
            }
            if (errs.isNotEmpty()) { bad++; if (firsts.size < 4) firsts += "seed $seed: $errs | $log" }
        }
        assertEquals(firsts.joinToString("\n"), 0, bad)
    }
}

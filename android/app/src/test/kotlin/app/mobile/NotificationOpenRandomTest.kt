package app.mobile

import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Taps on rows, in any order with other wishes, a slow device and a screen that follows a switch late or not at all (UL-671). */
class NotificationOpenRandomTest {
    private var opened = 0
    private var failed = 0

    /** Another tap came while the switch of one waited for the screen. */
    private var overtaken = 0

    private fun scenario(seed: Int) = notificationScreens { screens ->
        val random = Random(seed)
        notifications.all += listOf(ServerNotification(5, "elsewhere"), ServerNotification(6, "elsewhere"))
        screens.model.reload()
        now()
        val log = mutableListOf<String>()
        // Writes held by a step: one left held turns a failed check into a test that never ends.
        val turns = mutableListOf<CompletableDeferred<Unit>>()
        // Where the reader is: what was opened or chosen last.
        var place = "team"
        var seen = 0
        fun settle() {
            while (seen < screens.opened.size) place = screens.opened[seen++].substringBefore(' ')
        }
        fun letGo() {
            turns.forEach { it.complete(Unit) }
            turns.clear()
            now()
        }
        try {
            repeat(30) {
                when (random.nextInt(15)) {
                    0, 1, 2, 3, 4 -> {
                        val n = random.nextInt(1, 7)
                        log += "tap $n"
                        if (random.nextInt(4) == 0) fail(if (n == 4) "card WEB-1" else "look", httpError(500))
                        screens.model.open(screens.row(n), screens.tab::openTask)
                        if (random.nextBoolean()) now()
                    }
                    5 -> {
                        log += "elsewhere"
                        screens.goElsewhere()
                    }
                    6 -> {
                        now()
                        settle()
                        val to = listOf("team", "other").filter { it != workspaceDao.hidden }.random(random)
                        log += "choose $to"
                        screens.goElsewhere()
                        place = to
                        scope.launch { workspaces.switchTo(to) }
                    }
                    7 -> {
                        log += "hold writes"
                        val turn = CompletableDeferred<Unit>()
                        turns += turn
                        scope.launch { tokens.signIns.bound { write { turn.await() } } }
                    }
                    8 -> {
                        log += "release writes"
                        letGo()
                    }
                    9 -> {
                        val wait = random.nextLong(0, 12_000)
                        log += "slow device $wait"
                        workspaceDao.onSlugOf = { delay(wait) }
                    }
                    10 -> {
                        log += "look held or free"
                        if ("look" in held) release("look") else held += "look"
                    }
                    11, 12 -> {
                        now()
                        settle()
                        // The screen shows what the reader has, and does not follow a switch.
                        val isStill = workspaceDao.hidden == null && turns.isEmpty() && current.slug.value == place
                        log += "screen ${if (isStill) "stands still" else "follows"}"
                        workspaceDao.hide(listOf("team", "other").single { it != place }.takeIf { isStill })
                    }
                    // A tap that switches on a screen that does not follow, and another that leads nowhere or somewhere.
                    13 -> if (workspaceDao.hidden == null && turns.isEmpty() && "look" !in held) {
                        now()
                        settle()
                        if (current.slug.value == place) {
                            log += "two taps on a screen that stands still"
                            val isHere = place == "team"
                            workspaceDao.onSlugOf = {}
                            workspaceDao.hide(if (isHere) "other" else "team")
                            screens.tap(if (isHere) 5 else 4)
                            if (current.slug.value != place) overtaken += 1
                            if (random.nextBoolean()) fail("look", httpError(500)) else workspaceDao.hide(null)
                            screens.tap(if (isHere) 6 else 1)
                            workspaceDao.hide(null)
                        }
                    }
                    else -> {
                        val wait = random.nextLong(1, 11_000)
                        log += "wait $wait"
                        later(wait)
                    }
                }
                settle()
            }
            workspaceDao.onSlugOf = {}
            release("look")
            letGo()
            later(90_000)
            workspaceDao.hide(null)
            later(90_000)
            settle()
            assertEquals("seed $seed $log opened ${screens.opened}", place, current.slug.value)
            assertTrue("seed $seed $log", screens.model.opening.value.let { it == null || it.hasFailed })
            val before = screens.opened.toList()
            later(600_000)
            assertEquals("seed $seed: nothing happens later", before, screens.opened)
            assertEquals(place, current.slug.value)
            opened += before.size
            if (screens.model.opening.value != null) failed += 1
        } finally {
            letGo()
        }
    }

    @Test
    fun `the reader ends where they went last`() {
        for (seed in 1001..1400) scenario(seed)
        assertTrue("$opened opened, $failed failed, $overtaken overtaken", opened > 400 && failed > 20 && overtaken > 40)
    }
}

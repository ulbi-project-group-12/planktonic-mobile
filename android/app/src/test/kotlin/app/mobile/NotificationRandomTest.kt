package app.mobile

import app.mobile.api.models.NotificationList200Response
import app.mobile.chats.ChannelAsk
import app.mobile.notifications.NotificationText
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException

/** The notification centre while the reader loses places and gets them back, in any order with the requests (UL-671). */
class NotificationRandomTest {
    private var named = 0
    private var hiddenRows = 0

    private fun scenario(seed: Int) = myWorkWorld {
        val random = Random(seed)
        notifications.pageSize = random.nextInt(2, 6)
        notifications.all += (5..12).map { if (it % 4 == 0) ServerNotification(it, task = listOf("WEB-1", "CORE-1").random(random)) else ServerNotification(it, listOf("general", "backend", "bob", "elsewhere").random(random)) }
        // By place: when its newest loss was heard. By row: when the newest answer that had it was asked for. Both by the app's own counter.
        val lostAt = mutableMapOf<String, Long>()
        val askedAt = mutableMapOf<String, Long>()
        val log = mutableListOf<String>()
        /** What the newest pages began with. */
        val tops = mutableSetOf<String>()
        onAnswer = { name, at, answer ->
            val code = (answer.exceptionOrNull() as? HttpException)?.response()?.errorBody()?.source()?.peek()?.readUtf8().orEmpty()
            log += "$at $name ${if (answer.isSuccess) "ok" else code}"
            if ("workspace.not_found" in code) lostAt["team"] = tasks.asking()
            if (name == "notifications" && answer.isSuccess) tops += "${(answer.getOrThrow() as NotificationList200Response).items.first().id}"
            if (name.startsWith("notifications") && answer.isSuccess) (answer.getOrThrow() as NotificationList200Response).items.forEach { askedAt["${it.id}"] = at }
        }
        /** No event has told of them yet: an answer may, or nothing. */
        val untold = mutableSetOf<Int>()
        pause = { delay(random.nextLong(0, 40)) }

        fun check() {
            val rows = center.list.value.rows ?: return
            assertEquals("seed $seed: no doubles", rows.size, rows.distinctBy { it.id }.size)
            assertEquals("seed $seed: in order", rows.sortedByDescending { it.createdAt }.map { it.id }, rows.map { it.id })
            // No gaps: what is here is all of the server's from the first to the last, but for what only an event could have told.
            val numbers = rows.map { it.id.takeLast(4).toInt(16) }
            assertEquals("seed $seed: no gaps", emptySet<Int>(), (numbers.last()..numbers.first()).toSet() - numbers.toSet() - untold)
            assertTrue("seed $seed: nothing newer is left out", rows.first().id in tops)
            for (row in rows) {
                val place = row.place
                if (place == null) {
                    hiddenRows += 1
                    continue
                }
                named += 1
                val channel = place.channelId?.let { id -> (projectOf.keys + "elsewhere").first { "${idOf(it)}" == id } }
                val losses = listOfNotNull(lostAt[place.slug], channel?.let(lostAt::get), (place.projectKey ?: channel?.let(projectOf::get))?.let(lostAt::get))
                assertTrue("seed $seed: ${row.text} was lost at $losses, and asked for at ${askedAt[row.id]}\n${log.takeLast(40).joinToString("\n")}", losses.all { it < askedAt.getValue(row.id) })
            }
        }

        var next = 13
        center.open()
        repeat(60) {
            when (random.nextInt(17)) {
                0, 1 -> center.open()
                2, 3 -> center.loadOlder()
                4 -> center.close()
                5 -> {
                    val key = listOf("WEB", "CORE").random(random)
                    if (!joined.remove(key)) joined += key else lostAt[key] = tasks.asking()
                    hearProject(key, isAdded = key in joined)
                }
                6 -> listOf("general", "backend", "bob").random(random).let { name ->
                    if (hidden.remove(name)) return@let
                    hidden += name
                    if (random.nextBoolean()) {
                        lostAt[name] = tasks.asking()
                        hearRemoved(name)
                    } else {
                        lostAt[name] = tasks.asking()
                        messages.noteRefused("${idOf(name)}", ChannelAsk.Press)
                    }
                }
                7 -> isMember = !isMember
                8 -> readChats()
                9 -> disconnect()
                10 -> scope.launch { connect() }
                11 -> fail("notifications", listOf(httpError(500), httpError(429), httpError(404, ""), java.io.IOException("offline")).random(random))
                12 -> fail("notifications older", httpError(500))
                // A connect while the server lets no first page through, and the reader asks for an older one.
                14 -> {
                    fail("notifications", httpError(429))
                    center.open()
                    later(100)
                    scope.launch { connect() }
                    later(random.nextLong(100, 1_990))
                    held += "notifications older"
                    center.loadOlder()
                    later(random.nextLong(1, 2_500))
                    release("notifications older")
                }
                13 -> notifications.all += ServerNotification(next.also { untold += it; next += 1 }, listOf("general", "backend", "bob", "elsewhere").random(random))
                // The event is written now and arrives later: what was lost meanwhile it must not name.
                15, 16 -> {
                    val n = next++
                    untold += n
                    notifications.all += ServerNotification(n, listOf("general", "backend", "bob", "elsewhere").random(random))
                    val writtenAt = tasks.asking()
                    val event = notifications.news(n)
                    val id = "${notificationId(n)}"
                    scope.launch {
                        delay(random.nextLong(0, 60))
                        // A row that an answer has brought is not replaced.
                        if (id !in askedAt) askedAt[id] = writtenAt
                        tops += id
                        sync.onEvent("notification:new", event)
                        untold -= n
                    }
                }
            }
            now()
            check()
            // Long enough for the rows of before a connect to go, now and then.
            if (random.nextInt(8) == 0) {
                later(2_100)
                check()
            }
            repeat(random.nextInt(1, 5)) {
                later(random.nextLong(1, 40))
                check()
            }
        }
        // All is well again: the centre tells what the server does.
        failures.clear()
        isMember = true
        joined += setOf("WEB", "CORE")
        hidden.clear()
        connect()
        later(1_200_000)
        center.open()
        later(1_000)
        repeat(30) {
            center.loadOlder()
            later(1_000)
        }
        val expected = notifications.all.sortedByDescending { it.n }.map { it.task ?: if (it.channel == "bob") "mention in direct" else "mention in ${it.channel}" }
        assertEquals("seed $seed\n${log.takeLast(40).joinToString("\n")}", expected, told())
        assertTrue(center.list.value.rows!!.none { it.text == NotificationText.Other })
    }

    @Test
    fun `nothing that was lost is named before a later answer names it`() {
        for (seed in 1001..1400) scenario(seed)
        assertTrue("$named named, $hiddenRows hidden", named > 10_000 && hiddenRows > 5_000)
    }
}

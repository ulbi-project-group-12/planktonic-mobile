package app.mobile

import app.mobile.realtime.ConnectionState
import kotlin.random.Random
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bell and what shows as read against a model of the server (UL-1005): events that cross and get lost, slow, failed and lost answers, a second device,
 * connections that break, notifications that are committed late. Whatever the order was, the number and the rows end at the server's.
 */
class NotificationReadRandomTest {
    private var ended = 0
    private var failedLists = 0
    private var readRows = 0

    private fun scenario(seed: Int) = myWorkWorld {
        val random = Random(seed)
        val server = notifications
        server.pageSize = random.nextInt(2, 6)
        server.all.clear()
        server.all += (1..8).map { ServerNotification(it, listOf("general", "backend", "bob").random(random), isRead = random.nextInt(3) == 0) }
        val log = mutableListOf<String>()
        var next = 9

        /** Numbers that have their time and are not committed yet. */
        val uncommitted = mutableListOf<Int>()
        server.clock = { createdAt(next - 1) }
        var connection = 1
        var isUp = true
        server.publish = { name, payload ->
            val sent = connection
            // Now and then twice, the second time much later.
            for (latest in if (random.nextInt(4) == 0) listOf(400L, 8_000L) else listOf(400L)) if (isUp) scope.launch {
                delay(random.nextLong(0, latest))
                if (isUp && connection == sent) sync.onEvent(name, payload).also { log += "heard $name $payload" }
            }
        }
        pause = { delay(random.nextLong(0, 300)) }
        server.isLost = { random.nextInt(8) == 0 }
        // The first is of before the connect of this world.
        val numbers = mutableSetOf(4)
        var isLooking = true
        val tapped = mutableSetOf<Int>()
        var hasLate = false
        var unknown = 0

        fun time() = test.testScheduler.currentTime

        /** When the reader last did something, or had the answer to it. */
        var actedAt = time()
        var refusals = 0
        var pausedUntil = 0L
        onAnswer = { name, _, answer ->
            log += "$name ${answer.getOrNull() ?: answer.exceptionOrNull()}"
            if (name.startsWith("read")) actedAt = time()
            // What the reader asked for may wait for the end of that pause.
            if ((answer.exceptionOrNull() as? retrofit2.HttpException)?.code() == 429) pausedUntil = maxOf(pausedUntil, time() + (10_000L shl refusals++).coerceAtMost(300_000) + 1_500)
        }
        val wrong = mutableListOf<String>()
        server.mostCounting = 0
        server.onCount = {
            if (server.mostCounting > 1) wrong += "two requests for the number at one time"
            if (!isUp && time() > maxOf(actedAt + 1_500, pausedUntil)) wrong += "the number was asked for without a connection"
        }

        /** As the client does: a drop ends the catch-up, and nobody hears of a connection after it. */
        var connecting: Job? = null
        suspend fun connectUntilLost() {
            sync.onState(ConnectionState.SYNCING)
            runCatching { sync.onConnected() }
            currentCoroutineContext().ensureActive()
            sync.onState(ConnectionState.CONNECTED)
        }
        fun lose() {
            isUp = false
            connection += 1
            connecting?.cancel()
            disconnect()
        }

        fun check() {
            assertEquals("seed $seed\n${log.takeLast(20).joinToString("\n")}", emptyList<String>(), wrong)
            numbers += server.unread
            center.unread.value?.let { assertTrue("seed $seed: $it is none of the server's numbers", it in numbers) }
            if (hasLate) return
            for (row in center.list.value.rows.orEmpty().filter { !it.isUnread }) {
                val n = row.id.takeLast(4).toInt(16)
                readRows += 1
                assertTrue("seed $seed: $n shows as read\n${log.takeLast(20).joinToString("\n")}", n in tapped || server.all.first { it.n == n }.isRead)
            }
        }

        fun commit(n: Int) {
            server.all += ServerNotification(n, listOf("general", "backend", "bob").random(random))
            server.publish("notification:new", server.news(n))
        }
        /** The other device: at once, and heard as any other reading. */
        fun elsewhere(numbers: List<Int>, name: kotlinx.serialization.json.JsonObject) {
            if (numbers.isEmpty()) return
            server.all.replaceAll { if (it.n in numbers) it.copy(isRead = true) else it }
            server.publish("notification:read", name)
        }

        center.open()
        repeat(60) {
            when (random.nextInt(21).also { if (it in listOf(5, 6, 7, 8, 11, 12)) actedAt = time() }) {
                0, 1, 2 -> commit(next++)
                3 -> uncommitted += next++
                4 -> uncommitted.removeFirstOrNull()?.let { hasLate = true; commit(it) }
                5, 6, 7 -> center.list.value.rows?.filter { it.isUnread }?.randomOrNull(random)?.let { tapped += it.id.takeLast(4).toInt(16); center.markRead(it.id) }
                8 -> center.readAll()
                9 -> server.all.filter { !it.isRead }.randomOrNull(random)?.let { elsewhere(listOf(it.n), server.readOne(it.n)) }
                10 -> server.clock().let { upTo -> elsewhere(server.all.filter { !it.isRead }.map { it.n }, server.readAllAt(upTo)) }
                11 -> center.retryRead()
                12 -> if (random.nextBoolean()) center.open().also { isLooking = true } else center.loadOlder()
                13 -> if (random.nextInt(3) == 0) center.close().also { isLooking = false }
                14 -> {
                    lose()
                }
                15 -> if (!isUp) {
                    // The server has the socket before the catch-up begins.
                    isUp = true
                    connecting = scope.launch { connectUntilLost() }
                }
                16 -> fail(listOf("unread", "read", "read all", "notifications", "notifications older").random(random), listOf(httpError(500), httpError(429), java.io.IOException("offline")).random(random))
                17 -> later(random.nextLong(500, 20_000))
                // Long ago, and not here.
                18 -> if (random.nextInt(6) == 0) repeat(1_001) { sync.onEvent("notification:read", server.readOne(100_000 + unknown++)) }
                19 -> fail("unread", httpError(500), httpError(500))
                // The connection goes while a retry waits.
                20 -> if (isUp) {
                    fail("unread", httpError(500))
                    commit(next++)
                    later(1_000)
                    lose()
                    later(15_000)
                }
            }
            now()
            check()
            repeat(random.nextInt(1, 4)) {
                later(random.nextLong(1, 250))
                check()
            }
        }
        // The last of it arrives. Nobody touches the phone any more.
        server.isLost = { false }
        failures.clear()
        if (!isUp) {
            isUp = true
            connecting = scope.launch { connectUntilLost() }
        }
        later(1_200_000)
        check()
        val story = "seed $seed\n${log.takeLast(40).joinToString("\n")}"
        assertEquals(story, server.unread, center.unread.value)
        val state = center.list.value
        assertFalse(story, state.isReadingAll)
        fun expected(count: Int) = server.all.sortedByDescending { it.n }.take(count).map { it.n to !it.isRead }
        fun shown() = center.list.value.rows!!.map { it.id.takeLast(4).toInt(16) to it.isUnread }
        if (state.failed) failedLists += 1 else if (state.rows != null && isLooking) {
            ended += 1
            assertEquals(story, expected(state.rows!!.size), shown())
        }
        val before = asked.size
        later(HOUR)
        assertEquals("seed $seed: all is known, and nothing is asked", before, asked.size)
        center.open()
        later(5_000)
        assertEquals(story, expected(shown().size), shown())
        assertEquals(story, server.unread, center.unread.value)
    }

    @Test
    fun `the number and the rows end at the server's in every order`() {
        for (seed in 1..600) scenario(seed)
        assertTrue("$ended ended on screen, $failedLists failed, $readRows read", ended > 200 && readRows > 10_000)
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}

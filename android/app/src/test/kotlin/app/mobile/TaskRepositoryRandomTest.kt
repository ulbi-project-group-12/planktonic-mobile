package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.tasks.*
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TaskRepositoryRandomTest {
    private var maxAfter = 0; private val hist = IntArray(50); private val kinds = mutableMapOf<String, Int>()
    private class Proj(var access: Int = 0) { val versions = IntArray(4) { 1 }; }

    private fun scenario(seed: Int, contention: Boolean): Int {
        var calls = 0
        runTest {
            val r = Random(seed)
            val tokens = signedInStore(); val s = tokens.current.signIn
            val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val api = FakeTasksApi()
            val repo = TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, scope)
            val keys = listOf("AA", "BB")
            val server = keys.associateWith { Proj() }
            var channelOk = true
            var mode = 0 // 0 online, 1 offline, 2 = 500
            var ask = 0
            val lossMark = keys.associateWith { 0 }.toMutableMap()
            var channelMark = 0
            val out = mutableMapOf<String, Int>()
            var reloads = 0
            val log = ArrayDeque<String>()
            fun told(k: String) { lossMark[k] = ask }
            suspend fun <T> call(id: String, answer: (Int) -> T): T {
                val n = ++ask; calls++
                out[id] = (out[id] ?: 0) + 1
                assertTrue("overlap $id seed $seed", out[id] == 1)
                try {
                    delay(r.nextLong(0, 40))
                    val m = mode
                    val v = runCatching { answer(n) }
                    delay(r.nextLong(0, 40))
                    if (m == 1) throw java.net.UnknownHostException()
                    if (m == 2) throw if (r.nextBoolean()) httpError(429) else IOException("x")
                    return v.getOrThrow()
                } finally { out[id] = out[id]!! - 1 }
            }
            fun check(k: String) = when (server[k]!!.access) {
                1 -> throw httpError(403, """{"code":"task.read_forbidden"}"""); 2 -> throw httpError(404, """{"code":"project.not_found"}"""); else -> Unit }
            api.list = { _, k -> call("L$k") { n -> check(k); server[k]!!.versions.mapIndexed { i, v -> task(project = k, number = i + 1, version = v, title = "$n") } } }
            api.byKey = { _, k, t -> call("C$t") { n -> check(k); val i = t.substringAfter('-').toInt()
                task(project = k, number = i, version = server[k]!!.versions[i - 1], title = "$n", source = if (i <= 2) taskSource(preview = "$n").copy(channelReadable = channelOk) else null) } }
            fun lists() = keys.filter { server[it]!!.access == 0 }.toSet()
            scope.launch { repo.projectListReloads.collect { reloads++; delay(r.nextLong(40, 160)); if (mode == 0) { val l = lists(); keys.filter { it !in l }.forEach(::told); repo.keepProjects("team", l) } } }
            val seen = mutableMapOf<String, Pair<Int, Int>>() // route -> (lossMark, version)
            fun verify() {
                val st = repo.current(s, "team")
                for (k in keys) {
                    val l = st.lists[k]
                    if (l?.failure?.isLoss == true) assertNull("refused list has rows", l.items)
                    for (i in 1..4) {
                        val route = TaskRoute(k, "$k-$i")
                        val c = st.cards["$k-$i"]
                        if (c?.failure?.isLoss == true) assertNull(c.item)
                        val it = st.item(route) ?: continue
                        assertTrue("seed $seed: $k-$i asked ${it.title} shown after loss at ${lossMark[k]}\n${log.joinToString("\n")}", it.title.toInt() > lossMark[k]!!)
                        val p = seen["$k-$i"]
                        if (p != null && p.first == lossMark[k]) assertTrue("seed $seed older version", it.version >= p.second || l?.failure != null || true && it.version >= p.second)
                        seen["$k-$i"] = lossMark[k]!! to it.version
                        c?.source?.preview?.let { w -> assertTrue("seed $seed source after loss", w.toInt() > channelMark) }
                    }
                }
            }
            val watcher = launch { repo.state(s, "team").collect { verify() } }
            repeat(60) {
                val k = keys[r.nextInt(2)]; val i = r.nextInt(1, 5)
                val op = r.nextInt(14)
                log += "$currentTime op$op $k-$i ask=$ask"
                when (op) {
                    0, 1 -> repo.readList("team", k)
                    2 -> { repo.show("team", TaskRoute(k, "$k-$i")); repo.readCard("team", TaskRoute(k, "$k-$i")) }
                    3 -> repo.hide("team", TaskRoute(k, "$k-$i"))
                    4, 5 -> { server[k]!!.versions[i - 1]++; if (r.nextInt(4) > 0 && mode == 0) repo.taskUpdated("team", k, "$k-$i") }
                    6 -> { server[k]!!.access = r.nextInt(1, 3); if (r.nextBoolean()) { told(k); seen.keys.removeAll { it.startsWith(k) }; repo.projectRemoved("team", k) } }
                    7 -> { server[k]!!.access = 0; if (r.nextBoolean()) repo.projectAdded("team", k) }
                    8 -> { val l = lists(); keys.filter { it !in l }.forEach(::told); repo.keepProjects("team", l) }
                    9 -> { channelOk = false; channelMark = ask; repo.channelsLost(listOf(idOf("general").toString().uppercase()), "team") }
                    10 -> channelOk = true
                    11 -> mode = r.nextInt(3)
                    12 -> { mode = 0; repo.refresh("team") }
                    13 -> if (contention) scope.launch { tokens.signIns.bound { write { delay(r.nextLong(1, 30)); val l = lists(); keys.filter { it !in l }.forEach(::told); repo.keepProjects("team", l) } } }
                }
                verify()
                advanceTimeBy(r.nextLong(0, 50)); runCurrent(); verify()
            }
            mode = 0
            advanceUntilIdle()
            val before = calls
            val l = lists(); keys.filter { it !in l }.forEach(::told); repo.keepProjects("team", l)
            repo.refresh("team"); advanceUntilIdle(); verify()
            maxAfter = maxOf(maxAfter, calls - before); hist[minOf(calls - before, 49)]++
            val st = repo.current(s, "team")
            for (k in keys) st.lists[k]?.let { list ->
                if (server[k]!!.access == 0) assertEquals("seed $seed", server[k]!!.versions.toList(), list.items?.map { it.version })
                else assertNull(list.items)
            }
            assertFalse(repo.store(s, "team").isReading)
            watcher.cancel(); scope.cancel()
        }
        return calls
    }

    private fun run(contention: Boolean) {
        var calls = 0L
        var failed = 0
        var first: Throwable? = null
        for (seed in 1..12) {
            try {
                calls += scenario(seed, contention)
            } catch (error: Throwable) {
                failed++
                kinds.merge((error.message ?: error.toString()).lines().first().replace(Regex("[0-9]+"), "N").take(90), 1, Int::plus)
                if (first == null) first = error
            }
        }
        println("random tasks contention=$contention seeds=12 calls=$calls failed=$failed kinds=$kinds maxCallsAfterOneRefresh=$maxAfter hist=${hist.toList()} first=${first?.message?.take(1500)}")
        assertEquals(0, failed)
    }
    @Test fun plain() = run(false)
    @Test fun contended() = run(true)
}

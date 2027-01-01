package app.mobile

import app.mobile.api.models.MentionListMine200Response
import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.api.models.TaskListMine200ResponseInner
import app.mobile.tasks.TaskRoute
import java.net.UnknownHostException
import kotlin.random.Random
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.HttpException

/** "My work" while the reader comes and goes, in the workspace, its projects and its channels, and any request is out (UL-661). */
class MyWorkRandomTest {
    /** What was heard of one place, by the moments of the app's own counter. */
    private class Gate(private val always: Boolean = false) {
        var admitted = 0L
        var heard = 0L
        var isClosed = false

        fun refuse(at: Long, now: Long) {
            // It counts from when it was heard, also when the reader was let in by something asked later.
            heard = now
            if (!always && !isClosed && at <= admitted) return
            isClosed = true
        }

        fun admit(at: Long) {
            admitted = maxOf(admitted, at)
            if (at > heard) isClosed = false
        }
    }

    private class Model {
        val workspace = Gate(always = true)
        val projects = listOf("WEB", "CORE").associateWith { Gate() }
        val channels = listOf("general", "backend", "bob").associateWith { 0L }.toMutableMap()
        var listedAt = 0L

        /** The rows of the last answer about the tasks, by key, and when that was asked for. */
        var tasks: Pair<Long, Map<String, String>> = 0L to emptyMap()

        /** By number of the mention, each text the server gave, and when it was last asked for. */
        val mentions = mutableMapOf<Int, MutableMap<String, Long>>()
        val deleted = mutableSetOf<Int>()

        /** The newest text that was on screen: none older comes after it. */
        val versions = mutableMapOf<Int, Int>()
    }

    private val seen = mutableMapOf<String, Int>()

    private fun scenario(seed: Int, isAdminSeed: Boolean = seed % 3 == 0) = myWorkWorld(connected = seed % 2 == 0) {
        val random = Random(seed)
        isAdmin = isAdminSeed
        pageSize = random.nextInt(1, 5)
        mentions += (4..9).map { ServerMention(it, listOf("general", "backend", "bob").random(random), "v0 $it", isReply = it % 3 == 0) }
        var model = Model()
        var account = 0
        val log = mutableListOf<String>()
        fun fail(text: String): Nothing = throw AssertionError("seed $seed: $text\n${log.takeLast(70).joinToString("\n")}")
        // Requests of an account that is gone tell the app nothing.
        val owners = mutableMapOf<Long, Int>()
        onAnswer = { name, at, answer ->
            val now = tasks.asking()
            val error = answer.exceptionOrNull()
            log += "$at..$now $name ${error?.let { (it as? HttpException)?.response()?.errorBody()?.source()?.peek()?.readUtf8() ?: "$it" } ?: "ok"}"
            val code = (error as? HttpException)?.takeIf { it.code() in setOf(403, 404) }?.response()?.errorBody()?.source()?.peek()?.readUtf8().orEmpty()
            fun ofProject(key: String) = if ("\"code\"" in code && "auth." !in code) model.projects.getValue(key).refuse(at, now) else if (error == null) model.projects.getValue(key).admit(at) else Unit
            when {
                owners.any { (from, _) -> from > at } -> Unit
                "workspace.not_found" in code -> model.workspace.refuse(at, now)
                "channel.not_found" in code -> model.channels[name.substringAfter(' ')] = now
                name == "projects" && error == null && at >= model.listedAt -> {
                    model.listedAt = at
                    @Suppress("UNCHECKED_CAST")
                    val joined = (answer.getOrThrow() as List<ProjectList200ResponseInner>).filter { it.canCreateChannel }.map { it.key }
                    model.workspace.admit(at)
                    for ((key, gate) in model.projects) if (key in joined) gate.admit(at) else gate.refuse(at, now)
                }
                name.startsWith("tasks ") -> ofProject(name.substringAfter(' '))
                // They let nobody in.
                name.startsWith("choices ") -> if (error != null) ofProject(name.substringAfter(' '))
                name.startsWith("card ") -> ofProject(name.substringAfter(' ').substringBefore('-'))
                name == "mine" && error == null -> {
                    @Suppress("UNCHECKED_CAST")
                    val rows = answer.getOrThrow() as List<TaskListMine200ResponseInner>
                    model.tasks = at to rows.associate { it.key to it.title }
                    model.workspace.admit(at)
                    rows.map { it.project.key }.toSet().forEach { model.projects.getValue(it).admit(at) }
                }
                name.startsWith("mentions") && error == null -> (answer.getOrThrow() as MentionListMine200Response).items.forEach {
                    val n = it.message.excerpt.substringAfterLast(' ').toInt()
                    model.mentions.getOrPut(n, ::mutableMapOf)[it.message.excerpt] = at
                }
            }
        }
        pause = { delay(random.nextLong(0, 60)) }

        fun check() {
            seen.merge(if (keys() == null) "no tasks" else if (keys()!!.isEmpty()) "empty tasks" else "tasks", 1, Int::plus)
            seen.merge(if (numbers() == null) "no mentions" else if (numbers()!!.isEmpty()) "empty mentions" else "mentions", 1, Int::plus)
            val (askedAt, rows) = model.tasks
            for (task in mine?.items.orEmpty()) {
                val heard = maxOf(model.workspace.heard, model.projects.getValue(task.projectKey).heard)
                if (rows[task.key] != task.title) fail("${task.key} '${task.title}' is not of the last answer $rows")
                if (askedAt <= heard) fail("${task.key} shows, asked at $askedAt, lost at $heard")
            }
            for (mention in list?.mentions.orEmpty()) {
                val n = mention.excerpt.substringAfterLast(' ').toInt()
                val channel = mentions.first { it.n == n }.channel
                val heard = maxOf(model.workspace.heard, model.channels.getValue(channel), projectOf[channel]?.let { model.projects.getValue(it).heard } ?: 0)
                val at = model.mentions[n]?.get(mention.excerpt) ?: fail("nobody gave '${mention.excerpt}'")
                if (at <= heard) fail("mention $n of $channel shows, asked at $at, lost at $heard")
                if (n in model.deleted) fail("mention $n was deleted")
                val version = mention.excerpt.substringBefore(' ').removePrefix("v").toIntOrNull() ?: 0
                if (version < (model.versions[n] ?: 0)) fail("mention $n shows v$version after v${model.versions[n]}")
                model.versions[n] = version
            }
            if (list?.mentions.orEmpty().distinctBy { it.id }.size != list?.mentions.orEmpty().size) fail("a mention twice")
        }

        var isShown = false
        var here = "team"
        var version = 0
        repeat(random.nextInt(20, 60)) {
            val step = random.nextInt(26)
            log += "-- step $step"
            when (step) {
                0 -> isMember = !isMember
                1, 2 -> listOf("WEB", "CORE").random(random).let { key ->
                    val isAdded = key !in joined
                    if (isAdded) joined += key else joined -= key
                    if (random.nextBoolean()) {
                        if (!isAdded) model.projects.getValue(key).refuse(tasks.asking(), tasks.asking())
                        hearProject(key, isAdded)
                    }
                }
                3, 4 -> projectOf.keys.random(random).let { name ->
                    if (hidden.remove(name)) return@let
                    hidden += name
                    if (random.nextBoolean()) {
                        model.channels[name] = tasks.asking()
                        hearRemoved(name)
                    }
                }
                5, 6 -> mentions.random(random).let { one ->
                    if (one.isDeleted) return@let
                    val isDeletion = random.nextInt(3) == 0
                    // Everybody in the channel hears it.
                    if (isDeletion) model.deleted += one.n
                    change(one.n) { if (isDeletion) it.copy(isDeleted = true) else it.copy(text = "v${++version} ${it.n}") }
                }
                7 -> tasksOf[random.nextInt(tasksOf.size)].let { one -> tasksOf[tasksOf.indexOf(one)] = one.copy(title = "title ${++version}") }.also { hearTask("WEB-1") }
                8 -> trouble = listOf({ UnknownHostException() }, { httpError(503) }, { bareError(404) }, { bareError(403) }, { httpError(403, """{"code":"auth.email_not_verified"}""") }).random(random)
                9, 10 -> trouble = null
                11 -> fail(listOf("mine", "mentions", "mentions older").random(random), httpError(429))
                12 -> tasks.readMine(here)
                13 -> mentioned.openList(here).also { isShown = true }
                14, 15 -> mentioned.loadOlder()
                16 -> tasks.readCard(here.takeIf { it == "team" } ?: return@repeat, TaskRoute("WEB", "WEB-1"))
                17 -> if (random.nextInt(3) == 0) tasks.readChoices(here.takeIf { it == "team" } ?: return@repeat, "WEB") else tasks.readList(here.takeIf { it == "team" } ?: return@repeat, "CORE")
                18 -> scope.launchCatching { conversations.refresh("team") }
                19 -> scope.launchCatching { conversations.members("team") }
                20 -> scope.launchCatching { messages.refreshLatest("${idOf(projectOf.keys.random(random))}") }
                21, 22 -> if (isShown) leave().also { isShown = false } else if (here == "team") appear().also { isShown = true }
                23 -> if (random.nextBoolean()) scope.launchCatching { connect() } else disconnect()
                24 -> {
                    here = if (here == "team") "other" else "team"
                    visit(here, isShown)
                }
                25 -> if (random.nextInt(3) == 0) {
                    signOut()
                    model = Model()
                    owners[tasks.asking()] = ++account
                    if (keys() != null || numbers() != null) fail("something is left after the sign-out")
                    signIn("next $account")
                    here = "team"
                    visit(here, isShown = false)
                    isShown = false
                }
            }
            now()
            repeat(random.nextInt(0, 5)) {
                check()
                later(random.nextLong(1, 50))
            }
            check()
        }
        // All is quiet, and the reader is let in everywhere.
        log += "-- the end"
        trouble = null
        failures.clear()
        isMember = true
        joined += listOf("WEB", "CORE")
        hidden.clear()
        if (here != "team") visit("team", isShown = false)
        appear()
        later(1_000)
        disconnect()
        scope.launchCatching { connect() }
        repeat(60) {
            later(60_000)
            check()
        }
        val calm = asked.count { it.name == "mine" || it.name.startsWith("mentions") }
        repeat(8) { mentioned.loadOlder().also { later(1_000) } }
        val older = asked.count { it.name.startsWith("mentions") }
        if (keys() != tasksOf.map { it.key }) fail("the tasks are ${keys()}, ${mine?.failure}, refused ${tasks.current(signIn, "team").isRefused}")
        assertEquals("seed $seed", tasksOf.map { it.title }, mine!!.items!!.map { it.title })
        if (numbers() != readable().map { it.n }) fail("the mentions are ${numbers()} and not ${readable().map { it.n }}: $list")
        assertEquals("seed $seed", readable().map { it.text }, list!!.mentions!!.map { it.excerpt })
        if (mine!!.loading || list!!.loading || mine!!.failure != null || list!!.failed) fail("still at work")
        later(3_600_000)
        assertEquals("seed $seed reads by itself", older, asked.count { it.name.startsWith("mentions") })
        if (calm > 700) fail("$calm requests")
        seen.merge("most requests", calm, ::maxOf)
    }

    @Test
    fun `what shows was asked for after every loss, and all comes back`() {
        val from = System.getenv("MY_WORK_SEED")?.toInt() ?: 1
        val count = System.getenv("MY_WORK_SEEDS")?.toInt() ?: 100
        for (seed in from until from + count) scenario(seed)
        println("my work: $seen")
    }
}

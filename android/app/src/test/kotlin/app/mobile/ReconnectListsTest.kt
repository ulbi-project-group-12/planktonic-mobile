package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.api.models.ChannelListMembers200Response
import app.mobile.api.models.ChannelListMembers200ResponseMembersInner
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelMembers
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.FrameSocketFactory
import app.mobile.realtime.ListTrust
import app.mobile.realtime.RealtimeClient
import app.mobile.realtime.RealtimeHandler
import app.mobile.realtime.UnconfirmedRows
import app.mobile.tasks.TaskRoute
import app.mobile.ui.chats.ChannelMembersViewModel
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val LIMIT = UnconfirmedRows.LIMIT_MS

/** All lists of a workspace on screen at once, over the real repositories and the real realtime handler. */
class ReconnectWorld(val world: MyWorkWorld, val screens: NotificationScreens) {
    private val api = FakeChannelsApi().apply {
        invites = { world.answerOf("invitations") { emptyList() } }
        roster = {
            world.answerOf("roster") {
                if (!world.mayRead("general")) throw noChannel()
                ChannelListMembers200Response(canInvite = true, inviteCandidates = emptyList(), members = listOf(ChannelListMembers200ResponseMembersInner(canRemove = false, name = "Ada", role = "ADMIN", userId = idOf("user:Ada"))))
            }
        }
    }
    val members = ChannelMembersViewModel(
        ChannelMembers(SessionApi(api), world.tokens.signIns, AppConfiguration.Ready(AppEnvironment.PROD, "https://app.example.com")),
        world.conversations, world.tokens.signIns, world.messages.closedChannels,
    )

    private fun project(key: String) = world.tasks.current(world.signIn, "team").lists[key]?.items?.map { it.key }

    /** What each list names, in words that have the channel or the project in them; null without rows. */
    val lists: Map<String, () -> List<String>?> = mapOf(
        "my tasks" to { world.keys() },
        "mentions" to { world.list?.mentions?.map { it.excerpt } },
        "notifications" to { world.told() },
        "tasks of a project" to { project("WEB") },
        "projects" to { screens.tab.ui.value.projects?.map { it.name.uppercase() }?.ifEmpty { null } },
        "channels" to { screens.chats.list.value?.takeIf { it.trust == ListTrust.SHOWN }?.sections?.flatMap { it.rows }?.map { it.name } },
        "members" to { members.state.value.roster?.people?.map { "general ${it.name}" } },
    )

    /** The requests that each of them waits for. */
    val reads = mapOf(
        "my tasks" to "mine", "mentions" to "mentions", "notifications" to "notifications", "tasks of a project" to "tasks WEB", "projects" to "projects",
        "channels" to "directs", "members" to "roster",
    )

    fun shown() = lists.filterValues { !it().isNullOrEmpty() }.keys

    /** Those that say that they could not be read. */
    private val failed: Map<String, () -> Boolean> = mapOf(
        "my tasks" to { world.mine?.failure != null }, "mentions" to { world.list!!.failed }, "notifications" to { world.center.list.value.failed },
        "tasks of a project" to { world.tasks.current(world.signIn, "team").lists["WEB"]?.failure != null }, "projects" to { screens.tab.ui.value.projectsFailed },
        "channels" to { screens.chats.list.value?.trust == ListTrust.FAILED }, "members" to { members.state.value.failed },
    )

    /** Without rows and without a word on that. */
    fun silent() = lists.keys - shown() - failed.filterValues { it() }.keys

    fun end() = members.viewModelScope.cancel()
}

/** The lists are loaded, and the connection is up. */
fun reconnectWorld(test: suspend MyWorkWorld.(ReconnectWorld) -> Unit) = notificationScreens { screens ->
    val lists = ReconnectWorld(this, screens)
    val watching = scope.launch { screens.chats.list.collect {} }
    try {
        lists.members.start("team", "${idOf("general")}", isPrivate = false)
        tasks.readList("team", "WEB")
        appear()
        later(10_000)
        assertEquals(lists.lists.keys, lists.shown())
        test(lists)
    } finally {
        watching.cancel()
        lists.end()
        now()
    }
}

/** The real client of the connection over sockets that the test answers for. */
private class RealConnection(scope: CoroutineScope, handler: RealtimeHandler) {
    val sockets = mutableListOf<FakeFrameSocket>()
    val client = RealtimeClient("wss://app.example.com", FrameSocketFactory { FakeFrameSocket().also { sockets += it } }, FakeRealtimeAuth(), handler, Random(1))
    private val running = scope.launch { client.run() }

    fun accept() = sockets.last().accept()

    fun lose() = sockets.last().frames.close()

    fun end() = running.cancel()
}

/** What the lists show after a connect (UL-1122): what was missed is unknown, a lost access too. */
class ReconnectListsTest {
    private val kinds = mapOf<String, () -> Throwable>("500" to { httpError(500) }, "network" to { IOException("no route") }, "timeout" to { SocketTimeoutException("timeout") })

    @Test
    fun `no list keeps its old rows when the reread of a connect fails`() {
        val table = mutableListOf<String>()
        for ((name, failure) in kinds) {
            val kept = mutableMapOf<String, List<String>?>()
            reconnectWorld { lists ->
                disconnect()
                joined -= "WEB"
                hidden += "general"
                trouble = failure
                later(60_000)
                assertEquals("without a connection they stay", lists.lists.keys, lists.shown())
                connect()
                later(1)
                lists.lists.forEach { (list, rows) -> kept[list] = rows() }
                // Each says so, and can be asked again.
                assertTrue(mine!!.failure != null && !mine!!.loading)
                assertTrue(list!!.failed && !list!!.loading)
                assertTrue(center.list.value.failed)
                assertTrue(tasks.current(signIn, "team").lists.getValue("WEB").failure != null)
                assertTrue(lists.screens.tab.ui.value.projectsFailed)
                assertEquals(ListTrust.FAILED, lists.screens.chats.list.value!!.trust)
                assertTrue(lists.members.state.value.failed)
            }
            savedWorld {
                set(1, on = true)
                openList()
                disconnect()
                server.readable -= CHANNEL
                repeat(9) { server.failures += failure() }
                connect()
                later(1)
                kept["saved"] = bodies()
                assertTrue(list!!.failed && !list!!.loading)
            }
            pinWorld({ server.set(1, on = true) }) {
                assertEquals(listOf(1L), shown())
                disconnect()
                server.failure = failure
                connect()
                later(1)
                kept["pinned"] = bodies()
                assertTrue(state!!.failed && !state!!.loading)
            }
            kept.filterValues { !it.isNullOrEmpty() }.forEach { (list, rows) -> table += "$list after $name: $rows" }
        }
        assertEquals("", table.sorted().joinToString("\n"))
    }

    @Test
    fun `saved and pinned messages that were read again stay`() {
        savedWorld {
            set(1, on = true)
            openList()
            disconnect()
            connect()
            later(3 * LIMIT)
            assertEquals(listOf("m1"), bodies())
            // A read that takes too long, and its answer.
            disconnect()
            server.holds = true
            connect()
            later(LIMIT - 1)
            assertEquals(listOf("m1"), bodies())
            later(1)
            assertNull(bodies())
            server.holds = false
            answerAll()
            assertEquals(listOf("m1"), bodies())
        }
        pinWorld({ server.set(1, on = true) }) {
            disconnect()
            connect()
            later(3 * LIMIT)
            assertEquals(listOf("m1"), bodies())
            disconnect()
            server.holds = true
            connect()
            later(LIMIT - 1)
            assertEquals(listOf("m1"), bodies())
            later(1)
            assertNull(bodies())
            server.holds = false
            server.asked.indices.forEach(::answer)
            now()
            assertEquals(listOf("m1"), bodies())
        }
    }

    /** The reads of the catch-up end with the connection, and nobody else tells that they failed. */
    @Test
    fun `a connection that is lost during its catch-up leaves no list loading`() {
        for (name in listOf("projects", "directs", "channels CORE")) reconnectWorld { lists ->
            held += lists.reads.values + name
            disconnect()
            val connection = RealConnection(scope, sync)
            now()
            connection.accept()
            later(LIMIT)
            assertEquals(ListTrust.AWAITED, lists.screens.chats.list.value!!.trust)
            connection.lose()
            connection.end()
            disconnect()
            assertEquals(ListTrust.FAILED, lists.screens.chats.list.value!!.trust)
            assertEquals(true to emptyList<Any>(), lists.screens.tab.ui.value.let { it.projectsFailed to it.projects })
            // The others have reads of their own, which outlive it.
            trouble = { IOException("no route") }
            held.toList().forEach { fail(it, IOException("no route")); release(it) }
            later(1)
            assertEquals(name, emptySet<String>(), lists.silent())
            trouble = null
            failures.clear()
            val asked = count("directs")
            lists.screens.chats.refresh()
            later(1)
            assertEquals("a pull asks", asked + 1, count("directs"))
            assertTrue(setOf("channels", "projects").all { it in lists.shown() })
        }
    }

    /** It may never come. */
    @Test
    fun `tasks do not wait for a read of before the connect`() = reconnectWorld { lists ->
        held += listOf("mine", "tasks WEB")
        tasks.readMine("team")
        tasks.readList("team", "WEB")
        now()
        disconnect()
        held.clear()
        connect()
        later(LIMIT)
        assertEquals(lists.lists.keys, lists.shown())
    }

    /** The connect comes as the answer of before it is being taken in: too late to stop that read, and it says nothing all the same. */
    @Test
    fun `an answer that meets the connect neither confirms tasks nor takes them`() {
        for (name in listOf("mine", "tasks WEB")) for (isFailed in listOf(false, true)) reconnectWorld { _ ->
            val rows = { if (name == "mine") keys() else tasks.current(signIn, "team").lists.getValue("WEB").items?.map { it.key } }
            tasks.disconnected()
            if (isFailed) fail(name, httpError(500))
            onAnswer = { answered, _, _ ->
                if (answered == name) {
                    onAnswer = { _, _, _ -> }
                    held += name
                    tasks.connected()
                }
            }
            if (name == "mine") tasks.readMine("team") else tasks.readList("team", "WEB")
            later(LIMIT - 1)
            assertTrue("$name failed $isFailed", !rows().isNullOrEmpty())
            later(1)
            assertNull("$name failed $isFailed", rows())
            release(name)
            assertTrue("$name failed $isFailed", !rows().isNullOrEmpty())
        }
    }

    /** Its projects are hidden meanwhile: the choice is the same after it. */
    @Test
    fun `a slow connect reads the tasks of the chosen project once`() = reconnectWorld { lists ->
        val tab = lists.screens.tab
        tab.pickProject("WEB")
        later(1)
        held += "projects"
        disconnect()
        val asked = count("tasks WEB")
        connectAside()
        later(LIMIT)
        assertNull(tab.ui.value.projects)
        release("projects")
        later(1)
        assertEquals("WEB", tab.ui.value.selectedProject)
        assertEquals(asked + 1, count("tasks WEB"))
        // "Try again" in place of the projects brings the tasks too.
        trouble = { httpError(500) }
        disconnect()
        connect()
        later(1)
        trouble = null
        tab.refresh()
        later(1)
        assertNotNull(tasks.current(signIn, "team").lists.getValue("WEB").items)
    }

    /** The catch-up waits for something, and the test goes on. */
    private fun MyWorkWorld.connectAside() {
        scope.launch {
            sync.onState(ConnectionState.SYNCING)
            runCatching { sync.onConnected() }
            sync.onState(ConnectionState.CONNECTED)
        }
        now()
    }

    /** Wanted again while it is out, and refused. A press goes out at once all the same. */
    @Test
    fun `tasks that the server wants to rest are not read again before its time`() {
        for (isPressed in listOf(false, true)) reconnectWorld { _ ->
            held += listOf("mine", "tasks WEB")
            for (name in held) fail(name, httpError(429, """{"retryAfterMs":30000}"""))
            tasks.readMine("team")
            tasks.readList("team", "WEB")
            now()
            val asked = listOf(count("mine"), count("tasks WEB"))
            hearTask("WEB-1")
            tasks.readMine("team")
            release("mine")
            release("tasks WEB")
            later(1)
            fun more() = listOf(count("mine"), count("tasks WEB")).zip(asked, Int::minus)
            assertEquals(listOf(0, 0), more())
            assertTrue("it can be asked for", mine!!.failure != null && !mine!!.loading)
            if (isPressed) {
                tasks.readMine("team")
                tasks.readList("team", "WEB")
                now()
                assertEquals(listOf(1, 1), more())
                assertTrue(!keys().isNullOrEmpty())
            }
            later(30_000 - 2)
            assertEquals(if (isPressed) listOf(1, 1) else listOf(0, 0), more())
            later(1)
            assertEquals(listOf(1, 1), more())
            assertTrue(!keys().isNullOrEmpty())
            assertNotNull(tasks.current(signIn, "team").lists.getValue("WEB").items)
        }
    }

    /** The time was of the answer before: the next one is as good as any. */
    @Test
    fun `a rest that is over holds back no later read`() = reconnectWorld { _ ->
        fail("mine", httpError(429, """{"retryAfterMs":30000}"""))
        tasks.readMine("team")
        now()
        failures.clear()
        held += "mine"
        tasks.readMine("team")
        now()
        val asked = count("mine")
        tasks.readMine("team")
        release("mine")
        assertEquals(asked + 1, count("mine"))
        assertTrue(!keys().isNullOrEmpty())
    }

    /** What is wanted again while it is out waits too. */
    @Test
    fun `a card and the choices of a form wait for the time of the server`() = reconnectWorld { _ ->
        val route = app.mobile.tasks.TaskRoute.of("WEB", "WEB-1")
        for ((name, read) in listOf<Pair<String, () -> Unit>>("card WEB-1" to { tasks.readCard("team", route) }, "choices WEB" to { tasks.readChoices("team", "WEB") })) {
            // The choices are two reads.
            val asked = if (name == "card WEB-1") 1 else 2
            held += name
            repeat(asked) { fail(name, httpError(429, """{"retryAfterMs":30000}""")) }
            read()
            now()
            assertEquals(name, asked, count(name))
            read()
            release(name)
            later(29_999)
            assertEquals(name, asked, count(name))
            later(1)
            assertEquals(name, asked * 2, count(name))
        }
    }

    /** The connect reads only what is on screen; an answer that it made worthless has one after it all the same. */
    @Test
    fun `a list that was left during its read is read again`() = myWorkWorld {
        appear()
        held += "mine"
        tasks.readMine("team")
        now()
        leave()
        disconnect()
        val asked = count("mine")
        connect()
        assertNull("nobody looks", keys())
        release("mine")
        later(1)
        assertEquals(asked + 1, count("mine"))
        assertTrue(!keys().isNullOrEmpty() && !mine!!.loading)
    }

    /** The connect comes before the job of the read has had a thread: nothing of that job ever runs. */
    @Test
    fun `a read that a connect meets before it began is made by the next`() = reconnectWorld { _ ->
        for ((name, read, rows) in listOf<Triple<String, () -> Unit, () -> List<Any>?>>(
            Triple("mine", { tasks.readMine("team") }, { mine?.items }),
            Triple("tasks WEB", { tasks.readList("team", "WEB") }, { tasks.current(signIn, "team").lists["WEB"]?.items }),
        )) {
            disconnect()
            read()
            connect()
            later(60_000)
            assertTrue("$name after the connect", !rows().isNullOrEmpty())
            val asked = count(name)
            read()
            later(1)
            assertEquals("$name when it is asked for again", asked + 1, count(name))
            disconnect()
            connect()
            later(60_000)
            assertTrue("$name after one more connect", !rows().isNullOrEmpty())
        }
    }

    @Test
    fun `a read of before the connect that fails late takes nothing`() = reconnectWorld { lists ->
        held += listOf("tasks WEB", "mine")
        fail("tasks WEB", httpError(500))
        fail("mine", httpError(500))
        tasks.readList("team", "WEB")
        tasks.readMine("team")
        now()
        disconnect()
        connect()
        releaseFirst("tasks WEB")
        releaseFirst("mine")
        later(LIMIT - 1)
        assertEquals(lists.lists.keys, lists.shown())
        release("tasks WEB")
        release("mine")
        later(2 * LIMIT)
        assertEquals(lists.lists.keys, lists.shown())
    }

    @Test
    fun `tasks that were first read without a connection go with a failed read too`() = myWorkWorld {
        disconnect()
        signOut()
        signIn("next")
        appear()
        assertTrue(!keys().isNullOrEmpty())
        fail("mine", httpError(500))
        tasks.readMine("team")
        now()
        assertNull(keys())
    }

    /** During a pause of the server only what the reader asks for goes out. */
    @Test
    fun `an older page does not stand alone`() {
        myWorkWorld {
            pageSize = 2
            appear()
            fail("mentions", httpError(429))
            mentioned.openList("team")
            now()
            disconnect()
            connect()
            assertEquals(listOf(3, 2), numbers())
            held += "mentions older"
            mentioned.loadOlder()
            later(LIMIT)
            assertEquals(1, count("mentions older"))
            assertNull(numbers())
            release("mentions older")
            assertNull(numbers())
            later(60_000)
            assertEquals(listOf(3, 2), numbers())
        }
        savedWorld {
            server.pageSize = 2
            (1L..3L).forEach { set(it, on = true) }
            openList()
            server.failures += httpError(429, """{"retryAfterMs":20000}""")
            openList()
            disconnect()
            connect()
            assertEquals(listOf("m3", "m2"), bodies())
            hold()
            saved.loadOlder()
            later(LIMIT)
            assertEquals("list older", server.names().last())
            assertNull(bodies())
            answerAll()
            assertNull(bodies())
            later(60_000)
            assertEquals(listOf("m3", "m2"), bodies())
        }
    }

    @Test
    fun `the next account does not wait for the connect of the last one`() = reconnectWorld { _ ->
        held += "projects"
        val connecting = scope.launch { connect() }
        now()
        val trust = mutableListOf<ListTrust>()
        val watching = scope.launch { conversations.observeList("other").collect { trust += it.trust } }
        now()
        assertEquals(listOf(ListTrust.AWAITED), trust)
        connecting.cancel()
        signOut()
        signIn("other")
        assertEquals(ListTrust.SHOWN, trust.last())
        watching.cancel()
    }

    @Test
    fun `a read that takes too long takes the rows, and its answer brings the new ones`() {
        for (name in listOf("mine", "mentions", "notifications", "tasks WEB", "projects", "directs", "roster")) reconnectWorld { lists ->
            val list = lists.reads.entries.first { it.value == name }.key
            val rows = lists.lists.getValue(list)
            val before = rows()
            disconnect()
            held += name
            val connecting = scope.launch { connect() }
            now()
            later(LIMIT - 1)
            assertEquals(name, before, rows())
            later(1)
            assertNull(name, rows()?.ifEmpty { null })
            release(name)
            later(1)
            assertEquals(name, before, rows())
            connecting.cancel()
        }
    }

    /** The time runs from the server's yes, whatever the catch-up waits for, and a list does not wait for the catch-up with its own read. */
    @Test
    fun `a catch-up that hangs does not keep the rows`() {
        for (hanging in listOf("projects", "directs", "channels CORE")) for (isAnswered in listOf(true, false)) reconnectWorld { lists ->
            val name = "$hanging, answered: $isAnswered"
            disconnect()
            hidden += "general"
            joined -= "WEB"
            held += hanging
            if (!isAnswered) held += lists.reads.values
            val connection = RealConnection(scope, sync)
            now()
            connection.accept()
            now()
            assertEquals(name, ConnectionState.SYNCING, connection.client.state.value)
            later(LIMIT - 1)
            if (!isAnswered) assertEquals(name, lists.lists.keys, lists.shown())
            if (isAnswered) assertEquals(name, listOf(listOf("CORE-1"), listOf("bob 3", "backend 2")), listOf(keys(), list!!.mentions!!.map { it.excerpt }))
            later(1)
            lists.lists.forEach { (list, rows) -> assertTrue("$name: $list has ${rows()}", rows().orEmpty().none { "general" in it || "WEB" in it }) }
            if (!isAnswered) assertEquals(name, emptySet<String>(), lists.shown())
            connection.end()
        }
    }

    @Test
    fun `a catch-up that hangs does not keep saved and pinned messages`() {
        suspend fun check(api: FakeWorkspaceApi, scope: CoroutineScope, handler: RealtimeHandler, later: (Long) -> Unit, bodies: () -> List<String>?, answer: () -> Unit) {
            val gate = CompletableDeferred<Unit>()
            api.projects = { gate.await(); emptyList() }
            val connection = RealConnection(scope, handler)
            later(1)
            connection.accept()
            later(0)
            later(LIMIT - 1)
            assertEquals(ConnectionState.SYNCING, connection.client.state.value)
            assertEquals(listOf("m1"), bodies())
            later(1)
            assertNull(bodies())
            answer()
            later(1)
            assertEquals("the catch-up is not waited for", listOf("m1"), bodies())
            assertEquals(ConnectionState.SYNCING, connection.client.state.value)
            connection.end()
        }
        savedWorld {
            set(1, on = true)
            openList()
            disconnect()
            server.holds = true
            check(workspaceApi, scope, sync, ::later, { bodies() }, ::answerAll)
        }
        pinWorld({ server.set(1, on = true) }) {
            disconnect()
            server.holds = true
            check(workspaceApi, scope, sync, ::later, { bodies() }) {
                server.holds = false
                server.asked.indices.forEach(::answer)
            }
        }
    }

    @Test
    fun `a connection that is lost during its catch-up gives no new time`() = reconnectWorld { lists ->
        disconnect()
        held += lists.reads.values
        val connection = RealConnection(scope, sync)
        now()
        connection.accept()
        later(100)
        connection.lose()
        now()
        // The client's own pause before the next try.
        later(1_600)
        assertEquals(2, connection.sockets.size)
        connection.accept()
        later(LIMIT - 1_701)
        assertEquals(lists.lists.keys, lists.shown())
        later(1)
        assertEquals(emptySet<String>(), lists.shown())
        connection.end()
    }

    /** Not even for Room, which the catch-up asks first. */
    @Test
    fun `the time runs before the catch-up has done anything`() = reconnectWorld { lists ->
        disconnect()
        held += lists.reads.values
        sync.onState(ConnectionState.SYNCING)
        later(LIMIT - 1)
        assertEquals(lists.lists.keys, lists.shown())
        later(1)
        assertEquals(emptySet<String>(), lists.shown())
    }

    /** Without a screen that would read it on its own. */
    @Test
    fun `a workspace that opens during the connect is read`() = myWorkWorld {
        var reads = 0
        val mine = tasksApi.mine
        tasksApi.mine = { slug -> if (slug == "other") reads++; mine(slug) }
        tasks.showMine("other", true)
        now()
        disconnect()
        val connects = conversations.connects.value.count
        val asked = reads
        sync.onState(ConnectionState.SYNCING)
        current.set("other")
        runCatching { sync.onConnected() }
        sync.onState(ConnectionState.CONNECTED)
        now()
        assertEquals("one connect", connects + 1, conversations.connects.value.count)
        assertEquals(asked + 1, reads)
        assertEquals(ListTrust.SHOWN, conversations.observeList("other").first().trust)
    }

    /** The workspace is not known at the connect, and is found [after] it: the time has run since the connect. */
    private fun unknownAtFirst(after: Long, check: suspend MyWorkWorld.(trust: suspend () -> ListTrust) -> Unit) = reconnectWorld { lists ->
        conversations.refresh("other")
        assertNotNull(projects.observe(signIn, "other").first())
        disconnect()
        val rows = workspaceDao.rows.value
        workspaceDao.rows.value = emptyList()
        now()
        held += lists.reads.values
        val asked = count("tasks WEB")
        val connection = RealConnection(scope, sync)
        now()
        connection.accept()
        now()
        later(after)
        workspaceDao.rows.value = rows
        now()
        assertTrue("its tasks are read once it is known", count("tasks WEB") > asked)
        // The time is for the one on screen alone.
        assertEquals(ListTrust.AWAITED, conversations.observeList("other").first().trust)
        assertNull(projects.observe(signIn, "other").first())
        check { conversations.observeList("team").first().trust }
        connection.end()
    }

    @Test
    fun `the time runs from the connect also while the workspace is not known`() {
        unknownAtFirst(500) { trust ->
            assertEquals(ListTrust.SHOWN, trust())
            later(LIMIT - 501)
            assertEquals(ListTrust.SHOWN, trust())
            assertNotNull(tasks.current(signIn, "team").lists.getValue("WEB").items)
            later(1)
            assertEquals(ListTrust.AWAITED, trust())
            assertNull(projects.observe(signIn, "team").first())
            assertNull(tasks.current(signIn, "team").lists.getValue("WEB").items)
        }
        unknownAtFirst(LIMIT + 1) { trust ->
            assertEquals("it gets no time of its own", ListTrust.AWAITED, trust())
            assertNull(tasks.current(signIn, "team").lists.getValue("WEB").items)
        }
    }

    @Test
    fun `a connect before Room has said which workspace is open counts too`() = reconnectWorld { _ ->
        disconnect()
        val rows = workspaceDao.rows.value
        workspaceDao.rows.value = emptyList()
        now()
        val connects = conversations.connects.value.count
        val asked = count("tasks WEB")
        sync.onState(ConnectionState.SYNCING)
        workspaceDao.rows.value = rows
        runCatching { sync.onConnected() }
        now()
        assertEquals(connects + 1, conversations.connects.value.count)
        assertEquals("whoever hears first which one it is", asked + 1, count("tasks WEB"))
    }

    /** The catch-up has not begun, and nothing of it tells the connect. */
    @Test
    fun `a connect before the workspace is known takes the old chats without its catch-up`() = reconnectWorld { lists ->
        disconnect()
        val rows = workspaceDao.rows.value
        workspaceDao.rows.value = emptyList()
        now()
        held += lists.reads.values
        sync.onState(ConnectionState.SYNCING)
        now()
        workspaceDao.rows.value = rows
        later(LIMIT - 1)
        assertEquals(ListTrust.SHOWN, conversations.observeList("team").first().trust)
        later(1)
        assertEquals(ListTrust.AWAITED, conversations.observeList("team").first().trust)
        assertTrue("channels" !in lists.shown())
    }

    /** A connection that is over has nobody to read for. */
    @Test
    fun `a workspace that is known after the connection was lost is not read`() = reconnectWorld { lists ->
        disconnect()
        val rows = workspaceDao.rows.value
        workspaceDao.rows.value = emptyList()
        now()
        sync.onState(ConnectionState.SYNCING)
        disconnect()
        val asked = count("tasks WEB")
        workspaceDao.rows.value = rows
        later(1)
        assertEquals(asked, count("tasks WEB"))
        assertTrue("tasks of a project" in lists.shown())
    }

    @Test
    fun `connects one after another share the time of the first`() = reconnectWorld { lists ->
        held += lists.reads.values
        // The chats and what is read with them never come: a connection that is not through with that is lost again.
        repeat(3) {
            disconnect()
            sync.onState(ConnectionState.SYNCING)
            val connecting = scope.launch { sync.onConnected() }
            sync.onState(ConnectionState.CONNECTED)
            now()
            assertEquals(lists.lists.keys, lists.shown())
            later(600)
            connecting.cancel()
        }
        later(LIMIT - 1_800 - 1)
        assertEquals(lists.lists.keys, lists.shown())
        later(1)
        assertEquals(emptySet<String>(), lists.shown())
    }

    @Test
    fun `a short break with good reads changes nothing on screen`() = reconnectWorld { lists ->
        val gaps = mutableListOf<String>()
        val before = lists.lists.mapValues { it.value() }
        fun look() = lists.lists.forEach { (list, rows) -> if (rows() != before[list]) gaps += "$list: ${rows()}" }
        pause = { delay(150); look() }
        val watching = listOf(
            scope.launch { lists.screens.chats.list.collect { look() } }, scope.launch { lists.screens.tab.ui.collect { look() } }, scope.launch { lists.members.state.collect { look() } },
            scope.launch { mentioned.list.collect { look() } }, scope.launch { center.list.collect { look() } },
        )
        repeat(3) {
            disconnect()
            later(3_000)
            connect()
            later(200)
        }
        later(10_000)
        assertEquals(emptyList<String>(), gaps)
        watching.forEach(Job::cancel)
        pause = {}
    }

    @Test
    fun `no event and no answer from before the connect brings the rows back`() = reconnectWorld { lists ->
        disconnect()
        // Asked for without a connection, and answered by the server before the access went.
        held += lists.reads.values
        tasks.readMine("team")
        tasks.readList("team", "WEB")
        mentioned.openList("team")
        lists.screens.model.reload()
        readChats()
        lists.members.load()
        now()
        joined -= "WEB"
        hidden += "general"
        held.clear()
        trouble = { httpError(500) }
        connect()
        later(LIMIT)
        assertEquals(emptySet<String>(), lists.shown())
        asked.forEach { it.gate.complete(Unit) }
        now()
        assertEquals(emptySet<String>(), lists.shown())
        change(3) { it.copy(text = "bob new 3") }
        hearTask("CORE-1")
        comes(9, "bob")
        assertEquals(emptyList<String>(), (lists.shown() - "notifications").toList())
        assertEquals(null, told())
        // "Try again" after the server is well.
        trouble = null
        tasks.readMine("team")
        mentioned.openList("team")
        lists.screens.model.reload()
        readChats()
        later(1)
        assertEquals(listOf("CORE-1"), keys())
        assertEquals(listOf(3, 2), numbers())
        assertEquals(listOf("backend", "Bob"), lists.lists.getValue("channels")())
        assertEquals(listOf("CORE"), lists.lists.getValue("projects")())
    }

    @Test
    fun `without a connection a failed read takes the rows, and the stored chats stay`() = reconnectWorld { lists ->
        disconnect()
        trouble = { IOException("no route") }
        tasks.readMine("team")
        tasks.readList("team", "WEB")
        mentioned.openList("team")
        lists.screens.model.reload()
        lists.members.load()
        readChats()
        later(1)
        assertEquals(setOf("channels", "projects"), lists.shown())
    }

    @Test
    fun `an open conversation and an open task stay, and keep their names`() = reconnectWorld { lists ->
        val route = TaskRoute.of("WEB", "WEB-1")
        val general = "${idOf("general")}"
        // It is known by its row alone.
        fail("card WEB-1", httpError(500))
        lists.screens.tab.showCard(route)
        later(1)
        disconnect()
        trouble = { httpError(500) }
        connect()
        later(LIMIT)
        val state = lists.screens.tab.ui.value
        assertNull(state.tasks.lists.getValue("WEB").items)
        assertNotNull(state.tasks.server(route))
        assertEquals(listOf("general"), lists.screens.chats.list.value!!.archived.filter { it.id == general }.map { it.name })
        assertTrue(conversations.observe("team").let { rows -> var names = emptyList<String>(); scope.launch { rows.collect { names = it.map { row -> row.name } } }; now(); "general" in names })
    }

    @Test
    fun `an open form keeps what is typed, and its project`() = reconnectWorld { lists ->
        val tab = lists.screens.tab
        tab.pickProject("WEB")
        later(1)
        tab.startNewTask()
        tab.updateNewTaskTitle("half a title")
        tab.updateNewTaskDetails("and why")
        later(1)
        disconnect()
        trouble = { httpError(500) }
        connect()
        later(LIMIT)
        assertEquals(setOf<String>(), lists.shown())
        assertEquals(listOf("half a title", "and why"), tab.newTask.value!!.run { listOf(title, details) })
        trouble = null
        connect()
        later(1)
        assertEquals("WEB", tab.ui.value.selectedProject)
        assertEquals(listOf("half a title", "and why"), tab.newTask.value!!.run { listOf(title, details) })
        tab.submitNewTask()
        later(1)
        assertEquals(1, count("create WEB"))
    }

    private var drops = 0
    private var fills = 0

    /** Access is lost without a connection, and nothing tells of it: whatever fails, comes late or comes again, after the time of the next connect no list names it. */
    private fun scenario(seed: Int) = reconnectWorld { lists ->
        val random = Random(seed)
        val log = mutableListOf<String>()
        val time = { test.testScheduler.currentTime }

        /** What is lost, and by when it has to be gone: the connect counts, and not what its catch-up waits for. */
        val lost = mutableMapOf<String, Long?>()
        var connecting: Job? = null
        var isUp = true
        fun readAll() {
            tasks.readMine("team")
            tasks.readList("team", "WEB")
            mentioned.openList("team")
            lists.screens.model.reload()
            scope.launch { runCatching { conversations.refresh("team") } }
            lists.members.load()
        }

        /** [meetsReads]: every list is asked for just before it, and none of those jobs has begun when it comes. */
        fun goLive(meetsReads: Boolean = false) {
            isUp = true
            connecting = scope.launch {
                if (meetsReads) readAll()
                sync.onState(ConnectionState.SYNCING)
                lost.keys.toList().forEach { name -> if (lost[name] == null) lost[name] = time() + LIMIT }
                runCatching { sync.onConnected() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                sync.onState(ConnectionState.CONNECTED)
            }
            now()
        }
        fun goOff() {
            connecting?.cancel()
            isUp = false
            disconnect()
        }
        fun check() {
            assertTrue("seed $seed: no read is out without a connection\n${log.takeLast(60).joinToString("\n")}", isUp || lists.screens.chats.list.value?.trust != ListTrust.AWAITED)
            for ((list, rows) in lists.lists) {
                val told = rows()
                if (told == null) drops++ else fills++
                for ((name, by) in lost) {
                    val at = by ?: continue
                    if (time() >= at && told.orEmpty().any { name in it }) throw AssertionError("seed $seed: $list shows $told at ${time()}, $name is lost and had to go by $at\n${log.takeLast(60).joinToString("\n")}")
                }
            }
        }
        // No list's own read: a catch-up that waits for one of these holds up none of them.
        val catchUp = listOf("channels WEB", "channels CORE", "page general", "page backend", "page bob")
        pause = { delay(random.nextLong(0, 90)) }
        repeat(random.nextInt(20, 50)) {
            val step = random.nextInt(18)
            log += "${time()} step $step up=$isUp lost=$lost trouble=${trouble != null} held=$held"
            when (step) {
                0, 1, 2 -> if (isUp) goOff() else goLive(meetsReads = random.nextInt(3) == 0)
                3, 4 -> if (!isUp) {
                    val name = listOf("general", "backend").random(random)
                    if (name !in lost) {
                        hidden += name
                        lost[name] = null
                    }
                }
                5 -> lost.keys.randomOrNull(random)?.let { lost -= it; hidden -= it }
                6, 7 -> trouble = kinds.values.random(random).takeIf { trouble == null }
                8, 9 -> fail(lists.reads.values.random(random), kinds.values.random(random)())
                10 -> held += (lists.reads.values + catchUp).random(random)
                11, 12 -> held.randomOrNull(random)?.let(::release)
                13 -> { readAll(); now() }
                14 -> if (isUp) { hearTask("CORE-1"); comes(10 + it, "bob") }
                15 -> if (isUp) change(3) { old -> old.copy(text = "bob ${it}x 3") }
                else -> Unit
            }
            check()
            repeat(random.nextInt(1, 5)) {
                later(listOf(1L, 50L, 400L, 1_999L, 2_000L, 5_000L).random(random))
                check()
            }
        }
        // All is well again: every list is back, whatever it went through.
        pause = {}
        trouble = null
        failures.clear()
        held.toList().forEach(::release)
        asked.forEach { it.gate.complete(Unit) }
        lost.clear()
        hidden.clear()
        if (isUp) goOff()
        later(5_000)
        assertEquals("seed $seed: what shows nothing says so\n${log.takeLast(60).joinToString("\n")}", emptySet<String>(), lists.silent())
        goLive()
        later(130_000)
        assertEquals("seed $seed\n${log.takeLast(60).joinToString("\n")}", lists.lists.keys, lists.shown())
    }

    @Test
    fun `in any order nothing that was lost shows after the time of a connect`() {
        for (seed in 1..(System.getenv("RECONNECT_ORDERS")?.toInt() ?: 80)) scenario(seed)
        assertTrue("$drops $fills", drops > 1_000 && fills > 1_000)
    }
}

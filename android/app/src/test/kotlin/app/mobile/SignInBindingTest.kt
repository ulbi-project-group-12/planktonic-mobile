package app.mobile

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.AuthMe200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.auth.AccountCleanup
import app.mobile.auth.AuthRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DrainResult
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.RealtimeSync
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import app.mobile.workspace.WorkspaceResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.random.Random

/**
 * What one sign-in asked for never reaches the next one (UL-783): every call of the repositories with
 * the account changed after each of its steps in turn, over the real Room and the real sign-out.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SignInBindingTest {
    private enum class Change {
        SIGN_OUT, OTHER_USER, SAME_USER, REPLACED, REFRESHED,

        /** The server refused the refresh token; then nobody, somebody else or the same user signs in. */
        ENDED, ENDED_OTHER_USER, ENDED_SAME_USER,
        ;

        /** The person asked for it, so nothing unsent may stay. */
        val asked get() = this == SIGN_OUT || this == OTHER_USER || this == SAME_USER
    }

    /** Runs everything on the test's thread, in turn or, with [random], in any order. */
    private class Turns(private val random: Random?) : CoroutineDispatcher() {
        private val waiting = mutableListOf<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(waiting) { waiting += block }
        }

        fun run(onStep: (Int) -> Unit = {}): Int {
            var steps = 0
            while (true) {
                val next = synchronized(waiting) {
                    if (waiting.isEmpty()) null else waiting.removeAt(random?.nextInt(waiting.size) ?: 0)
                } ?: return steps
                next.run()
                onStep(++steps)
                check(steps < 100_000) { "never ends" }
            }
        }
    }

    /** What the server has for one sign-in. Ids are the same for all, so a late row would take the place of a new one. */
    private class Server(private val signIn: Int, private val userId: java.util.UUID) {
        val messages = FakeMessagesApi().apply {
            server += (1L..4L).map { serverMessage(it, body = "m$it of $signIn") } + serverMessage(5, author = userId, body = "own of $signIn")
        }
        val workspaces = FakeWorkspaceApi().apply {
            list = { listOf(workspace("team", "Team of $signIn"), workspace("other", "Other of $signIn")) }
            projects = { listOf(project("CORE")) }
            members = { listOf(member("Ada").copy(name = "Ada of $signIn")) }
        }
        val channels = FakeChannelsApi().apply {
            channels = { listOf(channel("channel:general").copy(name = "general of $signIn", lastReadSeq = "2", unreadCount = 3)) }
            directMessages = { listOf(directMessage("Ada")) }
        }
        val reads = FakeReadStateApi()
        val invites = FakeInviteApi()
        var profile: () -> AuthMe200Response = { me(verified = true).copy(id = userId, name = "User of $signIn") }
        val profiles = FakeMeApi { profile() }
        val users = FakeUsersApi { request -> profile().copy(name = request.name ?: profile().name) }
        val logout = FakeLogoutApi()
    }

    private inner class World(private val db: AppDatabase, private val change: Change, random: Random? = null) {
        val turns = Turns(random)

        /** The change, or the work's own sign-out, is through. */
        var over = false
        val scope = CoroutineScope(SupervisorJob() + turns)
        val tokens = signedInStore()
        val first = checkNotNull(tokens.signIns.current)
        private val next = if (change == Change.SAME_USER || change == Change.ENDED_SAME_USER) ME else idOf("user:Bob")
        private val servers = mutableMapOf(first to Server(1, ME))
        val server get() = servers.getValue(first)

        /** The sign-ins the calls of the first one's work went out in. */
        val asked = mutableListOf<Int?>()

        /** The answer to this request of the work, counted from 0, waits for [release]. */
        var held = -1
        val release = CompletableDeferred<Unit>()

        /** [pick] of the server of whoever is signed in, with a step before and after each answer. */
        @Suppress("UNCHECKED_CAST")
        private inline fun <reified A : Any> api(crossinline pick: Server.() -> A): SessionApi<A> =
            SessionApi(Proxy.newProxyInstance(A::class.java.classLoader, arrayOf(A::class.java)) { _, method, arguments ->
                val caller = arguments.last() as Continuation<Any?>
                val signIn = tokens.signIns.current
                val ofWork = caller.context[CoroutineName] == WORK
                if (ofWork) asked += signIn
                val waits = ofWork && asked.size - 1 == held
                val target = servers.getOrPut(signIn ?: -1) { Server(2, next) }.pick()
                val call: suspend () -> Any? = {
                    yield()
                    val answer = runCatching {
                        suspendCoroutineUninterceptedOrReturn<Any?> { answered ->
                            try {
                                method.invoke(target, *arguments.copyOf(arguments.size - 1), answered)
                            } catch (failure: InvocationTargetException) {
                                throw failure.targetException
                            }
                        }
                    }
                    if (waits) release.await() else yield()
                    answer.getOrThrow()
                }
                call.startCoroutineUninterceptedOrReturn(caller)
            } as A)

        val current = MemoryCurrentWorkspaceStore()
        private val users = db.currentUserDao()
        val workspaces = WorkspaceRepository(db.workspaceDao(), current, PendingInvite(), api { workspaces }, api { invites }, tokens.signIns)
        val conversations = ConversationRepository(db.conversationDao(), api { channels }, api { workspaces }, users, api { reads }, tokens.signIns)
        val messages = MessageRepository(
            db.messageDao(), api { messages }, api { workspaces }, users, FakeSendScheduler(), Clock { 1_765_000_000_000L }, tokens.signIns,
        )
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope)
        private val hooks = setOf(messages, conversations, workspaces, sync)
        val auth = AuthRepository(
            tokens, users, FakeLoginApi { error("not used") }, FakeRegisterApi(), api { profiles }, FakeEmailVerificationApi(),
            SessionApi(FakeEmailVerificationApi()), api { logout }, FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
            api { users }, FakeAppLanguage(), hooks, tokens.signIns,
        )

        init {
            AccountCleanup(tokens.signIns, users, hooks, scope).start()
        }

        suspend fun load(unsent: String = "unsent") {
            workspaces.refresh()
            conversations.refresh("team")
            messages.refreshMembers("team")
            messages.refreshLatest(channel)
            messages.send(channel, unsent)
        }

        /** The user's own message, as the screen has it when an edit starts. */
        lateinit var own: MessageEntity

        suspend fun change(change: Change) {
            when (change) {
                Change.REFRESHED -> tokens.rotate("refresh", Tokens("access2", "refresh2"))
                Change.SIGN_OUT -> auth.signOut()
                Change.OTHER_USER, Change.SAME_USER -> {
                    auth.signOut()
                    auth.beginSession(Tokens("next", "next-refresh"))
                    load()
                }
                Change.REPLACED -> {
                    auth.beginSession(Tokens("next", "next-refresh"))
                    load()
                }
                Change.ENDED -> tokens.rotate("refresh", null)
                Change.ENDED_OTHER_USER, Change.ENDED_SAME_USER -> {
                    tokens.rotate("refresh", null)
                    auth.beginSession(Tokens("next", "next-refresh"))
                    load("of the next")
                }
            }
        }

        private fun unsent(rows: List<MessageEntity>) = rows.filter { it.status != MessageStatus.SENT }.map { "${it.authorId} ${it.body} ${it.status}" }.sorted()

        /** The unsent messages that wait for their author, and those in the feed. */
        suspend fun waiting() = unsent(db.messageDao().kept("$ME").map { it.message } + db.messageDao().kept("${idOf("user:Bob")}").map { it.message })
        suspend fun unsentShown() = unsent(db.messageDao().unsent())

        /** What the server of the first sign-in got from its user. */
        fun delivered() = server.messages.server.filter { it.authorId == ME }.map { it.body }

        /** What was sent in the next sign-in. */
        fun sentLater() = servers.filterKeys { it != first }.values.flatMap { it.messages.createRequests }.map { it.body }

        /** Everything kept for the account, in Room and beside it, but for what [waiting] has. */
        fun kept(): String {
            val tables = db.query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name", null).use { names ->
                generateSequence { if (names.moveToNext()) names.getString(0) else null }.toList()
            }.filterNot { it.startsWith("android") || it.startsWith("room") || it.startsWith("sqlite") || it == "kept_messages" }
                // What went with a lost channel waits for its author as those do (UL-1103), and a sign-out erases it.
                .filterNot { it == "lost_texts" && !this.change.asked }
            val rows = tables.flatMap { table ->
                db.query("SELECT * FROM `$table`", null).use { row ->
                    generateSequence {
                        // Chosen at random for a message written here.
                        if (row.moveToNext()) row.columnNames.filter { it != "clientMsgId" }.map {
                            val value = row.getString(row.getColumnIndexOrThrow(it))
                            // A random id: what counts is whether it is the sign-in of now.
                            if (it == "signInId" && value != null) "of now: ${value == tokens.signIns.currentId}" else value
                        } else null
                    }.map { "$table $it" }.sorted().toList()
                }
            }
            val beside = "current=${current.slug.value} behind=${messages.behind.value} live=${conversations.newestLiveForeign(channel)} " +
                "proven=${conversations.provenThrough(channel)}"
            return (rows + beside).joinToString("\n")
        }

        fun close() {
            scope.cancel()
            turns.run()
        }
    }

    private class Work(val name: String, val prepare: suspend World.() -> Unit = {}, val act: suspend World.() -> Any?)

    private val channel = CHANNEL.toString()

    private fun event(message: MessagesList200ResponseMessagesInner) = JsonObject(
        mapOf("message" to Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), message)),
    )

    private val missed: suspend World.() -> Unit = { server.messages.server += listOf(serverMessage(6, body = "missed"), serverMessage(7, body = "missed too")) }

    private val works = listOf(
        Work("workspaces") { workspaces.refresh() },
        Work("workspaces offline", { server.workspaces.list = { throw IOException("offline") } }) { workspaces.refresh() },
        Work("select") { workspaces.select("other") },
        Work("select refused", { server.workspaces.get = { throw httpError(403) } }) { workspaces.select("other") },
        Work("select refused, then offline", {
            server.workspaces.get = { throw httpError(404) }
            server.workspaces.list = { throw IOException("offline") }
        }) { workspaces.select("other") },
        Work("switch") { workspaces.switchTo("other") },
        Work("create") { workspaces.create("New", "new") },
        Work("invite") { workspaces.acceptInvite("token") },
        Work("conversations") { conversations.refresh("team") },
        Work("people") { conversations.members("team") },
        Work("direct message") { conversations.openDirectMessage("team", idOf("user:Ada").toString()) },
        Work("direct message refused", { server.channels.open = { throw httpError(404) } }) {
            conversations.openDirectMessage("team", idOf("user:Ada").toString())
        },
        Work("read mark") { conversations.markRead(channel, 4, first) },
        Work("members") { messages.refreshMembers("team") },
        Work("newest page") { messages.refreshLatest(channel) },
        Work("newest page offline", { server.messages.listFailure = { IOException("offline") } }) { messages.refreshLatest(channel) },
        Work("older page") { messages.loadOlder(channel) },
        Work("window") { messages.readWindowAround(channel, 2, 3) },
        Work("catch-up", missed) { messages.catchUp(channel) },
        Work("catch-up of all", missed) { messages.catchUpAll() },
        Work("failed catch-up", { server.messages.listFailure = { IOException("offline") } }) { messages.catchUp(channel) },
        Work("repair", { server.messages.listFailure = { httpError(403) } }) { messages.repair(channel) },
        Work("send") { messages.send(channel, "hello") },
        Work("queue") { messages.drain(channel) },
        Work("queue refused", { server.messages.createFailure = { httpError(400) } }) { messages.drain(channel) },
        Work("queue given up", { server.messages.createFailure = { IOException("offline") } }) { messages.drain(channel, last = true) },
        Work("edit") { own.let { messages.edit(it.authorId, it.clientMsgId, "edited") } },
        Work("edit in conflict", { server.messages.run { server[4] = server[4].copy(body = "elsewhere", version = 2) } }) {
            own.let { messages.edit(it.authorId, it.clientMsgId, "edited") }
        },
        Work("edit refused", { server.messages.changeFailure = { httpError(403) } }) {
            own.let { messages.edit(it.authorId, it.clientMsgId, "edited") }
        },
        Work("edit in a window") { messages.editWindow(own, "edited") },
        Work("delete") { own.let { messages.delete(it.authorId, it.clientMsgId) } },
        Work("delete refused", { server.messages.changeFailure = { IOException("offline") } }) {
            own.let { messages.delete(it.authorId, it.clientMsgId) }
        },
        Work("live message", missed) { messages.receiveLive(LiveMessageKind.NEW, serverMessage(7, body = "missed too")) },
        Work("connect", missed) { tokens.signIns.bound(first) { sync.onConnected() } },
        Work("event", missed) { tokens.signIns.bound(first) { sync.onEvent(RealtimeSync.MESSAGE_NEW, event(serverMessage(7, body = "missed too"))) } },
        Work("mention") {
            tokens.signIns.bound(first) {
                val mention = mapOf("channelId" to channel, "seq" to "9", "authorId" to idOf("user:Ada").toString())
                sync.onEvent(RealtimeSync.MENTION_NEW, JsonObject(mention.mapValues { JsonPrimitive(it.value) }))
            }
        },
        Work("removed channel") {
            tokens.signIns.bound(first) {
                sync.onEvent(RealtimeSync.CHANNEL_REMOVED, JsonObject(mapOf("channelIds" to JsonArray(listOf(JsonPrimitive(channel))))))
            }
        },
        Work("profile") { auth.refreshProfile() },
        Work("profile save") { auth.updateProfile(name = "Renamed") },
    )

    /** The end of [works] started together in the first sign-in, with [change] after step [at] of them. */
    private inner class End(works: List<Work>, change: Change, at: Int, random: Random? = null, held: Int = -1) {
        val kept: String
        val results: List<Any?>
        val steps: Int
        val requests: Int
        var waiting = emptyList<String>()
        var unsentShown = emptyList<String>()
        val delivered: List<String>
        val sentLater: List<String?>

        init {
            val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
                .allowMainThreadQueries()
            val label = "${works.map { it.name }}, $change after step $at"
            val turns = lateTurns()
            val built = db.setQueryCoroutineContext(turns).build()
            val world = World(built, change, random)
            turns.target = world.turns
            try {
                val prepared = world.scope.launch {
                    world.auth.refreshProfile()
                    world.load()
                    world.own = world.messages.observeConfirmed(channel).first().first { it.seq == 5L }
                    works.forEach { it.prepare(world) }
                }
                world.turns.run()
                assertTrue("$label: not prepared", prepared.isCompleted && !prepared.isCancelled)
                world.held = held
                val ends = arrayOfNulls<Any?>(works.size)
                val jobs = mutableListOf<Job>()
                val complaints = mutableListOf<String>()
                works.forEachIndexed { index, work ->
                    jobs += world.scope.launch(WORK, CoroutineStart.UNDISPATCHED) {
                        val result = runCatching { work.act(world) }
                        ends[index] = result
                        if (world.tokens.signIns.current != world.first) {
                            val failure = result.exceptionOrNull()
                            if (failure != null && failure !is SignInChangedException) complaints += "${work.name} ended with $failure"
                            if (LOUD.any { "$result".contains(it) }) complaints += "the next user is told $result"
                        }
                    }
                }
                fun start() {
                    jobs += world.scope.launch {
                        world.change(change)
                        world.over = true
                    }
                }
                if (at == 0) start()
                steps = world.turns.run { if (it == at) start() }
                if (at > steps) start()
                world.turns.run()
                world.release.complete(Unit)
                world.turns.run()
                requests = world.asked.size
                assertTrue("$label: stuck", jobs.all { it.isCompleted })
                assertEquals(label, emptyList<String>(), complaints)
                assertTrue("$label: failed", jobs.none { it.isCancelled })
                assertTrue("$label: sent in ${world.asked}", world.asked.all { it == world.first })
                kept = world.kept()
                built.query("SELECT authorId FROM lost_texts", null).use { while (it.moveToNext()) assertEquals("$label: whose", "$ME", it.getString(0)) }
                world.scope.launch {
                    waiting = world.waiting()
                    unsentShown = world.unsentShown()
                }
                world.turns.run()
                delivered = world.delivered()
                sentLater = world.sentLater()
                if (change.asked) assertEquals("$label: still waits", emptyList<String>(), waiting)
                results = ends.toList()
            } finally {
                world.close()
                built.close()
            }
        }
    }

    /** Room wants its dispatcher before there is a world. */
    private class LateTurns : CoroutineDispatcher() {
        lateinit var target: CoroutineDispatcher
        override fun dispatch(context: CoroutineContext, block: Runnable) = target.dispatch(context, block)
    }

    private fun lateTurns() = LateTurns()

    private fun changedEverywhere(change: Change) {
        val alone = End(emptyList(), change, 0).kept
        for (work in works) {
            var at = 0
            do {
                val end = End(listOf(work), change, at)
                assertEquals("${work.name}, $change after step $at", alone, end.kept)
                at += 1
            } while (at <= end.steps)
        }
    }

    @Test
    fun nothingIsLeftAfterASignOut() = changedEverywhere(Change.SIGN_OUT)

    @Test
    fun nothingReachesAnotherUser() = changedEverywhere(Change.OTHER_USER)

    @Test
    fun nothingReachesTheNextSignInOfTheSameUser() = changedEverywhere(Change.SAME_USER)

    @Test
    fun nothingReachesASignInThatTookThePlaceOfThisOne() = changedEverywhere(Change.REPLACED)

    @Test
    fun nothingButTheOwnUnsentMessagesIsLeftWhenTheServerEndedTheSession() = changedEverywhere(Change.ENDED)

    @Test
    fun nothingReachesAnotherUserAfterTheServerEndedTheSession() = changedEverywhere(Change.ENDED_OTHER_USER)

    /** A session that is not signed out loses no message, whatever was going on, and sends none by itself (UL-876). */
    @Test
    fun noUnsentMessageIsLostWithoutASignOut() {
        for (change in listOf(Change.ENDED, Change.ENDED_OTHER_USER, Change.ENDED_SAME_USER, Change.REPLACED)) {
            for (work in works.filter { it.name != "removed channel" }) {
                fun check(end: End, label: String) {
                    val mine = (if (change == Change.ENDED_SAME_USER) end.unsentShown else end.waiting).filter { it.startsWith("$ME") && "of the next" !in it }
                    val written = listOf("unsent") + if (work.name == "send" && end.results.single() == Result.success(SendResult.Queued)) listOf("hello") else emptyList()
                    for (body in written) {
                        val rows = mine.filter { it == "$ME $body FAILED" }
                        assertTrue("$label: $body is ${end.delivered} and $mine", rows.size == 1 || (rows.isEmpty() && body in end.delivered))
                    }
                    assertEquals("$label: waits", if (change == Change.ENDED_SAME_USER) emptyList<String>() else mine, end.waiting)
                    assertEquals("$label: sent by itself", emptyList<String?>(), end.sentLater)
                    if (work.name == "send") assertEquals("$label: given back", Result.success(SendResult.Queued), end.results.single())
                }
                var at = 0
                do {
                    val end = End(listOf(work), change, at)
                    check(end, "${work.name}, $change after step $at")
                    at += 1
                } while (at <= end.steps)
                var held = 0
                do {
                    val end = End(listOf(work), change, Int.MAX_VALUE, held = held)
                    check(end, "${work.name}, $change before answer $held")
                    held += 1
                } while (held < end.requests)
            }
        }
    }

    @Test
    fun aSignOutWinsOverTheServerEndingTheSessionMeanwhile() {
        val signOut = Work("sign-out") { auth.signOut() }
        for (work in listOf(null, works.first { it.name == "send" }, works.first { it.name == "queue" })) {
            var at = 0
            do {
                val end = End(listOfNotNull(work, signOut), Change.ENDED, at)
                assertEquals("${work?.name}, ended after step $at", emptyList<String>(), end.waiting + end.unsentShown)
                at += 1
            } while (at <= end.steps)
        }
    }

    /** Sent at each step of a sign-out: nothing of it is left once that is over. */
    @Test
    fun nothingWrittenDuringASignOutStays() {
        var steps = 0
        var after = false
        while (!after) {
            val signOut = Work("sign-out") {
                try {
                    auth.signOut()
                } finally {
                    over = true
                }
            }
            val send = Work("late send") {
                repeat(steps) { yield() }
                after = over
                messages.send(channel, "late")
            }
            // Something else holds the lock that the sign-out and the message wait for.
            val busy = Work("busy") { while (!over) messages.delete("$ME", "no such message") }
            val end = End(listOf(signOut, send, busy), Change.ENDED, Int.MAX_VALUE)
            assertEquals("sent at step $steps", emptyList<String>(), end.waiting + end.unsentShown)
            steps += 1
        }
    }

    /** Sent at each step of a change that is no sign-out: never in the feed of the next user or of nobody. */
    @Test
    fun aMessageSentDuringTheChangeIsOnlyItsAuthors() {
        for (change in listOf(Change.ENDED, Change.REPLACED, Change.ENDED_OTHER_USER)) {
            var steps = 0
            var after = false
            while (!after) {
                val send = Work("late send") {
                    repeat(steps) { yield() }
                    after = over
                    messages.send(channel, "late")
                }
                val busy = Work("busy") { repeat(3) { messages.delete("$ME", "no such message") } }
                val end = End(listOf(busy, send), change, 0)
                assertEquals("$change, sent at step $steps", emptyList<String>(), end.unsentShown.filter { it.startsWith("$ME") || change == Change.ENDED })
                assertEquals("$change, sent at step $steps", emptyList<String>(), end.waiting.filter { !it.startsWith("$ME") || !it.endsWith("FAILED") })
                steps += 1
            }
        }
    }

    @Test
    fun anAnswerThatComesAfterTheChangeIsForNobody() {
        for (change in Change.entries - Change.REFRESHED - Change.ENDED_SAME_USER) {
            val alone = End(emptyList(), change, 0).kept
            for (work in works) {
                var held = 0
                do {
                    val end = End(listOf(work), change, Int.MAX_VALUE, held = held)
                    assertEquals("${work.name}, $change before answer $held", alone, end.kept)
                    held += 1
                } while (held < end.requests)
            }
        }
    }

    @Test
    fun aTokenRefreshChangesNothing() {
        for (work in works) {
            val alone = End(listOf(work), Change.REFRESHED, Int.MAX_VALUE)
            for (at in 0..alone.steps) {
                val end = End(listOf(work), Change.REFRESHED, at)
                assertEquals("${work.name}, refreshed after step $at", alone.kept, end.kept)
                // A failure is an exception of its own each time.
                assertEquals("${work.name}, refreshed after step $at", "${alone.results}", "${end.results}")
            }
        }
    }

    @Test
    fun severalAtOnceInAnyOrderLeaveNothing() {
        val changes = Change.entries - Change.REFRESHED - Change.ENDED_SAME_USER
        val alone = changes.associateWith { End(emptyList(), it, 0).kept }
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val change = changes.random(random)
            val started = List(3) { works.random(random) }
            val end = End(started, change, random.nextInt(60), random)
            assertEquals("seed $seed: ${started.map { it.name }}, $change", alone[change], end.kept)
        }
    }

    @Test
    fun aWorkerOfTheFormerAccountDoesNotGiveUpWhatTheNextOneWrote() = runTest {
        val tokens = signedInStore()
        val users = FakeCurrentUserDao().apply { user.value = me().copy(id = ME).let { app.mobile.data.local.CurrentUserEntity("$ME", it.email, it.name, true, null, "UTC") } }
        val answer = CompletableDeferred<Unit>()
        val api = FakeMessagesApi()
        val slow = object : app.mobile.api.apis.MessagesApi by api {
            override suspend fun messagesCreate(
                channelId: java.util.UUID,
                messagesCreateRequest: app.mobile.api.models.MessagesCreateRequest,
            ): MessagesList200ResponseMessagesInner {
                api.createRequests += messagesCreateRequest
                answer.await()
                throw IOException("offline")
            }
        }
        val messages = MessageRepository(
            FakeMessageDao(), SessionApi(slow), SessionApi(FakeWorkspaceApi()), users, FakeSendScheduler(), Clock { 1_765_000_000_000L }, tokens.signIns,
        )
        messages.send(channel, "of the first")
        val worker = async { messages.drain(channel, last = true) }
        runCurrent()
        tokens.signIns.change {
            messages.onSignOut()
            tokens.save(Tokens("next", "next-refresh"))
            tokens.noteUser("$ME")
        }
        messages.send(channel, "of the next")
        answer.complete(Unit)

        assertEquals(DrainResult.Done, worker.await())
        assertEquals(listOf("of the next" to MessageStatus.PENDING), messages.observe(channel).first().map { it.body to it.status })
        assertEquals(listOf("of the first"), api.createRequests.map { it.body })
    }

    @Test
    fun aCancelledCallerLeavesNeitherAWriteNorAnAccountChangeHalfDone() = runTest {
        val signIns = signedInStore().signIns
        val done = mutableListOf<String>()
        val both: suspend () -> Unit = {
            done += "first"
            yield()
            done += "second"
        }
        for (work in listOf<suspend () -> Unit>({ signIns.bound { write(both) } }, { signIns.change(both) })) {
            done.clear()
            val job = launch(start = CoroutineStart.UNDISPATCHED) { work() }
            assertEquals(listOf("first"), done)
            job.cancel()
            job.join()
            assertEquals(listOf("first", "second"), done)
        }
    }

    @Test
    fun whatStartsSignedOutAsksNothing() = runTest {
        val tokens = MemoryTokenStore()
        val api = FakeWorkspaceApi().apply { get = { error("must not be asked") } }
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(api), SessionApi(FakeInviteApi()), tokens.signIns,
        )
        assertEquals(WorkspaceResult.SignInEnded, workspaces.select("other"))
    }

    private companion object {
        val SEEDS = System.getenv("SIGN_IN_SEEDS")?.toInt() ?: 400
        val WORK = CoroutineName("work")

        /** Results a screen shows something for. */
        val LOUD = listOf("Offline", "Forbidden", "NotFound", "Unavailable", "Conflict", "Gone", "Retry")
    }
}

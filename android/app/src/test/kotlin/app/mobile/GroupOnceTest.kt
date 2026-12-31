package app.mobile

import app.mobile.chats.Closing
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.mobile.api.models.ChannelCreateGroupConversationRequest
import app.mobile.api.models.ChannelGetById200Response
import app.mobile.api.models.ChannelOpenDirectMessage200Response
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.GroupAttempts
import app.mobile.chats.NewGroups
import app.mobile.chats.OpenResult
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.push.PendingPushOpen
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.chats.GroupNotice
import app.mobile.ui.chats.NewMessageState
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import kotlinx.serialization.SerializationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What becomes of one POST of a group. */
private sealed interface Fate {
    data object Answered : Fate

    /** The server handles it, and the answer does not come, or [status] comes instead. */
    data class AnswerLost(val status: Int? = null) : Fate

    /** The server gets it only at [KeyedServer.deliverLate], after the app has given up. */
    data object Late : Fate

    /** Refused before anything is looked up. */
    data class Refused(val status: Int) : Fate
    data object NeverLeft : Fate

    /** Handled, with an answer nobody can read. */
    data object Unreadable : Fate
}

/**
 * The api of UL-1038: the same key and people get the group of the first call, the same key with other people or with a group
 * its author has left is a 409.
 */
private class KeyedServer(private val author: () -> Int) {
    data class Group(val id: UUID, val slug: String, val author: Int, val key: UUID?, val people: Set<UUID>, var isLeft: Boolean = false)

    data class Post(val slug: String, val author: Int, val key: UUID?, val people: Set<UUID>)

    val groups = mutableListOf<Group>()
    val posts = mutableListOf<Post>()
    val fates = ArrayDeque<Fate>()
    private val late = mutableListOf<Post>()
    var gate: CompletableDeferred<Unit>? = null
    var ignoresKeys = false

    /** What the app heard of each post, in order: null while it is out, or when nobody waited for it any more. */
    val heard = mutableListOf<String?>()

    val made get() = groups.map { it.id.toString() }

    fun next(vararg next: Fate) {
        fates += next
    }

    fun deliverLate() {
        late.forEach { post -> runCatching { handle(post) } }
        late.clear()
    }

    suspend fun create(slug: String, request: ChannelCreateGroupConversationRequest): ChannelOpenDirectMessage200Response {
        val post = Post(slug, author(), request.clientRequestId?.value, request.userIds.toSet())
        val index = posts.size
        posts += post
        heard += null
        try {
            gate?.await()
        } catch (cancelled: CancellationException) {
            late += post
            throw cancelled
        }
        fun lost(error: Exception): Nothing {
            heard[index] = "lost"
            throw error
        }
        return when (val fate = fates.removeFirstOrNull() ?: Fate.Answered) {
            Fate.Answered -> try {
                handle(post).also { heard[index] = "made" }
            } catch (reused: Exception) {
                heard[index] = "reused"
                throw reused
            }
            is Fate.AnswerLost -> {
                runCatching { handle(post) }
                lost(fate.status?.let { httpError(it) } ?: SocketTimeoutException())
            }
            Fate.Late -> {
                late += post
                lost(IOException("reset"))
            }
            is Fate.Refused -> {
                heard[index] = "refused"
                throw httpError(fate.status, """{"code":"no"}""")
            }
            Fate.NeverLeft -> {
                heard[index] = "refused"
                throw UnknownHostException()
            }
            Fate.Unreadable -> {
                runCatching { handle(post) }
                lost(SerializationException("no channelId"))
            }
        }
    }

    private fun handle(post: Post): ChannelOpenDirectMessage200Response {
        val made = groups.firstOrNull { !ignoresKeys && post.key != null && it.author == post.author && it.key == post.key }
        if (made != null) {
            if (made.people == post.people && !made.isLeft) return ChannelOpenDirectMessage200Response(made.id)
            val id = if (made.isLeft) "null" else "\"${made.id.toString().uppercase()}\""
            throw httpError(409, """{"statusCode":409,"code":"channel.client_request_id_reused","message":"No","channelId":$id}""")
        }
        return ChannelOpenDirectMessage200Response(idOf("made:${groups.size + 1}").also { groups += Group(it, post.slug, post.author, post.key, post.people) })
    }

    fun read(id: UUID): ChannelGetById200Response {
        val group = groups.firstOrNull { it.id == id && it.author == author() && !it.isLeft } ?: throw httpError(404, """{"code":"channel.not_found"}""")
        return channelDetails("GROUP", id = id).copy(groupParticipants = group.people.map { peer(NAMES.getValue(it)) })
    }

    companion object {
        val NAMES = listOf("Ada", "Alan", "Grace").associateBy { idOf("user:$it") }
    }
}

/** A group conversation is not created twice after a lost answer (UL-1061). */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupOnceTest {
    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private class World(val scope: TestScope) {
        val tokens = signedInStore()
        val server = KeyedServer { tokens.signIns.current ?: -1 }
        val current = MemoryCurrentWorkspaceStore()
        val workspaceApi = FakeWorkspaceApi().apply {
            list = { listOf(workspace("team"), workspace("other")) }
            members = { KeyedServer.NAMES.values.map { member(it) } }
        }
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), current, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)

        /** Groups the lists do not name. */
        val unlisted = mutableSetOf<UUID>()
        var listFails = false
        val api = FakeChannelsApi().apply {
            createGroup = server::create
            byId = server::read
            groups = { slug ->
                if (listFails) throw IOException("offline")
                server.groups.filter { it.slug == slug && it.author == tokens.signIns.current && !it.isLeft && it.id !in unlisted }.map { group ->
                    groupConversation("x").copy(channelId = group.id, participants = group.people.map { peer(KeyedServer.NAMES.getValue(it)) })
                }
            }
        }
        private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC") }
        val dao = FakeConversationDao()
        val access = ChannelAccess()
        val conversations = ConversationRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, access)
        var time = 0L
        val attempts = GroupAttempts { time }
        val closed = ClosedChannels()
        val push = PendingPushOpen()

        inner class Window {
            private val store = ViewModelStore()
            val model: ChatsViewModel = ViewModelProvider.create(
                store,
                viewModelFactory {
                    initializer {
                        ChatsViewModel(
                            workspaces, conversations, FakeRealtime(), push, tokens.signIns,
                            NewGroups(SessionApi(api), tokens.signIns), DepartedChats(), closedChannels = closed, attempts = attempts,
                        )
                    }
                },
            )[ChatsViewModel::class]

            val ready get() = model.newMessage.value as NewMessageState.Ready
            val notice get() = ready.notice

            fun open(vararg picked: String) {
                model.startNewMessage()
                scope.advanceUntilIdle()
                toggle(*picked)
            }

            fun toggle(vararg names: String) = names.forEach { model.togglePerson(idOf("user:$it").toString()) }

            fun press() {
                model.submitNewMessage()
                scope.runCurrent()
            }

            /** A later press, not the second tap of a double one. */
            fun pressLater() {
                time += 1_000
                press()
            }

            fun openEarlier() {
                model.openEarlierGroup()
                scope.runCurrent()
            }

            /** The conversation that opened, taken from the shell's hands. */
            fun opened(): String? = model.openedId.also { model.showOpened() }

            /** The activity is finished for good. */
            fun end() = store.clear()
        }

        suspend fun window(): Window {
            workspaces.refresh()
            return Window().also { scope.advanceUntilIdle() }
        }

        val keys get() = server.posts.map { it.key }

        fun go(slug: String) {
            current.set(slug)
            scope.advanceUntilIdle()
        }

        suspend fun signOut() {
            tokens.save(null)
            attempts.onSignOut()
            conversations.onSignOut()
            scope.advanceUntilIdle()
        }

        suspend fun signIn(name: String) {
            signOut()
            tokens.save(Tokens(name, "refresh"))
            workspaces.refresh()
            scope.advanceUntilIdle()
        }
    }

    private fun once(test: suspend World.() -> Unit) = runTest { World(this).test() }

    /** The ticket: the answer is lost, "Create" is pressed again, and the group that exists opens. */
    @Test
    fun theRepeatOpensTheGroupThatExists() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        assertEquals(GroupNotice.MayExist, window.notice)
        assertNull(window.opened())

        window.pressLater()

        assertEquals(1, server.groups.size)
        assertEquals(server.made.single(), window.opened())
        assertNull(window.model.newMessage.value)
        assertEquals(2, keys.size)
        assertEquals(1, keys.toSet().size)
        assertEquals(7, keys.first()?.version())
    }

    @Test
    fun eachGroupHasItsOwnKey() = once {
        val window = window()
        repeat(2) {
            window.open("Ada", "Alan")
            window.pressLater()
            assertEquals(server.made.last(), window.opened())
        }
        assertEquals(2, keys.filterNotNull().toSet().size)
        assertEquals(2, server.groups.size)
    }

    @Test
    fun aLostAnswerKeepsTheKey() {
        val fates = listOf(
            Fate.AnswerLost(), Fate.AnswerLost(408), Fate.AnswerLost(500), Fate.AnswerLost(502), Fate.AnswerLost(504), Fate.Unreadable, Fate.Late,
        )
        for (fate in fates) once {
            val window = window()
            window.open("Ada", "Alan")
            server.next(fate)
            window.press()
            assertEquals("$fate", GroupNotice.MayExist, window.notice)
            assertNull("$fate", window.ready.failed)
            window.pressLater()
            server.deliverLate()
            assertEquals("$fate", 1, keys.toSet().size)
            assertEquals("$fate", 1, server.groups.size)
        }
    }

    /** The app gives up after 30 seconds; the server may not. */
    @Test
    fun theDeadlineKeepsTheKey() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.gate = CompletableDeferred()
        window.press()
        scope.advanceTimeBy(30_001)
        assertEquals(GroupNotice.MayExist, window.notice)
        server.gate = null
        server.deliverLate()
        window.pressLater()
        assertEquals(server.made.single(), window.opened())
    }

    @Test
    fun aClearRefusalFreesTheKey() {
        for (fate in listOf(400, 401, 403, 404, 409, 413, 422, 429).map { Fate.Refused(it) } + Fate.NeverLeft) once {
            val window = window()
            window.open("Ada", "Alan")
            server.next(fate)
            window.press()
            assertNull("$fate", window.notice)
            assertEquals("$fate", if (fate == Fate.NeverLeft) OpenResult.Offline else OpenResult.GroupRefused, window.ready.failed)
            window.press()
            assertEquals("$fate", 2, keys.toSet().size)
        }
    }

    /** It says nothing about the first try, which may have been made. */
    @Test
    fun aRefusedRepeatKeepsTheKey() {
        for (fate in listOf(400, 404, 429).map { Fate.Refused(it) } + Fate.NeverLeft) once {
            val window = window()
            window.open("Ada", "Alan")
            server.next(Fate.AnswerLost(), fate)
            window.press()
            window.pressLater()
            assertEquals("$fate", GroupNotice.MayExist, window.notice)
            assertEquals("$fate", if (fate == Fate.NeverLeft) OpenResult.Offline else OpenResult.GroupRefused, window.ready.failed)
            window.pressLater()
            assertEquals("$fate", 1, keys.toSet().size)
            assertEquals("$fate", server.made.single(), window.opened())
        }
    }

    /** Other people under the same key: the server names the first group, and nothing more is sent. */
    @Test
    fun otherPeopleFindTheFirstGroup() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        window.toggle("Grace")
        assertEquals(GroupNotice.EarlierMayExist, window.notice)
        window.pressLater()

        assertEquals(GroupNotice.EarlierExists("Ada, Alan"), window.notice)
        assertNull(window.opened())
        assertTrue(window.ready.canSubmit)
        // It is about what was chosen earlier, whoever is ticked now.
        window.toggle("Grace", "Ada")
        assertEquals(GroupNotice.EarlierExists("Ada, Alan"), window.notice)
        scope.advanceUntilIdle()
        assertEquals(2, keys.size)

        window.openEarlier()
        assertEquals(server.made.single(), window.opened())
        assertNull(window.model.newMessage.value)
        assertEquals(2, keys.size)
        assertTrue("a listed one is not asked for", api.read.isEmpty())
    }

    /** The first request never arrived: the new choice is what gets made, and the late one finds it. */
    @Test
    fun otherPeopleGetTheirGroupIfThereIsNoFirst() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.Late)
        window.press()
        window.toggle("Grace")
        window.pressLater()
        server.deliverLate()
        assertEquals(3, server.groups.single().people.size)
        assertEquals(server.made.single(), window.opened())
        window.open("Ada", "Alan")
        assertNull(window.notice)
        assertFalse(window.ready.hasDoubt)
    }

    @Test
    fun aNewKeyNeedsASeparatePress() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        window.toggle("Grace")
        window.pressLater()
        time += 499
        window.press()
        assertEquals("the second tap of a double one", 2, keys.size)
        time += 1
        window.press()
        assertEquals(3, keys.size)
        assertEquals(2, keys.toSet().size)
        assertEquals(server.made.last(), window.opened())
    }

    @Test
    fun aGroupTheUserHasLeftCannotBeOpened() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        server.groups.single().isLeft = true
        window.pressLater()
        assertEquals(GroupNotice.EarlierLeft, window.notice)
        assertFalse(window.ready.canOpenEarlier)
        window.openEarlier()
        assertTrue(api.read.isEmpty())
        assertNull(window.opened())
        window.pressLater()
        assertEquals(server.made.last(), window.opened())
        assertEquals(2, keys.toSet().size)
    }

    /** Two sets of people may exist: the words fit what is ticked, and the key stays one. */
    @Test
    fun theWarningFitsThePeopleTicked() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.Late, Fate.AnswerLost())
        window.press()
        window.toggle("Grace")
        assertEquals(GroupNotice.EarlierMayExist, window.notice)
        window.toggle("Grace")
        assertEquals(GroupNotice.MayExist, window.notice)
        window.toggle("Alan")
        assertNull("one person is a direct message", window.notice)
        assertTrue("the room is kept", window.ready.hasDoubt)
        window.toggle("Alan", "Grace")
        window.pressLater()
        assertEquals(GroupNotice.EarlierMayExist, window.notice)
        window.toggle("Alan")
        assertEquals(GroupNotice.EarlierMayExist, window.notice)
        window.pressLater()
        assertEquals(1, keys.toSet().size)
        // Which of the two exists is known by its row only.
        assertEquals(GroupNotice.EarlierExists("Ada, Alan, Grace"), window.notice)
        closed.set(setOf(server.made.single()), emptyMap(), emptySet())
        scope.runCurrent()
        assertEquals("a closed channel shows nothing of itself", GroupNotice.EarlierExists(null), window.notice)
    }

    @Test
    fun longNamesAreCut() = once {
        val names = listOf("Ada", "Alan").associateWith { it + "a".repeat(29) }
        workspaceApi.members = { KeyedServer.NAMES.values.map { name -> member(name).let { it.copy(name = names[name] ?: name) } } }
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        window.toggle("Grace")
        window.pressLater()
        assertEquals(GroupNotice.EarlierExists("Ada${"a".repeat(29)}, Alan${"aa"}\u2026"), window.notice)
    }

    /** The sheet is closed and opened, the workspace switched there and back, the activity ended. */
    @Test
    fun theKeyOutlivesTheSheetTheWorkspaceAndTheActivity() {
        for (event in listOf("sheet", "workspace", "activity")) once {
            var window = window()
            window.open("Ada", "Alan")
            server.next(Fate.AnswerLost())
            window.press()
            when (event) {
                "sheet" -> window.model.dismissNewMessage()
                "workspace" -> {
                    go("other")
                    go("team")
                }
                else -> {
                    window.end()
                    window = window()
                }
            }
            assertNull(event, window.model.newMessage.value)
            window.open("Ada", "Alan")
            assertEquals(event, GroupNotice.MayExist, window.notice)
            window.pressLater()
            assertEquals(event, 1, keys.toSet().size)
            assertEquals(event, server.made.single(), window.opened())
        }
    }

    /** Taken away while its POST was out, whatever became of it: the next press finds the group. */
    @Test
    fun aGroupNobodyWasToldOfIsFoundByTheNextPress() {
        for (event in listOf("workspace", "activity")) for (arrives in listOf(true, false)) once {
            var window = window()
            window.open("Ada", "Alan")
            server.gate = CompletableDeferred()
            window.press()
            if (event == "workspace") {
                go("other")
                go("team")
            } else {
                window.end()
                window = window()
            }
            server.gate?.complete(Unit)
            server.gate = null
            if (arrives) server.deliverLate()
            scope.runCurrent()
            assertNull(event, window.opened())
            window.open("Ada", "Alan")
            assertFalse(event, window.ready.waits)
            assertEquals(event, GroupNotice.MayExist, window.notice)
            window.pressLater()
            server.deliverLate()
            assertEquals(event, 1, keys.toSet().size)
            assertEquals(event, server.made.single(), window.opened())
        }
    }

    /** The server has answered, and the workspace changes before the sheet could say so. */
    @Test
    fun aSwitchWhileTheNewGroupIsStoredKeepsTheKey() = once {
        val window = window()
        window.open("Ada", "Alan")
        val stored = CompletableDeferred<Unit>()
        dao.beforeRows = { stored.await() }
        window.press()
        assertEquals("made", server.heard.single())
        current.set("other")
        dao.beforeRows = {}
        stored.complete(Unit)
        scope.advanceUntilIdle()
        assertNull(window.opened())
        go("team")
        window.open("Ada", "Alan")
        window.pressLater()
        assertEquals(1, keys.toSet().size)
        assertEquals(server.made.single(), window.opened())
    }

    /**
     * Both things happen, in either order and with any few steps of other work between them. Returns whether the
     * shell was given a conversation and took it; one that it has to refuse is a failure.
     */
    private fun atAnyMoment(event: World.() -> Unit, test: suspend World.(window: World.Window, both: (() -> Unit) -> Boolean) -> Unit): Set<Boolean> {
        val outcomes = mutableSetOf<Boolean>()
        for (moment in -12..12) {
            Dispatchers.setMain(StandardTestDispatcher())
            once {
                val window = window()
                test(window) { other ->
                    var isTaken = false
                    val shell = scope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                        window.model.opened.collect {
                            if (it == null) return@collect
                            assertTrue("$moment: offered too late", window.model.take(it))
                            isTaken = true
                        }
                    }
                    val change = { event() }
                    val (first, second) = if (moment < 0) change to other else other to change
                    scope.launch(StandardTestDispatcher(scope.testScheduler)) {
                        first()
                        repeat(abs(moment)) { yield() }
                        second()
                    }
                    scope.runCurrent()
                    shell.cancel()
                    outcomes += isTaken
                    isTaken
                }
            }
        }
        return outcomes
    }

    private val switches: Map<String, World.() -> Unit> = mapOf(
        "workspace" to { current.set("other") },
        "sign-in" to { tokens.save(Tokens("next", "refresh")) },
    )

    /** A group that did not open is found by the next press, and nothing of the last account is stored. */
    @Test
    fun aSwitchAroundTheAnswerLosesNothing() {
        for ((name, event) in switches) {
            val outcomes = atAnyMoment(event) { window, both ->
                window.open("Ada", "Alan")
                val gate = CompletableDeferred<Unit>().also { server.gate = it }
                window.press()
                val isOpen = both { gate.complete(Unit) }
                server.gate = null
                if (name == "sign-in") {
                    if (!isOpen) assertTrue(dao.rows.value.isEmpty())
                    return@atAnyMoment
                }
                go("team")
                window.open("Ada", "Alan")
                assertEquals(!isOpen, window.ready.hasDoubt)
                window.pressLater()
                if (!isOpen) assertEquals(1, keys.toSet().size)
            }
            assertEquals("both came about", setOf(true, false), outcomes)
        }
    }

    /** The same while the new group is being stored. */
    @Test
    fun aSwitchAroundTheStoringLosesNothing() {
        val outcomes = atAnyMoment(switches.getValue("workspace")) { window, both ->
            window.open("Ada", "Alan")
            val stored = CompletableDeferred<Unit>()
            dao.beforeRows = { stored.await() }
            window.press()
            assertEquals("made", server.heard.single())
            val isOpen = both { stored.complete(Unit) }
            dao.beforeRows = {}
            go("team")
            window.open("Ada", "Alan")
            assertEquals(!isOpen, window.ready.hasDoubt)
        }
        assertEquals("both came about", setOf(true, false), outcomes)
    }

    /** That a group exists already is said in the sheet, or found again by the next press. */
    @Test
    fun aSwitchAroundTheNewsOfAnEarlierGroupLosesNothing() {
        val outcomes = mutableSetOf<Boolean>()
        atAnyMoment(switches.getValue("workspace")) { window, both ->
            window.open("Ada", "Alan")
            server.next(Fate.AnswerLost())
            window.press()
            window.toggle("Alan", "Grace")
            val gate = CompletableDeferred<Unit>().also { server.gate = it }
            window.pressLater()
            var isSaid = false
            var shown: String? = "team"
            val workspace = scope.launch(StandardTestDispatcher(scope.testScheduler)) { workspaces.current.collect { shown = it?.slug } }
            scope.runCurrent()
            val screen = scope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                window.model.newMessage.collect {
                    val notice = (it as? NewMessageState.Ready)?.notice
                    if (notice is GroupNotice.EarlierExists && shown == "team") isSaid = true
                }
            }
            both { gate.complete(Unit) }
            screen.cancel()
            workspace.cancel()
            server.gate = null
            outcomes += isSaid
            go("team")
            window.open("Ada", "Grace")
            assertEquals(!isSaid, window.ready.hasDoubt)
        }
        assertEquals("both came about", setOf(true, false), outcomes)
    }

    /** What was ticked in one workspace is never asked for in another, or by another account. */
    @Test
    fun aSwitchAroundThePressSendsNothingElsewhere() {
        for ((_, event) in switches) atAnyMoment(event) { window, both ->
            window.open("Ada", "Alan")
            val signIn = tokens.signIns.current
            both { window.model.submitNewMessage() }
            assertTrue("${server.posts}", server.posts.all { it.slug == "team" && it.author == signIn })
        }
    }

    /** The press waits for a list that is being stored. */
    @Test
    fun aSwitchWhileThePressWaitsSendsNothingElsewhere() {
        for ((_, event) in switches) atAnyMoment(event) { window, both ->
            window.open("Ada", "Alan")
            val signIn = tokens.signIns.current
            val held = CompletableDeferred<Unit>()
            dao.beforeReplace = { held.await() }
            window.model.refresh()
            scope.runCurrent()
            window.press()
            assertTrue(server.posts.isEmpty())
            both { held.complete(Unit) }
            assertTrue("${server.posts}", server.posts.all { it.slug == "team" && it.author == signIn })
        }
    }

    @Test
    fun aSwitchAroundTheAnswerOfTheEarlierGroupOpensNothingElsewhere() {
        for ((_, event) in switches) {
            val outcomes = atAnyMoment(event) { _, both ->
                val window = unlisted()
                val gate = CompletableDeferred<Unit>()
                api.byId = {
                    gate.await()
                    server.read(it)
                }
                window.openEarlier()
                both { gate.complete(Unit) }
            }
            assertTrue("nothing opens after a switch", false in outcomes)
        }
    }

    /** While the repeat is out nothing is said, and the room for the words is kept. */
    @Test
    fun aRepeatThatIsOutSaysNothing() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        server.gate = CompletableDeferred()
        window.pressLater()
        assertTrue(window.ready.creating)
        assertNull(window.notice)
        assertTrue(window.ready.hasDoubt)
    }

    @Test
    fun aKeyIsOfOneWorkspaceAndOneSignIn() {
        for (event in listOf("workspace", "sign-in", "same account")) once {
            val window = window()
            window.open("Ada", "Alan")
            server.next(Fate.AnswerLost())
            window.press()
            if (event == "workspace") go("other") else signIn(if (event == "sign-in") "next" else "access")
            window.open("Ada", "Alan")
            assertNull(event, window.notice)
            assertFalse(event, window.ready.hasDoubt)
            window.pressLater()
            assertEquals(event, 2, keys.toSet().size)
        }
    }

    /** Also before the sign-out has cleaned up. */
    @Test
    fun aSignInFindsNothingOfTheLastOne() = once {
        val of = attempts.of(1, "team")
        of.failed(app.mobile.data.CreateFailure.Lost, checkNotNull(of.begin(setOf("a"), of.open())))
        assertTrue(attempts.of(2, "team").state.value.unanswered.isEmpty())
        assertTrue(attempts.of(1, "team") === of)
        attempts.onSignOut()
        assertTrue(of.state.value.unanswered.isEmpty())
        assertFalse("nothing of it is kept", attempts.of(1, "team") === of)
    }

    @Test
    fun aLateAnswerOfTheLastSignInChangesNothing() {
        for (fate in listOf(Fate.Answered, Fate.AnswerLost(), Fate.Refused(400))) once {
            val window = window()
            window.open("Ada", "Alan")
            val gate = CompletableDeferred<Unit>().also { server.gate = it }
            window.press()
            server.next(fate)
            signIn("next")
            server.gate = null
            gate.complete(Unit)
            scope.advanceUntilIdle()
            assertNull("$fate", window.opened())
            server.fates.clear()
            window.open("Ada", "Alan")
            assertFalse("$fate", window.ready.hasDoubt)
            window.pressLater()
            assertEquals("$fate", 2, keys.toSet().size)
            assertTrue("$fate", conversations.observe("team").first().all { it.id == server.made.last() })
        }
    }

    /** Two screens of one store. */
    @Test
    fun theSecondWindowWaitsAndIsToldOfTheSameGroup() = once {
        val (first, second) = window() to window()
        first.open("Ada", "Alan")
        second.open("Ada", "Alan")
        val gate = CompletableDeferred<Unit>().also { server.gate = it }
        first.press()
        assertTrue(second.ready.waits)
        assertFalse(second.ready.canSubmit)
        assertFalse("the other sheet can be put away", second.ready.creating)
        second.press()
        assertEquals(1, keys.size)
        second.toggle("Alan")
        assertTrue("a direct message waits for nothing", second.ready.canSubmit)
        second.toggle("Alan")
        server.gate = null
        gate.complete(Unit)
        scope.runCurrent()
        assertEquals("not on screen yet", GroupNotice.MayExist, second.notice)
        assertEquals(server.made.single(), first.opened())
        scope.runCurrent()
        assertEquals(GroupNotice.JustMade, second.notice)
        second.press()
        assertEquals("the second tap of a double one", 1, keys.size)
        second.toggle("Grace")
        assertNull(second.notice)
        second.toggle("Grace")
        second.openEarlier()
        assertEquals(server.made.single(), second.opened())
    }

    @Test
    fun theSecondWindowSharesTheDoubt() = once {
        val (first, second) = window() to window()
        first.open("Ada", "Alan")
        second.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        first.press()
        assertEquals(GroupNotice.MayExist, second.notice)
        second.pressLater()
        assertEquals(server.made.single(), second.opened())
        assertEquals(1, keys.toSet().size)
    }

    /**
     * The 201 came, and something keeps the group from the screen: nobody was told of it. The next press repeats the key, and
     * the group that exists opens.
     */
    @Test
    fun aGroupThatDidNotGetOnScreenIsFoundByTheNextPress() {
        val events = mapOf<String, World.(World.Window) -> Unit>(
            "a newer wish before the answer" to { window ->
                window.model.leave()
                server.gate!!.complete(Unit)
                scope.runCurrent()
            },
            "a newer wish before the shell takes it" to { window ->
                server.gate!!.complete(Unit)
                scope.runCurrent()
                window.model.leave()
                assertFalse(window.model.showOpened())
            },
            "the workspace before the shell takes it" to { window ->
                server.gate!!.complete(Unit)
                scope.runCurrent()
                go("other")
                assertFalse(window.model.showOpened())
                go("team")
            },
            "the activity, and nobody takes it" to { window ->
                server.gate!!.complete(Unit)
                scope.runCurrent()
                window.end()
            },
        )
        for ((name, event) in events) once {
            val window = window()
            window.open("Ada", "Alan")
            server.gate = CompletableDeferred()
            window.press()
            event(window)
            server.gate = null
            assertEquals(name, "made", server.heard.single())
            val next = window()
            next.open("Ada", "Alan")
            assertEquals(name, GroupNotice.MayExist, next.notice)
            next.pressLater()
            assertEquals(name, 1, keys.toSet().size)
            assertEquals(name, server.made.single(), next.opened())
            // On screen now: the same people again are a separate group.
            next.open("Ada", "Alan")
            assertNull(name, next.notice)
            next.pressLater()
            assertEquals(name, 2, server.groups.size)
        }
    }

    /** The user left it, or was removed, while the answer was on its way: that is said, and the next group is a decision. */
    @Test
    fun aGroupThatIsLostBeforeItOpensIsNamedByTheNextPress() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.gate = CompletableDeferred()
        window.press()
        conversations.removeChannels(listOf(idOf("made:1").toString()))
        server.gate!!.complete(Unit)
        server.gate = null
        scope.runCurrent()
        assertNull(window.opened())
        server.groups.single().isLeft = true
        window.open("Ada", "Alan")
        window.pressLater()
        assertEquals(GroupNotice.EarlierLeft, window.notice)
        assertEquals(1, server.groups.size)
    }

    /** The repeat finds a group that a list left out while it was on its way: that is no removal. */
    @Test
    fun aGroupThatOnlyAListDroppedOpens() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        scope.advanceUntilIdle()
        val id = server.made.single()
        assertTrue(conversations.isListed("team", id))
        server.gate = CompletableDeferred()
        window.pressLater()
        unlisted += UUID.fromString(id)
        conversations.refresh("team")
        assertFalse(conversations.isListed("team", id))
        assertTrue(conversations.isLost(id))
        // One more, asked for before the answer and stored after it.
        val held = CompletableDeferred<Unit>()
        api.beforeGroups = { held.await() }
        val older = scope.launch { conversations.refresh("team") }
        scope.runCurrent()
        api.beforeGroups = {}
        listFails = true
        server.gate!!.complete(Unit)
        server.gate = null
        scope.runCurrent()
        assertEquals(id, window.opened())
        assertFalse(conversations.isLost(id))
        held.complete(Unit)
        older.join()
        assertTrue("an older list does not hide it", conversations.isListed("team", id))
        listFails = false
        conversations.refresh("team")
        assertFalse("a newer one does", conversations.isListed("team", id))
    }

    /** The same when the group itself is asked for. */
    @Test
    fun anEarlierGroupThatAListDroppedMeanwhileOpens() = once {
        val window = unlisted()
        val id = server.made.single()
        listFails = false
        conversations.refresh("team")
        closed.set(setOf(id), mapOf(id to Closing(1, pagesAt = 1)), setOf(id))
        val gate = CompletableDeferred<Unit>()
        api.byId = {
            gate.await()
            server.read(it)
        }
        window.openEarlier()
        unlisted += UUID.fromString(id)
        conversations.refresh("team")
        assertFalse(conversations.isListed("team", id))
        gate.complete(Unit)
        scope.runCurrent()
        assertEquals(id, window.opened())
    }

    // "Open conversation".

    /** A sheet that says a group exists which no list names. */
    private suspend fun World.unlisted(): World.Window {
        val window = window()
        listFails = true
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        window.toggle("Grace")
        window.pressLater()
        assertEquals(GroupNotice.EarlierExists("Ada, Alan"), window.notice)
        return window
    }

    /** Asked for before the workspace was refused (UL-1100): what was ticked stays, and the people are read again on the return. */
    @Test
    fun anAnswerOfBeforeARefusalOfTheWorkspaceKeepsTheSheet() {
        // Open again before the answer comes, or after it. In the first case the screen hears of neither.
        for (isShort in listOf(true, false)) once {
            val ledger = app.mobile.chats.ReactionLedger(closing = closed)
            val window = unlisted()
            val picked = window.ready.picked
            var reads = 0
            val members = workspaceApi.members
            workspaceApi.members = { reads++; members(it) }
            val gate = CompletableDeferred<Unit>()
            api.byId = {
                gate.await()
                server.read(it)
            }
            window.openEarlier()
            ledger.refuseWorkspace("team", emptyList())
            if (isShort) ledger.listed("team", emptyList(), ledger.nextMoment())
            scope.runCurrent()
            gate.complete(Unit)
            scope.runCurrent()
            assertNull(window.opened())
            assertEquals(picked, window.ready.picked)
            assertFalse(window.ready.opening)
            if (!isShort) ledger.listed("team", emptyList(), ledger.nextMoment())
            scope.runCurrent()
            assertEquals("$isShort", 1, reads)
            window.openEarlier()
            assertEquals(server.made.single(), window.opened())
        }
    }

    /** Pressed while the people are read again after a refusal: they are read once more when the press has ended. */
    @Test
    fun aPressLosesNoReadOfThePeople() {
        for (isPressLonger in listOf(true, false)) once {
            val ledger = app.mobile.chats.ReactionLedger(closing = closed)
            val window = unlisted()
            val picked = window.ready.picked
            val everybody = window.ready.members
            val read = CompletableDeferred<Unit>()
            val press = CompletableDeferred<Unit>()
            var reads = 0
            workspaceApi.beforeMembers = { if (++reads == 1) read.await() }
            ledger.refuseWorkspace("team", emptyList())
            scope.runCurrent()
            ledger.listed("team", emptyList(), ledger.nextMoment())
            scope.runCurrent()
            assertEquals(1, reads)
            api.byId = {
                press.await()
                throw httpError(500)
            }
            window.openEarlier()
            for (each in if (isPressLonger) listOf(read, press) else listOf(press, read)) {
                assertEquals("nobody of before", 0, window.ready.members.size)
                each.complete(Unit)
                scope.runCurrent()
            }
            assertEquals("$isPressLonger", 2, reads)
            assertEquals(everybody to picked, window.ready.members to window.ready.picked)
            assertFalse(window.ready.opening)
        }
    }

    @Test
    fun aGroupNoListNamesIsAskedForAndOpensWithItsPeople() = once {
        val window = unlisted()
        window.openEarlier()
        assertEquals("team" to server.groups.single().id, api.read.single())
        assertEquals(server.made.single(), window.opened())
        val row = conversations.observe("team").first().single()
        assertEquals("Ada, Alan" to ConversationKind.GROUP, row.name to row.kind)
        assertNull(window.model.newMessage.value)
        assertEquals(2, keys.size)
    }

    @Test
    fun onlyARefusalOfTheGroupItselfSaysThatTheUserIsOut() {
        val answers = listOf(
            httpError(404, """{"code":"channel.not_found"}""") to null,
            httpError(403, """{"code":"channel.forbidden"}""") to null,
            httpError(403, """{"code":"auth.unverified"}""") to OpenResult.Unavailable,
            httpError(408) to OpenResult.Unavailable,
            httpError(429) to OpenResult.Unavailable,
            httpError(500) to OpenResult.Unavailable,
            IOException() to OpenResult.Offline,
        )
        for ((error, reason) in answers) once {
            val window = unlisted()
            api.byId = { throw error }
            window.openEarlier()
            assertNull("$error", window.opened())
            assertEquals("$error", reason, window.ready.failed)
            assertFalse("$error", window.ready.opening)
            assertEquals("$error", if (reason == null) GroupNotice.EarlierLeft else GroupNotice.EarlierExists("Ada, Alan"), window.notice)
            if (reason == null) return@once
            api.byId = server::read
            window.openEarlier()
            assertEquals("$error", server.made.single(), window.opened())
        }
    }

    @Test
    fun aGroupThatDoesNotAnswerIsGivenUpAfterHalfAMinute() = once {
        val window = unlisted()
        api.byId = { kotlinx.coroutines.awaitCancellation() }
        window.openEarlier()
        window.openEarlier()
        assertEquals("the second tap asks for nothing", 1, api.read.size)
        assertTrue(window.ready.finding && !window.ready.canSubmit && !window.ready.canOpenEarlier)
        assertFalse("it can be put away", window.ready.creating)
        scope.advanceTimeBy(30_001)
        assertEquals(OpenResult.Unavailable, window.ready.failed)
        assertTrue(window.ready.canOpenEarlier)
    }

    /** `channel:removed` was heard: before the question nothing opens unasked, during it whatever the answer is. */
    @Test
    fun aRemovalWinsOverAnOlderAnswer() {
        for (answer in listOf("readable", "nothing", "refused")) once {
            val window = unlisted()
            val gate = CompletableDeferred<Unit>()
            api.byId = {
                gate.await()
                when (answer) {
                    "readable" -> server.read(it)
                    "nothing" -> throw IOException()
                    else -> throw httpError(404, """{"code":"channel.not_found"}""")
                }
            }
            window.openEarlier()
            conversations.removeChannels(listOf(server.made.single()))
            gate.complete(Unit)
            scope.runCurrent()
            assertEquals(answer, GroupNotice.EarlierLeft, window.notice)
            assertNull(answer, window.opened())
        }
    }

    /** Back in the group since: the row of a removal, or none, decides nothing. */
    @Test
    fun aRemovedGroupIsAskedFor() = once {
        val window = unlisted()
        conversations.removeChannels(listOf(server.made.single()))
        window.openEarlier()
        assertEquals(1, api.read.size)
        assertEquals(server.made.single(), window.opened())
    }

    @Test
    fun aRefusalFromBeforeAReturnDecidesNothing() = once {
        val window = unlisted()
        api.byId = {
            access.note(it.toString())
            throw httpError(404, """{"code":"channel.not_found"}""")
        }
        window.openEarlier()
        assertEquals(GroupNotice.EarlierExists("Ada, Alan"), window.notice)
        assertEquals(OpenResult.Unavailable, window.ready.failed)
    }

    /** Removed and let in again while the question is out: the newest question decides, whatever order the answers come in. */
    @Test
    fun aReadAskedForAfterTheRemovalWinsOverIt() {
        for (answer in listOf("readable", "nothing", "refused")) for (isBack in listOf(true, false)) once {
            val window = unlisted()
            val id = server.made.single()
            val gate = CompletableDeferred<Unit>()
            api.byId = {
                gate.await()
                when (answer) {
                    "readable" -> server.read(it)
                    "nothing" -> throw IOException()
                    else -> throw httpError(404, """{"code":"channel.not_found"}""")
                }
            }
            window.openEarlier()
            val before = access.lastRemoval()
            conversations.removeChannels(listOf(id))
            // As `NoteChannelAccess` does for each read of the channel.
            access.note(id)
            access.noteRead(id, askedAt = if (isBack) access.lastRemoval() else before)
            gate.complete(Unit)
            scope.runCurrent()
            val where = "$answer $isBack"
            when {
                !isBack -> assertEquals(where, GroupNotice.EarlierLeft, window.notice)
                answer == "readable" -> assertEquals(where, id, window.opened())
                else -> {
                    assertEquals(where, GroupNotice.EarlierExists("Ada, Alan"), window.notice)
                    assertTrue(where, window.ready.canOpenEarlier)
                }
            }
        }
    }

    /** Its messages are asked for again, and only that opens it. */
    @Test
    fun aListedGroupThatIsClosedIsAskedFor() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        window.toggle("Grace")
        window.pressLater()
        scope.advanceUntilIdle()
        val id = server.made.single()
        closed.set(setOf(id), mapOf(id to Closing(1, pagesAt = 1)), setOf(id))
        val retried = mutableListOf<String>()
        val presses = scope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { closed.presses.collect { retried += it } }
        window.openEarlier()
        assertEquals(1, api.read.size)
        assertEquals(listOf(id), retried)
        assertEquals(id, window.opened())
        presses.cancel()
    }

    @Test
    fun aRoomThatFailsAsksTheServer() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        window.toggle("Grace")
        window.pressLater()
        scope.advanceUntilIdle()
        dao.beforeRows = { throw IllegalStateException("disk") }
        window.openEarlier()
        assertEquals(server.made.single(), window.opened())
        dao.beforeRows = {}
    }

    @Test
    fun anOpenThatIsOvertakenOpensNothing() {
        for (event in listOf("close", "workspace", "sign-out", "wish")) once {
            val window = unlisted()
            val gate = CompletableDeferred<Unit>()
            api.byId = {
                gate.await()
                server.read(it)
            }
            window.openEarlier()
            when (event) {
                "close" -> window.model.dismissNewMessage()
                "workspace" -> go("other")
                "sign-out" -> signOut()
                else -> push.openings.ask()
            }
            gate.complete(Unit)
            scope.advanceUntilIdle()
            assertNull(event, window.opened())
            assertNull(event, window.model.newMessage.value)
        }
    }

    /** Put away, it is not said again. */
    @Test
    fun whatTheSheetSaidIsNotSaidByTheNext() = once {
        val window = unlisted()
        window.model.dismissNewMessage()
        window.open("Ada", "Alan")
        assertNull(window.notice)
        assertFalse(window.ready.hasDoubt)
    }

    @Test
    fun aDirectMessageTakesNoKeyAndIsHeldUpByNothing() = once {
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        window.toggle("Alan")
        window.press()
        assertEquals(1, keys.size)
        assertEquals(1, api.opened.size)
        window.open("Ada", "Alan")
        assertEquals("the doubt is still there", GroupNotice.MayExist, window.notice)
    }

    /** The server named the group as readable: a leave must not go by an older "not found". */
    @Test
    fun aNamedGroupCountsAsSeen() = once {
        val window = window()
        listFails = true
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        val id = server.made.single()
        assertEquals(0, conversations.accesses(id))
        window.toggle("Grace")
        window.pressLater()
        assertEquals(1, conversations.accesses(id))
        window.pressLater()
        assertEquals(1, conversations.accesses(server.made.last()))
    }

    /** An api from before UL-1038: as it was, and the words say nothing that is untrue there. */
    @Test
    fun anOlderServerIgnoresTheKey() = once {
        server.ignoresKeys = true
        val window = window()
        window.open("Ada", "Alan")
        server.next(Fate.AnswerLost())
        window.press()
        window.pressLater()
        assertEquals(2, server.groups.size)
        assertEquals(server.made.last(), window.opened())
    }

    /**
     * Two windows, two workspaces, sign-ins, lost, late and refused answers in any order. A press sends at most one request, and
     * nothing is sent without one; the key changes only when nothing under it is in doubt; no group exists that the user was not
     * told of, unless the key that finds it is kept.
     */
    @Test
    fun anyOrderMakesNoGroupBehindTheUsersBack() {
        var checked = 0
        for (seed in 0 until 150) once {
            val random = Random(seed)
            val log = mutableListOf<String>()
            val windows = mutableListOf(window(), window())

            /** The key in doubt of each sign-in and workspace, kept apart from the code. */
            val doubts = mutableMapOf<Pair<Int, String>, UUID>()
            val told = mutableSetOf<String>()
            var settled = 0

            fun settle() {
                scope.runCurrent()
                val opened = windows.mapNotNull { it.opened() }
                told += opened
                // In the order they were sent: one is out at a time.
                while (settled < server.posts.size) {
                    val post = server.posts[settled]
                    val place = post.author to post.slug
                    val isOut = server.heard[settled] == null && attempts.of(post.author, post.slug).state.value.isSending && tokens.signIns.current == post.author
                    if (isOut) break
                    when (server.heard[settled]) {
                        "reused" -> doubts -= place
                        // Only what got on screen was told.
                        "made" -> if (server.groups.single { it.key == post.key }.id.toString() in opened) doubts -= place else doubts[place] = checkNotNull(post.key)
                        "refused" -> Unit
                        else -> doubts[place] = checkNotNull(post.key)
                    }
                    settled++
                }
                for (window in windows) {
                    val ready = window.model.newMessage.value as? NewMessageState.Ready ?: continue
                    val signIn = tokens.signIns.current ?: continue
                    val slug = current.slug.value ?: "team"
                    if (ready.notice is GroupNotice.EarlierExists || ready.notice == GroupNotice.EarlierLeft) {
                        // The 409 was about the group of the key that was in doubt until then.
                        server.groups.filter { it.author == signIn && it.slug == slug && it.key == server.posts.last { p -> p.slug == slug && p.author == signIn }.key }
                            .forEach { told += it.id.toString() }
                    }
                }
            }

            repeat(40) { step ->
                val window = windows.random(random)
                val before = server.posts.size
                val action = random.nextInt(15)
                log += "$step:$action"
                time += listOf(0L, 100L, 1_000L).random(random)
                when (action) {
                    0, 1 -> if (window.model.newMessage.value == null) window.open("Ada", "Alan")
                    2 -> window.toggle(listOf("Ada", "Alan", "Grace").random(random))
                    in 3..6 -> {
                        // Time goes by meanwhile: a request that is out may be given up.
                        if (window.model.newMessage.value == null) window.open(*listOf("Ada", "Alan", "Grace").shuffled(random).take(random.nextInt(2, 4)).toTypedArray())
                        settle()
                        if (random.nextInt(3) == 0 && server.gate == null) server.gate = CompletableDeferred()
                        server.fates.clear()
                        server.next(
                            listOf(Fate.Answered, Fate.Answered, Fate.AnswerLost(), Fate.AnswerLost(502), Fate.Late, Fate.Refused(404), Fate.NeverLeft, Fate.Unreadable).random(random),
                        )
                        window.press()
                    }
                    7 -> {
                        server.gate?.complete(Unit)
                        server.gate = null
                    }
                    8 -> server.deliverLate()
                    9 -> window.model.dismissNewMessage()
                    10 -> go(if (current.slug.value == "other") "team" else "other")
                    11 -> window.openEarlier()
                    14 -> window.model.leave()
                    12 -> server.groups.randomOrNull(random)?.isLeft = true
                    13 -> if (random.nextInt(4) == 0) {
                        signIn("s$step")
                    } else {
                        window.end()
                        windows[windows.indexOf(window)] = window()
                    }
                }
                val sent = server.posts.drop(before)
                assertTrue("seed $seed $log", sent.size <= if (action in 3..6) 1 else 0)
                sent.singleOrNull()?.let { post ->
                    val kept = doubts[post.author to post.slug]
                    if (kept != null) assertEquals("seed $seed $log", kept, post.key)
                    else assertTrue("seed $seed $log ${server.posts.map { "${it.author} ${it.slug} ${it.key.toString().takeLast(4)}" }} ${server.heard}", server.posts.dropLast(1).none { it.key == post.key })
                    checked++
                }
                settle()
                val signIn = tokens.signIns.current
                for (group in server.groups.filter { it.author == signIn && it.id.toString() !in told }) {
                    val attempt = attempts.of(group.author, group.slug).state.value
                    val isKept = attempt.isSending || attempt.unanswered.isNotEmpty()
                    assertTrue("seed $seed $log: ${group.id}", isKept && server.posts.last { it.author == group.author && it.slug == group.slug }.key == group.key)
                }
            }
            server.gate?.complete(Unit)
            assertEquals("no key makes two groups", server.groups.size, server.groups.map { it.key }.toSet().size)
            windows.forEach { it.end() }
        }
        assertTrue("$checked", checked > 500)
    }
}

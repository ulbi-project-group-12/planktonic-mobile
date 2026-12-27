package app.mobile

import app.mobile.api.models.WorkspaceGetPresence200Response
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.PresenceRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who is online (UL-598), through the real realtime handler and list reads. No time passes, so nothing is repeated by a pause. */
@OptIn(ExperimentalCoroutinesApi::class)
class PresenceRepositoryTest {
    private val ada = idOf("user:Ada").toString()
    private val grace = idOf("user:Grace").toString()
    private val linus = idOf("user:Linus").toString()
    private val direct = idOf("dm:Grace").toString()

    private inner class App(val test: TestScope, scope: CoroutineScope) {
        val asked = mutableListOf<String>()
        private val answers = mutableListOf<CompletableDeferred<Set<String>>>()
        val workspaceApi = FakeWorkspaceApi().apply {
            list = { listOf(workspace("team"), workspace("other")) }
            presence = { slug ->
                asked += slug
                val answer = CompletableDeferred<Set<String>>().also { answers += it }
                WorkspaceGetPresence200Response(answer.await().map(UUID::fromString))
            }
        }
        val tokens = signedInStore()
        val channelsApi = FakeChannelsApi().apply { directMessages = { listOf(directMessage("Grace")) } }
        val presence = PresenceRepository(SessionApi(workspaceApi), tokens.signIns, scope)
        val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC") }
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
        val conversations = ConversationRepository(
            FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, presence = presence,
        )
        private val messages = MessageRepository(FakeMessageDao(), SessionApi(FakeMessagesApi()), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 0L }, tokens.signIns)
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, presence = presence)

        val online get() = presence.online.value

        suspend fun connect() {
            sync.onState(ConnectionState.CONNECTING)
            sync.onState(ConnectionState.SYNCING)
            catchUp()
            sync.onState(ConnectionState.CONNECTED)
            test.runCurrent()
        }

        /** As [app.mobile.realtime.RealtimeClient] does: a failed one does not keep the connection from being up. */
        suspend fun catchUp() {
            try {
                sync.onConnected()
            } catch (_: IOException) {
            }
        }

        fun answer(index: Int, vararg ids: String) {
            answers[index].complete(ids.toSet())
            test.runCurrent()
        }

        fun fail(index: Int, failure: Exception) {
            answers[index].completeExceptionally(failure)
            test.runCurrent()
        }

        suspend fun changed(userId: String, status: String) {
            sync.onEvent("presence:changed", buildJsonObject { put("userId", userId); put("status", status) })
            test.runCurrent()
        }

        /** Reads the lists as the screen does; false when that failed. */
        suspend fun readLists(slug: String = "team"): Boolean = try {
            conversations.refresh(slug)
            true
        } catch (_: Exception) {
            false
        }.also { test.runCurrent() }

        fun refuse(isRefused: Boolean, code: Int = 404) {
            channelsApi.directMessages = { if (isRefused) throw httpError(code) else listOf(directMessage("Grace")) }
        }

        suspend fun switchTo(slug: String) {
            workspaces.switchTo(slug)
            test.runCurrent()
        }
    }

    private fun runPresenceTest(test: suspend App.() -> Unit) = runTest {
        val job = SupervisorJob()
        try {
            val app = App(this, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
            app.workspaces.refresh()
            runCurrent()
            app.test()
        } finally {
            job.cancel()
        }
    }

    private suspend fun App.connectedWith(vararg ids: String) {
        connect()
        answer(0, *ids)
        assertEquals(ids.toSet(), online)
    }

    @Test
    fun theSnapshotAndTheEventsOverItSayWhoIsOnline() = runPresenceTest {
        connectedWith(ada, grace)
        changed(linus, "online")
        changed(ada, "offline")
        assertEquals(setOf(grace, linus), online)
        assertEquals(listOf("team"), asked)
        assertEquals(mapOf(direct to grace), conversations.peers.value)
    }

    @Test
    fun theSnapshotIsReadOnceTheCatchUpIsOver() = runPresenceTest {
        sync.onState(ConnectionState.SYNCING)
        catchUp()
        test.runCurrent()
        assertEquals(emptyList<String>(), asked)
        sync.onState(ConnectionState.CONNECTED)
        test.runCurrent()
        assertEquals(1, asked.size)
    }

    @Test
    fun aConnectionLostDuringItsCatchUpReadsNothing() = runPresenceTest {
        sync.onState(ConnectionState.SYNCING)
        sync.onState(ConnectionState.RECONNECTING)
        test.runCurrent()
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun nothingIsKnownWithoutASnapshot() = runPresenceTest {
        changed(grace, "online")
        assertNull(online)
        connect()
        changed(grace, "online")
        assertNull(online)
    }

    @Test
    fun nothingIsKnownWhileNotConnected() {
        for (state in ConnectionState.entries - ConnectionState.CONNECTED) runPresenceTest {
            connectedWith(grace)
            sync.onState(state)
            assertNull("$state", online)
            changed(linus, "online")
            assertNull("$state", online)
            readLists()
            assertEquals(1, asked.size)
        }
    }

    @Test
    fun aSnapshotOfAnEarlierConnectionIsDropped() = runPresenceTest {
        connect()
        sync.onState(ConnectionState.RECONNECTING)
        answer(0, grace)
        assertNull(online)
        connect()
        assertNull(online)
        answer(1, linus)
        assertEquals(setOf(linus), online)
    }

    @Test
    fun anEventDuringTheSnapshotReadsItOnceMore() = runPresenceTest {
        connect()
        changed(grace, "online")
        changed(ada, "online")
        answer(0, linus)
        assertNull(online)
        assertEquals(2, asked.size)
        // Over the second answer, and no third request.
        changed(linus, "offline")
        changed(ada, "online")
        answer(1, grace, linus)
        assertEquals(setOf(grace, ada), online)
        assertEquals(2, asked.size)
    }

    /** Each of the two reads. */
    @Test
    fun aFailedReadLeavesItUnknownUntilTheNextConnect() {
        for (failure in listOf(httpError(503), httpError(429), httpError(500), IOException("lost"))) for (second in listOf(false, true)) runPresenceTest {
            connect()
            if (second) {
                changed(grace, "online")
                answer(0, grace)
            }
            val reads = asked.size
            fail(reads - 1, failure)
            assertNull(online)
            changed(grace, "online")
            readLists()
            assertNull(online)
            assertEquals(reads, asked.size)
            sync.onState(ConnectionState.RECONNECTING)
            connect()
            answer(reads, grace)
            assertEquals(setOf(grace), online)
        }
    }

    @Test
    fun anotherWorkspaceIsReadAnew() = runPresenceTest {
        connectedWith(grace)
        switchTo("other")
        assertNull(online)
        switchTo("team")
        assertEquals(listOf("team", "other", "team"), asked)
        answer(1, ada)
        assertNull(online)
        answer(2, linus)
        assertEquals(setOf(linus), online)
        // A list of the workspace that is not open says nothing here.
        refuse(true)
        readLists("other")
        assertEquals(setOf(linus), online)
    }

    @Test
    fun aWorkspaceOpenedWhileDisconnectedIsReadByTheConnect() = runPresenceTest {
        switchTo("other")
        assertEquals(emptyList<String>(), asked)
        connect()
        assertEquals(listOf("other"), asked)
    }

    @Test
    fun aWorkspaceOpenedAfterTheConnectIsRead() = runTest {
        val job = SupervisorJob()
        val app = App(this, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        app.connect()
        assertEquals(emptyList<String>(), app.asked)
        app.workspaces.refresh()
        runCurrent()
        assertEquals(listOf("team"), app.asked)
        job.cancel()
    }

    @Test
    fun aSignOutForgetsAndDropsALateAnswer() = runPresenceTest {
        connectedWith(grace)
        presence.onSignOut()
        assertNull(online)
        assertEquals(1, asked.size)
        // One that is out at the sign-out; the next account's connection is up when it is answered.
        sync.onState(ConnectionState.RECONNECTING)
        connect()
        tokens.signIns.change {
            presence.onSignOut()
            tokens.save(Tokens("other", "other"))
        }
        answer(1, grace)
        assertNull(online)
        sync.onState(ConnectionState.OFFLINE)
        connect()
        assertEquals(3, asked.size)
        answer(2, linus)
        assertEquals(setOf(linus), online)
    }

    @Test
    fun aReadThatHadNotGoneOutIsNotMadeForTheNextAccount() = runPresenceTest {
        sync.onState(ConnectionState.CONNECTED)
        tokens.save(Tokens("other", "other"))
        test.runCurrent()
        assertEquals(emptyList<String>(), asked)
        assertNull(online)
    }

    /** Before anybody told the repository of the sign-out. */
    @Test
    fun anAnswerAfterTheSessionEndedIsNobodys() = runPresenceTest {
        connect()
        tokens.save(null)
        answer(0, grace)
        assertNull(online)
    }

    @Test
    fun aSignOutForgetsWhoTheDirectMessagesAreWith() = runPresenceTest {
        readLists()
        assertEquals(mapOf(direct to grace), conversations.peers.value)
        conversations.onSignOut()
        assertEquals(emptyMap<String, String>(), conversations.peers.value)
    }

    @Test
    fun aRefusedWorkspaceIsUnknownUntilItsListsAreReadAgain() {
        for (code in listOf(403, 404)) runPresenceTest {
            connectedWith(grace)
            refuse(true, code)
            readLists()
            assertNull(online)
            changed(grace, "online")
            assertNull(online)
            assertEquals(1, asked.size)
            refuse(false)
            readLists()
            answer(1, grace)
            assertEquals(setOf(grace), online)
            // Once.
            readLists()
            assertEquals(2, asked.size)
        }
    }

    /** Access comes back on the same connection. */
    @Test
    fun aRefusedSnapshotIsReadAgainOnceTheListsAre() {
        for (code in listOf(403, 404)) runPresenceTest {
            refuse(true, code)
            connect()
            fail(0, httpError(code))
            readLists()
            assertEquals(1, asked.size)
            refuse(false)
            readLists()
            assertEquals(2, asked.size)
            answer(1, grace)
            assertEquals(setOf(grace), online)
        }
    }

    @Test
    fun aRefusedSnapshotIsNotAskedAgainByItself() = runPresenceTest {
        connect()
        fail(0, httpError(404))
        assertEquals(1, asked.size)
        readLists()
        fail(1, httpError(404))
        assertEquals(2, asked.size)
    }

    /** A list asked for before the refused question proves nothing; one asked for after it does, whichever came first. */
    @Test
    fun onlyAListAskedAfterTheRefusedSnapshotReadsAgain() = runPresenceTest {
        val held = CompletableDeferred<Unit>()
        connect()
        sync.onState(ConnectionState.RECONNECTING)
        channelsApi.beforeGroups = { held.await() }
        val early = test.launch { conversations.refresh("team") }
        test.runCurrent()
        channelsApi.beforeGroups = {}
        sync.onState(ConnectionState.CONNECTED)
        test.runCurrent()
        assertEquals(2, asked.size)
        fail(1, httpError(404))
        held.complete(Unit)
        early.join()
        test.runCurrent()
        assertEquals(2, asked.size)

        readLists()
        assertEquals(3, asked.size)
        readLists()
        fail(2, httpError(404))
        assertEquals(4, asked.size)
        answer(3, grace)
        assertEquals(setOf(grace), online)
    }

    @Test
    fun anOlderRefusalOfTheListsTakesNothingAway() = runPresenceTest {
        connectedWith(grace)
        val held = CompletableDeferred<Unit>()
        channelsApi.directMessages = { held.await(); throw httpError(404) }
        val old = test.launch { runCatching { conversations.refresh("team") } }
        test.runCurrent()
        refuse(false)
        readLists()
        held.complete(Unit)
        old.join()
        assertEquals(setOf(grace), online)
        assertEquals(1, asked.size)
    }

    @Test
    fun aSnapshotAskedBeforeTheListsWereRefusedIsDropped() = runPresenceTest {
        connect()
        refuse(true)
        readLists()
        answer(0, grace)
        assertNull(online)
        refuse(false)
        readLists()
        assertEquals(2, asked.size)
    }

    /** The refusal waits for the lists also when the snapshot that was asked for after it fails. */
    @Test
    fun aFailedSnapshotDoesNotForgetTheRefusalOfTheLists() = runPresenceTest {
        connectedWith(grace)
        val held = CompletableDeferred<Unit>()
        channelsApi.directMessages = { held.await(); throw httpError(404) }
        val old = test.launch { runCatching { conversations.refresh("team") } }
        test.runCurrent()
        sync.onState(ConnectionState.RECONNECTING)
        sync.onState(ConnectionState.CONNECTED)
        test.runCurrent()
        held.complete(Unit)
        old.join()
        fail(1, httpError(503))
        assertNull(online)
        refuse(false)
        readLists()
        assertEquals(3, asked.size)
    }

    @Test
    fun aFailedListReadTakesNothingAway() = runPresenceTest {
        connectedWith(grace)
        channelsApi.directMessages = { throw httpError(503) }
        readLists()
        channelsApi.directMessages = { throw IOException("lost") }
        readLists()
        assertEquals(setOf(grace), online)
    }

    @Test
    fun aWorkspaceThatIsBackIsNotReadWhileDisconnected() = runPresenceTest {
        connectedWith(grace)
        refuse(true)
        readLists()
        sync.onState(ConnectionState.OFFLINE)
        refuse(false)
        readLists()
        assertEquals(1, asked.size)
    }

    @Test
    fun nothingIsSaidOfSomebodyWhoLeftTheWorkspace() = runPresenceTest {
        connectedWith(ada, grace, linus)
        channelsApi.directMessages = { listOf(directMessage("Grace", active = false)) }
        channelsApi.groups = { listOf(groupConversation("Ada", "Linus").let { group -> group.copy(participants = group.participants.map { it.copy(active = it.name != "Linus") }) }) }
        readLists()
        assertEquals(setOf(ada), online)
        assertEquals(emptyMap<String, String>(), conversations.peers.value)
        // Back: the next event tells.
        refuse(false)
        readLists()
        assertEquals(setOf(ada), online)
        assertEquals(mapOf(direct to grace), conversations.peers.value)
        changed(grace, "online")
        assertEquals(setOf(ada, grace), online)
    }

    @Test
    fun aSnapshotOlderThanSomebodysLeavingDoesNotBringThemBack() = runPresenceTest {
        connect()
        channelsApi.directMessages = { listOf(directMessage("Grace", active = false)) }
        readLists()
        answer(0, ada, grace)
        assertEquals(setOf(ada), online)
    }

    /** Somebody who came back: the lists were asked for before the snapshot that has them. */
    @Test
    fun anOlderListTakesNobodyOutOfANewerSnapshot() {
        for (listFirst in listOf(true, false)) runPresenceTest {
            val held = CompletableDeferred<Unit>()
            channelsApi.directMessages = { held.await(); listOf(directMessage("Grace", active = false)) }
            val old = test.launch { conversations.refresh("team") }
            test.runCurrent()
            sync.onState(ConnectionState.CONNECTED)
            test.runCurrent()
            if (!listFirst) answer(0, grace)
            held.complete(Unit)
            old.join()
            if (listFirst) answer(0, grace)
            assertEquals(setOf(grace), online)
        }
    }

    /** They came, left the workspace, went offline and came back: no event told of the last three. */
    @Test
    fun anEventOlderThanSomebodysLeavingDoesNotBringThemBack() {
        for (second in listOf(true, false)) runPresenceTest {
            connect()
            if (second) {
                changed(linus, "online")
                answer(0)
            }
            changed(grace, "online")
            channelsApi.directMessages = { listOf(directMessage("Grace", active = false)) }
            readLists()
            refuse(false)
            readLists()
            answer(asked.size - 1, ada)
            assertEquals(setOf(ada), online)
        }
    }

    /** What came during the first read is in the second one's answer, or no longer so. */
    @Test
    fun theSecondReadTakesNoEventOfTheFirst() = runPresenceTest {
        connect()
        changed(linus, "online")
        answer(0, linus)
        answer(1, grace)
        assertEquals(setOf(grace), online)
    }

    @Test
    fun aListAskedBeforeTheSecondReadTakesNobodyOutOfIt() = runPresenceTest {
        val held = CompletableDeferred<Unit>()
        connect()
        channelsApi.directMessages = { held.await(); listOf(directMessage("Grace", active = false)) }
        val old = test.launch { conversations.refresh("team") }
        test.runCurrent()
        changed(linus, "online")
        answer(0)
        held.complete(Unit)
        old.join()
        answer(1, grace)
        assertEquals(setOf(grace), online)
    }

    /** Whether the snapshot that was asked for after the lists is answered before or after their refusal. */
    @Test
    fun aRefusalOlderThanTheSnapshotTakesNothingAway() {
        for (refusedFirst in listOf(true, false)) runPresenceTest {
            val held = CompletableDeferred<Unit>()
            channelsApi.directMessages = { held.await(); throw httpError(404) }
            val old = test.launch { runCatching { conversations.refresh("team") } }
            test.runCurrent()
            sync.onState(ConnectionState.CONNECTED)
            test.runCurrent()
            if (!refusedFirst) answer(0, grace)
            held.complete(Unit)
            old.join()
            if (refusedFirst) answer(0, grace)
            assertEquals(setOf(grace), online)
            assertEquals(1, asked.size)
        }
    }

    @Test
    fun theSameWorkspaceOpenedAgainAndTheListOfAnotherChangeNothing() = runPresenceTest {
        connectedWith(grace)
        presence.open("team")
        channelsApi.directMessages = { listOf(directMessage("Grace", active = false)) }
        readLists("other")
        assertEquals(setOf(grace), online)
        assertEquals(1, asked.size)
    }

    @Test
    fun theSecondReadKnowsWhoCameBack() = runPresenceTest {
        connect()
        channelsApi.directMessages = { listOf(directMessage("Grace", active = false)) }
        readLists()
        changed(linus, "online")
        answer(0)
        answer(1, grace, linus)
        assertEquals(setOf(grace, linus), online)
    }

    @Test
    fun aStatusOfANewerServerIsNotOnlineAndADamagedEventIsNothing() = runPresenceTest {
        connectedWith(grace, linus)
        changed(grace, "away")
        assertEquals(setOf(linus), online)
        val damaged: List<JsonElement?> = listOf(
            null, JsonPrimitive("x"), buildJsonObject { put("userId", linus) }, buildJsonObject { put("userId", "nobody"); put("status", "online") },
        )
        damaged.forEach { sync.onEvent("presence:changed", it) }
        assertEquals(setOf(linus), online)
    }

    @Test
    fun idsAreComparedInLowerCase() = runPresenceTest {
        connectedWith(grace)
        changed(grace.uppercase(), "offline")
        assertEquals(emptySet<String>(), online)
        presence.apply(linus.uppercase(), isOnline = true)
        assertEquals(setOf(linus), online)
    }

    /**
     * People come and go, events are handled late, reads are answered late, out of date, refused or not at all, the
     * connection drops, the workspace changes and access to it goes and comes back. Nothing is known without a snapshot
     * of this connection, workspace and access; once every event has been handled, what is known is the truth; and
     * nothing is asked for but what the model asks for.
     */
    @Test
    fun whatIsSaidIsTrueWhateverTheOrder() {
        var known = 0
        var overAnswer = 0
        for (seed in 0 until 300) runPresenceTest {
            class Read(val then: Set<String>, val second: Boolean, val isRefused: Boolean) {
                var isCurrent = true
                var sawEvent = false
            }
            val random = Random(seed)
            val people = listOf(ada, grace, linus)
            var truth = emptySet<String>()
            val events = ArrayDeque<Pair<String, Boolean>>()
            val reads = mutableMapOf<Int, Read>()
            var requests = 0
            var isConnected = false
            var isKnown = false
            var isIn = true
            // The server said no, and a list asked for later has not said yes.
            var isRefused = false
            var slug = "team"
            fun ask(second: Boolean = false) {
                reads[requests++] = Read(truth, second, isRefused = !isIn)
                isRefused = false
            }
            fun forget() {
                reads.values.forEach { it.isCurrent = false }
                isKnown = false
            }
            repeat(120) { step ->
                val where = "seed $seed, step $step"
                when (val op = random.nextInt(24)) {
                    0, 1 -> if (isConnected) {
                        if (op == 0) {
                            sync.onState(listOf(ConnectionState.RECONNECTING, ConnectionState.OFFLINE).random(random))
                            isConnected = false
                            events.clear()
                            forget()
                        } else {
                            slug = if (slug == "team") "other" else "team"
                            switchTo(slug)
                            forget()
                            ask()
                        }
                    }
                    2 -> {
                        isIn = !isIn
                        refuse(!isIn)
                        readLists(slug)
                        if (!isIn) {
                            events.clear()
                            forget()
                            isRefused = true
                        } else if (isConnected && isRefused) {
                            forget()
                            ask()
                        }
                    }
                    3 -> {
                        readLists(slug)
                        if (!isIn) {
                            forget()
                            isRefused = true
                        }
                    }
                    in 4..11 -> {
                        val id = people.random(random)
                        val comes = id !in truth
                        truth = if (comes) truth + id else truth - id
                        if (isConnected && isIn) events += id to comes
                    }
                    in 12..19 -> events.removeFirstOrNull()?.let { (id, comes) ->
                        changed(id, if (comes) "online" else "offline")
                        reads.values.forEach { it.sawEvent = true }
                    }
                    else -> (if (random.nextInt(3) == 0) reads.keys.randomOrNull(random) else reads.keys.maxOrNull())?.let { index ->
                        val read = reads.remove(index)!!
                        val fails = random.nextInt(5) == 0
                        when {
                            read.isRefused -> fail(index, httpError(404))
                            fails -> fail(index, httpError(503))
                            else -> answer(index, *(if (random.nextBoolean()) read.then else truth).toTypedArray())
                        }
                        when {
                            !read.isCurrent -> Unit
                            // The lists have said since that the user is in again.
                            read.isRefused && isIn -> ask()
                            read.isRefused -> isRefused = true
                            fails -> Unit
                            read.sawEvent && !read.second -> ask(second = true)
                            else -> {
                                isKnown = true
                                if (read.sawEvent) overAnswer++
                            }
                        }
                    }
                }
                if (!isConnected && random.nextBoolean()) {
                    connect()
                    isConnected = true
                    ask()
                }
                if (!isKnown) assertNull(where, online) else if (events.isEmpty()) assertEquals(where, truth, online)
                if (isKnown) known++
                assertEquals(where, requests, asked.size)
            }
        }
        assertTrue("The runs reach too little: $known, $overAnswer", known > 1000 && overAnswer > 50)
    }
}

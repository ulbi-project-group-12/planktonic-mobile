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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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

/** Who is online (UL-598), through the real realtime handler and list reads. Time passes only where a test says so: nothing else is repeated by a pause. */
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
        val messagesApi = FakeMessagesApi()
        val messages = MessageRepository(FakeMessageDao(), SessionApi(messagesApi), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 0L }, tokens.signIns)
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
            } catch (_: Exception) {
            }
        }

        /** The lists fail during the catch-up, or a feed does; the socket stays. */
        suspend fun connectWithFailure() {
            channelsApi.directMessages = { throw httpError(503) }
            connect()
        }

        /** The lists that a failed catch-up owes are read after a pause; no other test lets time pass. */
        suspend fun listsRecover() {
            refuse(false)
            test.advanceTimeBy(RealtimeSync.LONGEST_SETTLE_PAUSE_MS * 2)
            test.runCurrent()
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

    /** It came after the list was asked for, and says more than the list. */
    @Test
    fun anEventNewerThanTheListsAskingStays() {
        for (isKnown in listOf(true, false)) runPresenceTest {
            connect()
            if (isKnown) answer(0)
            val held = CompletableDeferred<Unit>()
            channelsApi.directMessages = { held.await(); listOf(directMessage("Grace", active = false)) }
            val list = test.launch { conversations.refresh("team") }
            test.runCurrent()
            changed(grace, "online")
            held.complete(Unit)
            list.join()
            if (!isKnown) {
                answer(0)
                assertEquals("The event asks for a second read", 2, asked.size)
                // Older than the event as well: the server had not seen it yet.
                answer(1, grace)
            }
            assertEquals(setOf(grace), online)
        }
    }

    /** In the second read, whose answer nothing repeats. */
    @Test
    fun anEventNewerThanTheListsAskingStaysOverTheSecondAnswer() = runPresenceTest {
        connect()
        changed(linus, "online")
        answer(0)
        val held = CompletableDeferred<Unit>()
        channelsApi.directMessages = { held.await(); listOf(directMessage("Grace", active = false)) }
        val list = test.launch { conversations.refresh("team") }
        test.runCurrent()
        changed(grace, "online")
        held.complete(Unit)
        list.join()
        answer(1, linus)
        assertEquals(setOf(grace, linus), online)
    }

    /** An older list that is answered last takes back neither a newer list's word nor an event. */
    @Test
    fun aListOlderThanAnEventSaysNothingOfThem() = runPresenceTest {
        connectedWith(ada)
        val held = CompletableDeferred<Unit>()
        channelsApi.directMessages = { held.await(); listOf(directMessage("Grace", active = false)) }
        val old = test.launch { conversations.refresh("team") }
        test.runCurrent()
        changed(grace, "online")
        refuse(false)
        readLists()
        held.complete(Unit)
        old.join()
        assertEquals(setOf(ada, grace), online)
    }

    @Test
    fun aServerThatIsBackOnTheSameConnectionIsReadOnceMore() = runPresenceTest {
        connectWithFailure()
        fail(0, httpError(503))
        assertEquals(1, asked.size)
        listsRecover()
        assertEquals(2, asked.size)
        fail(1, httpError(503))
        // Once for a connection, whatever else is read.
        channelsApi.directMessages = { throw httpError(503) }
        sync.askForList()
        test.runCurrent()
        listsRecover()
        assertEquals(2, asked.size)
        assertNull(online)
        // The next one has its own.
        sync.onState(ConnectionState.RECONNECTING)
        connectWithFailure()
        fail(2, IOException("lost"))
        listsRecover()
        answer(3, grace)
        assertEquals(setOf(grace), online)
    }

    @Test
    fun aServerThatIsBackDuringTheReadIsReadOnceMoreWhenThatFails() = runPresenceTest {
        connectWithFailure()
        listsRecover()
        assertEquals(1, asked.size)
        fail(0, httpError(503))
        assertEquals(2, asked.size)
        fail(1, httpError(503))
        assertEquals(2, asked.size)
        assertNull(online)
    }

    /** The reload does not wait for the feeds of the catch-up. */
    @Test
    fun aServerThatIsBackBeforeTheCatchUpIsOverIsRememberedToo() = runPresenceTest {
        channelsApi.directMessages = { throw httpError(503) }
        sync.onState(ConnectionState.SYNCING)
        catchUp()
        listsRecover()
        assertEquals(0, asked.size)
        sync.onState(ConnectionState.CONNECTED)
        test.runCurrent()
        fail(0, httpError(503))
        answer(1, grace)
        assertEquals(setOf(grace), online)
    }

    @Test
    fun aServerThatIsBackReadsNothingThatIsKnownOrRefused() {
        for (code in listOf(null, 403, 404)) for (backFirst in listOf(false, true)) runPresenceTest {
            connectWithFailure()
            if (backFirst) listsRecover()
            // A list asked for after the refused question would read again: only the one that is owed is.
            if (code == null) answer(0, grace) else fail(0, httpError(code))
            val reads = asked.size
            if (!backFirst) listsRecover()
            if (code == null) {
                assertEquals(1, asked.size)
                assertEquals(setOf(grace), online)
            } else {
                assertEquals("By the list, once", 2, asked.size)
                fail(1, httpError(code))
                assertEquals(2, asked.size)
            }
            assertTrue(reads in 1..2)
        }
    }

    /** The lists are read well: then it is a feed that was missing. */
    @Test
    fun aFeedThatIsReadAgainMeansThatTheServerIsBack() = runPresenceTest {
        readLists()
        messages.refreshLatest(direct)
        messagesApi.listFailure = { httpError(503) }
        connect()
        fail(0, httpError(503))
        assertEquals(1, asked.size)
        messagesApi.listFailure = null
        listsRecover()
        assertEquals(2, asked.size)
        answer(1, grace)
        assertEquals(setOf(grace), online)
    }

    /** A list read that outlives its connection says nothing of what the next one missed. */
    @Test
    fun aRecoveryOfAnEarlierConnectionLeavesThisOneItsOwn() = runPresenceTest {
        connect()
        val held = CompletableDeferred<Unit>()
        channelsApi.directMessages = { held.await(); listOf(directMessage("Grace")) }
        sync.askForList()
        test.runCurrent()
        sync.onState(ConnectionState.RECONNECTING)
        connectWithFailure()
        fail(1, httpError(503))
        held.complete(Unit)
        test.runCurrent()
        assertEquals(2, asked.size)
        listsRecover()
        assertEquals(3, asked.size)
    }

    /** What the connection before had missed is no failure of this one. */
    @Test
    fun aConnectThatMissedNothingReadsNoMore() {
        for (wasUp in listOf(true, false)) runPresenceTest {
            channelsApi.directMessages = { throw httpError(503) }
            sync.onState(ConnectionState.SYNCING)
            catchUp()
            if (wasUp) sync.onState(ConnectionState.CONNECTED)
            test.runCurrent()
            sync.onState(ConnectionState.RECONNECTING)
            refuse(false)
            connect()
            val reads = asked.size
            fail(reads - 1, httpError(503))
            listsRecover()
            assertEquals(reads, asked.size)
        }
    }

    @Test
    fun aRecoveryJustBeforeTheConnectionIsUpUsesNothingUp() = runPresenceTest {
        sync.onState(ConnectionState.SYNCING)
        catchUp()
        presence.recovered("team")
        sync.onState(ConnectionState.CONNECTED)
        test.runCurrent()
        fail(0, httpError(503))
        presence.recovered("team")
        test.runCurrent()
        assertEquals(2, asked.size)
    }

    /** The server did answer: it is asked for such a feed only every ten minutes. */
    @Test
    fun aRefusedFeedIsNeitherAFailureNorWaitedFor() {
        for (anotherFails in listOf(false, true)) runPresenceTest {
            readLists()
            messages.refreshLatest(direct)
            if (anotherFails) messages.refreshLatest(idOf("dm:Ada").toString())
            var failures = 0
            messagesApi.listFailure = { httpError(if (failures++ == 0) 404 else 503) }
            if (!anotherFails) messagesApi.listFailure = { httpError(404) }
            connect()
            assertEquals(1, messages.refused.value.size)
            assertEquals(if (anotherFails) 2 else 1, messages.failing.value.size)
            fail(0, httpError(503))
            if (anotherFails) messagesApi.listFailure = null
            listsRecover()
            assertEquals(if (anotherFails) 2 else 1, asked.size)
        }
    }

    /** Whoever tells of a recovery, and however often. */
    @Test
    fun aConnectionHasOneReadMore() = runPresenceTest {
        connect()
        fail(0, httpError(503))
        presence.recovered("team")
        test.runCurrent()
        fail(1, httpError(503))
        presence.recovered("team")
        test.runCurrent()
        assertEquals(2, asked.size)
    }

    /** The event was heard before the snapshot that is shown was answered, and after the list was asked for. */
    @Test
    fun aListOlderThanAnEventThatTheSnapshotTookSaysNothing() = runPresenceTest {
        connect()
        changed(linus, "online")
        answer(0)
        val held = CompletableDeferred<Unit>()
        channelsApi.directMessages = { held.await(); listOf(directMessage("Grace", active = false)) }
        val list = test.launch { conversations.refresh("team") }
        test.runCurrent()
        changed(grace, "online")
        answer(1, linus)
        held.complete(Unit)
        list.join()
        assertEquals(setOf(grace, linus), online)
    }

    /** One list names them, another fails before or after it, or hangs. */
    @Test
    fun somebodyWhoLeftIsForgottenThoughAnotherListFails() {
        for (inGroup in listOf(true, false)) for (isKnown in listOf(true, false)) for (failsFirst in listOf(true, false)) runPresenceTest {
            connect()
            if (isKnown) answer(0, ada, grace)
            readLists()
            val listed = conversations.observe("team").first()
            val peers = conversations.peers.value
            val gates = List(2) { CompletableDeferred<Unit>() }
            val (names, fails) = gates
            val group = groupConversation("Grace").let { all -> all.copy(participants = all.participants.map { it.copy(active = false) }) }
            channelsApi.directMessages = { if (inGroup) emptyList() else names.await().let { listOf(directMessage("Grace", active = false)) } }
            channelsApi.groups = { if (inGroup) names.await().let { listOf(group) } else emptyList() }
            workspaceApi.projects = { fails.await().let { throw httpError(503) } }
            val list = test.launch { runCatching { conversations.refresh("team") } }
            test.runCurrent()
            for (gate in if (failsFirst) gates.reversed() else gates) {
                gate.complete(Unit)
                test.runCurrent()
                if (isKnown) assertEquals(if (names.isCompleted) setOf(ada) else setOf(ada, grace), online)
            }
            list.join()
            if (!isKnown) answer(0, ada, grace)
            assertEquals(setOf(ada), online)
            assertEquals("The stored lists are replaced as a whole", listed, conversations.observe("team").first())
            assertEquals(peers, conversations.peers.value)
        }
    }

    @Test
    fun aListOfAnotherWorkspaceIsNoReturnToThisOne() = runPresenceTest {
        connectedWith(grace)
        refuse(true)
        readLists()
        refuse(false)
        readLists("other")
        assertEquals(1, asked.size)
        readLists()
        assertEquals(2, asked.size)
    }

    @Test
    fun somebodyWhoLeftIsForgottenByAListOfTheWorkspaceOnScreenOnly() = runPresenceTest {
        connectedWith(ada, grace)
        channelsApi.directMessages = { listOf(directMessage("Grace", active = false)) }
        workspaceApi.projects = { throw httpError(503) }
        readLists("other")
        assertEquals(setOf(ada, grace), online)
    }

    /** Asked for in the order A, B, C: C is refused, then A, and B says nothing of what came after it. */
    @Test
    fun anOlderRefusalDoesNotReplaceANewerOne() = runPresenceTest {
        connectedWith(grace)
        val (a, b, c) = List(3) { CompletableDeferred<Boolean>() }
        for (gate in listOf(a, b, c)) {
            channelsApi.directMessages = { if (gate.await()) listOf(directMessage("Grace")) else throw httpError(404) }
            test.launch { runCatching { conversations.refresh("team") } }
            test.runCurrent()
        }
        for ((gate, isIn) in listOf(c to false, a to false, b to true)) {
            gate.complete(isIn)
            test.runCurrent()
        }
        assertNull(online)
        assertEquals(1, asked.size)
        refuse(false)
        readLists()
        assertEquals(2, asked.size)
    }

    /** The one read more is for the workspace whose list the connect missed. */
    @Test
    fun aRecoveryOfAnotherWorkspaceIsNotThisOnes() = runPresenceTest {
        connectWithFailure()
        switchTo("other")
        fail(1, httpError(503))
        // A list of the other one is read, for an event.
        refuse(false)
        sync.askForList()
        test.runCurrent()
        assertEquals(2, asked.size)
        assertNull(online)
        switchTo("team")
        fail(2, httpError(503))
        assertEquals(3, asked.size)
        listsRecover()
        assertEquals(4, asked.size)
        answer(3, grace)
        assertEquals(setOf(grace), online)
    }

    @Test
    fun aRecoveryThatWasRememberedIsNotForTheNextWorkspace() = runPresenceTest {
        connectWithFailure()
        listsRecover()
        switchTo("other")
        fail(1, httpError(503))
        assertEquals(2, asked.size)
        presence.recovered("team")
        test.runCurrent()
        assertEquals(2, asked.size)
    }

    /** The refusal drops the read that would have used it. */
    @Test
    fun aRememberedRecoveryOutlivesARefusal() = runPresenceTest {
        connectWithFailure()
        listsRecover()
        refuse(true)
        readLists()
        refuse(false)
        readLists()
        assertEquals(2, asked.size)
        fail(1, httpError(503))
        assertEquals(3, asked.size)
        fail(2, httpError(503))
        assertEquals(3, asked.size)
    }

    @Test
    fun aConnectionThatIsLostHasNothingToRecover() = runPresenceTest {
        connectWithFailure()
        fail(0, httpError(503))
        sync.onState(ConnectionState.RECONNECTING)
        listsRecover()
        assertEquals(1, asked.size)
    }

    /** Whichever list is refused, whichever fails otherwise, and in either order. */
    @Test
    fun aRefusalOfOneListCountsWhateverTheOthersSay() {
        val names = listOf("projects", "directs", "groups", "channels")
        for (refused in names) for (failing in names - refused) for (refusedFirst in listOf(true, false)) {
            // Its channels are asked for only once the projects are known.
            if ("channels" in listOf(refused, failing) && "projects" in listOf(refused, failing)) continue
            runPresenceTest {
                connectedWith(grace)
                val gates = names.associateWith { CompletableDeferred<Unit>() }
                suspend fun <T> said(name: String, answer: T): T {
                    gates.getValue(name).await()
                    if (name == refused) throw httpError(404)
                    if (name == failing) throw httpError(503)
                    return answer
                }
                workspaceApi.projects = { said("projects", listOf(project("CORE"))) }
                channelsApi.directMessages = { said("directs", listOf(directMessage("Grace"))) }
                channelsApi.groups = { said("groups", emptyList()) }
                channelsApi.channels = { said("channels", emptyList()) }
                var failure: Throwable? = null
                val list = test.launch { failure = runCatching { conversations.refresh("team") }.exceptionOrNull() }
                test.runCurrent()
                if ("channels" in listOf(refused, failing)) gates.getValue("projects").complete(Unit)
                test.runCurrent()
                val order = if (refusedFirst) listOf(refused, failing) else listOf(failing, refused)
                for (name in order) {
                    gates.getValue(name).complete(Unit)
                    test.runCurrent()
                    if (name == refused) assertNull("$refused refused, $failing failed", online) else if (!refusedFirst) assertEquals(setOf(grace), online)
                }
                gates.values.forEach { it.complete(Unit) }
                list.join()
                assertTrue("$failure", failure is retrofit2.HttpException)
                assertNull(online)
                assertEquals(1, asked.size)
                refuse(false)
                workspaceApi.projects = { emptyList() }
                channelsApi.groups = { emptyList() }
                readLists()
                assertEquals(2, asked.size)
            }
        }
    }

    /** The project list says at once that the load failed, as before; the hanging one is still heard, unless nobody waits. */
    @Test
    fun aListThatHangsDoesNotHoldBackTheFailureOfAnother() {
        for (isCancelled in listOf(false, true)) runPresenceTest {
            connectedWith(grace)
            val held = CompletableDeferred<Unit>()
            channelsApi.directMessages = { held.await(); throw httpError(404) }
            if (!isCancelled) workspaceApi.projects = { throw httpError(503) }
            val list = test.launch { runCatching { conversations.refresh("team") } }
            test.runCurrent()
            assertEquals(!isCancelled, list.isCompleted)
            list.cancel()
            test.runCurrent()
            held.complete(Unit)
            test.runCurrent()
            assertEquals(if (isCancelled) setOf(grace) else null, online)
        }
    }

    @Test
    fun aRefusalThatComesAfterTheSignInOrTheWorkspaceChangedSaysNothing() {
        for (signsOut in listOf(true, false)) runPresenceTest {
            connectedWith(grace)
            val held = CompletableDeferred<Unit>()
            channelsApi.directMessages = { held.await(); throw httpError(404) }
            workspaceApi.projects = { throw httpError(503) }
            readLists()
            sync.onState(ConnectionState.RECONNECTING)
            if (signsOut) tokens.save(Tokens("other", "other")) else switchTo("other")
            workspaceApi.projects = { emptyList() }
            refuse(false)
            sync.onState(ConnectionState.CONNECTED)
            test.runCurrent()
            // Asked for before the refusal is told, and not answered yet.
            answer(1, linus)
            held.complete(Unit)
            test.runCurrent()
            assertEquals(setOf(linus), online)
        }
    }

    /**
     * People come and go, events are handled late, reads are answered late, out of date, refused or not at all, the
     * connection drops, the workspace changes and access to it goes and comes back. The server fails at a connect and
     * recovers, also while a read is out, and one list fails beside another. Nothing is known without a snapshot
     * of this connection, workspace and access; once every event has been handled, what is known is the truth; and
     * nothing is asked for but what the model asks for.
     */
    @Test
    fun whatIsSaidIsTrueWhateverTheOrder() {
        var known = 0
        var overAnswer = 0
        var recoveries = 0
        var remembered = 0
        for (seed in 0 until 500) runPresenceTest {
            class Read(val then: Set<String>, val second: Boolean, val isRefused: Boolean) {
                var isCurrent = true
                /** Whom events told of since it was asked for. */
                val told = mutableSetOf<String>()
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
            // The workspaces whose list a connect could not read, and whether that was this connect.
            val owed = mutableSetOf<String>()
            var missed: String? = null
            var isServerBack = false
            var hasRecovered = false
            // The requests made before the last list that was read.
            var listedAt = 0
            fun ask(second: Boolean = false) {
                reads[requests++] = Read(truth, second, isRefused = !isIn)
                if (!second) isRefused = false
            }
            fun recover() {
                if (isServerBack && reads.values.none { it.isCurrent } && !isKnown && !isRefused && !hasRecovered) {
                    hasRecovered = true
                    recoveries++
                    ask()
                }
            }
            // One list of the next load fails with a 503, whatever the others say.
            fun mix(): Boolean {
                val kind = random.nextInt(4)
                workspaceApi.projects = { if (kind == 0) throw httpError(503) else emptyList() }
                channelsApi.groups = { if (kind == 1) throw httpError(503) else emptyList() }
                return kind < 2
            }
            fun forget() {
                reads.values.forEach { it.isCurrent = false }
                isKnown = false
            }
            repeat(120) { step ->
                val where = "seed $seed, step $step"
                when (val op = random.nextInt(29)) {
                    0, 1 -> if (isConnected) {
                        if (op == 0) {
                            sync.onState(listOf(ConnectionState.RECONNECTING, ConnectionState.OFFLINE).random(random))
                            isConnected = false
                            missed = null
                            isServerBack = false
                            hasRecovered = false
                            events.clear()
                            forget()
                        } else {
                            slug = if (slug == "team") "other" else "team"
                            switchTo(slug)
                            isServerBack = false
                            forget()
                            ask()
                        }
                    }
                    2 -> {
                        isIn = !isIn
                        refuse(!isIn)
                        val fails = mix()
                        readLists(slug)
                        if (!isIn) {
                            events.clear()
                            forget()
                            isRefused = true
                        } else if (!fails) {
                            listedAt = requests
                            if (isConnected && isRefused) {
                                forget()
                                ask()
                            }
                        }
                    }
                    3 -> {
                        val fails = mix()
                        readLists(slug)
                        if (!isIn) {
                            forget()
                            isRefused = true
                        } else if (!fails) {
                            listedAt = requests
                            if (isConnected && isRefused) {
                                forget()
                                ask()
                            }
                        }
                    }
                    // Somebody left the workspace, and is back offline: no event tells of it, but one list does, whatever becomes of the others.
                    27 -> if (isIn && events.none { it.first == grace }) {
                        truth = truth - grace
                        val fails = mix()
                        channelsApi.directMessages = { listOf(directMessage("Grace", active = false)) }
                        readLists(slug)
                        refuse(false)
                        reads.values.forEach { it.told -= grace }
                        if (!fails) {
                            listedAt = requests
                            if (isConnected && isRefused) {
                                forget()
                                ask()
                            }
                        }
                    }
                    // Three loads at once, answered in any order.
                    28 -> {
                        mix()
                        workspaceApi.projects = { emptyList() }
                        channelsApi.groups = { emptyList() }
                        val before = requests
                        val gates = List(3) { CompletableDeferred<Boolean>() }
                        for (gate in gates) {
                            channelsApi.directMessages = { if (gate.await()) listOf(directMessage("Grace")) else throw httpError(404) }
                            test.launch { runCatching { conversations.refresh(slug) } }
                            test.runCurrent()
                        }
                        var answered = -1
                        var refusal = if (isRefused) -1 else null
                        for (load in gates.indices.shuffled(random)) {
                            val says = random.nextBoolean()
                            gates[load].complete(says)
                            test.runCurrent()
                            if (says) {
                                answered = maxOf(answered, load)
                                listedAt = before
                                if (isConnected && refusal.let { it != null && it < load }) {
                                    forget()
                                    ask()
                                    refusal = null
                                }
                            } else if (load > answered) {
                                refusal = maxOf(refusal ?: -1, load)
                                isKnown = false
                                // One that was asked for since goes on.
                                reads.filterKeys { it < before }.values.forEach { it.isCurrent = false }
                            }
                        }
                        isRefused = refusal != null
                        refuse(!isIn)
                    }
                    // Time passes, and the lists that are owed are read.
                    in 24..26 -> {
                        workspaceApi.projects = { emptyList() }
                        channelsApi.groups = { emptyList() }
                        test.advanceTimeBy(RealtimeSync.LONGEST_SETTLE_PAUSE_MS * 2)
                        test.runCurrent()
                        if (isConnected && slug in owed) {
                            if (isIn) {
                                owed -= slug
                                listedAt = requests
                                if (isRefused) {
                                    forget()
                                    ask()
                                }
                                if (missed == slug) {
                                    missed = null
                                    isServerBack = true
                                    recover()
                                }
                            } else {
                                forget()
                                isRefused = true
                            }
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
                        reads.values.forEach { it.told += id }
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
                            // A list asked for since has said that the user is in.
                            read.isRefused && index < listedAt -> ask()
                            read.isRefused -> isRefused = true
                            fails -> {
                                read.isCurrent = false
                                if (isServerBack && !hasRecovered) remembered++
                                recover()
                            }
                            read.told.isNotEmpty() && !read.second -> ask(second = true)
                            else -> {
                                isKnown = true
                                isRefused = false
                                if (read.told.isNotEmpty()) overAnswer++
                            }
                        }
                    }
                }
                if (!isConnected && random.nextBoolean()) {
                    val fails = mix()
                    connect()
                    isConnected = true
                    missed = slug.takeIf { fails || !isIn }
                    if (missed != null) owed += slug else owed -= slug
                    ask()
                }
                if (!isKnown) assertNull(where, online) else if (events.isEmpty()) assertEquals(where, truth, online)
                if (isKnown) known++
                assertEquals(where, requests, asked.size)
            }
        }
        val reached = listOf(known, overAnswer, recoveries, remembered)
        assertTrue("The runs reach too little: $reached", known > 1000 && overAnswer > 50 && recoveries > 50 && remembered > 30)
    }

    /** A 403 about the account says nothing of the workspace (UL-1100): a list or a snapshot that gets it is one that failed. */
    @Test
    fun aRefusalOfTheAccountIsNoneOfTheWorkspace() = runPresenceTest {
        connectedWith(ada)
        channelsApi.directMessages = { throw httpError(403, """{"code":"auth.email_not_verified"}""") }
        readLists()
        assertEquals(setOf(ada), online)
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.directMessages = { listOf(directMessage("Grace")) }
        channelsApi.channels = { throw httpError(403, """{"code":"auth.email_not_verified"}""") }
        readLists()
        assertEquals(setOf(ada), online)
    }

    @Test
    fun aSnapshotThatTheAccountMayNotReadIsReadAgain() = runPresenceTest {
        connect()
        fail(0, httpError(403, """{"code":"auth.email_not_verified"}"""))
        presence.recovered("team")
        test.runCurrent()
        assertEquals(2, asked.size)
    }
}

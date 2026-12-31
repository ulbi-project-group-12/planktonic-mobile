package app.mobile

import android.app.Application
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelAsk
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ReactionLedger
import app.mobile.chats.SavedRepository
import app.mobile.chats.SendResult
import app.mobile.ui.chats.NewMessageState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A workspace that the server refuses as a whole (UL-1100): its chats close with it, and what is not sent waits. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WorkspaceRefusalTest {
    @After fun reset() = Dispatchers.resetMain()

    private fun world(prepare: WorkspaceRefusalWorld.() -> Unit = {}, block: suspend WorkspaceRefusalWorld.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val world = WorkspaceRefusalWorld(this)
        try {
            world.prepare()
            world.open()
            world.block()
        } finally {
            world.close()
        }
    }

    private val WorkspaceRefusalWorld.team get() = channels.getValue("team")
    private val WorkspaceRefusalWorld.other get() = channels.getValue("other")
    private val teamNames = listOf("Team", "team channel 0", "team channel 1", "team friend")

    private fun WorkspaceRefusalWorld.isClosed(vararg slugs: String) {
        assertEquals(slugs.toSet(), process.closed.workspaces.value.keys)
        assertEquals(slugs.flatMap { channels.getValue(it) }.map { "$it" }.toSet(), process.closed.ids.value)
    }

    @Test
    fun anyRefusalOfTheWorkspaceClosesItsListAndItsChannels() = world {
        assertEquals(teamNames, process.names())
        assertEquals(3, process.feed.items.value?.size)
        memberOf -= "team"
        // Not by a list of its chats.
        people("team")
        later(1)
        isClosed("team")
        assertEquals(emptyList<String>(), process.names())
        assertTrue(process.chats.list.value!!.isRefused)
        assertNull(process.feed.items.value)

        // The other one is as it was.
        current.set("other")
        later(1)
        assertEquals(listOf("Other", "other channel 0", "other channel 1", "other friend"), process.names())
        process.feed.open("${other[0]}")
        later(1)
        assertEquals(3, process.feed.items.value?.size)
    }

    @Test
    fun a403OfTheWorkspaceClosesItToo() = world {
        answers["team directs"] = { httpError(403, """{"code":"workspace.forbidden"}""") }
        list("team")
        later(1)
        isClosed("team")
    }

    @Test
    fun whatIsNoRefusalClosesNothing() = world {
        val troubles = listOf(WorkspaceRefusalWorld::offline, { httpError(500) }, { httpError(503) }, { httpError(408) }, { httpError(429) }, WorkspaceRefusalWorld::ofAccount, { httpError(403, """{"code":"platform.blocked"}""") })
        for (each in troubles) {
            trouble = each
            list("team")
            people("team")
            connect()
            later(5_000)
            isClosed()
            assertEquals(teamNames, process.names())
            assertEquals(3, process.feed.items.value?.size)
        }
    }

    @Test
    fun aListAskedForBeforeTheRefusalOpensNothing() = world {
        // In the background nobody asks by himself.
        disconnect()
        gates["team groups"] = CompletableDeferred()
        list("team")
        later(1)
        val gate = gates.remove("team groups")!!
        answers["team members"] = WorkspaceRefusalWorld::noWorkspace
        people("team")
        later(1)
        isClosed("team")
        gate.complete(Unit)
        later(1)
        isClosed("team")
        assertEquals(emptyList<String>(), process.names())
        list("team")
        later(1)
        isClosed()
        assertEquals(teamNames, process.names())
        assertEquals(3, process.feed.items.value?.size)
    }

    /** One that joined the list while the refusal was heard is as closed as the others. */
    @Test
    fun whatAnOlderListBringsIsClosedToo() = world(prepare = { hidden += team[1] }) {
        disconnect()
        hidden.clear()
        gates["team groups"] = CompletableDeferred()
        list("team")
        later(1)
        val gate = gates.remove("team groups")!!
        memberOf -= "team"
        people("team")
        later(1)
        gate.complete(Unit)
        later(1)
        assertEquals("team", process.closed.closings.value["${team[1]}"]?.workspace)
    }

    /** The same of a conversation that was just made there. */
    @Test
    fun whatWasMadeBeforeTheRefusalIsClosedToo() = world {
        disconnect()
        val asked = process.conversations.asking()
        memberOf -= "team"
        people("team")
        later(1)
        val made = "${idOf("made")}"
        assertTrue(process.conversations.addCreated("team", made, app.mobile.data.local.ConversationKind.GROUP, "Made", asked = asked))
        assertTrue(made in process.closed)
        assertEquals("team", process.closed.closings.value.getValue(made).workspace)
    }

    /** The reader was let in by what was asked for later. */
    @Test
    fun aRefusalOlderThanTheListClosesNothing() = world {
        disconnect()
        val gate = CompletableDeferred<Unit>()
        asked.clear()
        gates["team members"] = gate
        answers["team members"] = WorkspaceRefusalWorld::noWorkspace
        people("team")
        later(1)
        list("team")
        later(1)
        gate.complete(Unit)
        later(1)
        assertEquals(1, asked["team members"])
        isClosed()
        assertEquals(teamNames, process.names())
    }

    /** Its row is gone or cannot be read, and its messages are on the screen all the same. */
    @Test
    fun aChannelThatRoomDoesNotListClosesToo() = world {
        disconnect()
        db.openHelper.writableDatabase.execSQL("DELETE FROM conversations")
        memberOf -= "team"
        people("team")
        later(1)
        isClosed("team")
        assertNull(process.feed.items.value)
    }

    /** "No such channel" of a refused workspace is no word on the channel: the texts there stay. */
    @Test
    fun aChannelAskedAboutWhileTheWorkspaceIsRefusedIsNotDeleted() = world {
        val page = "${team[1]} page"
        gates[page] = CompletableDeferred()
        memberOf -= "team"
        process.scope.launch { runCatching { process.messages.refreshLatest("${team[1]}") } }
        later(1)
        val first = gates.getValue(page)
        val second = CompletableDeferred<Unit>()
        gates[page] = second
        asked.clear()
        first.complete(Unit)
        later(1)
        assertEquals("the channel is asked about", 1, asked[page])
        people("team")
        later(1)
        gates.clear()
        second.complete(Unit)
        later(1)
        isClosed("team")
        assertEquals(3, rows(team[1]).size)
    }

    @Test
    fun aSecondRefusalCountsFromWhenItWasHeard() = world {
        disconnect()
        memberOf -= "team"
        people("team")
        later(1)
        memberOf += "team"
        gates["team groups"] = CompletableDeferred()
        list("team")
        later(1)
        memberOf -= "team"
        people("team")
        later(1)
        gates.remove("team groups")!!.complete(Unit)
        later(1)
        isClosed("team")
    }

    @Test
    fun aPartOfTheListOpensNothing() = world {
        disconnect()
        memberOf -= "team"
        people("team")
        later(1)
        memberOf += "team"
        answers["team directs"] = { httpError(500) }
        list("team")
        later(1)
        isClosed("team")
        assertEquals(emptyList<String>(), process.names())
    }

    @Test
    fun itComesBackByItselfAndAsksSeldomMeanwhile() = world {
        memberOf -= "team"
        asked.clear()
        people("team")
        later(3_000)
        assertNotNull("the list is asked for by itself", asked["team projects"])
        later(117_000)
        isClosed("team")
        asked.clear()
        later(3_600_000)
        isClosed("team")
        // The list once a minute at most, as after any other failed read, and nobody asks about each channel.
        assertTrue("$asked", asked.values.sum() <= 60 * 3)
        assertTrue("$asked", team.none { asked["$it page"] != null })
        memberOf += "team"
        later(70_000)
        isClosed()
        assertEquals(teamNames, process.names())
        assertEquals(3, process.feed.items.value?.size)
        asked.clear()
        later(3_600_000)
        assertTrue("$asked", asked.values.sum() == 0)
    }

    /** With a list of tasks open "Projects" reads that and no list of the chats. */
    @Test
    fun itComesBackWithTasksOpenToo() = world {
        val account = tokens.signIns.current!!
        process.tasks.activate(account, "team")
        process.tasks.readList("team", "TEAM")
        later(1)
        answers["team members"] = WorkspaceRefusalWorld::noWorkspace
        people("team")
        later(60_000)
        isClosed()
        assertEquals(teamNames, process.names())
    }

    @Test
    fun aWorkspaceThatIsNotOpenComesBackToo() = world {
        memberOf -= "other"
        list("other")
        later(1)
        isClosed("other")
        process.messages.send("${other[0]}", "waits")
        later(30_000)
        asked.clear()
        later(3_600_000)
        assertTrue("$asked", asked.values.sum() <= 12 * 3)
        memberOf += "other"
        later(601_000)
        isClosed()
        // Without a worker: the opening sends it.
        assertTrue(fake.server.any { it.body == "waits" })
    }

    /** Something that is refused although the list lets the reader in cannot open and close the workspace without end. */
    @Test
    fun twoReadsThatContradictEachOtherAreNoLoop() = world {
        answers["team presence"] = WorkspaceRefusalWorld::noWorkspace
        disconnect()
        connect()
        later(600_000)
        asked.clear()
        later(3_600_000)
        assertTrue("$asked", asked.values.sum() == 0)
        answers.clear()
        disconnect()
        connect()
        later(10_000)
        isClosed()
    }

    @Test
    fun unsentTextsStayAndLeaveOnlyOnTheReturn() = world {
        disconnect()
        memberOf -= "team"
        people("team")
        later(1)
        assertEquals(SendResult.Queued, process.messages.send("${team[0]}", "waits"))
        drain(team[0])
        connect()
        later(3_600_000)
        assertNull(asked["${team[0]} send"])
        assertEquals(listOf("waits"), rows(team[0]).filter { it.id == null }.map { it.body })
        assertEquals(4, rows(team[0]).size)
        assertEquals(emptyList<String>(), process.messages.lostTexts.all.value.map { it.text })
        restart()
        connect()
        later(60_000)
        assertNull(asked["${team[0]} send"])
        memberOf += "team"
        later(120_000)
        assertEquals(1, asked["${team[0]} send"])
        assertEquals(emptyList<String>(), rows(team[0]).filter { it.id == null }.map { it.body })
        isClosed()
    }

    @Test
    fun theNextProcessShowsNothingBeforeItsOwnRead() = world {
        memberOf -= "team"
        people("team")
        later(1)
        trouble = WorkspaceRefusalWorld::offline
        restart()
        process.feed.open("${team[0]}")
        connect()
        later(10_000)
        isClosed("team")
        assertEquals(emptyList<String>(), process.names())
        assertNull(process.feed.items.value)
        trouble = null
        memberOf += "team"
        connect()
        later(10_000)
        isClosed()
        assertEquals(teamNames, process.names())
        // And that is what the next one starts with.
        restart()
        isClosed()
    }

    @Test
    fun anotherAccountFindsNothingClosed() = world {
        memberOf -= "team"
        people("team")
        later(1)
        isClosed("team")
        disconnect()
        signOutAndIn()
        isClosed()
        process.end()
        preferences.restart()
        assertEquals(emptySet<String>(), ClosedChannels(preferences.file("closed")).workspaces.value.keys)
    }

    /** Of a lost workspace the open channel often hears first: it opens with the workspace too, without a pause of its own. */
    @Test
    fun aChannelThatWasRefusedFirstOpensWithTheWorkspace() {
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        ledger.refuse("a", ChannelAsk.Page)
        ledger.listed("team", listOf("a"), ledger.nextMoment())
        assertEquals("no list opens a channel that was refused by itself", setOf("a"), closed.ids.value)
        assertEquals(emptyList<String>(), ledger.refuseWorkspace("team", listOf("a")))
        ledger.listed("team", listOf("a"), ledger.nextMoment())
        assertEquals(emptySet<String>(), closed.ids.value)
    }

    @Test
    fun aChannelThatTheNextListLacksStaysClosed() = world {
        memberOf -= "team"
        people("team")
        later(1)
        hidden += team[1]
        memberOf += "team"
        later(10_000)
        assertEquals(setOf("${team[1]}"), process.closed.ids.value)
        assertEquals(teamNames - "team channel 1", process.names())
    }

    @Test
    fun newMessageNamesNobodyAndKeepsWhoWasTicked() = world {
        process.chats.startNewMessage()
        later(1)
        val person = (process.chats.newMessage.value as NewMessageState.Ready).members.single()
        process.chats.togglePerson(person.userId)
        process.chats.searchPeople("team")
        disconnect()
        memberOf -= "team"
        list("team")
        later(1)
        val closed = process.chats.newMessage.value as NewMessageState.Ready
        assertTrue(closed.isRefused)
        assertFalse(closed.canSubmit)
        memberOf += "team"
        process.chats.retryNewMessage()
        later(1)
        val back = process.chats.newMessage.value as NewMessageState.Ready
        assertTrue(!back.isRefused && back.canSubmit)
        assertEquals(setOf(person.userId) to "team", back.picked to back.query)
        // Opened while it is closed.
        memberOf -= "team"
        process.chats.dismissNewMessage()
        process.chats.startNewMessage()
        later(1)
        assertEquals(NewMessageState.WorkspaceGone, process.chats.newMessage.value)
        memberOf += "team"
        list("team")
        later(1)
        assertNotNull(process.chats.newMessage.value as? NewMessageState.Ready)
    }

    /** The lists fail, and only the press hears it. */
    @Test
    fun theWordOnANewChannelClosesTheWorkspace() = world {
        disconnect()
        process.newChannel.start("TEAM")
        process.newChannel.updateName("design")
        later(1)
        for (list in WorkspaceRefusalWorld.LISTS) answers["team $list"] = WorkspaceRefusalWorld::offline
        memberOf -= "team"
        process.newChannel.submit()
        later(1)
        assertEquals(1, asked["team create"])
        isClosed("team")
    }

    /** No list of projects was read in this process: the sheet does not wait for one. */
    @Test
    fun newChannelInTheNextProcessSaysSoAtOnce() = world {
        process.newChannel.start("TEAM")
        process.newChannel.updateName("design")
        memberOf -= "team"
        people("team")
        later(1)
        trouble = WorkspaceRefusalWorld::offline
        restart()
        later(1)
        assertEquals("design", process.newChannel.state.value?.name)
        assertEquals(app.mobile.ui.chats.ProjectAccess.GONE to true, process.newChannel.state.value!!.let { it.access to it.isWorkspaceGone })
    }

    /** The press itself may be what hears it. */
    @Test
    fun newChannelNamesNothingAndKeepsItsText() = world {
        disconnect()
        process.newChannel.start("TEAM")
        process.newChannel.updateName("design")
        later(1)
        assertEquals("Team", process.newChannel.state.value?.projectName)
        memberOf -= "team"
        process.newChannel.submit()
        later(1)
        isClosed("team")
        val closed = process.newChannel.state.value!!
        assertEquals(listOf(null, true, "design"), listOf(closed.projectName, closed.isWorkspaceGone, closed.name))
        asked.clear()
        process.newChannel.submit()
        later(1)
        assertNull(asked["team create"])
        memberOf += "team"
        list("team")
        later(1)
        assertEquals(listOf("Team", false, "design"), process.newChannel.state.value!!.let { listOf(it.projectName, it.isWorkspaceGone, it.name) })
    }

    @Test
    fun savedMessagesGoWithTheWorkspaceButNotWithTheAccount() = world {
        val api = FakeSavedApi(fake.server).apply { readable += all }
        val saved = SavedRepository(process.messages, process.conversations, SessionApi(api), tokens.signIns, process.scope, process.tasks)
        val id = fake.server.first { it.channelId == team[0] }
        api.savedMessageSave(team[0], id.id)
        suspend fun read() {
            saved.openList("team")
            later(1)
        }
        saved.openList("team")
        later(1)
        assertEquals(1, saved.list.value?.entries?.size)
        api.failures += WorkspaceRefusalWorld.ofAccount()
        read()
        assertEquals(1, saved.list.value?.entries?.size)
        read()
        assertFalse(saved.list.value!!.failed)
        memberOf -= "team"
        people("team")
        later(1)
        assertNull(saved.list.value?.entries)
        assertTrue(saved.list.value!!.failed)
        memberOf += "team"
        list("team")
        later(1)
        assertEquals(1, saved.list.value?.entries?.size)
    }

    /** The ledger alone: a page of a channel may open it before its workspace, and the next refusal closes it again. */
    @Test
    fun aPageOpensItsChannelUntilTheNextRefusal() {
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        assertEquals(listOf("a", "b"), ledger.refuseWorkspace("team", listOf("a", "b")))
        val heard = closed.workspaces.value.getValue("team")
        val list = ledger.nextMoment()
        ledger.take("a", emptyList(), ledger.asking("a"))
        assertEquals(setOf("b"), closed.ids.value)
        // An older list does not close what was let in since.
        ledger.listed("team", listOf("a", "b", "c"), heard)
        assertEquals(setOf("b", "c"), closed.ids.value)
        assertEquals(listOf("a"), ledger.refuseWorkspace("team", listOf("a", "b", "c")))
        ledger.listed("team", listOf("a", "b", "c"), list)
        assertEquals(setOf("a", "b", "c"), closed.ids.value)
        ledger.listed("team", listOf("a", "b"), ledger.nextMoment())
        assertEquals(setOf("c") to emptySet<String>(), closed.ids.value to closed.workspaces.value.keys)
        assertNull(closed.closings.value.getValue("c").workspace)
    }

    /** What the server said of one channel after the list was asked for is the newer word on it. */
    @Test
    fun aChannelRefusedAfterTheListWasAskedForStaysClosed() {
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        ledger.refuseWorkspace("team", listOf("a", "b"))
        val list = ledger.nextMoment()
        ledger.refuse("a", ChannelAsk.Page)
        ledger.listed("team", listOf("a", "b"), list)
        assertEquals(setOf("a"), closed.ids.value)
    }

    @Test
    fun aRemovedChannelIsNotOpenedByTheList() {
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        ledger.forget(listOf("a"))
        ledger.refuseWorkspace("team", listOf("a"))
        ledger.listed("team", listOf("a"), ledger.nextMoment())
        assertEquals(setOf("a"), closed.ids.value)
    }

    @Test
    fun theNextProcessKnowsWhatWasClosedWithTheWorkspace() {
        val file = FakePreferences().file("closed")
        ReactionLedger(closing = ClosedChannels(file)).refuseWorkspace("team", listOf("a"))
        val closed = ClosedChannels(file)
        assertEquals("team", closed.closings.value.getValue("a").workspace)
        ReactionLedger(closing = closed).run { listed("team", listOf("a"), nextMoment()) }
        assertEquals(emptySet<String>(), closed.ids.value)
    }

    /** An older list stores its row once more. */
    @Test
    fun aRemovedChannelThatAnOlderListBringsStaysClosedInTheNextProcess() {
        val file = FakePreferences().file("closed")
        val ledger = ReactionLedger(closing = ClosedChannels(file))
        val list = ledger.nextMoment()
        ledger.forget(listOf("a"))
        ledger.refuseWorkspace("team", emptyList())
        assertEquals(emptySet<String>(), ClosedChannels(file).ids.value)
        ledger.listed("team", listOf("a"), list)
        assertEquals(setOf("a"), ClosedChannels(file).ids.value)
    }

    /** The same when the list came before the refusal. */
    @Test
    fun aRemovedChannelThatIsListedStaysClosedInTheNextProcess() {
        val file = FakePreferences().file("closed")
        val ledger = ReactionLedger(closing = ClosedChannels(file))
        ledger.forget(listOf("a"))
        ledger.refuseWorkspace("team", listOf("a"))
        assertEquals(setOf("a"), ClosedChannels(file).ids.value)
    }

    @Test
    fun theFileOfAnOlderVersionIsRead() {
        val file = FakePreferences().file("closed")
        file.write("a\nb@team\n@team\n@other".toByteArray())
        val closed = ClosedChannels(file)
        assertEquals(setOf("a", "b") to setOf("team", "other"), closed.ids.value to closed.workspaces.value.keys)
        val ledger = ReactionLedger(closing = closed)
        ledger.listed("team", listOf("a", "b"), ledger.nextMoment())
        assertEquals("a\n@other", file.read()!!.decodeToString())
    }
}

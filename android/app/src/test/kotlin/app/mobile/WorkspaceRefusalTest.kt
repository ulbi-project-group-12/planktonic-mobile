package app.mobile

import android.app.Application
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelAsk
import app.mobile.chats.ClosedChannels
import app.mobile.chats.DrainResult
import app.mobile.data.local.MessageStatus
import app.mobile.chats.ReactionLedger
import app.mobile.chats.SavedRepository
import app.mobile.chats.SendResult
import app.mobile.data.CreateFailure
import app.mobile.data.local.MessageEntity
import app.mobile.push.ClosedChannelNotifications
import app.mobile.push.MessageNotifications
import app.mobile.realtime.ListTrust
import app.mobile.tasks.isRefusal
import app.mobile.ui.chats.NewMessageState
import app.mobile.ui.chats.SheetPeople
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

    private fun world(prepare: WorkspaceRefusalWorld.() -> Unit = {}, isOpen: Boolean = true, block: suspend WorkspaceRefusalWorld.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val world = WorkspaceRefusalWorld(this)
        try {
            world.prepare()
            if (isOpen) world.open()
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
        val troubles = listOf(WorkspaceRefusalWorld::offline, { httpError(500) }, { httpError(503) }, { httpError(408) }, { httpError(429) }, WorkspaceRefusalWorld::ofAccount, { bareError(403) }, { bareError(404) }, { httpError(403, """{"code":"platform.blocked"}""") })
        for (each in troubles) {
            trouble = each
            list("team")
            people("team")
            later(1)
            isClosed()
            assertEquals(teamNames, process.names())
            connect()
            later(5_000)
            isClosed()
            // After a connect that could not read them they only do not show (UL-1122).
            assertEquals(ListTrust.FAILED, process.chats.list.value!!.trust)
            assertEquals(teamNames - "Team", process.names())
            assertEquals(3, process.feed.items.value?.size)
            trouble = null
            list("team")
            later(1)
            assertEquals(teamNames, process.names())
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
        answers["team members"] = { answers.clear().let { WorkspaceRefusalWorld.noWorkspace() } }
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

    /** A conversation that was just made there is not even listed: only a list that is asked for later names it (UL-1110). */
    @Test
    fun whatWasMadeBeforeTheRefusalIsNotListed() = world {
        disconnect()
        val asked = process.conversations.asking()
        memberOf -= "team"
        people("team")
        later(1)
        val made = "${idOf("made")}"
        assertFalse(process.conversations.addCreated("team", made, app.mobile.data.local.ConversationKind.GROUP, "Made", asked = asked))
        assertFalse(process.conversations.isListed("team", made))
    }

    /** Asked for before a list that was let in, and heard after it. Nobody knows which of the two the server gave last. The next list waits for what is returned. */
    private fun WorkspaceRefusalWorld.refusedLate(slug: String): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        gates["$slug members"] = gate
        answers["$slug members"] = WorkspaceRefusalWorld::noWorkspace
        people(slug)
        later(1)
        list(slug)
        later(1)
        gates.clear()
        answers.clear()
        val next = CompletableDeferred<Unit>()
        gates["$slug projects"] = next
        gate.complete(Unit)
        asked.clear()
        later(1)
        return next
    }

    /** The reader is out: also of a workspace that is not open. */
    @Test
    fun aRefusalOlderThanTheListClosesToo() = world {
        for (slug in slugs) {
            val list = refusedLate(slug)
            assertTrue(slug, process.closed.isRefusedWorkspace(slug))
            assertTrue(channels.getValue(slug).all { "$it" in process.closed })
            list.complete(Unit)
            later(60_000)
        }
    }

    /** The reader has just joined: one list, and all is there again. */
    @Test
    fun aLateRefusalCostsAReaderWhoIsInOneList() = world {
        for (slug in slugs) {
            refusedLate(slug).complete(Unit)
            later(3_600_000)
            isClosed()
            assertEquals("$slug $asked", 1, asked["$slug projects"])
            assertEquals(teamNames, process.names())
        }
    }

    /** The one list fails, and nobody else asks. */
    @Test
    fun theListAfterALateRefusalIsOwedUntilItIsAnswered() = world {
        for (slug in slugs) for (failure in listOf(WorkspaceRefusalWorld::offline, { httpError(500) })) {
            val list = refusedLate(slug)
            for (each in WorkspaceRefusalWorld.LISTS) answers["$slug $each"] = failure
            isClosed(slug)
            // Asked for before the failures began: this one is refused in part.
            list.complete(Unit)
            later(60_000)
            isClosed(slug)
            assertTrue("$asked", asked.getValue("$slug projects") in 2..6)
            answers.clear()
            later(130_000)
            isClosed()
        }
    }

    @Test
    fun aShortClosingTakesNoTypedText() = world {
        process.feed.composer("${team[0]}").set(app.mobile.ui.feed.ComposerText("half a sentence"))
        process.newChannel.start("TEAM")
        process.newChannel.updateName("design")
        process.chats.startNewMessage()
        later(1)
        val person = (process.chats.newMessage.value as NewMessageState.Ready).members.single().userId
        process.chats.togglePerson(person)
        process.chats.searchPeople("team")
        val list = refusedLate("team")
        isClosed("team")
        list.complete(Unit)
        later(60_000)
        isClosed()
        assertEquals("half a sentence", process.feed.draftOf("${team[0]}"))
        assertEquals("design" to "Team", process.newChannel.state.value?.let { it.name to it.projectName })
        assertEquals(setOf(person) to "team", (process.chats.newMessage.value as NewMessageState.Ready).let { it.picked to it.query })
        restart()
        process.feed.open("${team[0]}")
        later(10_000)
        assertEquals("half a sentence", process.feed.draftOf("${team[0]}"))
    }

    /** The first sign-in: a notification opens a channel, the first list fails in part, and then the workspace is refused. */
    private suspend fun WorkspaceRefusalWorld.openedWithoutList() {
        answers["team directs"] = { httpError(500) }
        start()
        connect()
        later(10)
        process.feed.open("${team[0]}")
        later(10_000)
        assertEquals(3, process.feed.items.value?.size)
        answers.clear()
        memberOf -= "team"
        later(60_000)
        assertTrue(process.closed.isRefusedWorkspace("team"))
    }

    @Test
    fun aChannelThatNoListHasHadClosesWithItsWorkspace() = world(isOpen = false) {
        openedWithoutList()
        assertNull(process.feed.items.value)
        asked.clear()
        process.messages.send("${team[0]}", "waits")
        drain(team[0])
        connect()
        later(3_600_000)
        assertNull(asked["${team[0]} send"])
        assertNull("the list tells of it", asked["${team[0]} page"])
        assertNull(process.feed.items.value)
        assertEquals("waits", rows(team[0]).last().body)
        trouble = WorkspaceRefusalWorld::offline
        restart()
        process.feed.open("${team[0]}")
        later(60_000)
        assertNull(process.feed.items.value)
        trouble = null
        memberOf += "team"
        connect()
        later(20_000)
        assertEquals(listOf("waits"), process.feed.items.value?.map { it.body }?.takeLast(1))
        assertEquals(1, asked["${team[0]} send"])
    }

    @Test
    fun aChannelThatIsOpenedInARefusedWorkspaceIsClosedAtOnce() = world(isOpen = false) {
        answers["team directs"] = { httpError(500) }
        start()
        memberOf -= "team"
        people("team")
        later(1)
        gates["${team[0]} page"] = CompletableDeferred()
        assertTrue(openFeed(team[0]))
        later(1)
        assertEquals("team", process.closed.workspaceOf("${team[0]}"))
    }

    /** Nobody knows of which workspace it is. */
    @Test
    fun nothingLeavesForAChannelThatNobodyCanPlace() = world {
        trouble = WorkspaceRefusalWorld::offline
        process.messages.send("${team[0]}", "waits")
        restart()
        db.openHelper.writableDatabase.execSQL("DELETE FROM conversations")
        later(1)
        trouble = null
        memberOf -= "team"
        withoutLookup {
            people("team")
            later(1)
        }
        assertEquals("nobody knows it yet", emptySet<String>(), process.closed.ids.value)
        // The question about the channel itself is out.
        gates["${team[0]} page"] = CompletableDeferred()
        asked.clear()
        drain(team[0])
        later(1)
        assertNull(asked["${team[0]} send"])
        assertTrue("${team[0]}" in process.closed)
        assertEquals("waits", rows(team[0]).last().body)
    }

    @Test
    fun aChannelThatNoListHasHadIsNoneOfAnotherWorkspace() = world(isOpen = false) {
        answers["team directs"] = { httpError(500) }
        start()
        assertTrue(openFeed(team[0]))
        later(1)
        memberOf -= "other"
        people("other")
        later(1)
        assertTrue(process.closed.isRefusedWorkspace("other"))
        assertEquals(emptySet<String>(), process.closed.ids.value)
    }

    /** In the next process nobody knows where it was opened: it may be of the refused workspace, or of another one. */
    @Test
    fun aStoredChannelThatNobodyCanPlaceIsAskedAboutOnce() = world(isOpen = false) {
        start()
        for (id in listOf(team[0], other[0])) process.messages.refreshLatest("$id")
        trouble = WorkspaceRefusalWorld::offline
        restart()
        db.openHelper.writableDatabase.execSQL("DELETE FROM conversations")
        trouble = null
        memberOf -= "team"
        asked.clear()
        val gate = CompletableDeferred<Unit>()
        for (id in all) gates["$id page"] = gate
        people("team")
        later(1)
        assertTrue(listOf(team[0], other[0]).all { "$it" in process.closed })
        gate.complete(Unit)
        connect()
        later(3_600_000)
        assertTrue("$asked", asked.getValue("team projects") > 3)
        assertTrue("${team[0]}" in process.closed || rows(team[0]).isEmpty())
        assertFalse("${other[0]}" in process.closed)
        assertEquals(3, rows(other[0]).size)
        assertTrue("$asked", asked.getValue("${other[0]} page") <= 3)
        assertTrue("$asked", asked.getValue("${team[0]} page") <= 3)
    }

    /** Nothing of it is stored yet: its first page is on its way, and may be older than the refusal. */
    @Test
    fun aChannelThatNobodyCanPlaceClosesAlsoBeforeItsFirstPage() = world(isOpen = false) {
        answers["team directs"] = { httpError(500) }
        start()
        val page = CompletableDeferred<Unit>()
        gates["${team[0]} page"] = page
        val read = process.scope.launch { runCatching { process.messages.refreshLatest("${team[0]}") } }
        later(1)
        memberOf -= "team"
        people("team")
        later(1)
        assertTrue("${team[0]}" in process.closed)
        page.complete(Unit)
        later(1)
        assertTrue(read.isCompleted)
        assertTrue("${team[0]}" in process.closed)
    }

    /** Nothing of it is stored, only its page was read. */
    @Test
    fun anEmptyChannelThatNobodyCanPlaceClosesToo() = world(isOpen = false) {
        answers["team directs"] = { httpError(500) }
        start()
        fake.server.removeAll { it.channelId == team[0] }
        process.messages.refreshLatest("${team[0]}")
        memberOf -= "team"
        people("team")
        later(1)
        assertTrue("${team[0]}" in process.closed)
    }

    /** Room could not name them at the refusal, and the workspace is open by the time it can. */
    @Test
    fun aWorkspaceThatIsBackClosesNoChannelOfOthers() = world(isOpen = false) {
        start()
        process.messages.refreshLatest("${other[0]}")
        trouble = WorkspaceRefusalWorld::offline
        restart()
        db.openHelper.writableDatabase.execSQL("DELETE FROM conversations")
        // Each screen has its rows.
        later(10_000)
        trouble = WorkspaceRefusalWorld::noWorkspace
        withoutLookup {
            people("team")
            later(1)
        }
        trouble = WorkspaceRefusalWorld::offline
        process.closed.onWorkspaceListed("team", emptyList(), process.closed.nextMoment())
        later(200_000)
        assertEquals(emptySet<String>(), process.closed.workspaces.value.keys)
        assertEquals(0, process.closed.lastRefusal("${other[0]}"))
    }

    /** Each time heard beside the list. Without a return of the reader the pace is that of any other refused workspace. */
    @Test
    fun itComesBackAfterAnyNumberOfRefusals() = world {
        repeat(5) { round ->
            memberOf -= "team"
            people("team")
            later(1)
            isClosed("team")
            memberOf += "team"
            later(600_000)
            assertEquals("round $round", emptySet<String>(), process.closed.workspaces.value.keys)
        }
    }

    @Test
    fun aWorkspaceThatTheServerNoLongerListsIsNotAskedAbout() = world {
        dropsLeft = true
        memberOf -= "other"
        people("other")
        later(1)
        isClosed("other")
        val sent = process.messages.send("${other[1]}", "waits")
        assertEquals(SendResult.Queued, sent)
        process.workspaces.refresh()
        asked.clear()
        later(3_600_000)
        assertNull("$asked", asked["other projects"])
        isClosed("other")
        repeat(2) {
            restart()
            connect()
            later(3_600_000)
            assertNull("$asked", asked["other projects"])
            assertTrue(other.all { "$it" in process.closed })
        }
        assertEquals("waits", rows(other[1]).last().body)
        memberOf += "other"
        process.workspaces.refresh()
        later(60_000)
        isClosed()
        assertEquals(1, asked["${other[1]} send"])
    }

    /** The open one, by a list that changed no choice, as that of an invitation. */
    @Test
    fun theOpenWorkspaceIsNotAskedAboutEitherWhenTheServerNoLongerListsIt() = world {
        dropsLeft = true
        memberOf -= "team"
        people("team")
        later(1)
        process.workspaces.find("unknown")
        assertEquals("team", current.slug.value)
        assertEquals(setOf("team"), process.closed.goneWorkspaces.value)
        later(60_000)
        asked.clear()
        later(3_600_000)
        assertNull("$asked", asked["team projects"])
        isClosed("team")
        memberOf += "team"
        process.workspaces.find("unknown")
        later(60_000)
        isClosed()
    }

    /** Room names what is stored, and then not which of the channels whose page is out are in a list. */
    @Test
    fun aChannelWhoseLookupFailedClosesWithTheNextTry() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val signIns = signedInStore().signIns
        val closed = ClosedChannels()
        val dao = FakeMessageDao().apply { listedFailure = java.io.IOException("Room") }
        val api = FakeMessagesApi()
        val workspaceApi = FakeWorkspaceApi().apply { members = { throw httpError(404, "{\"code\":\"workspace.not_found\"}") } }
        val tasks = app.mobile.tasks.TaskRepository(SessionApi(FakeTasksApi()), SessionApi(FakeTasksApi()), signIns, scope)
        val messages = app.mobile.chats.MessageRepository(
            dao, SessionApi(api), SessionApi(workspaceApi), FakeCurrentUserDao(), FakeSendScheduler(), app.mobile.data.Clock { 0L }, signIns,
            plaques = tasks.plaques, closedChannels = closed, tasks = tasks,
        )
        api.afterList = { kotlinx.coroutines.awaitCancellation() }
        scope.launch { messages.refreshLatest("$CHANNEL") }
        testScheduler.runCurrent()
        runCatching { messages.refreshMembers("team") }
        assertFalse("$CHANNEL" in closed)
        assertEquals("still owed", setOf("team"), messages.unlisted.value)
        dao.listedFailure = null
        messages.closeUnlisted()
        assertTrue("$CHANNEL" in closed)
        assertEquals(emptySet<String>(), messages.unlisted.value)
        scope.cancel()
    }

    /** A send looks at the workspace while its list lets the reader in: neither may break the other. */
    @Test
    fun aLookAtAWorkspaceThatOpensMeanwhileDoesNotFail() {
        val ledger = ReactionLedger(closing = ClosedChannels())
        val isOver = java.util.concurrent.atomic.AtomicBoolean()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val looks = List(3) {
            kotlin.concurrent.thread {
                while (!isOver.get()) runCatching { ledger.listed("team", listOf("a"), askedAt = 0) }.onFailure(failure::set)
            }
        }
        repeat(20_000) {
            ledger.refuseWorkspace("team", listOf("a"))
            ledger.listed("team", listOf("a"), ledger.nextMoment())
        }
        isOver.set(true)
        looks.forEach { it.join() }
        assertNull("${failure.get()}", failure.get())
    }

    /**
     * FCM shows a push itself while the app is in the background, with no more than the channel in it: one of a channel that no list has had names
     * and quotes it all the same. At the refusal, and in a process that starts with one.
     */
    @Test
    fun theNotificationsOfARefusedWorkspaceGoAlsoOfAChannelThatNobodyKnows() = world {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        org.robolectric.Shadows.shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        MessageNotifications.createChannel(context)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        fun shown() = manager.activeNotifications.map { it.tag }.toSet()
        fun show(vararg ids: String) = ids.forEach { MessageNotifications.show(context, "Ada", "secret", mapOf("type" to "message", "workspaceId" to "${idOf("team")}", "channelId" to it)) }
        fun follow() = ClosedChannelNotifications(context, process.closed, process.messages, process.scope).start()
        val new = "${idOf("team brand new")}"
        val ofOther = "${other[0]}"
        val opened = "${idOf("opened in other")}"
        follow()
        process.messages.noteOpened(opened, "other")
        show("${team[0]}", new, ofOther, opened)
        manager.notify("no channel", 0, android.app.Notification.Builder(context, MessageNotifications.CHANNEL).setSmallIcon(1).build())
        later(1)
        assertEquals(5, shown().size)
        memberOf -= "team"
        people("team")
        later(1)
        assertEquals(setOf(ofOther, opened, "no channel"), shown())

        disconnect()
        show("${team[0]}", new)
        restart()
        follow()
        later(1)
        assertEquals("the place of the opened one went with the process", setOf(ofOther, "no channel"), shown())

        // Its own page has let the reader in since, and then another workspace is refused.
        val back = "${idOf("team back")}"
        process.messages.reactions.take("${team[0]}", emptyList(), process.messages.reactions.nextMoment())
        show("${team[0]}")
        memberOf -= "other"
        people("other")
        later(1)
        assertEquals(setOf("no channel", "${team[0]}"), shown())
        memberOf += listOf("team", "other")
        list("other")
        list("team")
        later(1)
        show(back)
        later(1)
        assertTrue(back in shown())
        memberOf -= "team"
        people("team")
        later(1)
        assertEquals(setOf("no channel"), shown())
    }

    /** The app in front gets pushes and shows them itself. */
    private inner class Shade(private val world: WorkspaceRefusalWorld) {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>().also {
            org.robolectric.Shadows.shadowOf(it).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
            MessageNotifications.createChannel(it)
        }
        private val manager = context.getSystemService(android.app.NotificationManager::class.java)

        fun shown() = manager.activeNotifications.map { it.tag }.toSet()

        /** One that is there already: of the app, or without a workspace, as FCM's own ones are. */
        fun show(channel: String, slug: String?) = if (slug == null) {
            manager.notify(channel, 0, android.app.Notification.Builder(context, MessageNotifications.CHANNEL).setSmallIcon(1).build())
        } else {
            MessageNotifications.show(context, "Ada", "secret", mapOf("type" to "message", "channelId" to channel, "workspaceId" to "${idOf(slug)}"))
        }

        /** Shows the push of [channel] of the workspace [slug], in this process. It asks Room, which needs the scheduler of the test. */
        fun shows(slug: String, channel: String = "${idOf("$slug brand new")}"): Boolean {
            val process = world.process
            val service = org.robolectric.Robolectric.buildService(app.mobile.push.PushService::class.java).get().apply {
                tokens = world.tokens
                access = process.access
                closedChannels = process.closed
                workspaces = process.workspaces
                conversations = process.conversations
            }
            manager.cancelAll()
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
            val push = kotlin.concurrent.thread {
                runCatching {
                    service.onMessageReceived(
                        com.google.firebase.messaging.RemoteMessage(
                            androidx.core.os.bundleOf(
                                "type" to "message", "workspaceId" to "${idOf(slug)}", "channelId" to channel,
                                "gcm.n.e" to "1", "gcm.notification.title" to "Ada", "gcm.notification.body" to "secret",
                            ),
                        ),
                    )
                }.onFailure(failure::set)
            }
            while (push.isAlive) {
                world.later(0)
                Thread.sleep(1)
            }
            failure.get()?.let { throw it }
            return manager.activeNotifications.any { it.tag == channel }
        }
    }

    /** Whether the row of the workspace is still in Room or not, the channel is known or not, and the process is the same or the next. */
    @Test
    fun noPushOfARefusedWorkspaceShowsUntilItsReturn() {
        for (dropsRow in listOf(false, true)) world {
            val shade = Shade(this)
            dropsLeft = dropsRow
            assertTrue(shade.shows("team"))
            memberOf -= "team"
            people("team")
            later(1)
            assertFalse("$dropsRow at once", shade.shows("team"))
            fun check(moment: String) {
                val what = "row dropped $dropsRow, $moment"
                assertFalse("$what, new channel", shade.shows("team"))
                assertFalse("$what, known channel", shade.shows("team", "${team[0]}"))
                assertTrue("$what, the other workspace", shade.shows("other"))
                assertTrue("$what, one that was joined just now", shade.shows("joined"))
            }
            process.workspaces.refresh()
            later(1)
            assertEquals(!dropsRow, process.workspaces.idOf("team") != null)
            check("same process")
            disconnect()
            restart()
            later(1)
            check("next process")
            restart()
            later(1)
            check("the one after that")

            memberOf += "team"
            connect()
            process.workspaces.refresh()
            list("team")
            later(1)
            assertTrue("row dropped $dropsRow, after the return", shade.shows("team"))
            restart()
            later(1)
            assertTrue("row dropped $dropsRow, a process after the return", shade.shows("team"))
        }
    }

    /** The next process knows of it only that it is refused, and nothing of it is here. The server's list has it again before anybody reads its chats. */
    @Test
    fun theServersListEndsWhatIsLeftOfAWorkspaceThatWasGone() = world {
        val shade = Shade(this)
        dropsLeft = true
        memberOf -= "team"
        disconnect()
        for (table in listOf("messages", "conversations")) db.openHelper.writableDatabase.execSQL("DELETE FROM $table")
        people("team")
        later(1)
        process.workspaces.refresh()
        process.messages.reactions.forget(team.map { "$it" })
        restart()
        later(1)
        assertFalse(process.closed.isRefusedWorkspace("team"))
        assertFalse(shade.shows("team"))
        memberOf += "team"
        process.workspaces.refresh()
        assertTrue(shade.shows("team"))
        restart()
        assertTrue(shade.shows("team"))
    }

    /** The server's list lacks it first, which is no refusal, and that comes when its row is gone. */
    @Test
    fun noPushShowsOfAWorkspaceThatIsRefusedAfterItsRowWent() = world {
        val shade = Shade(this)
        dropsLeft = true
        memberOf -= "team"
        process.workspaces.refresh()
        assertNull(process.workspaces.idOf("team"))
        assertTrue(shade.shows("team"))
        people("team")
        later(1)
        assertFalse(shade.shows("team"))
        disconnect()
        restart()
        assertFalse(shade.shows("team"))
    }

    /** Room could not say the id at the refusal, or a build before had not kept it: the row says it before it goes. */
    @Test
    fun theIdOfARefusedWorkspaceIsKeptBeforeItsRowGoes() = world {
        val shade = Shade(this)
        disconnect()
        dropsLeft = true
        memberOf -= "team"
        val sql = db.openHelper.writableDatabase
        sql.execSQL("ALTER TABLE workspaces RENAME TO workspaces_away")
        people("team")
        later(1)
        sql.execSQL("ALTER TABLE workspaces_away RENAME TO workspaces")
        assertTrue(process.closed.isRefusedWorkspace("team"))
        assertFalse("by its row", shade.shows("team"))
        process.workspaces.refresh()
        assertFalse("without it", shade.shows("team"))
        restart()
        assertFalse(shade.shows("team"))
    }

    /** Then nobody can say which workspace a push is of, and it is shown, but for one that is refused by its id. */
    @Test
    fun aFailingDatabaseCostsNoPushButThatOfARefusedWorkspace() = world {
        val shade = Shade(this)
        memberOf -= "team"
        people("team")
        later(1)
        disconnect()
        db.openHelper.writableDatabase.execSQL("ALTER TABLE workspaces RENAME TO workspaces_away")
        assertFalse(shade.shows("team"))
        assertTrue(shade.shows("other"))
    }

    /** An id is kept also of a workspace that was left for good, so there is an end to them. */
    @Test
    fun theFileKeepsTheIdsOfTheLastRefusedWorkspaces() {
        val file = FakePreferences().file("closed")
        val ledger = ReactionLedger(closing = ClosedChannels(file))
        for (number in 0..ClosedChannels.IDS_KEPT) ledger.refuseWorkspace("w$number", emptyList(), "id$number")
        ledger.refuseWorkspace("w1", emptyList())
        ledger.workspacesListed(emptySet(), ledger.nextMoment())
        val next = ClosedChannels(file)
        assertEquals(emptySet<String>(), next.workspaces.value.keys)
        assertEquals((2..ClosedChannels.IDS_KEPT).map { "w$it" } + "w1", next.refusedWorkspaceIds.keys.toList())
        assertTrue(next.isRefusedWorkspaceId("ID1"))
        assertFalse(next.isRefusedWorkspaceId("id0"))
    }

    @Test
    fun theNextAccountGetsThePushesOfAWorkspaceThatTheLastOneLost() = world {
        val shade = Shade(this)
        dropsLeft = true
        memberOf -= "team"
        people("team")
        later(1)
        process.workspaces.refresh()
        assertFalse(shade.shows("team"))
        signOutAndIn()
        assertTrue(shade.shows("team"))
        disconnect()
        restart()
        assertTrue(shade.shows("team"))
    }

    /** One of the channels is looked up while the workspace opens again, and a new push of another is shown meanwhile. */
    @Test
    fun aNotificationOfAfterTheReturnStays() {
        for (isOfFcm in listOf(false, true)) staysAfterTheReturn(isOfFcm)
    }

    private fun staysAfterTheReturn(isOfFcm: Boolean) = runTest {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        org.robolectric.Shadows.shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        MessageNotifications.createChannel(context)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        manager.cancelAll()
        // FCM's own has only the channel.
        fun show(id: String) =
            if (isOfFcm) manager.notify(id, 0, android.app.Notification.Builder(context, MessageNotifications.CHANNEL).setSmallIcon(1).build())
            else MessageNotifications.show(context, "Ada", "hi", mapOf("type" to "message", "workspaceId" to "${idOf("team")}", "channelId" to id))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val closed = ClosedChannels()
        val dao = FakeMessageDao()
        val messages = app.mobile.chats.MessageRepository(
            dao, SessionApi(FakeMessagesApi()), SessionApi(FakeWorkspaceApi()), FakeCurrentUserDao(), FakeSendScheduler(), app.mobile.data.Clock { 0L }, signedInStore().signIns, closedChannels = closed,
        )
        val ids = listOf("${idOf("one")}", "${idOf("two")}")
        ids.forEach(::show)
        val gate = CompletableDeferred<Unit>()
        var lookups = 0
        dao.beforeWorkspaceOf = { if (++lookups == 2) gate.await() }
        ClosedChannelNotifications(context, closed, messages, scope).start()
        messages.reactions.refuseWorkspace("team", emptyList())
        testScheduler.runCurrent()
        messages.reactions.listed("team", emptyList(), messages.reactions.nextMoment())
        ids.forEach(::show)
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(2, lookups)
        assertEquals(ids.toSet(), manager.activeNotifications.map { it.tag }.toSet())
        scope.cancel()
    }

    /**
     * The app is in the background, so FCM shows the push itself and tells nobody: that goes when the refusal is heard again. The app's own ones
     * of another workspace stay, also of a channel that no list has had.
     */
    @Test
    fun whatFcmShowsAfterTheRefusalGoesWhenItIsHeardAgain() {
        for (dropsRow in listOf(false, true)) world {
            val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
            org.robolectric.Shadows.shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
            MessageNotifications.createChannel(context)
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            manager.cancelAll()
            fun ofFcm(id: String) = manager.notify(id, 0, android.app.Notification.Builder(context, MessageNotifications.CHANNEL).setSmallIcon(1).setContentText("secret").build())
            fun ofApp(slug: String, id: String) = MessageNotifications.show(context, "Ada", "hi", mapOf("type" to "message", "workspaceId" to "${idOf(slug)}", "channelId" to id))
            fun shown() = manager.activeNotifications.map { it.tag }.toSet()
            ClosedChannelNotifications(context, process.closed, process.messages, process.scope).start()
            dropsLeft = dropsRow
            memberOf -= "team"
            people("team")
            later(1)
            process.workspaces.refresh()
            disconnect()
            val new = "${idOf("team brand new")}"
            val known = "${team[0]}"
            val newOfOther = "${idOf("other brand new")}"
            ofFcm(new)
            ofFcm(known)
            ofFcm("${other[0]}")
            ofApp("other", newOfOther)
            later(1)
            assertEquals("nothing was heard", 4, shown().size)
            people("team")
            later(1)
            assertEquals("$dropsRow", setOf("${other[0]}", newOfOther), shown())

            // A list of the other one is no word on it, and neither is the return.
            ofFcm(new)
            list("other")
            later(1)
            assertTrue(new in shown())
            memberOf += "team"
            process.workspaces.refresh()
            list("team")
            later(1)
            assertFalse(process.closed.isRefusedWorkspace("team"))
            assertEquals(setOf("${other[0]}", newOfOther, new), shown())
        }
    }

    /** Nothing of it is here: the file does not grow with each workspace that was left. */
    @Test
    fun theFileForgetsAWorkspaceThatIsGone() {
        val file = FakePreferences().file("closed")
        val ledger = ReactionLedger(closing = ClosedChannels(file))
        ledger.refuseWorkspace("team", emptyList())
        assertEquals("@team", file.read()?.decodeToString())
        // Asked for before the refusal was heard.
        ledger.workspacesListed(emptySet(), askedAt = 0)
        assertEquals("@team", file.read()?.decodeToString())
        ledger.workspacesListed(emptySet(), ledger.nextMoment())
        assertNull(file.read())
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
        answers["team members"] = { answers.clear().let { WorkspaceRefusalWorld.noWorkspace() } }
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
        asked.clear()
        connect()
        later(55_000)
        // That of the connect, and three rounds.
        assertTrue("$asked", asked.getValue("team projects") <= 4)
        later(1_000_000)
        asked.clear()
        // Seldom from then on, but for ever: the reader may be in.
        later(3_600_000)
        assertTrue("$asked", asked.getValue("team projects") in 5..7)
        answers.clear()
        disconnect()
        connect()
        later(10_000)
        isClosed()
    }

    /** The answer to a list that was out while the workspace opened and closed again asks for no round beyond the three. */
    @Test
    fun aListThatWasOvertakenTwiceAddsNoRound() = world {
        fun refused() {
            // Once: the names are read again as soon as it is open.
            answers["team members"] = { answers.clear().let { WorkspaceRefusalWorld.noWorkspace() } }
            people("team")
            later(1)
        }
        repeat(2) {
            refused()
            later(20_000)
            isClosed()
        }
        val out = CompletableDeferred<Unit>()
        gates["team directs"] = out
        asked.clear()
        refused()
        later(20_000)
        assertEquals("$asked", 1, asked["team projects"])
        isClosed("team")
        gates.clear()
        list("team")
        later(1)
        isClosed()
        refused()
        isClosed("team")
        asked.clear()
        out.complete(Unit)
        later(50_000)
        assertNull("$asked", asked["team projects"])
        later(200_000)
        isClosed()
    }

    /** Refused again while the list is out: that opens nothing, and nobody else asks. */
    @Test
    fun aListThatWasOvertakenByARefusalIsAskedForAgain() = world {
        for (slug in slugs) {
            val list = refusedLate(slug)
            assertEquals("$slug $asked", 1, asked["$slug projects"])
            answers["$slug members"] = WorkspaceRefusalWorld::noWorkspace
            people(slug)
            later(1)
            answers.clear()
            gates.clear()
            list.complete(Unit)
            later(1)
            isClosed(slug)
            later(20_000)
            isClosed()
        }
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

    /** The worker has no attempt left while the workspace is refused: the text waits without one, and goes on the return. */
    @Test
    fun theLastAttemptGivesNothingUpInARefusedWorkspace() {
        for (isRestarted in listOf(false, true)) world {
            disconnect()
            memberOf -= "team"
            people("team")
            later(1)
            process.messages.send("${team[0]}", "waits")
            assertEquals("no worker goes on", DrainResult.Done, process.messages.drain("${team[0]}", last = true))
            suspend fun waiting() = rows(team[0]).filter { it.id == null }.map { it.body to it.status }
            assertEquals(listOf("waits" to MessageStatus.PENDING), waiting())
            if (isRestarted) restart()
            connect()
            later(60_000)
            assertEquals(DrainResult.Done, process.messages.drain("${team[0]}", last = true))
            assertEquals(listOf("waits" to MessageStatus.PENDING), waiting())
            assertNull(asked["${team[0]} send"])
            memberOf += "team"
            later(120_000)
            assertEquals(1, asked["${team[0]} send"])
            assertEquals(0, waiting().size)
        }
    }

    /** Its worker may have ended while the workspace was refused. */
    @Test
    fun whatTheOpeningCannotSendGetsAWorker() = world {
        disconnect()
        memberOf -= "team"
        people("team")
        later(1)
        process.messages.send("${team[0]}", "waits")
        process.messages.drain("${team[0]}", last = true)
        failing += "${team[0]} send"
        process.scheduler.resumed.clear()
        list("team")
        later(1)
        assertEquals("not while it is refused", emptyList<String>(), process.scheduler.resumed)
        memberOf += "team"
        list("team")
        later(1)
        assertEquals(1, asked["${team[0]} send"])
        assertEquals(listOf("${team[0]}"), process.scheduler.resumed)
        failing.clear()
        assertEquals(DrainResult.Done, process.messages.drain("${team[0]}"))
        assertEquals(2, asked["${team[0]} send"])
    }

    /** Only the server id is left of it. FCM's own one tells no workspace, and may be of one that was joined just now. */
    @Test
    fun aRecordedNotificationOfAWorkspaceThatIsGoneGoesAtTheStart() = world {
        val shade = Shade(this)
        dropsLeft = true
        memberOf -= "team"
        disconnect()
        for (table in listOf("messages", "conversations")) db.openHelper.writableDatabase.execSQL("DELETE FROM $table")
        people("team")
        later(1)
        process.workspaces.refresh()
        process.messages.reactions.forget(team.map { "$it" })
        restart()
        later(1)
        assertEquals(emptySet<String>(), process.closed.workspaces.value.keys)
        val (ofTeam, ofOther, unknown) = listOf("a", "b", "c").map { "${idOf("brand new $it")}" }
        shade.show(ofTeam, "team")
        shade.show(ofOther, "other")
        shade.show(unknown, null)
        ClosedChannelNotifications(shade.context, process.closed, process.messages, process.scope).start()
        later(1)
        assertEquals(setOf(ofOther, unknown), shade.shown())
    }

    /** Its page speaks for the channel, also when the notification names the workspace and no list has had the channel. */
    @Test
    fun aRecordedNotificationOfAChannelThatItsPageOpenedStays() = world {
        val shade = Shade(this)
        disconnect()
        val (opened, unknown) = listOf("a", "b").map { "${idOf("brand new $it")}" }
        memberOf -= "team"
        people("team")
        later(1)
        val ledger = process.messages.reactions
        ledger.refuse(opened, app.mobile.chats.ChannelAsk.Page)
        ledger.take(opened, emptyList(), ledger.nextMoment())
        listOf(opened, unknown).forEach { shade.show(it, "team") }
        ClosedChannelNotifications(shade.context, process.closed, process.messages, process.scope).start()
        later(1)
        assertEquals(setOf(opened), shade.shown())
    }

    /** In one step, so that no screen sees the workspace closed. */
    @Test
    fun aReturnThatNobodySawClosedReadsThePeopleAgainToo() = world {
        disconnect()
        process.feed.askMentionable()
        process.chats.startNewMessage()
        later(1)
        assertNotNull(process.feed.mentionable.value)
        assertEquals(1, sheet().members.size)
        asked.clear()
        personOf = { "$it renamed" }
        process.messages.reactions.refuseWorkspace("team", emptyList())
        process.closed.onWorkspaceListed("team", emptyList(), process.closed.nextMoment())
        later(1)
        assertNull(process.feed.mentionable.value)
        assertTrue("team renamed" in process.feed.memberNames.value.values)
        assertEquals(listOf("team renamed"), sheet().members.map { it.name })
        assertEquals("one for each", 2, asked["team members"])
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

    /** The people are read again on the return: a refusal meanwhile is told at once all the same. */
    @Test
    fun newMessageHidesItsPeopleAlsoWhileTheyAreReadAgain() = world {
        readNoNames()
        process.chats.startNewMessage()
        later(1)
        process.chats.togglePerson((process.chats.newMessage.value as NewMessageState.Ready).members.single().userId)
        disconnect()
        memberOf -= "team"
        list("team")
        later(1)
        memberOf += "team"
        gates["team members"] = CompletableDeferred()
        asked.clear()
        list("team")
        later(1)
        assertEquals(1, asked["team members"])
        assertFalse((process.chats.newMessage.value as NewMessageState.Ready).isRefused)
        val gate = gates.remove("team members")!!
        memberOf -= "team"
        list("team")
        later(1)
        val closed = process.chats.newMessage.value as NewMessageState.Ready
        assertTrue(closed.isRefused)
        assertFalse(closed.canSubmit)
        gate.complete(Unit)
        later(1)
        assertTrue((process.chats.newMessage.value as NewMessageState.Ready).isRefused)
        // And back: the read of the second return is the one that counts.
        memberOf += "team"
        list("team")
        later(1)
        assertTrue((process.chats.newMessage.value as NewMessageState.Ready).canSubmit)
    }

    /** A list that was stored while the names were on their way, which then failed, is the one more try: nobody waits for the next (UL-1110). */
    @Test
    fun aListDuringAReadOfTheNamesThatFailsBringsTheNextRead() = world {
        disconnect()
        memberOf -= "team"
        list("team")
        later(1)
        memberOf += "team"
        personOf = { "$it somebody new" }
        answers["team members"] = { httpError(500) }
        val gate = CompletableDeferred<Unit>()
        gates["team members"] = gate
        asked.clear()
        list("team")
        later(1)
        assertEquals("the names are on their way", 1, asked["team members"])
        list("team")
        later(1)
        assertEquals(1, asked["team members"])
        answers.clear()
        gates.clear()
        gate.complete(Unit)
        later(1)
        assertEquals(2, asked["team members"])
        assertTrue("team somebody new" in process.feed.memberNames.value.values)
    }

    /** The feed reads the same people, for the names of who wrote: not while the reads of "New message" are counted. */
    private fun WorkspaceRefusalWorld.readNoNames() = process.feed.viewModelScope.cancel()

    private fun WorkspaceRefusalWorld.sheet() = process.chats.newMessage.value as NewMessageState.Ready

    /** "New message" is open, the workspace is back, and the read of its people waits for the gate. */
    private fun WorkspaceRefusalWorld.peopleAreReadAgain(): CompletableDeferred<Unit> {
        readNoNames()
        process.chats.startNewMessage()
        later(1)
        process.chats.togglePerson(sheet().members.single().userId)
        disconnect()
        memberOf -= "team"
        list("team")
        later(1)
        memberOf += "team"
        val gate = CompletableDeferred<Unit>()
        gates["team members"] = gate
        personOf = { "$it somebody new" }
        asked.clear()
        list("team")
        later(1)
        assertEquals(1, asked["team members"])
        return gate
    }

    @Test
    fun theRefusalOfAnotherWorkspaceLosesNoReadOfThePeople() = world {
        val gate = peopleAreReadAgain()
        memberOf -= "other"
        people("other")
        later(1)
        isClosed("other")
        gate.complete(Unit)
        later(1)
        assertEquals(listOf("team somebody new"), sheet().members.map { it.name })
        assertEquals(1, asked["team members"])
    }

    /** Nobody of before the refusal is named again: not while the people are read, nor when that fails. Who was ticked stays. */
    @Test
    fun peopleOfBeforeARefusalStayAwayUntilAReadSucceeds() = world {
        val gate = peopleAreReadAgain()
        val picked = sheet().picked
        assertEquals(emptyList<String>(), sheet().members.map { it.name })
        assertFalse(sheet().canSubmit)
        assertEquals(SheetPeople.Awaited, sheet().people)
        answers["team members"] = { httpError(500) }
        // The read that is out has its answer already.
        gate.complete(Unit)
        later(1)
        assertEquals(listOf("team somebody new"), sheet().members.map { it.name })

        memberOf -= "team"
        list("team")
        later(1)
        assertEquals("not even in the state", 0, sheet().members.size)
        memberOf += "team"
        asked.clear()
        list("team")
        later(60_000)
        assertEquals("a failure asks for nothing by itself", 1, asked["team members"])
        assertEquals(SheetPeople.Failed, sheet().people)
        process.chats.searchPeople("some")
        process.chats.searchPeople("")
        later(60_000)
        assertEquals(1, asked["team members"])
        assertEquals(0 to picked, sheet().members.size to sheet().picked)
        // Any list is a sign that the server answers.
        list("team")
        later(1)
        assertEquals(2, asked["team members"])
        assertEquals(0, sheet().members.size)
        answers.clear()
        process.chats.retryNewMessage()
        later(1)
        assertEquals(3, asked["team members"])
        assertEquals(listOf("team somebody new") to picked, sheet().members.map { it.name } to sheet().picked)
        assertTrue(sheet().canSubmit)
        list("team")
        later(1)
        assertEquals("nothing is owed any more", 3, asked["team members"])
    }

    /** It may take long, and is of before the second refusal anyway. */
    @Test
    fun aReadOfThePeopleThatWasRefusedMeanwhileHoldsUpNoOther() = world {
        val gate = peopleAreReadAgain()
        gates.remove("team members")
        memberOf -= "team"
        list("team")
        later(1)
        memberOf += "team"
        list("team")
        later(1)
        assertEquals(listOf("team somebody new"), sheet().members.map { it.name })
        gate.complete(Unit)
        later(1)
        assertEquals(2, asked["team members"])
    }

    /** The server lets the lists in and refuses the people, time after time. */
    @Test
    fun aRefusalOfThePeopleAloneIsNoLoop() = world {
        process.chats.startNewMessage()
        later(1)
        answers["team members"] = WorkspaceRefusalWorld::noWorkspace
        asked.clear()
        people("team")
        later(600_000)
        assertTrue("$asked", asked.getValue("team members") < 30)
    }

    /** The names of who wrote are read once when the workspace is open again, and the `@` list is a new one. */
    @Test
    fun theNamesAndTheMentionListAreOfAfterTheReturn() = world {
        disconnect()
        process.feed.askMentionable()
        later(1)
        assertNotNull(process.feed.mentionable.value)
        memberOf -= "team"
        asked.clear()
        list("team")
        later(1)
        isClosed("team")
        assertNull(process.feed.mentionable.value)
        assertNull("nothing is asked of a refused one", asked["team members"])
        personOf = { "$it renamed" }
        memberOf += "team"
        list("team")
        later(1)
        assertEquals(1, asked["team members"])
        assertNull(process.feed.mentionable.value)
        assertTrue("team renamed" in process.feed.memberNames.value.values)
        // Another workspace says nothing about this one.
        memberOf -= "other"
        list("other")
        later(1)
        memberOf += "other"
        list("other")
        later(60_000)
        assertEquals(1, asked["team members"])
    }

    /** Closed and opened again meanwhile: the new sheet has asked for itself. */
    @Test
    fun aReadOfAnEarlierSheetIsNotOwedToTheNextOne() = world {
        val gate = peopleAreReadAgain()
        process.chats.dismissNewMessage()
        gates.remove("team members")
        process.chats.startNewMessage()
        later(1)
        gate.complete(Unit)
        later(1)
        assertEquals(listOf("team somebody new"), sheet().members.map { it.name })
        assertEquals(2, asked["team members"])
    }

    /** Asked for before the refusal, and answered when the workspace is open again. */
    @Test
    fun peopleOfBeforeARefusalAreNotShown() = world {
        readNoNames()
        disconnect()
        for (failure in listOf(null, { httpError(500) })) {
            val old = CompletableDeferred<Unit>()
            gates["team members"] = old
            failure?.let { answers["team members"] = it }
            process.chats.startNewMessage()
            later(1)
            gates.clear()
            answers.clear()
            // In one step, so that the screen hears of neither.
            process.messages.reactions.refuseWorkspace("team", emptyList())
            process.closed.onWorkspaceListed("team", emptyList(), process.closed.nextMoment())
            asked.clear()
            old.complete(Unit)
            later(1)
            assertEquals("one fresh read", 1, asked["team members"])
            assertEquals(1, (process.chats.newMessage.value as NewMessageState.Ready).members.size)
            process.chats.dismissNewMessage()
        }
    }

    @Test
    fun aSheetThatStillLoadsClosesWithTheWorkspace() = world {
        readNoNames()
        disconnect()
        val old = CompletableDeferred<Unit>()
        gates["team members"] = old
        process.chats.startNewMessage()
        later(1)
        gates.clear()
        memberOf -= "team"
        people("team")
        later(1)
        assertEquals(NewMessageState.WorkspaceGone, process.chats.newMessage.value)
        old.complete(Unit)
        later(1)
        assertEquals(NewMessageState.WorkspaceGone, process.chats.newMessage.value)
        memberOf += "team"
        asked.clear()
        list("team")
        later(1)
        assertEquals(1, asked["team members"])
        assertTrue(process.chats.newMessage.value is NewMessageState.Ready)
    }

    /** The press was before the refusal: its answer unticks nobody and tells nothing. */
    @Test
    fun anAnswerToAPressOfBeforeARefusalTellsNothing() = world {
        disconnect()
        process.chats.startNewMessage()
        later(1)
        val person = (process.chats.newMessage.value as NewMessageState.Ready).members.single().userId
        process.chats.togglePerson(person)
        val old = CompletableDeferred<Unit>()
        gates["team open direct"] = old
        answers["team open direct"] = { httpError(403, "{\"code\":\"channel.dm_self\"}") }
        process.chats.submitNewMessage()
        later(1)
        memberOf -= "team"
        people("team")
        later(1)
        memberOf += "team"
        list("team")
        later(1)
        asked.clear()
        old.complete(Unit)
        later(1)
        val ready = process.chats.newMessage.value as NewMessageState.Ready
        assertEquals(setOf(person) to null, ready.picked to ready.failed)
        assertFalse(ready.opening)
        assertEquals("one fresh read", 1, asked["team members"])
    }

    /** Refused and open again before the answer to the press, and the screen has heard of neither: the people are read all the same. */
    @Test
    fun aPressOfBeforeARefusalThatNobodySawReadsThePeopleAgain() = world {
        readNoNames()
        disconnect()
        process.chats.startNewMessage()
        later(1)
        process.chats.togglePerson(sheet().members.single().userId)
        val old = CompletableDeferred<Unit>()
        gates["team open direct"] = old
        answers["team open direct"] = { httpError(500) }
        process.chats.submitNewMessage()
        later(1)
        // In one step.
        process.messages.reactions.refuseWorkspace("team", emptyList())
        process.closed.onWorkspaceListed("team", emptyList(), process.closed.nextMoment())
        personOf = { "$it somebody new" }
        asked.clear()
        old.complete(Unit)
        later(1)
        assertEquals(1, asked["team members"])
        assertEquals(listOf("team somebody new") to null, sheet().members.map { it.name } to sheet().failed)
        assertEquals(1, sheet().picked.size)
    }

    /** Neither the rows nor the failure of an older read show, and one read follows. */
    @Test
    fun savedMessagesOfBeforeARefusalAreNotShown() = world {
        disconnect()
        val api = FakeSavedApi(fake.server).apply { readable += all }
        val saved = SavedRepository(process.messages, process.conversations, SessionApi(api), tokens.signIns, process.scope, process.tasks)
        api.savedMessageSave(team[0], fake.server.first { it.channelId == team[0] }.id)
        for (failure in listOf(null, httpError(500))) {
            saved.closeList()
            api.asked.clear()
            api.holds = true
            failure?.let { api.failures += it }
            saved.openList("team")
            later(1)
            val old = api.asked.single()
            memberOf -= "team"
            people("team")
            later(1)
            assertNull(saved.list.value?.entries)
            memberOf += "team"
            list("team")
            later(1)
            assertEquals("one fresh read", 2, api.asked.size)
            old.gate.complete(Unit)
            later(1)
            assertNull("only the fresh one counts", saved.list.value?.entries)
            assertFalse(saved.list.value!!.failed)
            assertTrue(saved.list.value!!.loading)
            api.holds = false
            api.asked.last().gate.complete(Unit)
            later(1)
            assertEquals(1, saved.list.value?.entries?.size)
            assertFalse(saved.list.value!!.loading)
            assertEquals(2, api.asked.size)
        }
    }

    /** Its "not found" may be only that of the refused workspace, whichever that is. */
    @Test
    fun aTextInAChannelThatNobodyCanPlaceStaysWhileAnyWorkspaceIsRefused() = world {
        trouble = WorkspaceRefusalWorld::offline
        process.messages.send("${team[0]}", "waits")
        restart()
        db.openHelper.writableDatabase.execSQL("DELETE FROM conversations")
        later(1)
        trouble = null
        memberOf -= listOf("team", "other")
        people("other")
        later(1)
        asked.clear()
        connect()
        later(3_600_000)
        assertEquals("waits", rows(team[0]).last().body)
        assertTrue("${team[0]}" in process.closed)
        assertTrue("$asked", (asked["${team[0]} page"] ?: 0) in 1..3)
        assertNull(asked["${team[0]} send"])
        memberOf += listOf("team", "other")
        later(1_300_000)
        assertEquals(1, asked["${team[0]} send"])
        isClosed()
    }

    /** Pressed before the screen has heard of it. */
    @Test
    fun newMessageAsksForNothingInARefusedWorkspace() = world {
        disconnect()
        process.chats.startNewMessage()
        later(1)
        process.chats.togglePerson((process.chats.newMessage.value as NewMessageState.Ready).members.single().userId)
        process.messages.reactions.refuseWorkspace("team", team.map { "$it" })
        assertTrue((process.chats.newMessage.value as NewMessageState.Ready).canSubmit)
        process.chats.submitNewMessage()
        later(1)
        assertNull(asked["team open direct"])
        val closed = process.chats.newMessage.value as NewMessageState.Ready
        assertTrue(closed.isRefused && !closed.opening && closed.picked.size == 1)
    }

    /** The people let the reader in, and only the list opens the workspace. */
    @Test
    fun tryAgainOfNewMessageAsksForTheList() = world {
        disconnect()
        memberOf -= "team"
        process.chats.startNewMessage()
        later(1)
        assertEquals(NewMessageState.WorkspaceGone, process.chats.newMessage.value)
        memberOf += "team"
        process.chats.retryNewMessage()
        later(1)
        isClosed()
        assertFalse((process.chats.newMessage.value as NewMessageState.Ready).isRefused)
    }

    /** Room fails when the refusal is heard, in a process that has read nothing: sends wait, and the channels close once Room can say which they are. */
    @Test
    fun channelsThatCouldNotBeLookedUpCloseLater() = world {
        trouble = WorkspaceRefusalWorld::offline
        restart()
        later(1)
        trouble = null
        memberOf -= "team"
        withoutLookup {
            people("team")
            later(1)
        }
        process.messages.send("${team[0]}", "waits")
        assertEquals(setOf("team"), process.closed.workspaces.value.keys)
        assertEquals("nobody knows them yet", emptySet<String>(), process.closed.ids.value)
        drain(team[0])
        later(1)
        assertNull(asked["${team[0]} send"])
        assertEquals(listOf(app.mobile.data.local.MessageStatus.PENDING), rows(team[0]).filter { it.id == null }.map { it.status })
        later(5_000)
        isClosed("team")
        memberOf += "team"
        list("team")
        later(1)
        isClosed()
        drain(team[0])
        later(1)
        assertTrue(fake.server.any { it.body == "waits" })
    }

    /** Or the next process takes it for one that went out before. */
    @Test
    fun noTryIsNotedOfAMessageThatIsHeld() = world(isOpen = false) {
        start()
        list("team")
        later(10)
        trouble = WorkspaceRefusalWorld::offline
        restart()
        later(1)
        trouble = null
        memberOf -= "team"
        withoutLookup {
            people("team")
            later(1)
        }
        process.messages.send("${team[0]}", "waits")
        drain(team[0])
        later(1)
        assertNull(asked["${team[0]} send"])
        assertEquals(listOf(MessageEntity.NEVER_SENT), rows(team[0]).map { it.writtenAfterSeq })
    }

    /** What a page has let in since the refusal is not held. */
    @Test
    fun aChannelThatItsPageOpenedSendsInARefusedWorkspace() = world {
        disconnect()
        answers["team members"] = WorkspaceRefusalWorld::noWorkspace
        people("team")
        later(1)
        process.messages.refreshLatest("${team[0]}")
        assertFalse("${team[0]}" in process.closed)
        assertTrue(process.closed.isRefusedWorkspace("team"))
        process.messages.send("${team[0]}", "goes")
        drain(team[0])
        later(1)
        assertTrue(fake.server.any { it.body == "goes" })
    }

    @Test
    fun aConnectAsksForNoChannelOfARefusedWorkspace() = world {
        memberOf -= "team"
        people("team")
        later(1)
        disconnect()
        asked.clear()
        connect()
        later(1_000)
        assertNotNull(asked["team projects"])
        assertEquals(emptyList<String>(), team.map { "$it page" }.filter { it in asked })
        assertTrue(other.all { "$it page" in asked })
        memberOf += "team"
        later(70_000)
        assertTrue("what was missed is read on the return", team.all { "$it page" in asked })
    }

    /** Its own page was let in while the workspace is refused, and is refused now: that may be the word on the workspace again. */
    @Test
    fun aTextInAChannelThatItsPageOpenedStaysAfterTheNextRefusal() = world {
        memberOf -= "team"
        people("team")
        later(1)
        for (list in WorkspaceRefusalWorld.LISTS) answers["team $list"] = WorkspaceRefusalWorld::noWorkspace
        memberOf += "team"
        process.messages.refreshLatest("${team[1]}")
        assertFalse("${team[1]}" in process.closed)
        memberOf -= "team"
        process.messages.send("${team[1]}", "waits")
        drain(team[1])
        later(3_600_000)
        assertEquals("waits", rows(team[1]).lastOrNull()?.body)
        answers.clear()
        memberOf += "team"
        later(700_000)
        isClosed()
    }

    /** It was lost by itself before, and a list had it once more: what is written there now goes with no word on the workspace. */
    @Test
    fun aTextInAChannelThatWasLostBeforeStaysToo() = world {
        disconnect()
        process.messages.reactions.forget(listOf("${team[1]}"))
        memberOf -= "team"
        people("team")
        later(1)
        assertEquals(SendResult.Queued, process.messages.send("${team[1]}", "waits"))
        asked.clear()
        connect()
        later(120_000)
        assertNull(asked["${team[1]} page"])
        assertEquals(listOf("waits"), rows(team[1]).filter { it.id == null }.map { it.body })
        assertEquals(emptyList<String>(), process.messages.lostTexts.all.value.map { it.text })
    }

    /** One whose read had failed before is not repaired meanwhile, and is after. */
    @Test
    fun aFeedOfARefusedWorkspaceIsNotRepaired() = world {
        disconnect()
        val gate = "${team[1]} page"
        failing += gate
        connect()
        later(3_000)
        assertTrue("${team[1]}" in process.messages.behind.value)
        memberOf -= "team"
        people("team")
        later(1)
        asked.clear()
        later(300_000)
        assertNull(asked[gate])
        failing.clear()
        memberOf += "team"
        later(120_000)
        assertNotNull(asked[gate])
        assertEquals(emptySet<String>(), process.messages.behind.value)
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
        saved.connected()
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

    /** Whichever of two lists of all workspaces comes last, the one asked for later counts. */
    @Test
    fun anOlderListOfWorkspacesChangesNothing() {
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        ledger.refuseWorkspace("team", emptyList())
        val (older, newer) = List(2) { ledger.nextMoment() }
        ledger.workspacesListed(setOf("team"), newer)
        ledger.workspacesListed(emptySet(), older)
        assertEquals(emptySet<String>(), closed.goneWorkspaces.value)
    }

    /** The one rule: a refusal has a code of the api, and not one of the account. */
    @Test
    fun onlyTheApisOwnWordIsARefusal() {
        for (status in listOf(403, 404)) {
            for (code in listOf("workspace.not_found", "project.not_found", "channel.not_found", "access.forbidden", "resource.not_found")) assertTrue(code, isRefusal(status, code))
            for (code in listOf(null, "", " ", "auth.required", "platform.blocked", "impersonation.forbidden")) assertFalse("$status $code", isRefusal(status, code))
            assertEquals(CreateFailure.Lost, CreateFailure.of(bareError(status), "used", "id"))
            assertEquals(CreateFailure.Refused, CreateFailure.of(httpError(status), "used", "id"))
        }
        for (status in listOf(null, 400, 401, 409, 429, 500)) assertFalse("$status", isRefusal(status, "workspace.not_found"))
    }

    @Test
    fun aPageAskedForBeforeTheSecondRefusalOpensNothing() {
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        ledger.refuseWorkspace("team", listOf("a"))
        val page = ledger.asking("a")
        ledger.refuseWorkspace("team", listOf("a"))
        ledger.take("a", emptyList(), page)
        assertEquals(setOf("a"), closed.ids.value)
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

    /** Or it would be asked about alone, and its "not found" may be only that of the workspace. */
    @Test
    fun aRemovedChannelThatAnOlderListBringsBelongsToTheWorkspace() {
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        ledger.forget(listOf("one"))
        val askedAt = ledger.nextMoment()
        ledger.refuseWorkspace("team", emptyList())
        assertNull(closed.workspaceOf("one"))
        ledger.listed("team", listOf("one"), askedAt)
        assertEquals("team", closed.workspaceOf("one"))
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

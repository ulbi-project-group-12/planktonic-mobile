package app.mobile

import app.mobile.chats.ChannelAsk
import androidx.lifecycle.viewModelScope
import app.mobile.chats.ChannelClosure
import app.mobile.auth.Tokens
import app.mobile.data.Clock
import app.mobile.data.local.MemberEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.FeedViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

/** Saved messages in a feed (UL-606): the marks, what the menu offers, what the reader is told, and opening at a message. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedFeedTest {
    private class Feed(val world: SavedWorld, val model: FeedViewModel) {
        /** The screen that shows the rows. */
        lateinit var screen: Job

        fun items() = model.items.value.orEmpty()

        fun item(seq: Long): FeedItem = items().first { it.seq == seq }

        fun marked() = items().filter { it.saved == true }.map { it.seq }

        fun settle() = world.later(5_000)

        fun openAgain(at: Long?) {
            model.open(world.channel, "again ${UUID.randomUUID()}", at)
            settle()
        }
    }

    private fun feedTest(count: Int = 4, saved: List<Long> = emptyList(), at: Long? = null, before: SavedWorld.() -> Unit = {}, test: suspend Feed.() -> Unit) {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            runTest {
                val world = SavedWorld(this, backgroundScope, count)
                world.listChannel()
                world.workspaces.refresh()
                world.connect()
                saved.forEach { world.server.set(it, on = true) }
                world.before()
                val realtime = FakeRealtime(onState = world.messages::noteConnection)
                val model = FeedViewModel(world.messages, world.workspaces, realtime, world.conversations, world.tokens, Clock { 1L }, saved = world.saved)
                try {
                    val feed = Feed(world, model)
                    model.open(world.channel, "visit", at)
                    model.noteShown()
                    feed.screen = backgroundScope.launch { model.items.collect {} }
                    feed.settle()
                    feed.test()
                } finally {
                    model.viewModelScope.cancel()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun theMarksFollowTheMenu() = feedTest(saved = listOf(1)) {
        assertEquals(listOf(1L), marked())
        assertEquals(listOf(false), item(1).saveChoices)
        assertEquals(listOf(true), item(2).saveChoices)
        model.setSaved(item(2), on = true)
        settle()
        assertEquals(listOf(1L, 2L), marked())
        model.setSaved(item(1), on = false)
        settle()
        assertEquals(listOf(2L), marked())
        assertEquals(listOf("save 2", "remove 1"), world.server.names().filter { !it.startsWith("ids") })
        assertNull(model.notice.value)
        // Another screen of the channel comes and goes: the marks are read when it is back.
        model.noteHidden()
        world.server.set(3, on = true)
        model.noteShown()
        settle()
        assertEquals(listOf(2L, 3L), marked())
    }

    @Test
    fun whatIsNotKnownIsNotCalledUnsaved() = feedTest(saved = listOf(1), before = { server.failures += IOException() }) {
        assertNull(item(1).saved)
        assertEquals(emptyList<Long>(), marked())
        // Both can be asked for.
        assertEquals(listOf(true, false), item(1).saveChoices)
        model.setSaved(item(1), on = false)
        settle()
        assertEquals(listOf(true), item(1).saveChoices)
        assertEquals(emptyList<Long>(), world.server.all())
    }

    @Test
    fun aSavedRowOfADetachedWindowHasTheMark() = feedTest(count = 99, saved = listOf(5, 99)) {
        assertEquals(listOf(99L), marked())
        model.jumpTo(5)
        settle()
        assertEquals(listOf(5L), marked())
    }

    @Test
    fun nothingIsOfferedInAnArchivedChannelOrOnATombstone() = feedTest(saved = listOf(1)) {
        val stale = item(3)
        assertFalse(stale.copy(status = MessageStatus.PENDING).canSave)
        assertFalse(stale.copy(id = null).canSave)
        world.somebodyDeletes(2)
        settle()
        assertEquals(emptyList<Boolean>(), item(2).saveChoices)
        world.listChannel(archived = true)
        settle()
        assertEquals(emptyList<Boolean>(), item(1).saveChoices)
        assertEquals(listOf(1L), marked())
        // Nor does a menu that was open before.
        model.setSaved(stale, on = true)
        settle()
        assertEquals(listOf("ids general"), world.server.names())
    }

    @Test
    fun whatWentWrongIsTold() = feedTest(saved = listOf(1)) {
        val cases = listOf(noMessage() to FeedNotice.GONE, httpError(400) to FeedNotice.SAVED_FAILED)
        for ((failure, notice) in cases) {
            world.server.writes += failure to false
            model.setSaved(item(2), on = true)
            settle()
            assertEquals(notice, model.notice.value)
            assertEquals(listOf(1L), marked())
            model.consumeNotice()
        }
        world.server.writes += IOException() to false
        world.server.failures += IOException()
        model.setSaved(item(2), on = true)
        settle()
        assertEquals(FeedNotice.SAVED_UNCLEAR, model.notice.value)
        model.consumeNotice()
        // What was pressed in the list, or is of another channel, is told elsewhere.
        world.server.writes += listOf(httpError(400) to false, httpError(400) to false)
        world.set(1, on = false, fromList = true)
        world.set(101, on = true)
        settle()
        assertNull(model.notice.value)
    }

    // Opening at a message.

    @Test
    fun openingAtAMessageJumpsOnce() = feedTest(count = 99, at = 5) {
        assertEquals(5L, model.jumpSeq.value)
        val token = model.jumpToken.value
        assertTrue(items().any { it.seq == 5L } && items().none { it.seq == 99L })
        // The same visit after a rotation.
        model.open(world.channel, "visit")
        settle()
        assertEquals(token, model.jumpToken.value)
        // Asked for again while it is open.
        model.open(world.channel, "visit", 7)
        settle()
        assertEquals(7L, model.jumpSeq.value)
        // Another visit without a message.
        model.open(world.channel, "next")
        settle()
        assertTrue(items().any { it.seq == 99L })
    }

    @Test
    fun theMessageComesBeforeTheFirstUnreadOne() = feedTest(count = 99, at = 5, before = { readUpTo(90) }) {
        assertEquals(91L, model.firstUnreadSeq.value)
        assertEquals(5L, model.jumpSeq.value)
        assertTrue(items().any { it.seq == 5L })
    }

    @Test
    fun aMessageInTheStoredRunNeedsNoWindow() = feedTest(at = 2, before = { test.backgroundScope.launch { messages.refreshLatest(channel) }; now() }) {
        assertEquals(2L, model.jumpSeq.value)
        assertFalse(model.windowActive.value)
        assertEquals(4, items().size)
    }

    /** Room may fail at any one read: at a message, at the first unread one, and at the end. */
    @Test
    fun anOpeningOutlivesAnyFailureOfRoom() {
        for ((at, unread) in listOf(5L to false, 98L to false, null to true, null to false)) for (failing in 1..12) for (isStored in listOf(false, true)) {
            var reads = 0
            fun read() {
                reads += 1
                if (reads == failing) throw IOException("Room")
            }
            feedTest(
                count = 99, at = at,
                before = {
                    if (unread) readUpTo(90)
                    if (isStored) test.backgroundScope.launch { messages.refreshLatest(channel) }
                    now()
                    messageDao.beforeSeqs = { read() }
                },
            ) {
                val text = "at $at unread $unread read $failing stored $isStored"
                world.messageDao.beforeSeqs = {}
                if (model.syncFailed.value) {
                    model.refresh()
                    settle()
                }
                val expected = at ?: if (unread) 91L else null
                assertEquals(text, expected, model.jumpSeq.value)
                assertTrue(text, items().any { it.seq == (expected ?: 99L) })
                assertFalse(text, model.syncFailed.value)
            }
        }
    }

    /** The server alone brings the reader to the message; without it too, the jump waits for "Try again". */
    @Test
    fun anOpeningWithoutRoomGoesToTheMessage() {
        feedTest(count = 99, at = 5, before = { messageDao.beforeSeqs = { throw IOException("Room") } }) {
            assertEquals(5L, model.jumpSeq.value)
            assertTrue(items().any { it.seq == 5L })
        }
        feedTest(count = 99, at = 5, before = { messageDao.beforeSeqs = { throw IOException("Room") }; api.listFailure = { IOException() } }) {
            assertTrue(model.syncFailed.value)
            assertFalse(model.isShut)
            world.messageDao.beforeSeqs = {}
            world.api.listFailure = null
            model.refresh()
            settle()
            assertEquals(5L, model.jumpSeq.value)
        }
        feedTest(count = 99, before = { messageDao.beforeSeqs = { throw IOException("Room") } }) {
            assertTrue(model.syncFailed.value || items().any { it.seq == 99L })
        }
    }

    /**
     * Room knows the numbers of its messages and cannot hand over the messages, at all or from some look on: the server's are
     * shown, at the message, at the first unread one or at the end, and Room takes over once it works.
     */
    @Test
    fun whatRoomCannotHandOverIsShownFromTheServer() {
        for ((at, unread) in listOf(98L to false, 5L to false, null to true, null to false)) for (failsFrom in 1..8) for (others in listOf("work", "no numbers", "no writes")) {
            var looks = 0
            feedTest(
                count = 99, at = at,
                before = {
                    if (unread) readUpTo(90)
                    test.backgroundScope.launch { messages.refreshLatest(channel) }
                    now()
                    messageDao.onObserve = { if (++looks >= failsFrom) throw IOException("Room") }
                    if (others == "no numbers") messageDao.beforeSeqs = { throw IOException("Room") }
                    if (others == "no writes") messageDao.upsertFailure = IOException("Room")
                },
            ) {
                val text = "at $at unread $unread from look $failsFrom, others $others"
                val expected = at ?: if (unread) 91L else 99L
                // Also after something else has changed what is stored, so that Room is looked at again.
                repeat(2) {
                    assertTrue("$text: ${items().map { it.seq }}", items().any { it.seq == expected })
                    assertEquals(text, if (at == null && !unread) null else expected, model.jumpSeq.value)
                    world.messageDao.messages.value += unsent("mine $it").copy(channelId = "${UUID(7, 7)}")
                    settle()
                }
                world.messageDao.onObserve = {}
                world.messageDao.beforeSeqs = {}
                world.messageDao.upsertFailure = null
                settle()
                if (model.syncFailed.value) model.refresh()
                settle()
                assertFalse(text, model.syncFailed.value)
                assertTrue(text, items().any { it.seq == expected })
                if (expected > 90) {
                    world.somebodyWrites(100)
                    settle()
                    // As the last row on screen does.
                    model.loadNewer()
                    settle()
                    assertTrue("$text live: ${items().map { it.seq }}", items().any { it.seq == 100L })
                    assertFalse(text, model.windowActive.value)
                }
            }
        }
    }

    /** The feed is open and keeps its rows; what came since is only on the server for it. */
    @Test
    fun aJumpWhileTheOpenFeedCannotReadItsRows() = feedTest(count = 99) {
        world.messageDao.observeFailure = IOException("Room")
        world.somebodyWrites(100)
        world.somebodyWrites(101)
        settle()
        assertEquals((90L..99L).toList(), items().map { it.seq })
        val token = model.jumpToken.value
        model.jumpTo(95)
        settle()
        assertFalse("it is on screen", model.windowActive.value)
        model.jumpTo(101)
        settle()
        assertTrue(items().any { it.seq == 101L })
        assertEquals(101L, model.jumpSeq.value)
        model.jumpTo(5)
        settle()
        assertTrue(items().any { it.seq == 5L })
        model.jumpToLatest()
        settle()
        assertTrue(items().any { it.seq == 101L })
        assertNull(model.jumpSeq.value)
        assertTrue(model.jumpToken.value > token)
        world.messageDao.observeFailure = null
        settle()
        assertTrue(items().any { it.seq == 101L })
        assertFalse(model.windowActive.value)
    }

    /** Opened again, the channel has more than what stayed on screen; at once, not after Room's pause. */
    @Test
    fun aNewVisitWhileTheRowsCannotBeReadShowsWhatCameSince() {
        for (isUnread in listOf(true, false)) feedTest(count = 99, before = { readUpTo(99) }) {
            world.messageDao.observeFailure = IOException("Room")
            world.somebodyWrites(100)
            world.somebodyWrites(101)
            settle()
            world.conversationDao.rows.value = world.conversationDao.rows.value.map { it.copy(lastReadSeq = if (isUnread) 99 else 101, unreadCount = if (isUnread) 2 else 0) }
            model.open(world.channel, "next")
            world.now()
            val text = "unread $isUnread: ${items().map { it.seq }}"
            assertTrue(text, items().any { it.seq == 101L })
            assertEquals(text, if (isUnread) 100L else null, model.jumpSeq.value)
        }
    }

    /** The window is in the middle of the stored run, and goes on to the end without Room. */
    @Test
    fun theWayDownGoesOnWhileTheRowsCannotBeRead() = feedTest(count = 99) {
        world.messageDao.observeFailure = IOException("Room")
        world.somebodyWrites(100)
        settle()
        model.jumpTo(45)
        settle()
        assertTrue(items().any { it.seq == 45L } && items().none { it.seq == 99L })
        model.loadNewer()
        settle()
        assertTrue(items().any { it.seq == 99L })
        world.messageDao.observeFailure = null
        settle()
        assertFalse(model.windowActive.value)
        assertTrue(items().any { it.seq == 100L })
    }

    /** The newest page came, and what is needed to show it fails too: never a feed that only loads. */
    @Test
    fun anEndThatCannotBeShownIsAnError() {
        for (isKnown in listOf(true, false)) for (works in listOf(null) + (0..8)) feedTest(
            count = 99,
            before = {
                test.backgroundScope.launch { messages.refreshLatest(channel) }
                now()
                messageDao.observeFailure = IOException("Room")
                if (!isKnown) api.accessAnswer = { IOException() }
                api.listFailureFor = { _, _, around -> if (around != null) IOException() else null }
                var reads = 0
                if (works != null) messageDao.beforeSeqs = { if (reads++ >= works) throw IOException("Room") }
            },
        ) {
            val text = "end known $isKnown, numbers $works"
            assertTrue(text, model.syncFailed.value)
            world.messageDao.beforeSeqs = {}
            world.api.accessAnswer = { null }
            world.api.listFailureFor = null
            model.refresh()
            settle()
            settle()
            assertFalse(text, model.syncFailed.value)
            assertTrue(text, items().any { it.seq == 99L })
            assertNull(text, model.jumpSeq.value)
        }
    }

    /** Room takes no page and hands over no row: its own end is an old one, whether or not that is on screen. */
    @Test
    fun theEndIsTheServersWhenRoomTakesNothing() {
        for (isOnScreen in listOf(true, false)) feedTest(count = 99) {
            if (isOnScreen) {
                // The screen was away, and begins again without Room.
                screen.cancel()
                settle()
                settle()
                world.messageDao.observeFailure = IOException("Room")
                screen = world.test.backgroundScope.launch { model.items.collect {} }
            } else {
                world.messageDao.observeFailure = IOException("Room")
                world.somebodyWrites(100)
            }
            settle()
            world.messageDao.upsertFailure = IOException("Room")
            val roomsEnd = world.messageDao.maxSeq("$CHANNEL")!!
            world.api.server += (roomsEnd + 1..400L).map { serverMessage(it) }
            assertEquals(isOnScreen, items().any { it.seq == roomsEnd })
            openAgain(null)
            assertEquals(roomsEnd, world.messageDao.maxSeq("$CHANNEL"))
            assertTrue("on screen $isOnScreen: ${items().map { it.seq }}", items().any { it.seq == 400L })
            assertNull(model.jumpSeq.value)
        }
    }

    /** The reader presses while neither Room nor the server answers: Room's next failure asks the server once more. */
    @Test
    fun whatTheReaderDoesLetsTheServerBeAskedAgain() = feedTest(
        count = 99,
        before = {
            test.backgroundScope.launch { messages.refreshLatest(channel) }
            now()
            messageDao.observeFailure = IOException("Room")
            api.accessAnswer = { IOException() }
            api.listFailure = { IOException() }
        },
    ) {
        // Between two tries to catch up, which would show the messages as well.
        world.later(15_000)
        assertTrue(items().isEmpty() && model.syncFailed.value)
        model.jumpToLatest()
        world.now()
        world.api.accessAnswer = { null }
        world.api.listFailure = null
        settle()
        assertTrue(items().any { it.seq == 99L })
    }

    /** The reader has gone on since a jump: Room's failure does not bring them back to it. */
    @Test
    fun aJumpThatIsOverIsNotMadeAgain() = feedTest(count = 99) {
        model.jumpTo(5)
        settle()
        model.jumpTo(98)
        settle()
        model.jumpTo(5)
        settle()
        // The screen was away, and begins again without Room.
        screen.cancel()
        settle()
        settle()
        world.messageDao.observeFailure = IOException("Room")
        world.api.accessAnswer = { IOException() }
        screen = world.test.backgroundScope.launch { model.items.collect {} }
        settle()
        model.jumpToLatest()
        settle()
        settle()
        assertNull(model.jumpSeq.value)
        assertTrue(items().none { it.seq == 98L })
    }

    /** Room and the server both fail: that is said, and nobody is asked over and over. */
    @Test
    fun withoutRoomAndServerTheReaderTriesAgain() {
        for (at in listOf(98L, null)) feedTest(
            count = 99, at = at,
            before = {
                test.backgroundScope.launch { messages.refreshLatest(channel) }
                now()
                messageDao.observeFailure = IOException("Room")
                api.listFailure = { IOException() }
            },
        ) {
            assertTrue("at $at", model.syncFailed.value)
            val asked = world.api.listArgs.size
            world.later(60_000)
            assertTrue("at $at", world.api.listArgs.size - asked < 6)
            world.api.listFailure = null
            model.refresh()
            world.later(10_000)
            // The message is there; that the newest page failed too is still said (UL-1055), and goes with the next press.
            assertTrue("at $at", items().any { it.seq == (at ?: 99L) })
            assertEquals(at, model.jumpSeq.value)
            model.refresh()
            world.later(10_000)
            assertFalse("at $at", model.syncFailed.value)
            assertTrue("at $at", items().any { it.seq == (at ?: 99L) })
        }
    }

    /** Who is it, and what is unread: those reads of Room may fail as well. */
    @Test
    fun anOpeningOutlivesAFailureOfTheOtherTables() {
        for (at in listOf(5L, null)) for (failing in 1..4) feedTest(count = 99, before = { readUpTo(90) }) {
            var reads = 0
            val read = { if (++reads == failing) throw IOException("Room") }
            world.conversationDao.beforeObserveChannel = { read() }
            openAgain(at)
            assertTrue("conversations $failing", reads > 1)
            world.conversationDao.beforeObserveChannel = {}
            settle()
            assertTrue("conversations $failing", items().isNotEmpty())
            reads = 0
            world.users.onRead = { read() }
            openAgain(at)
            assertTrue("users $failing", reads > 0 && items().isNotEmpty())
            if (at != null) assertEquals("users $failing", at, model.jumpSeq.value)
        }
    }

    /** The rows cannot be read all the while the feed looks for the first unread message. */
    @Test
    fun theFirstUnreadMessageIsFoundWithoutTheStoredRows() = feedTest(count = 99, before = { readUpTo(90) }) {
        world.messageDao.observeFailure = IOException("Room")
        openAgain(null)
        assertEquals(91L, model.jumpSeq.value)
        assertTrue(items().any { it.seq == 91L })
        world.messageDao.observeFailure = null
        settle()
        assertTrue(items().any { it.seq == 91L })
    }

    /** What the server sent is shown all the while, with its marks; without it nothing is said of the channel. */
    @Test
    fun aWindowIsShownWhileTheStoredRowsCannotBeRead() {
        // The second one reaches the end of the channel.
        for (at in listOf(5L, 98L)) feedTest(count = 99, saved = listOf(at), at = at, before = { messageDao.observeFailure = IOException("Room") }) {
            repeat(3) {
                assertTrue(items().any { it.seq == at })
                assertEquals(listOf(at), marked())
                settle()
            }
            // Nor is Room asked whether it has the window by now.
            world.messageDao.beforeSeqs = { throw IOException("Room") }
            model.setSaved(item(at + 1), on = true)
            settle()
            assertEquals(listOf(at, at + 1), marked())
            assertTrue(model.windowActive.value)
            model.open("${UUID(7, 7)}", "next")
            settle()
            assertNull(model.items.value)
            world.messageDao.observeFailure = null
            settle()
            assertEquals(emptyList<FeedItem>(), model.items.value)
        }
    }

    /** The rows were read once, then Room fails for everything: the profile comes back first. */
    @Test
    fun aWindowIsShownAgainBeforeTheStoredRowsAre() = feedTest(count = 99) {
        model.jumpTo(5)
        settle()
        world.messageDao.observeFailure = IOException("Room")
        world.users.onRead = { throw IOException("Room") }
        world.users.user.value = world.users.user.value?.copy(name = "Me too")
        settle()
        world.users.onRead = {}
        settle()
        model.setSaved(item(6), on = true)
        settle()
        assertEquals(listOf(6L), marked())
    }

    private fun unsent(body: String) = MessageEntity("$ME", body, "$CHANNEL", null, null, body, 1, null, false, false, 0, MessageStatus.PENDING)

    /** Rows that stay while Room fails, or the server's window, are of whoever saw them: the next account has the same channel. */
    @Test
    fun nothingOfOneAccountIsShownToTheNextWhileRoomFails() {
        for (at in listOf(null, 5L)) for (isSwitch in listOf(true, false)) feedTest(count = 99, at = at) {
            val text = "at $at switch $isSwitch"
            world.messageDao.members.value = listOf(MemberEntity("team", "$BOB", "Bob"))
            world.messageDao.messages.value += unsent("mine")
            settle()
            assertTrue(text, items().isNotEmpty())
            assertEquals(text, "$ME", model.readerId.value)
            if (at == null) assertTrue(text, items().any { it.body == "mine" })
            world.messageDao.observeFailure = IOException("Room")
            world.users.onRead = { throw IOException("Room") }
            world.messageDao.messages.value += unsent("later")
            world.messageDao.membersFailure = IOException("Room")
            world.messageDao.members.value += MemberEntity("team", "$ME", "Me")
            world.users.user.value = world.users.user.value?.copy(name = "Me too")
            settle()
            assertTrue(text, items().isNotEmpty())
            assertEquals(text, setOf("$BOB"), model.memberNames.value.keys)
            val next = Tokens("next", "next")
            world.tokens.signIns.change {
                if (!isSwitch) world.tokens.save(null)
                world.tokens.save(next)
                world.tokens.noteUser("$BOB")
            }
            // At once, not after the pause of a retry.
            world.now()
            assertNull(text, model.items.value)
            assertNull(text, model.readerId.value)
            assertTrue(text, model.memberNames.value.isEmpty())
            settle()
            assertNull(text, model.items.value)
            // Their profile comes back before the rows do.
            world.messageDao.membersFailure = null
            world.users.onRead = {}
            world.users.user.value = world.users.user.value?.copy(id = "$BOB")
            settle()
            assertTrue(text, items().isEmpty())
            assertEquals(text, "$BOB", model.readerId.value)
            world.messageDao.observeFailure = null
            settle()
            assertTrue(text, items().none { it.body == "mine" || it.body == "later" })
        }
    }

    /** Room does not fail, it only takes its time. */
    @Test
    fun nothingOfOneAccountIsShownToTheNextWhileRoomIsSlow() = feedTest(count = 99) {
        assertTrue(items().isNotEmpty())
        val profile = CompletableDeferred<Unit>()
        // As a screen that is still there has it.
        var onScreen: List<FeedItem>? = null
        world.test.backgroundScope.launch { model.items.collect { onScreen = it } }
        world.now()
        assertTrue(onScreen.orEmpty().isNotEmpty())
        world.users.onRead = { profile.await() }
        world.tokens.signIns.change {
            world.tokens.save(Tokens("next", "next"))
            world.tokens.noteUser("$BOB")
        }
        world.now()
        assertNull(model.items.value)
        assertNull(onScreen)
        profile.complete(Unit)
        settle()
        assertTrue(items().isNotEmpty())
    }

    /** The rows that were read before the failure stay, and change with everything else that a row shows. */
    @Test
    fun theLastStoredRowsStayAndTakeTheMarks() = feedTest {
        world.messageDao.observeFailure = IOException("Room")
        world.somebodyEdits(4, "new")
        settle()
        model.setSaved(item(2), on = true)
        settle()
        assertEquals(listOf(1L, 2L, 3L, 4L), items().map { it.seq })
        assertEquals(listOf(2L), marked())
        world.messageDao.observeFailure = null
        settle()
        assertEquals("new", item(4).body)
    }

    /** Never the rows of the channel before under the name of the next one. */
    @Test
    fun aChannelWhoseRowsCannotBeReadShowsNoOthers() = feedTest(count = 99) {
        assertTrue(items().isNotEmpty())
        world.users.onRead = { throw IOException("Room") }
        world.users.user.value = world.users.user.value?.copy(name = "Me too")
        settle()
        // The channel on screen keeps its rows.
        assertTrue(items().isNotEmpty())
        model.open("${UUID(7, 7)}", "next")
        settle()
        assertNull(model.items.value)
    }

    /** Room does not say at first who the reader is, so whose the messages are: they wait, and come by themselves. */
    @Test
    fun aFeedOpensBeforeItsReaderIsKnown() {
        for (at in listOf(5L, null)) feedTest(count = 99, at = at, before = { readUpTo(90); users.onRead = { throw IOException("Room") } }) {
            assertNull(model.items.value)
            world.users.onRead = {}
            settle()
            assertTrue(items().any { it.seq == (at ?: 91L) })
            assertEquals("$ME", model.readerId.value)
        }
    }

    /** No flood: many feeds were visited, and the connect finds all their channels refused. */
    @Test
    fun manyRefusedChannelsReadTheListOfChatsNoMoreThanWithoutFeeds() = feedTest {
        val ids = (1..12L).map { UUID(9, it) }
        var lists = 0
        world.workspaceApi.projects = { listOf(project("PLAN")) }
        world.channelsApi.channels = { lists += 1; ids.mapIndexed { index, id -> channel("c$index").copy(id = id) } }
        world.conversations.refresh("team")
        val models = ids.mapIndexed { index, id ->
            FeedViewModel(world.messages, world.workspaces, FakeRealtime(onState = world.messages::noteConnection), world.conversations, world.tokens, Clock { 1L }, saved = world.saved).also {
                it.open("$id", "visit $index")
                it.noteShown()
                settle()
                it.noteHidden()
            }
        }
        try {
            world.disconnect()
            world.api.listFailure = { noChannel() }
            world.api.accessAnswer = { noChannel() }
            world.channelsApi.channels = { lists += 1; emptyList() }
            lists = 0
            world.connect()
            world.later(1_000)
            assertTrue("$lists reads", lists <= 2)
        } finally {
            models.forEach { it.viewModelScope.cancel() }
        }
    }

    @Test
    fun anOpeningInALostChannelIsNotFoundUntilTheChannelIsRead() {
        for (isStored in listOf(false, true)) feedTest(
            count = 99, at = 5,
            before = {
                listChannel()
                if (isStored) test.backgroundScope.launch { messages.refreshLatest(channel) }
                now()
                api.listFailure = { noChannel() }
                api.accessAnswer = { IOException() }
            },
        ) {
            val text = "stored $isStored"
            assertTrue(text, model.isShut)
            assertTrue(text, model.syncFailed.value)
            assertEquals(text, null, model.items.value)
            // "Try again", with the same answer: also while it is out.
            val seen = mutableListOf<Boolean>()
            val watching = world.test.backgroundScope.launch { model.closure.collect { seen += it != ChannelClosure.OPEN } }
            model.refresh()
            settle()
            assertEquals(text, listOf(true), seen)
            watching.cancel()
            world.api.listFailure = null
            world.api.accessAnswer = { null }
            model.refresh()
            settle()
            assertFalse(text, model.isShut)
            assertFalse(text, model.syncFailed.value)
            assertEquals(text, 5L, model.jumpSeq.value)
        }
    }

    /** The answer to the page around the message decides, whatever becomes of the newest page. */
    @Test
    fun theNewestPageEndsNotFoundOnlyWhenItComes() {
        for (newest in listOf(IOException(), null)) feedTest(
            count = 99, at = 5, before = { api.listFailureFor = { _, _, around -> if (around != null) noChannel() else newest } },
        ) {
            assertEquals(newest != null, model.isShut)
            assertEquals(newest != null, model.items.value == null)
            // "Try again" still leads to the message.
            world.api.listFailureFor = null
            model.refresh()
            settle()
            assertEquals(5L, model.jumpSeq.value)
            assertFalse(model.syncFailed.value)
        }
    }

    /** The repair read the channel; a later refusal closes it again. */
    @Test
    fun aReadOfSomebodyElseOpensTheChannel() = feedTest(count = 99, at = 5, before = { api.listFailure = { noChannel() } }) {
        assertTrue(model.isShut)
        world.api.listFailure = null
        world.messages.refreshLatest(world.channel)
        settle()
        assertFalse(model.isShut)
        assertTrue(items().any { it.seq == 99L })
        world.api.listFailure = { IOException() }
        world.messages.noteRefused(world.channel, ChannelAsk.Page)
        settle()
        assertTrue(model.isShut)
        assertNull(model.items.value)
    }

    /** The loss is confirmed and the stored rows go, with all that is known of the channel: that is no read of it. */
    @Test
    fun notFoundOutlivesTheDeletionOfTheLostChannel() = feedTest(
        count = 99, at = 5,
        before = {
            listChannel()
            test.backgroundScope.launch { messages.refreshLatest(channel) }
            now()
            api.listFailure = { noChannel() }
            api.accessAnswer = { noChannel() }
        },
    ) {
        assertTrue(world.conversations.isRemoved(world.channel))
        assertTrue(world.messageDao.messages.value.none { it.channelId == world.channel })
        assertTrue(model.isShut)
        model.refresh()
        settle()
        assertTrue(model.isShut)
        // Back in the channel. The answer passes `NoteChannelAccess` first.
        world.api.listFailure = null
        world.api.accessAnswer = { null }
        world.api.beforeList = { _, _, _ -> world.access.noteRead(world.channel) }
        model.refresh()
        settle()
        assertFalse(model.isShut)
        assertFalse(model.syncFailed.value)
        assertTrue(items().any { it.seq == 99L })
    }

    /** The refusal was asked for before a read that worked: it closes the channel until one that is asked for from then on. */
    @Test
    fun anOlderRefusalClosesTheChannel() = feedTest(count = 99) {
        val gate = CompletableDeferred<Unit>()
        world.api.beforeList = { _, _, around -> if (around != null) gate.await() }
        world.api.listFailureFor = { _, _, around -> if (around != null) noChannel() else null }
        model.jumpTo(5)
        settle()
        world.messages.refreshLatest(world.channel)
        world.api.listFailureFor = { _, _, around -> if (around != null) noChannel() else IOException() }
        // Also while the newest page is still out.
        val newest = CompletableDeferred<Unit>()
        world.api.beforeList = { _, _, around -> if (around != null) gate.await() else newest.await() }
        gate.complete(Unit)
        settle()
        assertTrue(model.isShut)
        newest.complete(Unit)
        settle()
        assertTrue(model.isShut)
        world.api.listFailureFor = null
        world.api.beforeList = null
        model.refresh()
        settle()
        assertFalse(model.isShut)
    }

    @Test
    fun anyOtherFailureOfAnOpeningIsTheOrdinaryOne() {
        val failures = listOf(IOException(), httpError(503), httpError(500), httpError(408), httpError(429), noMessage(), httpError(403, """{"code":"auth.email_not_verified"}"""), httpError(403, """{"code":"impersonation.forbidden"}"""))
        for (failure in failures) feedTest(count = 99, at = 5, before = { api.listFailure = { failure } }) {
            assertFalse("$failure", model.isShut)
            assertTrue("$failure", model.syncFailed.value)
            world.api.listFailure = null
            model.refresh()
            settle()
            assertEquals(5L, model.jumpSeq.value)
        }
    }

    @Test
    fun aRefusedVisitWithoutAMessageFindsTheChannelClosedToo() {
        for (unread in listOf(false, true)) feedTest(count = 99, before = { if (unread) readUpTo(90); api.listFailure = { noChannel() } }) {
            assertTrue(model.isShut)
            assertNull(model.items.value)
        }
    }

    @Test
    fun aNotFoundOpeningReadsNoListOfChats() = feedTest(count = 99, at = 5, before = { listChannel(); api.listFailure = { noChannel() }; api.accessAnswer = { IOException() } }) {
        var lists = 0
        world.channelsApi.directMessages = { lists += 1; emptyList() }
        openAgain(5)
        assertTrue(model.isShut)
        assertEquals(0, lists)
    }

    @Test
    fun aClosedChannelStaysClosedForAnotherOpeningButNotForAnotherAccount() = feedTest(count = 99, at = 5, before = { api.listFailure = { noChannel() } }) {
        assertTrue(model.isShut)
        world.api.listFailure = { IOException() }
        openAgain(5)
        assertTrue(model.isShut)
        world.api.listFailure = { noChannel() }
        openAgain(5)
        assertTrue(model.isShut)
        world.api.listFailure = null
        model.open("${UUID(7, 7)}", "next")
        settle()
        assertFalse(model.isShut)
        world.api.listFailure = { noChannel() }
        openAgain(5)
        assertTrue(model.isShut)
        world.signOut()
        world.signIn("next")
        settle()
        assertFalse(model.isShut)
        assertFalse(model.syncFailed.value)
    }

    @Test
    fun aFailedOpeningShowsTheEndAndIsTriedAgain() = feedTest(count = 99, at = 5, before = { api.listFailureFor = { _, _, around -> if (around != null) IOException() else null } }) {
        assertTrue(model.syncFailed.value)
        assertTrue(items().any { it.seq == 99L })
        world.api.listFailureFor = null
        model.refresh()
        settle()
        assertEquals(5L, model.jumpSeq.value)
        assertTrue(items().any { it.seq == 5L })
    }
}

/** The reader has read the channel up to [seq]. */
private fun SavedWorld.readUpTo(seq: Long) {
    listChannel()
    conversationDao.rows.value = conversationDao.rows.value.map { it.copy(lastReadSeq = seq, unreadCount = (99 - seq).toInt()) }
}

private val FeedViewModel.isShut: Boolean get() = closure.value != ChannelClosure.OPEN

package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.data.Clock
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.FeedViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
                    backgroundScope.launch { model.items.collect {} }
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
            assertFalse(model.isLost.value)
            world.messageDao.beforeSeqs = {}
            world.api.listFailure = null
            model.refresh()
            settle()
            assertEquals(5L, model.jumpSeq.value)
        }
        feedTest(count = 99, before = { messageDao.beforeSeqs = { throw IOException("Room") } }) { assertTrue(items().isEmpty() || model.syncFailed.value || items().any { it.seq == 99L }) }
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
            world.users.onRead = read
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
        world.messageDao.observeFailure = null
        settle()
        assertTrue(items().any { it.seq == 91L })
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

    @Test
    fun aRefusedOpeningIsALostChannelUntilItIsReadAgain() {
        val refusals = listOf(noChannel(), httpError(403, """{"code":"channel.forbidden"}"""))
        for (refusal in refusals) for (at in listOf(5L, null)) for (isStored in listOf(false, true)) feedTest(
            count = 99, at = at,
            before = {
                listChannel()
                if (isStored) test.backgroundScope.launch { messages.refreshLatest(channel) }
                now()
                api.listFailure = { refusal }
                api.accessAnswer = { IOException() }
            },
        ) {
            val text = "${refusal.code()} at $at stored $isStored"
            assertTrue(text, model.isLost.value)
            // Nothing is deleted for it.
            assertEquals(text, if (isStored) 10 else 0, world.messageDao.messages.value.count { it.channelId == world.channel })
            // Coming back asks again, and as long as the answer is the same nothing shows, also while it is out.
            val seen = mutableListOf<Boolean>()
            val watching = world.test.backgroundScope.launch { model.isLost.collect { seen += it } }
            model.refresh()
            settle()
            assertEquals(text, listOf(true), seen)
            watching.cancel()
            world.api.listFailure = null
            world.api.accessAnswer = { null }
            model.refresh()
            settle()
            assertFalse(text, model.isLost.value)
            assertFalse(text, model.syncFailed.value)
            assertTrue(text, items().isNotEmpty())
        }
    }

    /** The page around the message was refused, and the newest one did not come: that is the refusal. */
    @Test
    fun aRefusedPageCountsAlsoWhenTheNextReadOnlyFails() = feedTest(
        count = 99, at = 5, before = { api.listFailureFor = { _, _, around -> if (around != null) noChannel() else IOException() } },
    ) {
        assertTrue(model.isLost.value)
    }

    /** Not while the next read is out, and with a read of somebody else the old error goes too. */
    @Test
    fun aLossLastsUntilAReadAnswers() {
        for (at in listOf(5L, null)) feedTest(count = 99, at = at, before = { api.listFailure = { noChannel() } }) {
            val gate = CompletableDeferred<Unit>()
            world.api.beforeList = { _, _, _ -> gate.await() }
            world.messages.askRefusedAgain(world.channel)
            settle()
            assertFalse(world.channel in world.messages.refused.value)
            assertTrue(model.isLost.value)
            world.api.listFailure = null
            gate.complete(Unit)
            world.messages.refreshLatest(world.channel)
            settle()
            assertFalse(model.isLost.value)
            assertFalse(model.syncFailed.value)
            assertTrue(items().any { it.seq == 99L })
        }
    }

    /** A refusal that a later read has overtaken says nothing, neither now nor with the next refusal of a reaction. */
    @Test
    fun anOlderRefusalIsNoLoss() = feedTest(count = 99) {
        val gate = CompletableDeferred<Unit>()
        world.api.beforeList = { _, _, around -> if (around != null) gate.await() }
        world.api.listFailureFor = { _, _, around -> if (around != null) noChannel() else null }
        model.jumpTo(5)
        settle()
        world.messages.refreshLatest(world.channel)
        gate.complete(Unit)
        settle()
        assertFalse(model.isLost.value)
        world.api.listFailure = { IOException() }
        world.messages.noteRefused(world.channel, world.messages.reactions.nextMoment())
        settle()
        assertTrue(world.messages.reactions.isRefused(world.channel))
        assertFalse(model.isLost.value)
    }

    @Test
    fun aPassingFailureIsNoLoss() {
        for (failure in listOf(IOException(), httpError(503), httpError(500), httpError(408), httpError(429))) feedTest(
            count = 99, at = 5, before = { api.listFailure = { failure } },
        ) {
            assertFalse("$failure", model.isLost.value)
            assertTrue("$failure", model.syncFailed.value)
            world.api.listFailure = null
            model.refresh()
            settle()
            assertEquals(5L, model.jumpSeq.value)
        }
    }

    /** A refused reaction or pin hides those alone while the messages can be read. */
    @Test
    fun aRefusalOfSomethingElseHidesNoMessages() = feedTest {
        world.api.listFailure = { IOException() }
        world.messages.noteRefused(world.channel, world.messages.reactions.nextMoment())
        settle()
        assertTrue(world.messages.reactions.isRefused(world.channel))
        assertFalse(model.isLost.value)
    }

    /** The list of chats is read once for a loss, which takes the channel off it. */
    @Test
    fun aLossReadsTheListOfChatsOnce() {
        var lists = 0
        feedTest(
            count = 99, at = 5,
            before = {
                listChannel()
                channelsApi.directMessages = { lists += 1; emptyList() }
                lists = 0
                api.listFailure = { noChannel() }
            },
        ) {
            assertEquals(1, lists)
            assertTrue(world.conversationDao.rows.value.isEmpty())
            model.refresh()
            settle()
            assertEquals(1, lists)
        }
    }

    /** The channel is back: the reader need not wait for the next list of chats to write in it. */
    @Test
    fun aChannelThatIsBackIsInTheListAgain() = feedTest(count = 99, before = { listChannel(); api.listFailure = { noChannel() } }) {
        assertTrue(world.conversationDao.rows.value.isEmpty())
        world.workspaceApi.projects = { listOf(project("PLAN")) }
        world.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
        world.api.listFailure = null
        model.refresh()
        settle()
        assertEquals(listOf(world.channel), world.conversationDao.rows.value.map { it.id })
    }

    /** Leaving a lost channel is not the end of its loss, and says nothing of the next one. */
    @Test
    fun aLossEndsNoErrorOfTheNextChannel() = feedTest(count = 99, at = 5, before = { api.listFailure = { noChannel() } }) {
        assertTrue(model.isLost.value)
        world.api.listFailure = { IOException() }
        var lists = 0
        world.channelsApi.directMessages = { lists += 1; emptyList() }
        model.open("${UUID(7, 7)}", "next", 5)
        settle()
        assertEquals(0, lists)
        assertFalse(model.isLost.value)
        assertTrue(model.syncFailed.value)
    }

    /** Another person, or another workspace: nothing of the loss, and nothing of the jump, is left. */
    @Test
    fun aLossEndsWithTheSignIn() = feedTest(count = 99, at = 5, before = { api.listFailure = { noChannel() } }) {
        assertTrue(model.isLost.value)
        world.signOut()
        world.signIn("next")
        settle()
        assertFalse(model.isLost.value)
        world.workspaces.switchTo("other")
        world.api.listFailure = null
        openAgain(null)
        assertFalse(model.syncFailed.value)
        assertTrue(items().any { it.seq == 99L })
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

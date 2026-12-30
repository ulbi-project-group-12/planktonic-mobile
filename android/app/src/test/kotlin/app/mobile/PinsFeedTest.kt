package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.chats.PinNotice.Kind
import app.mobile.data.Clock
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.FeedViewModel
import java.io.IOException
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pins in a feed (UL-604): the marks, what the menu offers, and what the reader is told. */
@OptIn(ExperimentalCoroutinesApi::class)
class PinsFeedTest {
    private class Feed(val world: PinWorld, val model: FeedViewModel) {
        fun items() = model.items.value.orEmpty()

        fun item(seq: Long): FeedItem = items().first { it.seq == seq }

        fun marked() = items().filter { it.pinned }.map { it.seq }

        fun settle() = world.later(5_000)
    }

    private fun feedTest(count: Int = 4, pinned: List<Long> = emptyList(), test: suspend Feed.() -> Unit) {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            runTest {
                val world = PinWorld(this, backgroundScope, count)
                world.list()
                world.workspaces.refresh()
                world.connect()
                pinned.forEach { world.server.set(it, on = true) }
                val realtime = FakeRealtime(onState = world.messages::noteConnection)
                val model = FeedViewModel(world.messages, world.workspaces, realtime, world.conversations, world.tokens, Clock { 1L }, pinned = world.pins)
                try {
                    val feed = Feed(world, model)
                    model.open(world.channel)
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
    fun theMarksFollowTheEventsAndTheMenu() = feedTest(pinned = listOf(1)) {
        assertEquals(listOf(1L), marked())
        world.somebodyPins(3)
        settle()
        assertEquals(listOf(1L, 3L), marked())
        world.somebodyUnpins(1)
        settle()
        assertEquals(listOf(3L), marked())
        model.setPinned(item(2), on = true)
        settle()
        assertEquals(listOf(2L, 3L), marked())
        assertEquals(listOf(2L, 3L), model.pins.value!!.pins!!.map { it.message.seq })
        model.setPinned(item(3), on = false)
        settle()
        assertEquals(listOf(2L), marked())
        world.somebodyDeletes(2)
        settle()
        assertEquals(emptyList<Long>(), marked())
        assertEquals(listOf("pin 2", "unpin 3"), world.server.writeNames())
        assertNull(model.notice.value)
    }

    @Test
    fun aPinnedRowOfADetachedWindowHasTheMark() = feedTest(count = 300, pinned = listOf(5, 300)) {
        assertEquals(listOf(300L), marked())
        model.jumpTo(5)
        settle()
        assertTrue("${items().map { it.seq }}", items().none { it.seq == 300L })
        assertEquals(listOf(5L), marked())
        model.setPinned(item(6), on = true)
        settle()
        assertEquals(listOf(5L, 6L), marked())
    }

    @Test
    fun noPinItemsInAnArchivedChannelOrOnATombstone() = feedTest(pinned = listOf(1)) {
        assertTrue(item(1).canPin)
        world.somebodyDeletes(2)
        settle()
        assertFalse(item(2).canPin)
        val stale = item(3)
        assertFalse(stale.copy(status = MessageStatus.PENDING).canPin)
        assertFalse(stale.copy(status = MessageStatus.FAILED).canPin)
        assertFalse(stale.copy(id = null).canPin)
        assertFalse(stale.copy(seq = null).canPin)
        world.list(archived = true)
        settle()
        assertFalse(item(1).canPin)
        // The mark and the list stay.
        assertEquals(listOf(1L), marked())
        // Nor does a menu or a list that was open before.
        model.setPinned(stale, on = true)
        model.setPinned("${stale.id}", on = true)
        settle()
        assertEquals(emptyList<String>(), world.server.writeNames())
    }

    /** UL-1077: the refusal of a press closes the channel for one read, which takes the word on it from nobody. */
    @Test
    fun whatWentWrongIsStillSaidWhenTheChannelIsBackSoon() = feedTest {
        val server = world.api
        for (isLong in listOf(false, true)) {
            if (isLong) server.accessAnswer = { httpError(503) }
            world.server.writes += noChannel() to false
            model.setPinned(item(2), on = true)
            settle()
            assertEquals(isLong, world.channel in world.messages.closedChannels)
            if (isLong) {
                world.later(20_000)
                server.accessAnswer = { null }
                world.later(60_000)
            } else {
                assertNotNull(model.notice.value)
            }
            assertFalse(world.channel in world.messages.closedChannels)
            if (isLong) assertNull("of what is long past", model.notice.value)
        }
    }

    @Test
    fun whatWentWrongIsTold() = feedTest(pinned = listOf(1)) {
        val cases = listOf(
            pinForbidden() to FeedNotice.PIN_FORBIDDEN,
            noMessage() to FeedNotice.GONE,
            httpError(400) to FeedNotice.PIN_FAILED,
        )
        for ((failure, notice) in cases) {
            world.server.writes += failure to false
            model.setPinned(item(2), on = true)
            settle()
            assertEquals(notice, model.notice.value)
            assertEquals(listOf(1L), marked())
        }
        world.server.writes += httpError(400) to false
        model.setPinned(item(1), on = false)
        settle()
        assertEquals(FeedNotice.UNPIN_FAILED, model.notice.value)
        world.server.writes += IOException() to true
        world.server.failure = { IOException() }
        model.setPinned(item(2), on = true)
        settle()
        assertEquals(FeedNotice.PINS_UNCLEAR, model.notice.value)
        assertEquals(Kind.entries.size, FeedNotice.entries.count { "PIN" in it.name } + 1)
        // Of another channel: not here.
        model.consumeNotice()
        world.server.writes += httpError(400) to false
        world.pins.pin("${idOf("channel:other")}", "${idOf("message:3")}")
        settle()
        assertNull(model.notice.value)
    }

    @Test
    fun onlyAFeedOnScreenAsks() = feedTest(pinned = listOf(1)) {
        assertEquals(1, world.server.lists())
        model.noteShown()
        model.noteHidden()
        world.connect()
        assertEquals(2, world.server.lists())
        model.noteHidden()
        world.connect()
        assertEquals(2, world.server.lists())
        model.noteShown()
        settle()
        assertEquals(3, world.server.lists())
        model.reloadPins()
        settle()
        assertEquals(4, world.server.lists())
        assertNotNull(model.pins.value)
        // Another feed took the place of this one.
        world.open("${idOf("channel:other")}")
        assertNull(model.pins.value)
        settle()
        assertEquals(emptyList<Long>(), marked())
    }

    @Test
    fun aDirectMessageTakesPinsToo() = feedTest {
        world.conversationDao.rows.value = world.conversationDao.rows.value.map { it.copy(kind = ConversationKind.DIRECT) }
        settle()
        assertTrue(item(1).canPin)
    }
}

package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.data.Clock
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.FeedViewModel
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

/** Saved messages in a feed (UL-606): the marks, what the menu offers, what the reader is told, and opening at a message. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedFeedTest {
    private class Feed(val world: SavedWorld, val model: FeedViewModel) {
        fun items() = model.items.value.orEmpty()

        fun item(seq: Long): FeedItem = items().first { it.seq == seq }

        fun marked() = items().filter { it.saved == true }.map { it.seq }

        fun settle() = world.later(5_000)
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

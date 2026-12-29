package app.mobile

import app.mobile.api.models.MessagesList200ResponseMessagesInnerForwarded
import app.mobile.chats.LiveMessageKind
import app.mobile.data.local.ForwardedOriginal
import app.mobile.data.local.forwarded
import app.mobile.ui.feed.ComposerText
import java.time.OffsetDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the feed says of a forwarded message, and which ones it lets go (UL-608). */
@OptIn(ExperimentalCoroutinesApi::class)
class ForwardFeedTest {
    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private fun feedTest(body: suspend TestScope.(ReactionWorld) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val world = ReactionWorld(this)
        world.api.server.replaceAll { it.copy(authorId = ME) }
        world.open()
        body(world)
    }

    private val at: OffsetDateTime = OffsetDateTime.parse("2026-12-01T10:00:00Z")
    private val original = MessagesList200ResponseMessagesInnerForwarded("first", SECRET, at, idOf("message:9"))

    @Test
    fun aCopyShowsItsOriginalAndADeletedOneDoesNot() = feedTest { world ->
        val copy = world.api.server.first { it.seq == "2" }.copy(version = 2, forwarded = original)
        world.messages.receiveLive(LiveMessageKind.UPDATED, copy)
        world.settle()
        assertEquals(ForwardedOriginal("${idOf("message:9")}", "$SECRET", "first", at.toInstant().toEpochMilli()), world.item(2).forwarded)
        assertNull(world.item(1).forwarded)
        // Also after the process ended.
        assertEquals("first", world.dao.messages.value.first { it.seq == 2L }.forwarded()?.body)
        world.messages.receiveLive(LiveMessageKind.DELETED, copy.copy(version = 3, body = "", deletedAt = at))
        world.settle()
        assertNull(world.item(2).forwarded)
        assertFalse(world.item(2).canForward)
    }

    @Test
    fun aMessageInAListedChannelCanGoAlsoWhenThatIsArchived() = feedTest { world ->
        assertTrue(world.item(1).canForward)
        world.list(archived = true)
        world.settle()
        assertTrue(world.item(1).canForward)
        world.conversationDao.rows.value = emptyList()
        world.settle()
        assertFalse(world.feed.items.value.orEmpty().any { it.canForward })
    }

    @Test
    fun aMessageWithAChangeOnItsWayWaits() = feedTest { world ->
        val answer = CompletableDeferred<Unit>()
        world.api.beforeChange = { answer.await() }
        world.feed.startEdit(world.item(1))
        assertTrue(world.feed.saveEdit(ComposerText("edited")))
        testScheduler.runCurrent()
        assertFalse(world.item(1).canForward)
        assertTrue(world.item(2).canForward)
        world.api.changeFailure = { httpError(500) }
        answer.complete(Unit)
        world.settle()
        assertTrue(world.item(1).canForward)
    }
}

package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelClosure
import app.mobile.chats.GroupMembership
import app.mobile.chats.LostText
import app.mobile.chats.ThreadItems
import app.mobile.chats.ThreadWork
import app.mobile.data.Clock
import app.mobile.data.local.MemberEntity
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.chats.ChannelInfoViewModel
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext

/** What the user has just sent into a channel they are out of is deleted with it (UL-889), but not without a word (UL-1055). */
@OptIn(ExperimentalCoroutinesApi::class)
class LostTextsTest {
    private class Feed(val world: SavedWorld, val model: FeedViewModel) {
        val lost: List<LostText> get() = model.lostTexts.value
        val unsent get() = world.messageDao.messages.value.filter { it.id == null }.map { it.body }

        /** The server has dropped the reader, and no event came. */
        fun drop() {
            world.api.listFailure = ::noChannel
            world.api.accessAnswer = { noChannel() }
            world.api.createFailure = { noChannel() }
            world.channelsApi.channels = { emptyList() }
        }

        suspend fun send(text: String) {
            world.messages.send(world.channel, text)
            world.messages.drain(world.channel)
            settle()
        }

        suspend fun removed() {
            world.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", JsonArray(listOf(JsonPrimitive(world.channel)))) })
            settle()
        }

        fun settle() = world.later(100)
    }

    private fun feedTest(test: suspend Feed.() -> Unit) {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            runTest {
                val world = SavedWorld(this, backgroundScope, 4)
                world.api.server += serverMessage(5, author = ME, body = "mine")
                world.listChannel()
                world.workspaceApi.projects = { listOf(project("CORE")) }
                world.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
                world.workspaces.refresh()
                world.connect()
                val model = FeedViewModel(
                    world.messages, world.workspaces, FakeRealtime(onState = world.messages::noteConnection), world.conversations, world.tokens, Clock { 1L }, saved = world.saved,
                )
                try {
                    model.open(world.channel, "visit")
                    model.noteShown()
                    backgroundScope.launch { model.items.collect {} }
                    backgroundScope.launch { model.lostTexts.collect {} }
                    world.later(5_000)
                    Feed(world, model).test()
                } finally {
                    model.viewModelScope.cancel()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aTextSentIntoALostChannelIsTold() = feedTest {
        world.messageDao.members.value = listOf(MemberEntity("team", "$ADA", "Ada Lovelace"))
        drop()
        send("ask <@$ADA> first")
        assertTrue("it is deleted all the same", unsent.isEmpty())
        assertTrue(model.closure.value != ChannelClosure.OPEN)
        assertEquals("as it was typed", listOf("ask @Ada Lovelace first"), lost.map { it.text })
        model.closeLost(lost.map { it.key })
        assertEquals(emptyList<LostText>(), lost)
    }

    /** The event may come before the answer to the message, or after it. */
    @Test
    fun anEventTellsItToo() = feedTest {
        world.api.createFailure = { IOException("offline") }
        send("my text")
        assertEquals(listOf("my text"), unsent)
        assertTrue(lost.isEmpty())
        removed()
        assertTrue(unsent.isEmpty())
        assertEquals(listOf("my text"), lost.map { it.text })
    }

    @Test
    fun aRetryIsAPressToo() = feedTest {
        world.api.createFailure = { httpError(400) }
        send("my text")
        val message = world.messageDao.messages.value.single { it.id == null }
        world.messages.retry(message.authorId, restart(message))
        removed()
        assertEquals(listOf("my text"), lost.map { it.text })
    }

    /** What an earlier process left is no press of now: it goes as ever. */
    @Test
    fun anOldUnsentMessageGoesAsEver() = feedTest {
        world.api.createFailure = { httpError(400) }
        send("old")
        restart(world.messageDao.messages.value.single { it.id == null })
        removed()
        assertTrue(unsent.isEmpty())
        assertEquals(emptyList<LostText>(), lost)
    }

    /** The same row under a key that this process has not seen. */
    private fun Feed.restart(message: app.mobile.data.local.MessageEntity): String {
        val old = message.copy(clientMsgId = idOf("old").toString())
        world.messageDao.messages.value = world.messageDao.messages.value - message + old
        return old.clientMsgId
    }

    @Test
    fun whatTheServerHasAfterAllIsNotTold() = feedTest {
        val answer = CompletableDeferred<Unit>()
        world.api.beforeAnswer = { answer.await() }
        world.messages.send(world.channel, "on its way")
        world.scope.launch { world.messages.drain(world.channel) }
        settle()
        removed()
        assertEquals(1, lost.size)
        answer.complete(Unit)
        settle()
        assertEquals(emptyList<LostText>(), lost)
    }

    /** The user agreed to lose it. */
    @Test
    fun aLeaveTellsNothing() = feedTest {
        world.api.createFailure = { IOException("offline") }
        send("my text")
        world.sync.removeMembership(world.channel, RealtimeSync.RemovalCause.CONFIRMED_LEAVE) { true }
        settle()
        assertTrue(unsent.isEmpty())
        assertEquals(emptyList<LostText>(), world.messages.lostTexts.all.value)
    }

    /** The threads are told which it is. */
    @Test
    fun theThreadsHearWhetherItIsALoss() = feedTest {
        val heard = mutableListOf<Boolean>()
        val threads = object : ThreadWork {
            override val items = MutableStateFlow(emptyMap<String, ThreadItems>())

            override suspend fun removeChannel(channelId: String, only: Set<String>?, isLoss: Boolean) {
                heard += isLoss
            }
        }
        val sync = RealtimeSync(world.messages, world.conversations, world.workspaces, world.tokens.signIns, world.scope, threadWork = threads)
        for (cause in listOf(RealtimeSync.RemovalCause.LOSS, RealtimeSync.RemovalCause.REFUSAL, RealtimeSync.RemovalCause.CONFIRMED_LEAVE)) sync.removeMembership(world.channel, cause) { true }
        sync.onEvent("channel:removed", buildJsonObject { put("channelIds", JsonArray(listOf(JsonPrimitive(world.channel)))) })
        assertEquals(listOf(true, true, false, true), heard)
    }

    @Test
    fun itIsNotForTheNextAccount() = feedTest {
        drop()
        send("my text")
        assertEquals(1, lost.size)
        val texts = lost
        world.signOut()
        assertEquals(emptyList<LostText>(), world.messages.lostTexts.all.value)
        // A removal that ends only now.
        world.messages.tellLost(texts)
        world.signIn("next")
        settle()
        assertEquals(emptyList<LostText>(), lost)
    }

    /** The edit stays in its editor, but once the loss is certain nobody gets back to that. */
    @Test
    fun aSavedEditIsToldOnceTheLossIsCertain() = feedTest {
        val own = model.items.value!!.first { it.canEdit }
        model.startEdit(own)
        drop()
        world.api.changeFailure = { noChannel() }
        assertTrue(model.saveEdit(ComposerText("new words")))
        world.later(5_000)
        assertEquals(ChannelClosure.LOST, model.closure.value)
        assertEquals(listOf("new words" to true), lost.map { it.text to it.isEdit })
        val keys = lost.map { it.key }
        model.closeLost(keys)
        // Away and back.
        model.open(idOf("channel:other").toString(), "other")
        world.later(1_000)
        model.open(world.channel, "again")
        world.later(30_000)
        assertEquals(ChannelClosure.LOST, model.closure.value)
        assertEquals("told once", emptyList<LostText>(), lost)
    }

    @Test
    fun anEditThatIsThereAgainIsNotTold() = feedTest {
        model.startEdit(model.items.value!!.first { it.canEdit })
        drop()
        world.api.changeFailure = { noChannel() }
        model.saveEdit(ComposerText("new words"))
        world.later(5_000)
        assertEquals(1, lost.size)
        world.api.listFailure = null
        world.api.accessAnswer = { null }
        world.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
        world.messages.refreshLatest(world.channel)
        world.later(5_000)
        assertEquals(ChannelClosure.OPEN, model.closure.value)
        assertEquals(emptyList<LostText>(), lost)
        assertEquals("new words", model.editing.value?.text)
    }

    /** "About channel" offers "Try again" for as long as the feed does. */
    @Test
    fun aboutTheChannelKnowsThatTheLossIsCertain() = feedTest {
        val about = ChannelInfoViewModel(
            world.workspaces, GroupMembership(SessionApi(world.channelsApi), SessionApi(world.channelsApi), world.sync, world.messages, world.tokens.signIns, EmptyCoroutineContext),
            world.conversations, world.tokens.signIns, world.messages.closedChannels,
        )
        try {
            about.load(world.channel)
            settle()
            world.messages.noteRefused(world.channel, world.messages.reactions.nextMoment())
            assertEquals(true to false, about.state.value.let { it.isRefused to it.isLost })
            drop()
            runCatching { world.messages.refreshLatest(world.channel) }
            world.later(30_000)
            assertEquals(ChannelClosure.LOST, model.closure.value)
            assertEquals(true to true, about.state.value.let { it.isRefused to it.isLost })
        } finally {
            about.viewModelScope.cancel()
        }
    }

    /** Only typed: no Save was pressed. */
    @Test
    fun anOpenEditIsNotTold() = feedTest {
        model.startEdit(model.items.value!!.first { it.canEdit })
        model.setEditText(ComposerText("half"))
        drop()
        runCatching { world.messages.refreshLatest(world.channel) }
        world.later(5_000)
        assertEquals(ChannelClosure.LOST, model.closure.value)
        assertEquals(emptyList<LostText>(), lost)
    }
}

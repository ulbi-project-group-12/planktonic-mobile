package app.mobile

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInnerThread
import app.mobile.api.models.ThreadsList200ResponseRepliesInner
import app.mobile.chats.ChannelAsk
import app.mobile.chats.Typist
import app.mobile.chats.TypingRepository
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.MemberEntity
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.feed.ThreadViewModel
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private val CY: UUID = idOf("user:Cy")

/** Who types, as the line over the field says it, and what others hear of the reader (UL-987). Time is the test's. */
class TypingTest {
    private class World(val base: ReactionWorld) {
        val typing = TypingRepository(base.messages, base.conversations, base.clock(), base.scope)
        val threads = ThreadWorld(base, 1)
        val sync = RealtimeSync(base.messages, base.conversations, base.workspaces, base.tokens.signIns, base.scope, threads = threads.threads, typing = typing)
        val feed = model()
        val emitted get() = base.realtime.emitted
        val line get() = names(feed)

        init {
            base.workspaceApi.members = { listOf(member("Me"), member("Ada"), member("Bob")) }
            base.dao.members.value = listOf("Me" to ME, "Ada" to ADA, "Bob" to BOB).map { (name, id) -> MemberEntity("team", "$id", name) }
            connect()
            feed.noteShown()
            now()
        }

        /** Another window. */
        fun model() = FeedViewModel(
            base.messages, base.workspaces, base.realtime, base.conversations, base.tokens, base.clock(), typing = typing,
        ).also { it.open(base.channel) }

        fun thread() = ThreadViewModel(
            threads.threads, base.messages, base.workspaces, base.realtime, threads.composers, base.conversations, base.clock(), typing = typing,
        )

        fun names(model: FeedViewModel) = model.typists.value.joinToString { it.name }

        fun now() = base.testAdvance(0)

        fun later(millis: Long) = base.testAdvance(millis)

        fun state(state: ConnectionState) {
            sync.onState(state)
            base.realtime.state.value = state
            now()
        }

        fun connect() {
            state(ConnectionState.CONNECTING)
            state(ConnectionState.SYNCING)
            state(ConnectionState.CONNECTED)
        }

        suspend fun hears(who: Any, channel: String = base.channel) {
            sync.onEvent("typing", buildJsonObject { put("channelId", channel); put("userId", "$who") })
            now()
        }

        /** Only the two ids: the app cannot store such a message. */
        suspend fun writes(who: Any) {
            val message = buildJsonObject { put("channelId", base.channel); put("authorId", "$who") }
            runCatching { sync.onEvent("message:new", buildJsonObject { put("message", message) }) }
            now()
        }

        suspend fun refused() {
            // Without a code: a certain loss would take the row of the channel too.
            base.api.listFailure = { httpError(403) }
            base.api.accessAnswer = { httpError(403) }
            runCatching { base.messages.refreshLatest(base.channel) }
        }

        suspend fun allowed() {
            base.api.listFailure = null
            base.api.accessAnswer = { null }
            base.messages.refreshLatest(base.channel)
            now()
        }

        fun close() = feed.viewModelScope.cancel()
    }

    private fun typingTest(test: suspend World.() -> Unit) = reactionWorld {
        val world = World(this)
        try {
            world.test()
        } finally {
            world.close()
        }
    }

    // The line.

    @Test
    fun theLineShowsWhoTypes() = typingTest {
        assertEquals("", line)
        hears(ADA)
        assertEquals("Ada", line)
        later(2_000)
        hears(BOB)
        assertEquals("Ada, Bob", line)
        later(2_999)
        assertEquals("Ada, Bob", line)
        later(1)
        assertEquals("Bob", line)
        later(1_999)
        assertEquals("Bob", line)
        later(1)
        assertEquals("", line)
    }

    @Test
    fun aRepeatExtendsAndKeepsThePlace() = typingTest {
        hears(ADA)
        hears(BOB)
        later(4_000)
        hears(ADA)
        assertEquals("Ada, Bob", line)
        later(1_000)
        assertEquals("Ada", line)
        later(4_000)
        assertEquals("", line)
    }

    @Test
    fun idsAreComparedInLowerCase() = typingTest {
        hears("$ADA".uppercase(), base.channel.uppercase())
        hears(ADA)
        assertEquals("Ada", line)
        writes("$ADA".uppercase())
        assertEquals("", line)
    }

    @Test
    fun theReaderIsNeverShown() = typingTest {
        hears("$ME".uppercase())
        hears(ME)
        assertEquals("", line)
        hears(ADA)
        assertEquals("Ada", line)
    }

    @Test
    fun aNameThatComesLaterIsShown() = typingTest {
        hears(ADA)
        hears(CY)
        assertEquals("left out", "Ada", line)
        later(3_000)
        base.dao.members.value += MemberEntity("team", "$CY", "Cy")
        now()
        assertEquals("Ada, Cy", line)
        later(2_000)
        assertEquals("", line)
    }

    @Test
    fun anotherChannelAndHalfAnEventAreIgnored() = typingTest {
        hears(ADA, "${idOf("channel:design")}")
        sync.onEvent("typing", buildJsonObject { put("channelId", base.channel) })
        sync.onEvent("typing", buildJsonObject { put("userId", "$ADA") })
        now()
        assertEquals("", line)
        assertTrue(typing.typists.value.isEmpty())
    }

    @Test
    fun theirMessageEndsItAtOnce() = typingTest {
        hears(ADA)
        hears(BOB)
        writes(ADA)
        assertEquals("Bob", line)
        hears(ADA)
        assertEquals("Bob, Ada", line)
    }

    @Test
    fun aReplyInAThreadEndsNothing() = typingTest {
        val thread = threads.open()
        assertEquals(listOf("reply 1"), thread.state.value.bodies())
        hears(ADA)
        val json = Serializer.kotlinxSerializationJson
        sync.onEvent(RealtimeSync.THREAD_REPLY_NEW, buildJsonObject {
            put("reply", json.encodeToJsonElement(ThreadsList200ResponseRepliesInner.serializer(), serverReply(2, ADA)))
            put("thread", json.encodeToJsonElement(MessagesList200ResponseMessagesInnerThread.serializer(), summaryOf(2)))
        })
        now()
        assertEquals("the event was applied", listOf("reply 1", "reply 2"), thread.state.value.bodies())
        assertEquals("Ada", line)
        threads.threads.close(thread)
    }

    @Test
    fun aCatchUpHoldsNothingUp() = typingTest {
        state(ConnectionState.RECONNECTING)
        state(ConnectionState.SYNCING)
        hears(ADA)
        assertEquals("Ada", line)
        state(ConnectionState.CONNECTED)
        assertEquals("Ada", line)
    }

    @Test
    fun aBreakEmptiesTheLineAtOnce() = typingTest {
        for (broken in listOf(ConnectionState.RECONNECTING, ConnectionState.OFFLINE)) {
            hears(ADA)
            assertEquals("Ada", line)
            state(broken)
            assertEquals("", line)
            hears(BOB)
            assertEquals("an event of the ended connection", "", line)
            connect()
            assertEquals("", line)
        }
        hears(BOB)
        assertEquals("Bob", line)
    }

    @Test
    fun aSignOutEmptiesTheLine() = typingTest {
        hears(ADA)
        typing.onSignOut()
        now()
        assertEquals("", line)
        // The socket closes a moment later.
        typing.heard(base.channel, "$ADA")
        now()
        assertEquals("", line)
        feed.noteTyped()
        assertEquals(emptyList<String>(), emitted)
    }

    @Test
    fun anotherWorkspaceEmptiesTheLine() = typingTest {
        hears(ADA)
        typing.openWorkspace("team")
        now()
        assertEquals("the same one", "Ada", line)
        typing.openWorkspace("other")
        now()
        assertEquals("", line)
        typing.openWorkspace("team")
        now()
        assertEquals("", line)
    }

    @Test
    fun aClosedChannelShowsNothingAndNoOldLineComesBack() = typingTest {
        hears(ADA)
        refused()
        now()
        assertEquals("", line)
        hears(BOB)
        assertEquals("", line)
        feed.noteTyped()
        assertEquals(emptyList<String>(), emitted)
        allowed()
        assertEquals("", line)
        hears(BOB)
        assertEquals("Bob", line)
        feed.noteTyped()
        assertEquals(1, emitted.size)
    }

    /** Both in one go: no collector has seen the channel closed. */
    @Test
    fun aRefusalNobodySawEmptiesTheLine() = typingTest {
        hears(ADA)
        val before = base.messages.closedChannels.lastRefusal(base.channel)
        base.messages.noteRefused(base.channel, ChannelAsk.Page)
        base.api.listFailure = null
        base.messages.refreshLatest(base.channel)
        typing.heard(base.channel, "$BOB")
        now()
        assertTrue(base.messages.closedChannels.lastRefusal(base.channel) != before)
        assertEquals("Bob", line)
    }

    @Test
    fun aRemovedChannelComesBackWithoutTheLine() = typingTest {
        hears(ADA)
        val rows = base.conversationDao.rows.value
        sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(base.channel)) }) })
        now()
        assertEquals("", line)
        hears(ADA)
        assertEquals("", line)
        feed.noteTyped()
        assertEquals(emptyList<String>(), emitted)
        base.conversationDao.rows.value = rows
        base.comeBack()
        base.messages.refreshLatest(base.channel)
        now()
        assertEquals("", line)
    }

    /** The answer to a leave is here, and the shell has not closed the chat yet. */
    @Test
    fun aLeaveEmptiesTheLineAtOnce() = typingTest {
        hears(ADA)
        assertTrue(base.messages.leaveChannel(base.channel) { _, _ -> true })
        now()
        assertEquals("", line)
        hears(ADA)
        assertEquals("", line)
        feed.noteTyped()
        assertEquals(emptyList<String>(), emitted)
        // Let in again, but the chat on screen is still the one that was left.
        base.comeBack()
        base.messages.refreshLatest(base.channel)
        assertTrue(base.channel !in base.messages.closedChannels)
        hears(ADA)
        feed.noteTyped()
        assertEquals("", line)
        assertEquals(emptyList<String>(), emitted)
    }

    @Test
    fun aChannelThatWentFromTheListsComesBackWithoutTheLine() = typingTest {
        hears(ADA)
        val rows = base.conversationDao.rows.value
        base.conversationDao.rows.value = emptyList()
        now()
        assertEquals("", line)
        hears(ADA)
        feed.noteTyped()
        base.conversationDao.rows.value = rows
        now()
        assertEquals("", line)
        assertEquals(emptyList<String>(), emitted)
    }

    @Test
    fun nothingInAnArchivedChannel() = typingTest {
        hears(ADA)
        base.list(archived = true)
        now()
        assertEquals("", line)
        hears(BOB)
        assertEquals("", line)
        base.list()
        now()
        assertEquals("", line)
        hears(BOB)
        assertEquals("Bob", line)
    }

    @Test
    fun nothingIsHeardWhileNobodyLooks() = typingTest {
        feed.noteHidden()
        later(1_000)
        hears(ADA)
        assertTrue(typing.typists.value.isEmpty())
        feed.noteShown()
        now()
        assertEquals("", line)
        hears(ADA)
        assertEquals("Ada", line)
    }

    @Test
    fun aLeftChannelIsHeardNoMore() = typingTest {
        hears(ADA)
        feed.noteHidden()
        later(1_000)
        assertTrue(typing.typists.value.isEmpty())
        feed.noteShown()
        now()
        assertEquals("", line)
    }

    @Test
    fun aRotationOrAThreadOverTheFeedKeepsTheLine() = typingTest {
        hears(ADA)
        feed.noteHidden()
        later(300)
        feed.noteShown()
        later(1_500)
        assertEquals("Ada", line)
        feed.noteHidden()
        later(900)
        feed.noteShown()
        feed.noteHidden()
        later(900)
        hears(ADA)
        feed.noteShown()
        now()
        assertEquals("the pause begins anew", "Ada", line)
        // On a phone the thread takes the place of the feed.
        feed.noteHidden()
        val thread = thread()
        thread.noteShown(base.channel, threads.rootId)
        later(3_500)
        hears(BOB)
        thread.noteHidden(keeps = false)
        feed.noteShown()
        later(1_500)
        assertEquals("Bob", line)
        thread.viewModelScope.cancel()
    }

    @Test
    fun aThreadThatClosesIsHeardNoMore() = typingTest {
        val thread = thread()
        thread.noteShown(base.channel, threads.rootId)
        feed.noteHidden()
        later(2_000)
        hears(ADA)
        assertEquals("the thread has the channel", 1, typing.typists.value.size)
        thread.noteHidden(keeps = false)
        later(1_000)
        hears(BOB)
        assertTrue(typing.typists.value.isEmpty())
        thread.viewModelScope.cancel()
    }

    /** The screen is gone for good and never said that it is hidden. */
    @Test
    fun aFeedThatIsClearedIsHeardNoMore() = typingTest {
        val store = ViewModelStore().apply { put("feed", model().also { it.noteShown() }) }
        feed.noteHidden()
        later(2_000)
        hears(ADA)
        assertEquals(1, typing.typists.value.size)
        store.clear()
        later(1_000)
        hears(BOB)
        assertTrue(typing.typists.value.isEmpty())
    }

    /** The removal is known, and its row is still in Room. */
    @Test
    fun aLostChannelWhoseRowStaysIsNotHeard() = typingTest {
        assertTrue(base.conversations.removeChannels(listOf(base.channel), deleteRows = {}))
        now()
        assertTrue(base.conversationDao.rows.value.isNotEmpty())
        assertTrue(base.channel !in base.messages.closedChannels)
        hears(ADA)
        feed.noteTyped()
        assertEquals("", line)
        assertEquals(emptyList<String>(), emitted)
    }

    @Test
    fun onlyTheLastWindowLeaves() = typingTest {
        val second = model().also { it.noteShown() }
        hears(ADA)
        feed.noteHidden()
        later(2_000)
        assertEquals("Ada", names(second))
        second.noteHidden()
        later(1_000)
        assertEquals("", names(second))
        second.viewModelScope.cancel()
    }

    @Test
    fun aPersonIsSpokenOnceInTenSeconds() = typingTest {
        val (ann, bob) = listOf(Typist("a", "Ann"), Typist("b", "Bob"))
        fun speak(old: List<Typist>, now: List<Typist>, channel: String = base.channel) = typing.toSpeak(channel, old, now).joinToString { it.name }
        assertEquals("Ann", speak(emptyList(), listOf(ann)))
        assertEquals("another window", "", speak(emptyList(), listOf(ann)))
        assertEquals("only the new one", "Bob", speak(listOf(ann), listOf(ann, bob)))
        assertEquals("nobody joined", "", speak(listOf(ann, bob), listOf(bob)))
        assertEquals("another channel", "Ann", speak(emptyList(), listOf(ann), "other"))
        later(9_999)
        assertEquals("", speak(emptyList(), listOf(ann)))
        later(1)
        assertEquals("Ann", speak(emptyList(), listOf(ann)))
        later(10_000)
        assertEquals("whoever goes is no news", "", speak(listOf(ann, bob), listOf(ann)))
        assertEquals("nor is who was there", "Bob", speak(listOf(ann), listOf(ann, bob)))
    }

    // The user.

    @Test
    fun typingGoesOutOnceInThreeSeconds() = typingTest {
        feed.noteTyped()
        assertEquals(listOf("""typing {"channelId":"${base.channel}"}"""), emitted)
        later(2_999)
        feed.noteTyped()
        assertEquals(1, emitted.size)
        later(1)
        assertEquals("nothing goes by itself", 1, emitted.size)
        feed.noteTyped()
        assertEquals(2, emitted.size)
    }

    @Test
    fun aThreadSharesTheIntervalOfItsChannel() = typingTest {
        val thread = thread()
        thread.noteShown(base.channel, threads.rootId)
        now()
        thread.noteTyped()
        assertEquals(1, emitted.size)
        feed.noteTyped()
        assertEquals(1, emitted.size)
        assertTrue(thread.send(ComposerText("reply")))
        feed.noteTyped()
        assertEquals("a reply ends it", 2, emitted.size)
        thread.viewModelScope.cancel()
    }

    @Test
    fun aSendEndsTheInterval() = typingTest {
        feed.noteTyped()
        assertTrue(!feed.send(ComposerText(" ")))
        feed.noteTyped()
        assertEquals("nothing was sent", 1, emitted.size)
        assertTrue(feed.send(ComposerText("hello")))
        feed.noteTyped()
        assertEquals(2, emitted.size)
    }

    @Test
    fun aPacketThatDidNotGoHoldsNothing() = typingTest {
        base.realtime.takes = false
        feed.noteTyped()
        base.realtime.takes = true
        later(10_000)
        assertEquals(emptyList<String>(), emitted)
        feed.noteTyped()
        assertEquals(1, emitted.size)
    }

    @Test
    fun nothingIntoAChannelThatTakesNothing() = typingTest {
        base.list(archived = true)
        now()
        feed.noteTyped()
        assertEquals(emptyList<String>(), emitted)
        base.list()
        now()
        state(ConnectionState.RECONNECTING)
        feed.noteTyped()
        assertEquals(emptyList<String>(), emitted)
        connect()
        assertEquals("nothing was kept", emptyList<String>(), emitted)
        feed.noteTyped()
        assertEquals(1, emitted.size)
    }

    @Test
    fun nothingToSomebodyWhoLeft() = typingTest {
        base.list(kind = ConversationKind.DIRECT, active = false)
        now()
        feed.noteTyped()
        assertEquals(emptyList<String>(), emitted)
        base.list(kind = ConversationKind.DIRECT)
        now()
        feed.noteTyped()
        assertEquals(1, emitted.size)
    }

    @Test
    fun anOpenEditTellsNothing() = typingTest {
        val shown = base.scope.launch { feed.items.collect {} }
        assertTrue(feed.send(ComposerText("mine")))
        base.messages.drain(base.channel)
        base.settle()
        feed.startEdit(feed.items.value.orEmpty().first { it.canEdit })
        assertTrue(feed.editing.value != null)
        feed.noteTyped()
        assertEquals(emptyList<String>(), emitted)
        feed.cancelEdit()
        feed.noteTyped()
        assertEquals(1, emitted.size)
        shown.cancel()
    }

    @Test
    fun theIntervalOutlivesTheScreen() = typingTest {
        feed.noteTyped()
        feed.noteHidden()
        later(1_500)
        feed.noteShown()
        now()
        feed.noteTyped()
        assertEquals(1, emitted.size)
    }

    // In any order.

    private val seeds = 1..(System.getenv("TYPING_SEEDS")?.toInt() ?: 40)

    /** The reference goes through all that happened, each time anew. */
    @Test
    fun randomOrdersOfTheLine() = typingTest {
        val people = listOf("$ADA", "$BOB", "$ME")
        var shown = 0
        for (seed in seeds) {
            val random = Random(seed)
            /** Time, and who typed; "-" and who wrote; "" for whatever ends all of it. */
            val history = mutableListOf<Pair<Long, String>>()
            var isUp = true
            var isArchived = false
            repeat(60) { step ->
                val who = people.random(random)
                when (random.nextInt(12)) {
                    in 0..4 -> {
                        hears(who)
                        if (isUp && !isArchived) history += base.testTime to who
                    }
                    5 -> {
                        writes(who)
                        history += base.testTime to "-$who"
                    }
                    6 -> {
                        if (isUp) state(ConnectionState.RECONNECTING) else connect()
                        isUp = !isUp
                        history += base.testTime to ""
                    }
                    7 -> {
                        isArchived = !isArchived
                        base.list(archived = isArchived)
                        now()
                        history += base.testTime to ""
                    }
                    8 -> {
                        base.messages.noteRefused(base.channel, ChannelAsk.Page)
                        if (random.nextBoolean()) now()
                        allowed()
                        history += base.testTime to ""
                    }
                    else -> later(random.nextLong(1, 4_000))
                }
                val expected = LinkedHashMap<String, Long>()
                for ((at, what) in history) {
                    expected.values.removeAll { it <= at }
                    when {
                        what.isEmpty() -> expected.clear()
                        what.startsWith("-") -> expected -= what.drop(1)
                        else -> expected[what] = at + 5_000
                    }
                }
                expected.values.removeAll { it <= base.testTime }
                val ids = expected.keys.filter { it != "$ME" }
                shown += ids.size
                assertEquals("seed $seed step $step", ids, feed.typists.value.map { it.id })
            }
            if (!isUp) connect()
            base.list()
            later(5_000)
        }
        assertTrue("$shown", shown > seeds.count() * 5)
    }

    /** The reference: every write there was, and the last send. */
    @Test
    fun randomOrdersOfTheInterval() = typingTest {
        val writes = mutableListOf<Long>()
        for (seed in seeds) {
            val random = Random(seed)
            var sentAfter = writes.size
            var isUp = true
            repeat(60) { step ->
                when (random.nextInt(10)) {
                    in 0..4 -> {
                        base.realtime.takes = random.nextInt(4) > 0
                        val isHeld = writes.drop(sentAfter).any { base.testTime - it < 3_000 }
                        if (isUp && base.realtime.takes && !isHeld) writes += base.testTime
                        feed.noteTyped()
                    }
                    5 -> {
                        typing.sent(base.channel.uppercase())
                        sentAfter = writes.size
                    }
                    6 -> {
                        if (isUp) state(ConnectionState.OFFLINE) else connect()
                        isUp = !isUp
                    }
                    else -> later(random.nextLong(1, 2_500))
                }
                assertEquals("seed $seed step $step", writes.size, emitted.size)
            }
            if (!isUp) connect()
            later(3_000)
        }
        assertTrue("${writes.size}", writes.size > seeds.count() * 3)
    }
}

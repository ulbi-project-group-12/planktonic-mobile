package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.api.apis.ReactionsApi
import app.mobile.api.models.MessagesList200ResponseMessagesInnerReactionsInner
import app.mobile.api.models.ReactionsAdd200Response
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.chats.ReactionChange
import app.mobile.chats.ReactionCount
import app.mobile.chats.ReactionNotice
import app.mobile.chats.ReactionRepository
import app.mobile.data.Clock
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.Reaction
import app.mobile.data.local.reactions
import app.mobile.tasks.TaskRepository
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.util.UUID

val ADA: UUID = idOf("user:Ada")
val BOB: UUID = idOf("user:Bob")

fun reactionRow() = MessageEntity(
    authorId = "$ADA", clientMsgId = "c", channelId = "$CHANNEL", id = "m", seq = 1, body = "hi", createdAt = 0, editedAt = null,
    deleted = false, deletedByModerator = false, version = 1, status = MessageStatus.SENT,
)

/** `👍2* 🎉1`: the star is the reader's. */
fun List<Reaction>.text() = joinToString(" ") { "${it.emoji}${it.count}${if (it.mine) "*" else ""}" }

/** The server's reactions on the messages of [messages], as the reader [reader] is told of them. */
class FakeReactionsApi(private val messages: FakeMessagesApi, private val reader: UUID = ME) : ReactionsApi {
    private val people = mutableMapOf<UUID, LinkedHashMap<String, MutableSet<UUID>>>()

    /** `PUT 3 👍` of each request, as it reached the server. */
    val sent = mutableListOf<String>()

    /** Thrown for the next requests, one each; nothing of them is stored. */
    val failures = ArrayDeque<Throwable>()

    /** The next request is stored, and its answer lost. */
    var losesAnswer = false

    /** Holds each answer that the server has given: it is older than what happens meanwhile. */
    var held: CompletableDeferred<Unit>? = null

    private fun row(id: UUID) = messages.server.indexOfFirst { it.id == id }

    private fun change(who: UUID, id: UUID, emoji: String, on: Boolean) {
        val chips = people.getOrPut(id) { LinkedHashMap() }
        if (on) chips.getOrPut(emoji) { mutableSetOf() } += who else chips[emoji]?.remove(who)
        if (chips[emoji]?.isEmpty() == true) chips -= emoji
        val index = row(id)
        if (index >= 0) messages.server[index] = messages.server[index].copy(reactions = wire(id).takeIf { it.isNotEmpty() })
    }

    private fun wire(id: UUID) = people[id].orEmpty().map { (emoji, users) ->
        MessagesList200ResponseMessagesInnerReactionsInner(count = users.size, emoji = emoji, mine = reader in users)
    }

    /** Somebody, or the reader on another device, reacts. Returns the event of it. */
    fun react(who: UUID, emoji: String, seq: Long, on: Boolean = true): ReactionChange {
        val id = idOf("message:$seq")
        change(who, id, emoji, on)
        return ReactionChange("$CHANNEL", "$id", "$who", emoji, on, wire(id).map { ReactionCount(it.emoji, it.count) })
    }

    private suspend fun answer(id: UUID, emoji: String, on: Boolean): ReactionsAdd200Response {
        sent += "${if (on) "PUT" else "DELETE"} ${messages.server.firstOrNull { it.id == id }?.seq} $emoji"
        val gate = held
        val failure = failures.removeFirstOrNull()
        if (failure == null) change(reader, id, emoji, on)
        val answer = ReactionsAdd200Response(id, wire(id))
        val isLost = losesAnswer.also { losesAnswer = false }
        gate?.await()
        if (isLost) throw java.io.IOException("connection reset after the server stored it")
        failure?.let { throw it }
        return answer
    }

    override suspend fun reactionsAdd(channelId: UUID, messageId: UUID, emoji: String) = answer(messageId, emoji, on = true)

    override suspend fun reactionsRemove(channelId: UUID, messageId: UUID, emoji: String) = answer(messageId, emoji, on = false)
}

/** One phone with the feed of [CHANNEL] open on `count` messages, three a page. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReactionWorld(private val test: TestScope, count: Int = 3) {
    val channel = "$CHANNEL"
    val tokens = signedInStore()
    val api = FakeMessagesApi(pageSize = 3).apply { seed(count) }
    val server = FakeReactionsApi(api)
    val conversationDao = FakeConversationDao()
    val dao = FakeMessageDao(conversationDao)
    val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team"), workspace("other")) } }
    private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), clock(), tokens.signIns)
    private val access = ChannelAccess()
    val channelsApi = FakeChannelsApi()
    val taskApi = FakeTasksApi()
    val tasks = TaskRepository(SessionApi(taskApi), SessionApi(taskApi), tokens.signIns, test.backgroundScope, messages.plaques)
    val conversations = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, access = access, tasks = tasks, closed = messages.closedChannels)
    val realtime = FakeRealtime(onState = messages::noteConnection)
    val reactions = ReactionRepository(messages, conversations, SessionApi(server), tokens.signIns, test.backgroundScope)
    lateinit var feed: FeedViewModel

    init {
        list()
    }

    fun list(archived: Boolean = false, kind: ConversationKind = ConversationKind.CHANNEL, active: Boolean = true) {
        conversationDao.rows.value = listOf(ConversationEntity("team", channel, kind, "general", false, active, null, null, 0, null, null, null, archived))
    }

    fun newFeed() = FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1L }, reactions = reactions)

    suspend fun open() {
        workspaces.refresh()
        feed = newFeed()
        feed.open(channel)
        feed.noteShown()
        test.backgroundScope.launch { feed.items.collect {} }
        // As `RealtimeSync` does.
        test.backgroundScope.launch { messages.plaques.saves.collect { messages.saveReactions() } }
        settle()
    }

    /** Long enough for every retry; `advanceUntilIdle` does not wait for work of the application scope. */
    fun settle() = testAdvance(120_000)

    fun item(seq: Long): FeedItem = feed.items.value.orEmpty().first { it.seq == seq }

    /** What the feed shows; nothing when the channel is closed. */
    fun chips(seq: Long) = if (feed.items.value == null) "" else item(seq).reactions.text()

    /** What a new process would show. */
    fun stored(seq: Long) = dao.messages.value.first { it.seq == seq }.reactions().text()

    fun tap(emoji: String, seq: Long) {
        feed.react(item(seq), emoji)
        test.testScheduler.runCurrent()
    }

    suspend fun hear(vararg changes: ReactionChange) {
        changes.forEach { messages.applyReaction(it) }
        test.testScheduler.runCurrent()
    }

    suspend fun hearEdit(seq: Long, deleted: Boolean = false) {
        val index = api.server.indexOfFirst { it.seq == "$seq" }
        val at = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z")
        val old = api.server[index]
        api.server[index] = if (deleted) old.copy(body = "", version = old.version + 1, deletedAt = at, reactions = null) else old.copy(body = "new", version = old.version + 1, editedAt = at)
        // An event has only what every copy has.
        messages.receiveLive(if (deleted) LiveMessageKind.DELETED else LiveMessageKind.UPDATED, api.server[index].copy(reactions = null, thread = null, tasks = null))
        test.testScheduler.runCurrent()
    }

    /** Some answer of the server says that the reader is in the channel. */
    fun comeBack() = access.note(channel)

    /** What the reader is told, also twice the same. */
    fun notices(): List<ReactionNotice.Kind> = mutableListOf<ReactionNotice.Kind>().also { heard ->
        begin { reactions.notices.collect { heard += it.kind } }
    }

    /** Holds the answers of the message list that are given from now on. */
    fun holdPages(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        api.afterList = { gate.await() }
        return gate
    }

    fun testAdvance(millis: Long) {
        test.testScheduler.advanceTimeBy(millis)
        test.testScheduler.runCurrent()
    }

    val testTime get() = test.testScheduler.currentTime

    /** The monotonic time is the test's. */
    fun clock(now: () -> Long = { 1L }) = object : Clock {
        override fun now() = now()

        override fun elapsedRealtime() = test.testScheduler.currentTime
    }

    fun <T> begin(block: suspend () -> T): Deferred<T> = test.backgroundScope.async { block() }.also { test.testScheduler.runCurrent() }

    val reads get() = api.listArgs.size

    /** The application scope of this world. */
    val scope get() = test.backgroundScope

    fun reconnect() {
        realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
    }

    suspend fun signOut() = tokens.signIns.change {
        reactions.onSignOut()
        messages.onSignOut()
        tokens.save(null)
    }
}

/** [before] happens on the server before the feed is opened. */
@OptIn(ExperimentalCoroutinesApi::class)
fun reactionWorld(count: Int = 3, before: FakeReactionsApi.() -> Unit = {}, test: suspend ReactionWorld.() -> Unit) {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    try {
        runTest {
            val world = ReactionWorld(this, count)
            world.server.before()
            world.open()
            try {
                world.test()
            } finally {
                world.feed.viewModelScope.cancel()
                // Also when the test failed: a read or a write that is still refused would be repeated for ever.
                world.dao.draftFailure = null
            }
        }
    } finally {
        Dispatchers.resetMain()
    }
}

/** A page of [CHANNEL] goes out. */
fun app.mobile.chats.ReactionLedger.asking() = asking("$CHANNEL")

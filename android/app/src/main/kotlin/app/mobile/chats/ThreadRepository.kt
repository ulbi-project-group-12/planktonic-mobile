package app.mobile.chats

import app.mobile.api.apis.ThreadsApi
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesList200ResponseMessagesInnerThread
import app.mobile.api.models.MessagesUpdateRequest
import app.mobile.api.models.ThreadsList200Response
import app.mobile.api.models.ThreadsList200ResponseRepliesInner
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.data.local.MessageEntity
import app.mobile.di.ApplicationScope
import app.mobile.realtime.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** A live `thread:reply:new`, with the summary of its thread, or `thread:reply:updated` and `thread:reply:deleted`, without. */
class ThreadChange(val reply: ThreadsList200ResponseRepliesInner, val thread: MessagesList200ResponseMessagesInnerThread?)

/**
 * The threads on screen (UL-600), see [OpenThread], and what their events change under the messages of the feed
 * ([MessageRepository.noteThread]). Replies are in memory only: Room has the summary of a thread, never the replies.
 */
@Singleton
class ThreadRepository @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val threadsApi: SessionApi<ThreadsApi>,
    private val signIns: SignIns,
    @ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    private val lock = Any()

    /** Under [lock], with the job that watches the channel for each. */
    private val open = mutableMapOf<OpenThread, Job>()
    private var up = false

    /** Hears every copy of a reply that an event or a read brought, once the open threads have it: whoever wrote it may still wait (UL-989). */
    @Volatile
    internal var onStored: (channelId: String, rootId: String, replies: List<ThreadReply>) -> Unit = { _, _, _ -> }

    init {
        scope.launch {
            messages.liveMessages.collect { live -> if (live.kind != LiveMessageKind.NEW) applyRoot(messages.entityFromWire(live.message)) }
        }
        scope.launch { messages.answers.collect(::applyRoot) }
    }

    /** The caller closes it. Null when nobody is signed in. */
    fun open(channelId: String, rootId: String): OpenThread? {
        val signIn = signIns.current ?: return null
        val channel = channelId.lowercase()
        messages.closedChannels.renew(channel, ChannelAsk.thread(rootId))
        return synchronized(lock) {
            OpenThread(channel, rootId.lowercase(), Server(signIn), scope, up).also { thread ->
                open[thread] = watch(thread)
                thread.begin()
            }
        }
    }

    fun close(thread: OpenThread) {
        synchronized(lock) { open.remove(thread) }?.cancel()
        thread.close()
    }

    /** What anybody hears of the channel counts for its threads. */
    private fun watch(thread: OpenThread): Job {
        val ledger = messages.reactions
        var removals = messages.removals(thread.channelId)
        return scope.launch {
            combine(ledger.changes, messages.observeRemovals(thread.channelId), messages.closedChannels.renewals) { _, _, _ ->
                Around(ledger.refusedAt(thread.channelId), messages.removals(thread.channelId), mayRead(thread), isGivenUp(thread))
            }.distinctUntilChanged().collect { (refusedAt, now) ->
                val isRemoved = now != removals
                removals = now
                thread.noteChannel(refusedAt, isRemoved)
            }
        }
    }

    /** Not while its channel is closed, nor once the thread was refused too often. */
    private fun mayRead(thread: OpenThread) = messages.closedChannels.mayAsk(thread.channelId, ChannelAsk.thread(thread.rootId))

    /** Its channel is open, and nobody asks for the thread any more. */
    private fun isGivenUp(thread: OpenThread) = messages.closedChannels.isGivenUp(thread.channelId, ChannelAsk.thread(thread.rootId))

    /** What of its channel concerns a thread. */
    private data class Around(val refusedAt: Long, val removals: Int, val mayRead: Boolean, val isGivenUp: Boolean)

    private fun of(rootId: String): List<OpenThread> = synchronized(lock) { open.keys.filter { it.rootId.equals(rootId, ignoreCase = true) } }

    private fun applyRoot(row: MessageEntity) {
        of(row.id ?: return).forEach { it.applyRoot(row) }
    }

    /** From the one owner of the connection. Events come from the start of the catch-up on. */
    fun noteConnection(state: ConnectionState) {
        synchronized(lock) {
            up = state == ConnectionState.SYNCING || state == ConnectionState.CONNECTED
            open.keys.forEach { it.noteConnection(up) }
        }
    }

    suspend fun apply(change: ThreadChange) {
        val rootId = change.reply.parentId.toString()
        val reply = ThreadReply.of(change.reply)
        of(rootId).forEach {
            messages.closedChannels.renew(it.channelId, ChannelAsk.thread(it.rootId), isEvent = true)
            it.receive(reply, change.thread?.replyCount)
        }
        onStored(change.reply.channelId.toString(), rootId, listOf(reply))
        change.thread?.let { messages.noteThread(change.reply.channelId.toString(), rootId, it) }
    }

    // What the user writes (UL-989), see `ThreadComposer`. The requests throw what the server or the network did.

    suspend fun create(channelId: String, rootId: String, clientMsgId: String, body: String): ThreadReply = signIns.bound {
        val request = MessagesCreateRequest(clientMsgId = UUID.fromString(clientMsgId), body = body)
        ThreadReply.of(threadsApi { threadsCreate(UUID.fromString(channelId), UUID.fromString(rootId), request) })
    }

    suspend fun update(channelId: String, rootId: String, replyId: String, body: String, version: Int): ThreadReply = signIns.bound {
        val request = MessagesUpdateRequest(body = body, version = version)
        ThreadReply.of(threadsApi { threadsUpdate(UUID.fromString(channelId), UUID.fromString(rootId), UUID.fromString(replyId), request) })
    }

    suspend fun delete(channelId: String, rootId: String, replyId: String): ThreadReply = signIns.bound {
        ThreadReply.of(threadsApi { threadsDelete(UUID.fromString(channelId), UUID.fromString(rootId), UUID.fromString(replyId)) })
    }

    /** One reply as it is now, by its place in the thread; null when the thread does not have it. */
    suspend fun read(channelId: String, rootId: String, replyId: String, threadSeq: Long): ThreadReply? = signIns.bound {
        threadsApi { threadsList(UUID.fromString(channelId), UUID.fromString(rootId), "${threadSeq - 1}", "1") }
            .replies.map(ThreadReply::of).firstOrNull { it.id == replyId }
    }

    /** As an open thread has it. */
    fun reply(rootId: String, replyId: String): ThreadReply? = of(rootId).firstNotNullOfOrNull { it.state.value.reply(replyId) }

    /** The answer to a reply written here. */
    fun showOwn(rootId: String, reply: ThreadReply) = of(rootId).forEach { it.receiveOwn(reply) }

    /** The answer to an edit or a deletion made here. */
    fun showChanged(rootId: String, reply: ThreadReply) = of(rootId).forEach { it.receive(reply, null) }

    fun noteMissed(rootId: String) = of(rootId).forEach { it.noteMissed() }

    fun noteRefusedWrite(rootId: String) = of(rootId).forEach { it.noteRefusedWrite() }

    override suspend fun onSignOut() {
        val all = synchronized(lock) { open.toMap().also { open.clear() } }
        all.forEach { (thread, watcher) ->
            watcher.cancel()
            thread.close(forgets = true)
        }
    }

    private inner class Server(private val signIn: Int) : OpenThread.Server {
        override suspend fun read(thread: OpenThread, afterThreadSeq: Int, limit: Int, take: (ThreadsList200Response) -> Unit) = signIns.bound(signIn) {
            val closed = messages.closedChannels
            val part = ChannelAsk.thread(thread.rootId)
            val begun = closed.begin(thread.channelId, part)
            val page = threadsApi {
                threadsList(UUID.fromString(thread.channelId), UUID.fromString(thread.rootId), afterThreadSeq.toString(), limit.toString())
            }
            write { take(page) }
            closed.noteAnswered(thread.channelId, part, begun)
        }

        override fun entity(page: ThreadsList200Response): MessageEntity = messages.entityFromWire(page.root)

        override fun isRefusedSince(channelId: String, moment: Long): Boolean = messages.reactions.refusedAt(channelId) > moment

        override fun nextMoment(): Long = messages.reactions.nextMoment()

        override fun mayRead(thread: OpenThread): Boolean = this@ThreadRepository.mayRead(thread)

        override fun isGivenUp(thread: OpenThread): Boolean = this@ThreadRepository.isGivenUp(thread)

        override fun renew(thread: OpenThread) = messages.closedChannels.renew(thread.channelId, ChannelAsk.thread(thread.rootId))

        override fun accesses(channelId: String): Int = conversations.accesses(channelId)

        override fun removals(channelId: String): Int = messages.removals(channelId)

        override suspend fun noteRead(thread: OpenThread, page: ThreadsList200Response, askedAt: Long) = signIns.boundOr(Unit, signIn) {
            onStored(thread.channelId, thread.rootId, page.replies.map(ThreadReply::of))
            messages.noteThread(thread.channelId, thread.rootId, page.root.thread, askedAt)
        }

        override suspend fun noteNoMessage(thread: OpenThread) = signIns.boundOr(Unit, signIn) {
            messages.noteMissing(thread.rootId, signIn)
            messages.refuseThread(thread.channelId, thread.rootId)
        }

        override suspend fun noteRefused(thread: OpenThread) = messages.noteRefused(thread.channelId, ChannelAsk.thread(thread.rootId), signIn)
    }
}

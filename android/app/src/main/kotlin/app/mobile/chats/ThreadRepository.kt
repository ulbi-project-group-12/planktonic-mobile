package app.mobile.chats

import app.mobile.api.apis.ThreadsApi
import app.mobile.api.models.MessagesList200ResponseMessagesInnerThread
import app.mobile.api.models.ThreadsList200Response
import app.mobile.api.models.ThreadsList200ResponseRepliesInner
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.data.local.MessageEntity
import app.mobile.di.ApplicationScope
import app.mobile.realtime.ConnectionState
import kotlinx.coroutines.CancellationException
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
            combine(ledger.changes, messages.observeRemovals(thread.channelId)) { _, _ ->
                val refusedAt = if (ledger.isRefused(thread.channelId)) ledger.refusedAt(thread.channelId) else 0
                refusedAt to messages.removals(thread.channelId)
            }.distinctUntilChanged().collect { (refusedAt, now) ->
                val isRemoved = now != removals
                removals = now
                thread.noteChannel(refusedAt, isRemoved)
            }
        }
    }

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
        of(rootId).forEach { it.receive(reply, change.thread?.replyCount) }
        change.thread?.let { messages.noteThread(change.reply.channelId.toString(), rootId, it) }
    }

    override suspend fun onSignOut() {
        val all = synchronized(lock) { open.toMap().also { open.clear() } }
        all.forEach { (thread, watcher) ->
            watcher.cancel()
            thread.close(forgets = true)
        }
    }

    private inner class Server(private val signIn: Int) : OpenThread.Server {
        override suspend fun read(thread: OpenThread, afterThreadSeq: Int, limit: Int, take: (ThreadsList200Response) -> Unit) = signIns.bound(signIn) {
            val page = threadsApi {
                threadsList(UUID.fromString(thread.channelId), UUID.fromString(thread.rootId), afterThreadSeq.toString(), limit.toString())
            }
            write { take(page) }
        }

        override fun entity(page: ThreadsList200Response): MessageEntity = messages.entityFromWire(page.root)

        override fun isRefusedSince(channelId: String, moment: Long): Boolean = messages.reactions.refusedAt(channelId) > moment

        override fun nextMoment(): Long = messages.reactions.nextMoment()

        override fun accesses(channelId: String): Int = conversations.accesses(channelId)

        override fun removals(channelId: String): Int = messages.removals(channelId)

        override suspend fun noteRead(thread: OpenThread, page: ThreadsList200Response, askedAt: Long) = signIns.boundOr(Unit, signIn) {
            val summary = page.root.thread
            if (summary != null) messages.noteThread(thread.channelId, thread.rootId, summary, askedAt)
        }

        override suspend fun noteNoMessage(thread: OpenThread) = signIns.boundOr(Unit, signIn) { messages.refuseThread(thread.channelId, thread.rootId) }

        override suspend fun noteRefused(thread: OpenThread, askedAt: Long): Boolean = signIns.boundOr(true, signIn) {
            // The feed of the channel hears it from its own read, which also decides.
            if (messages.noteRefused(thread.channelId, askedAt)) {
                try {
                    messages.refreshLatest(thread.channelId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
            messages.reactions.isRefused(thread.channelId)
        }
    }
}

package app.mobile.chats

import app.mobile.api.models.ThreadsList200Response
import app.mobile.api.models.ThreadsList200ResponseRepliesInner
import app.mobile.auth.SignInChangedException
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.withExtrasOf
import app.mobile.data.local.withNewestThread
import app.mobile.files.UploadApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import retrofit2.HttpException

/** A reply in a thread (UL-600). It is no message of the channel: it has no `seq` there and is never unread. */
data class ThreadReply(
    val id: String,
    /** Its place in the thread: 1, 2, 3… without holes, deleted ones included. */
    val threadSeq: Int,
    val authorId: String,
    val clientMsgId: String,
    val body: String,
    /** Epoch milliseconds. */
    val createdAt: Long,
    val edited: Boolean,
    val deleted: Boolean,
    val deletedByModerator: Boolean,
    val version: Int,
) {
    /** This copy, or [held] when that is the later one: the higher version wins, and a deletion is final. */
    fun over(held: ThreadReply?): ThreadReply =
        if (held != null && ((held.deleted && !deleted) || version < held.version)) held else this

    companion object {
        fun of(wire: ThreadsList200ResponseRepliesInner) = ThreadReply(
            id = wire.id.toString(),
            threadSeq = wire.threadSeq,
            authorId = wire.authorId.toString(),
            clientMsgId = wire.clientMsgId.toString(),
            body = wire.body,
            createdAt = wire.createdAt.toInstant().toEpochMilli(),
            edited = wire.editedAt != null,
            deleted = wire.deletedAt != null,
            deletedByModerator = wire.deletedByModerator,
            version = wire.version,
        )
    }
}

enum class ThreadFailure {
    /** The server refused the thread (403, 404). */
    NOT_AVAILABLE,
    NOT_LOADED,
}

/** What an open thread shows. */
data class ThreadState(
    /** Null until a read succeeds, and again after a refusal. */
    val root: MessageEntity? = null,
    /** Oldest first, from the first reply on, without holes: one that does not join them is read. */
    val replies: List<ThreadReply> = emptyList(),
    /** The user's own replies past the last one here, until the pages before them are loaded (UL-989). */
    val ahead: List<ThreadReply> = emptyList(),
    /** Replies follow the last one here. */
    val hasMore: Boolean = false,
    /** Why nothing is shown. */
    val failure: ThreadFailure? = null,
    val loadingMore: Boolean = false,
    /** The last try to read further failed: the reader can ask again. */
    val moreFailed: Boolean = false,
    /** The number of the newest reply known to exist, loaded or not. */
    val newestKnown: Int = 0,
) {
    val loading: Boolean get() = root == null && failure == null
    val loadedThrough: Int get() = replies.lastOrNull()?.threadSeq ?: 0

    fun reply(id: String): ThreadReply? = (replies + ahead).firstOrNull { it.id == id }
}

/**
 * One open thread (UL-600): the root and its replies from the first one on, a page at a time, in memory only.
 *
 * One request is out at a time, and [nextRead] alone decides which, so two answers never race, and a burst of events
 * or reconnects costs the read under way and one after it. What comes live meanwhile meets the answer in [land].
 * [server] is how it reaches the api and the rest of the app; [close] ends it for good.
 */
class OpenThread internal constructor(
    val channelId: String,
    val rootId: String,
    private val server: Server,
    private val scope: CoroutineScope,
    connected: Boolean,
) {
    /** What the thread needs of others, see [ThreadRepository]. */
    internal interface Server {
        /** Runs [take] with the page while the sign-in is the same. Throws what the request did. */
        suspend fun read(thread: OpenThread, afterThreadSeq: Int, limit: Int, take: (ThreadsList200Response) -> Unit)

        fun entity(page: ThreadsList200Response): MessageEntity

        /** Whether an answer to a request of [moment] still says something of the channel. */
        fun isRefusedSince(channelId: String, moment: Long): Boolean

        fun nextMoment(): Long

        fun accesses(channelId: String): Int

        fun removals(channelId: String): Int

        /** The page is on screen: the row of the root gets its thread. */
        suspend fun noteRead(thread: OpenThread, page: ThreadsList200Response, askedAt: Long)

        /** The server has no such message. */
        suspend fun noteNoMessage(thread: OpenThread)

        /** The server refused the channel: it closes, whatever has become of this thread. */
        suspend fun noteRefused(thread: OpenThread)

        /** The channel is open, and this thread was not refused too often, see [ClosedChannels.mayAsk]. Nothing is read otherwise. */
        fun mayRead(thread: OpenThread): Boolean

        /** It was, and its channel is open: only the reader or a new reply has it read again. */
        fun isGivenUp(thread: OpenThread): Boolean

        /** The reader asks for it: it may be read again. */
        fun renew(thread: OpenThread)
    }

    private class Read(val after: Int, val limit: Int, val paging: Paging? = null)

    /** Past the last reply: the reader asked for it, or a catch-up goes on. */
    private enum class Paging { READER, CATCH_UP }

    /** From when the request went out. */
    private class Asked(val at: Long, val misses: Int, val newestKnown: Int, val accesses: Int, val removals: Int, val refusals: Int)

    private val lock = Any()
    private val stateFlow = MutableStateFlow(ThreadState())
    val state: StateFlow<ThreadState> = stateFlow.asStateFlow()

    // All below under [lock].
    private var closed = false

    /** The first page is wanted: on opening, on "Try again", after a reconnect and when the channel can be read again. */
    private var firstWanted = true

    /** Pages the reader wants past the last reply here, and how long each is. */
    private var pagesWanted = 0
    private var pageLimit = PAGE

    /** Pages a catch-up still reads there by itself. */
    private var catchUpPagesLeft = 0

    /** The rows after this number may have missed an edit or a deletion, and new ones may follow. */
    private var unverifiedAfter: Int? = null

    /** The socket is down: its next connection asks for what was missed. */
    private var paused = !connected

    /** Bumped when events may have been missed: a page asked for before proves nothing about them. */
    private var misses = 0

    /** Writes here that the server refused as it would the whole thread: a page asked for before proves nothing. */
    private var refusals = 0

    /** Refusals in a row that were older than something newer, see [fail]. */
    private var outdatedRefusals = 0

    /** The last refusal of the channel that was seen here. */
    private var bar = 0L

    /** When the last page that is shown was asked for, at first when the thread was opened. */
    private var landedAt = server.nextMoment()

    private var runner: Job? = null
    private var reading = false

    /** What was heard while a page is on its way, of messages not shown here: the page may be older. One for each message. */
    private val heldReplies = mutableMapOf<String, ThreadReply>()
    private var heldRoot: MessageEntity? = null

    /** More came than are kept: that page is not used. */
    private var changesLost = false

    private var retry: Job? = null
    private var pause = FIRST_PAUSE_MS

    /** Changes something, publishes it and reads what is needed now. */
    private inline fun change(block: () -> Unit) {
        synchronized(lock) {
            if (closed) return
            block()
            // With "Try again", which "not available" has not.
            if (stateFlow.value.failure == ThreadFailure.NOT_AVAILABLE && firstWanted && server.isGivenUp(this)) update { copy(failure = ThreadFailure.NOT_LOADED) }
            run()
            update { copy(loadingMore = pagesWanted > 0 || (catchUpPagesLeft > 0 && retry == null && !paused)) }
        }
    }

    private inline fun update(block: ThreadState.() -> ThreadState) {
        stateFlow.value = stateFlow.value.block()
    }

    // What the reader asks for.

    internal fun begin() = change { }

    /** "Try again", when nothing is shown. */
    fun reload() = change {
        server.renew(this)
        update { copy(failure = null) }
        firstWanted = true
        outdatedRefusals = 0
        stopBackingOff()
    }

    fun loadMore() = want(pages = 1, limit = PAGE)

    /** Everything up to the newest reply. */
    fun loadToEnd() = want(pages = Int.MAX_VALUE, limit = REREAD_PAGE)

    private fun want(pages: Int, limit: Int) = change {
        if (!stateFlow.value.hasMore) return@change
        if (pages > pagesWanted) {
            pagesWanted = pages
            pageLimit = limit
        }
        update { copy(moreFailed = false) }
        stopBackingOff()
    }

    // What the app hears.

    internal fun receive(reply: ThreadReply, replyCount: Int?) = change {
        // Of one whose number is known already a later copy may have come, and gone: only a read tells.
        val isNew = reply.threadSeq > stateFlow.value.newestKnown
        if (replyCount != null) update { copy(newestKnown = maxOf(newestKnown, replyCount)) }
        take(reply, isNew)
    }

    /** The server's answer to a reply written here: the user sees it at once, and the thread is read up to it. */
    internal fun receiveOwn(reply: ThreadReply) = change {
        take(reply, isNew = reply.threadSeq > stateFlow.value.newestKnown)
        val now = stateFlow.value
        // After a refusal nothing shows before a read.
        if (now.failure == ThreadFailure.NOT_AVAILABLE || server.isGivenUp(this) || now.reply(reply.id) != null) return@change
        update { copy(ahead = (ahead + reply).sortedBy { it.threadSeq }) }
        readToAhead()
    }

    private fun readToAhead() {
        if (stateFlow.value.ahead.isEmpty() || !stateFlow.value.hasMore) return
        pagesWanted = Int.MAX_VALUE
        pageLimit = REREAD_PAGE
        update { copy(moreFailed = false, loadingMore = true) }
        stopBackingOff()
    }

    /** The server may have a reply that nobody told of: everything here is read again. */
    internal fun noteMissed() = change { readAgain() }

    /**
     * The server refused a write as it would the thread or its channel. Nothing shows until a read that is asked for from
     * now on succeeds; that read also tells the channel.
     */
    internal fun noteRefusedWrite() = change {
        clear()
        refusals += 1
        firstWanted = true
        stopBackingOff()
    }

    /** An edit or the deletion of the root, or the answer to the user's own. Its thread outlives it. */
    internal fun applyRoot(row: MessageEntity) = change {
        val root = stateFlow.value.root
        if (root != null) update { copy(root = newer(row, root)) } else if (reading) heldRoot = heldRoot?.let { newer(row, it) } ?: row
    }

    /** See [paused]. On each connection everything here is read again, page by page, then what follows it. */
    internal fun noteConnection(up: Boolean) = change {
        if (paused != up) return@change
        paused = !up
        if (up) readAgain()
    }

    private fun readAgain() {
        misses += 1
        outdatedRefusals = 0
        unverifiedAfter = 0
        // What it says until then stays, so nothing flickers.
        if (stateFlow.value.root == null) firstWanted = true
        stopBackingOff()
    }

    /** The channel left the device, was last refused at the moment [refusedAt] (0: never), or can be read again: see [Server.mayRead]. */
    internal fun noteChannel(refusedAt: Long, removed: Boolean) = change {
        val isNews = refusedAt > bar
        bar = maxOf(bar, refusedAt)
        // A page that was asked for later has shown the thread again; a removal ends it all the same.
        if (!removed && (!isNews || refusedAt <= landedAt)) return@change
        clear()
        firstWanted = true
        stopBackingOff()
    }

    /** Nobody shows the thread any more: late answers and events change nothing. [forgets]: nor does anything stay of it. */
    fun close(forgets: Boolean = false) = synchronized(lock) {
        closed = true
        // Else a read that is out ends by itself: a refusal of the channel counts all the same.
        if (forgets) runner?.cancel()
        retry?.cancel()
        heldReplies.clear()
        heldRoot = null
        if (forgets) stateFlow.value = ThreadState(failure = ThreadFailure.NOT_AVAILABLE)
    }

    // Live replies.

    private fun take(reply: ThreadReply, isNew: Boolean) {
        val now = stateFlow.value
        update { copy(newestKnown = maxOf(newestKnown, reply.threadSeq)) }
        val index = now.replies.indexOfFirst { it.id == reply.id }
        val aheadIndex = now.ahead.indexOfFirst { it.id == reply.id }
        if (index >= 0) {
            update { copy(replies = replies.toMutableList().also { it[index] = reply.over(it[index]) }) }
        } else if (aheadIndex >= 0) {
            update { copy(ahead = ahead.toMutableList().also { it[aheadIndex] = reply.over(it[aheadIndex]) }) }
        } else if (now.root != null && !now.hasMore && isNew && reply.threadSeq == now.loadedThrough + 1) {
            // Past the pages loaded it would stand before the ones that are not.
            update { copy(replies = replies + reply) }
        } else {
            hold(reply)
        }
    }

    /** With [replies], and those of [ThreadState.ahead] that they have reached. */
    private fun ThreadState.joined(replies: List<ThreadReply>): ThreadState {
        val all = replies.toMutableList()
        val left = ahead.toMutableList()
        while (left.isNotEmpty() && left.first().threadSeq <= (all.lastOrNull()?.threadSeq ?: 0) + 1) {
            val next = left.removeAt(0)
            val index = all.indexOfFirst { it.id == next.id }
            if (index >= 0) all[index] = all[index].over(next) else all += next
        }
        return copy(replies = all, ahead = left)
    }

    private fun hold(reply: ThreadReply) {
        if (!reading || changesLost) return
        heldReplies[reply.id] = reply.over(heldReplies[reply.id])
        if (heldReplies.size <= HELD_LIMIT) return
        changesLost = true
        heldReplies.clear()
    }

    /** [row] over [held], each with what only the other has. */
    private fun newer(row: MessageEntity, held: MessageEntity): MessageEntity =
        if (MessageRepository.isStaleCopy(held, row)) held.withNewestThread(row) else row.withExtrasOf(held)

    // Reading.

    private fun nextRead(): Read? {
        val now = stateFlow.value
        if (closed || retry != null || !server.mayRead(this)) return null
        if (now.root == null) return if (firstWanted) Read(after = 0, PAGE) else null
        if (now.hasMore && pagesWanted > 0) return Read(now.loadedThrough, pageLimit, Paging.READER)
        if (paused) return null
        unverifiedAfter?.let { return Read(it, REREAD_PAGE) }
        if (now.hasMore) return if (catchUpPagesLeft > 0) Read(now.loadedThrough, REREAD_PAGE, Paging.CATCH_UP) else null
        // A live reply past a missed one.
        return if (now.newestKnown > now.loadedThrough) Read(now.loadedThrough, REREAD_PAGE) else null
    }

    private fun run() {
        if (runner != null || nextRead() == null) return
        runner = scope.launch(start = CoroutineStart.LAZY) {
            while (true) {
                val read = synchronized(lock) { nextRead().also { if (it == null) runner = null } } ?: return@launch
                perform(read)
            }
        }.also { it.start() }
    }

    private suspend fun perform(read: Read) {
        val asked = synchronized(lock) {
            reading = true
            Asked(server.nextMoment(), misses, stateFlow.value.newestKnown, server.accesses(channelId), server.removals(channelId), refusals)
        }
        try {
            var landed: ThreadsList200Response? = null
            server.read(this, read.after, read.limit) { page -> if (synchronized(lock) { land(page, read, asked) }) landed = page }
            landed?.let { server.noteRead(this, it, asked.at) }
        } catch (cancelled: CancellationException) {
            // Closed, or the app ends.
            throw cancelled
        } catch (_: SignInChangedException) {
            close(forgets = true)
        } catch (error: Exception) {
            fail(error, read, asked)
        } finally {
            synchronized(lock) {
                reading = false
                changesLost = false
                heldReplies.clear()
                heldRoot = null
            }
        }
    }

    /** False when the page is not used; it is asked for again as far as it is still wanted. */
    private fun land(page: ThreadsList200Response, read: Read, asked: Asked): Boolean {
        if (closed || isOutdated(asked)) return false
        if (changesLost) {
            backOff(null)
            return false
        }
        val before = stateFlow.value
        val wasAtEnd = before.root != null && !before.hasMore
        val nothingMissed = asked.misses == misses
        firstWanted = false
        outdatedRefusals = 0
        pause = FIRST_PAUSE_MS
        landedAt = asked.at

        val rows = before.replies.associateByTo(mutableMapOf()) { it.id }
        for (wire in page.replies) {
            val reply = ThreadReply.of(wire)
            rows[reply.id] = reply.over(heldReplies[reply.id]).over(rows[reply.id])
        }
        val replies = rows.values.sortedBy { it.threadSeq }
        val loadedThrough = replies.lastOrNull()?.threadSeq ?: 0
        val through = page.replies.lastOrNull()?.threadSeq ?: read.after
        // A page that brings nothing ends the thread, whatever it says: asking on would never end.
        val more = page.hasMore && through > read.after
        var newestKnown = maxOf(before.newestKnown, page.root.thread?.replyCount ?: 0)
        val reachesEnd = through >= loadedThrough
        // Not less than what is here, also when the server counts otherwise.
        newestKnown = maxOf(newestKnown, loadedThrough)
        // Asked for after the newest reply was known: the thread really ends here.
        if (reachesEnd && !more && newestKnown == asked.newestKnown) newestKnown = loadedThrough
        val hasMore = if (reachesEnd) more else before.hasMore
        var root = server.entity(page)
        heldRoot?.let { root = newer(it, root) }
        // A page brings what only a read has, whatever its text is.
        before.root?.let { held -> root = if (MessageRepository.isStaleCopy(held, root)) held.withExtrasOf(root) else root.withNewestThread(held) }

        when (read.paging) {
            Paging.READER -> if (pagesWanted != Int.MAX_VALUE) pagesWanted -= 1
            Paging.CATCH_UP -> catchUpPagesLeft -= 1
            // The reader had the whole thread: a catch-up goes on, within reason.
            null -> if (wasAtEnd && hasMore) catchUpPagesLeft = CATCH_UP_PAGES - 1
        }
        if (!hasMore) {
            pagesWanted = 0
            catchUpPagesLeft = 0
        }
        // A reconnect meanwhile started it over.
        if (nothingMissed && unverifiedAfter == read.after) unverifiedAfter = if (more && through < loadedThrough) through else null
        update {
            joined(replies).copy(
                root = root, hasMore = hasMore, failure = null, newestKnown = newestKnown,
                moreFailed = moreFailed && read.paging == null && hasMore,
                loadingMore = pagesWanted > 0 || (catchUpPagesLeft > 0 && !paused),
            )
        }
        // Not again after a page the reader's own way there failed at: they ask themself.
        if (read.paging == null) readToAhead()
        return true
    }

    /** The channel left, or it or the thread was refused, since: neither an answer nor a failure says anything of now. */
    private fun isOutdated(asked: Asked) =
        server.removals(channelId) != asked.removals || server.isRefusedSince(channelId, asked.at) || refusals != asked.refusals

    private suspend fun fail(error: Exception, read: Read, asked: Asked) {
        val refusal = (error as? HttpException)?.let(UploadApiException::of)
        val isMessage = refusal?.status == 404 && refusal.code == "message.not_found"
        if (refusal?.isChannelRefusal == true) {
            // First, and also when nobody shows the thread any more. [noteChannel] hears it too, maybe later.
            server.noteRefused(this)
            return change {
                if (stateFlow.value.root != null) clear()
                firstWanted = true
            }
        }
        if (isMessage) return refuse(asked)
        change {
            val missed = asked.misses != misses
            when {
                isOutdated(asked) -> Unit
                stateFlow.value.root == null -> {
                    // The reconnect asks once more.
                    firstWanted = missed
                    if (!missed) update { copy(failure = ThreadFailure.NOT_LOADED) }
                }
                read.paging == Paging.READER -> {
                    // The reader took over what a catch-up had left.
                    pagesWanted = 0
                    catchUpPagesLeft = 0
                    update { copy(moreFailed = true) }
                }
                else -> backOff(refusal?.retryAfterMs)
            }
        }
    }

    /**
     * The server has no such message: hides the thread at once. A refusal older than a reconnect, than an access to the channel or than a reply heard
     * since does not decide: it is asked for again, a few times at most, for in a busy channel there is always one.
     */
    private suspend fun refuse(asked: Asked) {
        var decides = false
        change {
            if (isOutdated(asked)) return@change
            val now = stateFlow.value
            val isOlder = asked.misses != misses || asked.accesses != server.accesses(channelId) || now.newestKnown > asked.newestKnown
            clear()
            if (isOlder && outdatedRefusals < OUTDATED_TRIES) {
                outdatedRefusals += 1
                firstWanted = true
                update { copy(failure = null) }
            } else {
                decides = true
            }
        }
        if (decides) server.noteNoMessage(this)
    }

    /** Refused: nothing of the thread shows again until a read succeeds. */
    private fun clear() {
        firstWanted = false
        pagesWanted = 0
        catchUpPagesLeft = 0
        unverifiedAfter = null
        stateFlow.value = ThreadState(failure = ThreadFailure.NOT_AVAILABLE)
    }

    /** The same read again after a pause that doubles until one succeeds, and not before the server's [time]. */
    private fun backOff(time: Long?) {
        val length = maxOf(pause, time ?: 0)
        pause = minOf(pause * 2, LONGEST_PAUSE_MS)
        retry?.cancel()
        retry = scope.launch(start = CoroutineStart.LAZY) {
            delay(length)
            change { retry = null }
        }.also { it.start() }
    }

    private fun stopBackingOff() {
        retry?.cancel()
        retry = null
    }

    internal companion object {
        /** Replies a page has when the reader pages, and when the thread reads again by itself. */
        const val PAGE = 50
        const val REREAD_PAGE = 100

        /** Pages of new replies a catch-up reads by itself; further ones wait behind "Load more replies". */
        const val CATCH_UP_PAGES = 5
        const val HELD_LIMIT = 200
        const val OUTDATED_TRIES = 3
        const val FIRST_PAUSE_MS = 1_000L
        const val LONGEST_PAUSE_MS = 60_000L
    }
}

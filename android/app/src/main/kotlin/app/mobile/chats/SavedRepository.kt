package app.mobile.chats

import app.mobile.api.apis.SavedMessagesApi
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.SavedMessageList200ResponseItemsInner
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.MessageEntity
import app.mobile.di.ApplicationScope
import app.mobile.files.UploadApiException
import app.mobile.realtime.UnconfirmedRows
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import app.mobile.tasks.isRefusal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import retrofit2.HttpException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** What is known of the reader's saves in one channel (UL-606). */
data class SavedMarks(private val ids: Set<String>? = null, private val others: Map<String, Boolean?> = emptyMap()) {
    /** Null while it is not known: that is not "not saved". */
    operator fun get(messageId: String): Boolean? = if (messageId in others) others[messageId] else ids?.contains(messageId)
}

/** A row of the "Saved" list. */
data class SavedEntry(
    /** The newest copy known; a deleted one is a tombstone without text. */
    val message: MessageEntity,
    val channelName: String?,
    /** Null for a kind this app does not know yet. */
    val kind: ConversationKind?,
    val isPrivate: Boolean,
    /** Epoch milliseconds. */
    val savedAt: Long,
    /** Its removal has no answer yet. */
    val isRemoving: Boolean = false,
) {
    val messageId: String get() = message.id.orEmpty()
}

/** The "Saved" list of the workspace [slug]. */
data class SavedListState(
    val slug: String,
    /** The newest save first; null until a read succeeds, and after the workspace refused one. */
    val entries: List<SavedEntry>? = null,
    val loading: Boolean = false,
    /** The last read failed: [entries] may be out of date. */
    val failed: Boolean = false,
    val hasOlder: Boolean = false,
    val loadingOlder: Boolean = false,
    val olderFailed: Boolean = false,
    /** Some are left out: their channels are not open to the reader (UL-1055). */
    val hidesClosed: Boolean = false,
)

/** Why a save or a removal did not go through, for the screen it was pressed on: a feed, or the list of the workspace [slug]. */
data class SavedNotice(val channelId: String, val kind: Kind, val fromList: Boolean, val slug: String?, val signIn: Int) {
    enum class Kind {
        SAVE_FAILED,
        REMOVE_FAILED,
        MESSAGE_GONE,

        /** The answer was lost, and nothing could be read after it. */
        UNCLEAR,
    }
}

/**
 * The reader's saved messages (UL-606), in memory only: the marks in the feeds and the "Saved" list of the workspace.
 * No event tells of a save, so the channel's saves are read when it comes on screen, after a write and after a reconnect.
 *
 * The moments of [ReactionLedger] order everything. A read counts from when it was asked for. A write counts from its
 * answer, because the server did it at some time before that, and a read that was out meanwhile may or may not have it;
 * so one more read follows. Whether a message is saved is what the latest of them says ([Evidence]); after a lost answer
 * that is "not known". Nothing from before a removal from the channel or its refusal counts ([bar]).
 *
 * A message has one request out at a time. The last wish of the reader shows at once in the feed and goes out after it.
 * The list keeps a row until the server has removed it. After a connect its rows go by [UnconfirmedRows].
 */
@Singleton
class SavedRepository @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val savedApi: SessionApi<SavedMessagesApi>,
    private val signIns: SignIns,
    @ApplicationScope private val scope: CoroutineScope,
    private val tasks: TaskRepository? = null,
) : SignOutHook {
    private class Evidence(val at: Long, val saved: Boolean?)

    private class Reading(val at: Long, val begun: Long)

    private class Channel(val id: String) {
        /** A feed of it is on screen. */
        var isShown = false

        /** The messages saved here, by the read asked for at [idsAt]. */
        var ids: Set<String>? = null
        var idsAt = 0L

        /** What ended writes say, by message, where [ids] are not newer. */
        val words = mutableMapOf<String, Evidence>()
        var reading: Reading? = null

        /** One more read once [reading] or the pauses are over. */
        var isWanted = false
        var failed = false

        /** The last refusal of the channel that was seen here: a read is owed after it. */
        var bar = 0L

        /** When the reader was last removed from it. */
        var goneAt = 0L

        /** Removed, and in no list of conversations since: then the "Saved" list is read again. */
        var awaitsListing = false
    }

    private class Write(val channelId: String, val messageId: String, var wish: Boolean, var fromList: Boolean, val signIn: Int) {
        /** The workspace of the last press. */
        var slug: String? = null

        /** What the request that is out asks for, and since when. */
        var sent = wish
        var at = 0L

        /** When its answer was lost: a read asked for later tells what became of it. */
        var lostAt: Long? = null

        /** A save of this row of presses was done, or may have been: a list read before does not have it. */
        var listLacks = false
    }

    private class Row(val at: Long, val entry: SavedEntry)

    private class Listing(val slug: String) {
        var rows: Map<String, Row>? = null
        var cursor: String? = null
        var pages = 0
        var reading: ListReading? = null
        var isWanted = false

        /** The reader waits for that read: no pause holds it back. */
        var isAsked = false
        var isOlderWanted = false
        var failed = false
        var olderFailed = false

        /** Messages that changed while [reading] was out: its answer may be older. */
        val copies = mutableMapOf<String, MessageEntity>()

        /** By channel, the refusal after which the list was read again. */
        val readAfter = mutableMapOf<String, Long>()

        /** The newest refusal of the workspace that is dealt with here, see [noteRefusedList]. */
        var bar = 0L

        /** Not read since the workspace was refused. */
        var isOutdated = false
    }

    private class ListReading(val at: Long, val isOlder: Boolean)

    private val ledger = messages.reactions
    private val closed = messages.closedChannels

    private val marksState = MutableStateFlow<Map<String, SavedMarks>>(emptyMap())

    /** By channel id in lower case; without an entry nothing is known. */
    val marks: StateFlow<Map<String, SavedMarks>> = marksState.asStateFlow()

    private val listState = MutableStateFlow<SavedListState?>(null)

    /** Null without a workspace. */
    val list: StateFlow<SavedListState?> = listState.asStateFlow()

    private val noticesFlow = MutableSharedFlow<SavedNotice>(extraBufferCapacity = 16)
    val notices: SharedFlow<SavedNotice> = noticesFlow

    private val lock = Any()

    // All below under [lock].
    private val channels = mutableMapOf<String, Channel>()
    private var listing: Listing? = null
    private var isListShown = false
    private val unconfirmed = UnconfirmedRows { isDue ->
        change {
            if (!isDue()) return@change
            listing?.drop()
            // What waited for an older page that went with them.
            listing?.let(::readOn)
        }
    }

    /** The sign-in that all this is of. */
    private var owner = signIns.current

    /** By message. */
    private val writes = mutableMapOf<String, Write>()
    private var removals = messages.removalCounts.value

    /** The server has asked for them (429); each is kept to its end. No read goes out by itself meanwhile. */
    private val pauses = mutableSetOf<Job>()

    /** The refusals (429) since a read was last answered. */
    private var limited = 0
    private var isLive = false

    /** When the server was found to answer again on this connection, see [recovered]. */
    private var recoveredAt = 0L

    init {
        scope.launch { messages.answers.collect(::applyCopy) }
        scope.launch { combine(ledger.changes, messages.removalCounts, signIns.changes, closed.renewals) { _, _, _, _ -> }.collect { change {} } }
        scope.launch {
            conversations.storedLists.collect { listed ->
                change {
                    val back = channels.values.filter { it.awaitsListing && it.id in listed }
                    back.forEach { it.awaitsListing = false }
                    if (back.isNotEmpty()) wantList()
                }
            }
        }
    }

    /**
     * Everything goes through here: first what became of the sign-in and the channels, at the end what shows.
     * Never a [SignedIn.write] in it: the lock of the sign-ins comes before this one.
     */
    private inline fun <T> change(block: () -> T): T = synchronized(lock) {
        checkOwner()
        checkChannels()
        try {
            block()
        } finally {
            show()
        }
    }

    /**
     * [change] with the answer to a request of [signIn]; null, and nothing changes, once that sign-in is over. A sign-out
     * is not halfway meanwhile: what comes after [onSignOut] but before the next sign-in would be shown in that one.
     */
    private suspend fun <T : Any> land(signIn: Int, block: () -> T): T? = signIns.boundOr(null, signIn) { write { change(block) } }

    /** What a screen left here between [onSignOut] and the end of its sign-in is not the next one's. */
    private fun checkOwner() {
        val now = signIns.current
        if (now == owner) return
        // Without a sign-in there was only the workspace.
        if (owner != null) clear()
        owner = now
    }

    // The channels.

    private fun channel(id: String): Channel = channels.getOrPut(id) { Channel(id) }

    /** What was asked for up to this moment says nothing of the channel any more. */
    private fun bar(channel: Channel): Long = ledger.refusedAt(channel.id)

    /** The channel is open, and its saves were not refused too often. */
    private fun mayRead(channel: Channel): Boolean = closed.mayAsk(channel.id, ChannelAsk.SAVED)

    private fun checkChannels() {
        val now = messages.removalCounts.value
        if (now !== removals) {
            val gone = now.keys.filter { now[it] != removals[it] }
            removals = now
            gone.forEach(::forget)
        }
        channels.values.forEach(::noteRefusal)
        listing?.let(::noteRefusedList)
        readListAfterRefusal()
    }

    /** The workspace was refused, whoever asked: what was known or asked for before is worth nothing, not even its failure. One read follows once it is open. */
    private fun noteRefusedList(list: Listing) {
        val refusedAt = closed.workspaceRefusedAt(list.slug)
        if (refusedAt > list.bar) {
            list.bar = refusedAt
            if (list.reading?.let { it.at < refusedAt } == true) list.reading = null
            list.drop()
            list.copies.clear()
            list.failed = false
            list.isOutdated = true
        }
        if (!list.isOutdated || closed.isRefusedWorkspace(list.slug)) return
        list.isOutdated = false
        if (list.reading == null) wantList()
    }

    /** A whole read that is out goes on, and its answer may be older than [Listing.copies]. */
    private fun Listing.drop() {
        unconfirmed.settle()
        // It goes on from rows that are not here any more, and would stand alone.
        if (reading?.isOlder == true) reading = null
        rows = null
        cursor = null
        pages = 0
        olderFailed = false
        isOlderWanted = false
    }

    /** The reader was removed from the channel: nothing of it stays, and nothing that waits is sent. */
    private fun forget(channelId: String) {
        val channel = channel(channelId)
        channel.goneAt = ledger.nextMoment()
        channel.awaitsListing = true
        channel.reading = null
        channel.isWanted = channel.isShown
        channel.bar = bar(channel)
        channel.ids = null
        channel.words.clear()
        writes.values.removeAll { it.channelId == channelId }
        listing?.let { list ->
            list.rows = list.rows?.filterValues { it.entry.message.channelId != channelId }
            list.copies.values.removeAll { it.channelId == channelId }
        }
    }

    /** The channel was refused, whoever asked: what was known is gone, and it is read once when the channel is open. */
    private fun noteRefusal(channel: Channel) {
        val now = bar(channel)
        if (now > channel.bar) {
            channel.bar = now
            channel.ids = null
            channel.words.clear()
            if (channel.isShown) channel.isWanted = true
        }
        if (channel.isWanted && channel.reading == null) want(channel)
    }

    /** Once for each refusal: the rows it hides may be the reader's again. */
    private fun readListAfterRefusal() {
        val list = listing ?: return
        if (!isListShown || list.reading != null) return
        val back = list.rows.orEmpty().values.map { it to channel(it.entry.message.channelId) }.filter { (row, channel) ->
            row.at <= bar(channel) && !ledger.isRefused(channel.id) && (list.readAfter[channel.id] ?: 0) < bar(channel)
        }
        if (back.isEmpty()) return
        back.forEach { (_, channel) -> list.readAfter[channel.id] = bar(channel) }
        wantList()
    }

    // The screens.

    /** A feed of the channel came on screen. */
    fun open(channelId: String): Unit = change {
        if (signIns.current == null) return
        val channel = channel(channelId.lowercase())
        if (channel.isShown) return
        channel.isShown = true
        want(channel)
    }

    /** The last feed of the channel left the screen. */
    fun close(channelId: String): Unit = change { channels[channelId.lowercase()]?.isShown = false }

    /** The "Saved" list of the workspace came on screen, or the reader asks for it again. */
    fun openList(slug: String): Unit = change {
        if (signIns.current == null) return
        enter(slug)
        isListShown = true
        val list = listing ?: return
        if (list.reading?.isOlder == false) return
        list.isAsked = true
        if (list.reading == null) readList(isOlder = false)
    }

    fun closeList(): Unit = change { isListShown = false }

    fun loadOlder(): Unit = change {
        val list = listing ?: return
        when {
            list.cursor == null || list.reading?.isOlder == true -> Unit
            list.reading != null -> list.isOlderWanted = true
            else -> readList(isOlder = true)
        }
    }

    // The connection, from its one owner.

    /** The workspace on screen. What was pressed in the one before goes on: its channels are the reader's all the same. */
    fun openWorkspace(slug: String?): Unit = change {
        if (slug == listing?.slug) return
        enter(slug)
        if (isListShown) wantList()
    }

    private fun enter(slug: String?) {
        if (slug == listing?.slug) return
        listing?.reading = null
        unconfirmed.settle()
        listing = slug?.let(::Listing)
    }

    /** A connect, before its catch-up. */
    fun connected(): Unit = change {
        isLive = true
        recoveredAt = 0
        for (channel in channels.values.filter(::isNeeded)) {
            channel.reading = null
            want(channel)
        }
        listing?.let { list ->
            list.reading = null
            if (unconfirmed.connected(scope, hasRows = list.rows != null, isListShown)) list.drop()
        }
        if (isListShown) wantList()
    }

    fun disconnected(): Unit = change {
        isLive = false
        recoveredAt = 0
    }

    /** The server answers again for the workspace [slug], which the connect found failing: what failed here is read once more. */
    fun recovered(slug: String): Unit = change {
        val list = listing
        if (!isLive || slug != list?.slug) return
        recoveredAt = ledger.nextMoment()
        channels.values.filter { it.failed && it.isShown && it.reading == null }.forEach(::want)
        if (isListShown && list.failed && list.reading == null) wantList()
    }

    // The saves of a channel.

    private fun hasLost(channel: Channel) = writes.values.any { it.lostAt != null && it.channelId == channel.id }

    private fun isNeeded(channel: Channel) = channel.isShown || hasLost(channel)

    private fun want(channel: Channel) {
        if (!isNeeded(channel)) return
        // No read tells what became of them.
        if (channel.reading == null && !mayRead(channel)) giveUpLost { it.channelId == channel.id }
        if (channel.reading == null && pauses.isEmpty() && mayRead(channel)) read(channel) else channel.isWanted = true
    }

    private fun read(channel: Channel) {
        val signIn = signIns.current ?: return
        val reading = Reading(ledger.nextMoment(), closed.begin(channel.id, ChannelAsk.SAVED))
        channel.reading = reading
        channel.isWanted = false
        scope.launch {
            val failure = attempt(signIn) {
                val ids = savedApi { savedMessageListInChannel(UUID.fromString(channel.id)) }.messageIds
                write { change { land(channel, reading, ids.mapTo(HashSet()) { it.toString() }) } }
            } ?: return@launch
            val answer = answerOf(failure)
            // First, and also when nobody waits for this read any more.
            if (answer?.isChannelRefusal == true) messages.noteRefused(channel.id, ChannelAsk.SAVED, signIn)
            land(signIn) {
                hold(answer)
                fail(channel, reading, answer)
            }
        }
    }

    /** Null when [block] went through, or the sign-in it was for is over. */
    private suspend fun attempt(signIn: Int, block: suspend SignedIn.() -> Unit): Exception? = try {
        signIns.bound(signIn, block)
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SignInChangedException) {
        null
    } catch (error: Exception) {
        error
    }

    private fun answerOf(error: Exception): UploadApiException? = (error as? HttpException)?.let(UploadApiException::of)

    private fun land(channel: Channel, reading: Reading, ids: Set<String>) {
        if (channel.reading !== reading) return
        channel.reading = null
        limited = 0
        channel.failed = false
        if (reading.at > bar(channel)) {
            closed.noteAnswered(channel.id, ChannelAsk.SAVED, reading.begun)
            channel.ids = ids
            channel.idsAt = reading.at
            channel.words.values.removeAll { it.at <= reading.at }
        }
        settleLost(channel, reading)
        if (channel.isWanted) want(channel)
    }

    private fun fail(channel: Channel, reading: Reading, answer: UploadApiException?) {
        if (channel.reading !== reading) return
        channel.reading = null
        channel.failed = true
        settleLost(channel, reading)
        if (channel.isWanted || (answer?.isChannelRefusal != true && recoveredAt > reading.at)) want(channel)
    }

    /**
     * After a 429 no read goes out by itself before the server's time, or after a pause that grows. What the reader
     * presses does: they are owed an answer now, also when that is another 429.
     */
    private fun hold(answer: UploadApiException?) {
        if (answer?.status != 429) return
        val wait = answer.retryAfterMs ?: (FIRST_PAUSE_MS shl limited.coerceAtMost(PAUSE_DOUBLINGS)).coerceAtMost(LONGEST_PAUSE_MS)
        limited += 1
        val pause = scope.launch(start = CoroutineStart.LAZY) {
            delay(wait)
            change {
                pauses -= coroutineContext.job
                if (pauses.isEmpty()) {
                    channels.values.filter { it.isWanted && it.reading == null }.forEach(::want)
                    if (listing?.run { isWanted && reading == null } == true) wantList()
                }
            }
        }
        pauses += pause
        pause.start()
        // The read that would tell is far off now, unless it is out already.
        giveUpLost()
    }

    private fun giveUpLost(which: (Write) -> Boolean = { true }) {
        for (write in writes.values.filter { write -> which(write) && write.lostAt.let { it != null && it > (channel(write.channelId).reading?.at ?: 0) } }) {
            end(write, SavedNotice.Kind.UNCLEAR)
        }
    }

    // Writing.

    /** Saves the message for the reader, or removes it. In the application's scope: it goes through also when the screen is left. */
    fun set(channelId: String, messageId: String, on: Boolean, fromList: Boolean = false) {
        val signIn = signIns.current ?: return
        val write = Write(channelId.lowercase(), messageId.lowercase(), on, fromList, signIn)
        change {
            val before = writes[write.messageId]
            if (before != null && before.lostAt == null) {
                before.wish = on
                before.fromList = fromList
                before.slug = listing?.slug
                return
            }
            write.slug = listing?.slug
            write.listLacks = before?.listLacks == true
            writes[write.messageId] = write
        }
        scope.launch {
            do {
                val wish = change {
                    if (writes[write.messageId] !== write) return@launch
                    write.at = ledger.nextMoment()
                    write.sent = write.wish
                    write.sent
                }
                val channel = UUID.fromString(write.channelId)
                val message = UUID.fromString(write.messageId)
                val failure = attempt(signIn) { savedApi { if (wish) savedMessageSave(channel, message) else savedMessageRemove(channel, message) } }
                val answer = failure?.let(::answerOf)
                if (answer?.isChannelRefusal == true) messages.noteRefused(write.channelId, ChannelAsk.Press, signIn)
                if (answer?.status == 404 && answer.code == MESSAGE_GONE) messages.noteMissing(write.messageId, signIn)
                val goesOn = land(signIn) {
                    hold(answer)
                    // Else the reader was removed from the channel.
                    if (writes[write.messageId] === write) settle(write, isDone = failure == null, answer) else false
                }
            } while (goesOn == true)
        }
    }

    /** The request of [write] has ended. True when the reader wants something else by now. */
    private fun settle(write: Write, isDone: Boolean, answer: UploadApiException?): Boolean {
        val channel = channel(write.channelId)
        val status = answer?.status
        val isGone = status == 404 && answer.code == MESSAGE_GONE
        val isLost = !isDone && (answer == null || answer.isUnclear)
        val isOff = isDone || (isGone && !write.sent)
        // Refused since it went out: it does not prove that the channel can be read again.
        if ((isOff || isLost) && write.at > bar(channel)) {
            channel.words[write.messageId] = Evidence(ledger.nextMoment(), write.sent.takeUnless { isLost })
        }
        if (write.sent && (isDone || isLost)) write.listLacks = true
        if (write.wish != write.sent) return true
        if (isLost) {
            write.lostAt = ledger.nextMoment()
            want(channel)
            if (pauses.isNotEmpty()) end(write, SavedNotice.Kind.UNCLEAR)
            return false
        }
        if (isOff && !write.sent) write.listLacks = false
        end(write, if (isOff) null else if (isGone) SavedNotice.Kind.MESSAGE_GONE else failureOf(write))
        if (channel.isShown) want(channel)
        return false
    }

    /** [reading] of the channel has ended. */
    private fun settleLost(channel: Channel, reading: Reading) {
        for (write in writes.values.filter { write -> write.channelId == channel.id && write.lostAt.let { it != null && it < reading.at } }) {
            val saved = channel.ids?.takeIf { channel.idsAt == reading.at && !channel.failed }?.contains(write.messageId)
            if (saved == false) write.listLacks = false
            end(write, if (saved == null) SavedNotice.Kind.UNCLEAR else failureOf(write).takeIf { saved != write.wish })
        }
    }

    private fun failureOf(write: Write) = if (write.wish) SavedNotice.Kind.SAVE_FAILED else SavedNotice.Kind.REMOVE_FAILED

    private fun end(write: Write, notice: SavedNotice.Kind?) {
        writes.remove(write.messageId, write)
        notice?.let { noticesFlow.tryEmit(SavedNotice(write.channelId, it, write.fromList, write.slug, write.signIn)) }
        if (write.listLacks) wantList()
    }

    // The list.

    private fun wantList() {
        val list = listing ?: return
        if (!isListShown) {
            // The list may be back before the read that is out.
            if (list.reading != null) list.isWanted = true
            return
        }
        if (list.reading == null && (list.isAsked || pauses.isEmpty())) readList(isOlder = false) else list.isWanted = true
    }

    /** Reads the next older page, or again all pages that are here. */
    private fun readList(isOlder: Boolean) {
        val list = listing ?: return
        val signIn = signIns.current ?: return
        val reading = ListReading(ledger.nextMoment(), isOlder)
        list.reading = reading
        if (isOlder) {
            list.isOlderWanted = false
        } else {
            list.isWanted = false
            list.isAsked = false
        }
        val pages = if (isOlder) 1 else list.pages.coerceAtLeast(1)
        var cursor = list.cursor.takeIf { isOlder }
        scope.launch {
            val failure = attempt(signIn) {
                val rows = mutableMapOf<String, Row>()
                val ids = mutableSetOf<String>()
                var read = 0
                do {
                    val at = ledger.nextMoment()
                    val page = hearingWorkspace(tasks, list.slug) { savedApi { savedMessageList(list.slug, cursor, PAGE_LIMIT) } }
                    page.items.mapNotNull(::entryOf).forEach { rows[it.messageId] = Row(at, it) }
                    page.items.mapTo(ids) { "${it.message.id}" }
                    cursor = page.nextCursor
                    read += 1
                } while (cursor != null && read < pages && synchronized(lock) { list.reading === reading })
                write {
                    change {
                        if (!isOlder && cursor == null) noteRemoved(list, reading, ids)
                        landList(list, reading, rows, cursor, read)
                    }
                }
            } ?: return@launch
            val answer = answerOf(failure)
            land(signIn) {
                hold(answer)
                failList(list, reading, answer)
            }
        }
    }

    /**
     * The whole list was read, and has only [ids]: what was in it before was removed elsewhere, unless something asked
     * for or answered later says otherwise. A list with more pages says nothing of what it lacks.
     */
    private fun noteRemoved(list: Listing, reading: ListReading, ids: Set<String>) {
        for ((id, row) in list.rows.orEmpty()) {
            val channel = channel(row.entry.message.channelId)
            // The list has nothing of a channel that is refused, saved or not.
            if (id in ids || row.at <= bar(channel) || ledger.isRefused(channel.id)) continue
            if ((channel.words[id]?.at ?: 0) < reading.at) channel.words[id] = Evidence(reading.at, false)
        }
    }

    private fun landList(list: Listing, reading: ListReading, answer: Map<String, Row>, cursor: String?, pages: Int) {
        if (list.reading !== reading) return
        list.reading = null
        limited = 0
        // Nothing is kept of a channel that the reader has lost since.
        val rows = answer.filterValues { it.at > channel(it.entry.message.channelId).goneAt }
            .mapValues { (id, row) -> Row(row.at, row.entry.withNewest(list.copies[id]).withNewest(list.rows?.get(id)?.entry?.message)) }
        for ((id, row) in rows) {
            val channel = channel(row.entry.message.channelId)
            // Of its own: the next list may have it on a page that is not read.
            if ((channel.words[id]?.at ?: 0) < row.at) channel.words[id] = Evidence(row.at, true)
        }
        list.copies.clear()
        list.rows = if (reading.isOlder) list.rows.orEmpty() + rows else rows
        list.cursor = cursor
        list.pages = if (reading.isOlder) list.pages + 1 else pages
        list.olderFailed = false
        list.isOutdated = false
        if (!reading.isOlder) {
            list.failed = false
            unconfirmed.settle()
        }
        readOn(list)
    }

    private fun failList(list: Listing, reading: ListReading, answer: UploadApiException?) {
        if (list.reading !== reading) return
        list.reading = null
        if (reading.isOlder) list.olderFailed = true else list.failed = true
        if (isRefusal(answer?.status, answer?.code)) {
            list.drop()
            list.copies.clear()
            list.failed = true
        } else {
            if (!reading.isOlder && unconfirmed.failed(isLive)) list.drop()
            if (recoveredAt > reading.at) list.isWanted = true
        }
        readOn(list)
    }

    /** What waited for the read that has ended. */
    private fun readOn(list: Listing) {
        if (list.isWanted || list.isAsked) wantList()
        if (list.reading == null && list.isOlderWanted) if (list.cursor != null) readList(isOlder = true) else list.isOlderWanted = false
    }

    /** Null for a row that no feed could show or open. */
    private fun entryOf(item: SavedMessageList200ResponseItemsInner): SavedEntry? {
        if (item.message.seq.toLongOrNull() == null) return null
        val kind = when (item.channel.type) {
            "PUBLIC", "PRIVATE" -> ConversationKind.CHANNEL
            "DM" -> ConversationKind.DIRECT
            "GROUP" -> ConversationKind.GROUP
            else -> null
        }
        return SavedEntry(messages.entityFromWire(item.message), item.channel.name, kind, item.channel.type == "PRIVATE", item.savedAt.toInstant().toEpochMilli())
    }

    /** With [copy] if that is the newer one. */
    private fun SavedEntry.withNewest(copy: MessageEntity?): SavedEntry = when {
        copy == null || MessageRepository.isStaleCopy(message, copy) -> this
        copy.deleted -> copy(message = copy.copy(body = "", attachmentsJson = null, forwardedJson = null))
        else -> copy(message = copy.copy(forwardedJson = copy.forwardedJson ?: message.forwardedJson))
    }

    /** `message:updated` and `message:deleted`. */
    fun applyMessage(wire: MessagesList200ResponseMessagesInner) {
        if (wire.seq.toLongOrNull() != null) applyCopy(messages.entityFromWire(wire))
    }

    /** A copy of a message, whatever brought it. */
    private fun applyCopy(message: MessageEntity) {
        val id = message.id ?: return
        change {
            val list = listing ?: return
            if (list.reading != null && list.copies[id].let { it == null || !MessageRepository.isStaleCopy(it, message) }) list.copies[id] = message
            list.rows?.get(id)?.let { row -> list.rows = list.rows.orEmpty() + (id to Row(row.at, row.entry.withNewest(message))) }
        }
    }

    // What shows.

    /** The latest that is known of a message, null without anything. [row] is its row in the list. */
    private fun evidence(channel: Channel, messageId: String, row: Row?): Evidence? = listOfNotNull(
        channel.ids?.let { Evidence(channel.idsAt, messageId in it) },
        channel.words[messageId],
        row?.let { Evidence(it.at, true) },
    ).filter { it.at > bar(channel) }.maxByOrNull { it.at }

    private fun show() {
        val rows = listing?.rows.orEmpty()
        val rowsOf = rows.values.groupBy { it.entry.message.channelId }
        marksState.value = channels.values.associate { channel ->
            val others = mutableMapOf<String, Boolean?>()
            for (id in channel.words.keys + rowsOf[channel.id].orEmpty().map { it.entry.messageId }) {
                evidence(channel, id, rows[id])?.let { others[id] = it.saved }
            }
            for (write in writes.values) if (write.channelId == channel.id && write.lostAt == null) others[write.messageId] = write.wish
            channel.id to SavedMarks(channel.ids?.takeIf { channel.idsAt > bar(channel) }, others)
        }
        listState.value = listing?.run {
            SavedListState(
                slug = slug,
                entries = this.rows?.takeUnless { closed.isRefusedWorkspace(slug) }?.values?.filter { row ->
                    val channel = channel(row.entry.message.channelId)
                    // Kept while the channel is closed: a list is no read of its messages, which alone opens it.
                    row.at > bar(channel) && !ledger.isRefused(channel.id) && evidence(channel, row.entry.messageId, row)?.saved != false
                }?.map { row -> row.entry.copy(isRemoving = writes[row.entry.messageId]?.wish == false) }
                    ?.sortedWith(compareByDescending<SavedEntry> { it.savedAt }.thenByDescending { it.messageId }),
                // During a pause nothing is on its way: without rows the reader can ask themselves.
                loading = reading?.isOlder == false || ((isWanted || isAsked) && (pauses.isEmpty() || this.rows != null)),
                failed = failed || closed.isRefusedWorkspace(slug) || (this.rows == null && reading == null && isWanted && pauses.isNotEmpty()),
                hasOlder = cursor != null,
                loadingOlder = reading?.isOlder == true || isOlderWanted,
                olderFailed = olderFailed,
                hidesClosed = this.rows?.values?.any { ledger.isRefused(it.entry.message.channelId.lowercase()) } == true,
            )
        }
    }

    override suspend fun onSignOut(): Unit = change(::clear)

    private fun clear() {
        // Also for the sign-in that goes on, when the sign-out fails: a read of before leads to no other.
        channels.values.forEach { it.reading = null }
        channels.clear()
        writes.clear()
        listing?.reading = null
        unconfirmed.settle()
        listing = null
        isListShown = false
        pauses.forEach(Job::cancel)
        pauses.clear()
        limited = 0
        recoveredAt = 0
    }

    internal companion object {
        private const val PAGE_LIMIT = "50"
        private const val MESSAGE_GONE = "message.not_found"
        const val FIRST_PAUSE_MS = 10_000L
        const val LONGEST_PAUSE_MS = 300_000L
        private const val PAUSE_DOUBLINGS = 5
    }
}

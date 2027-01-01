package app.mobile.chats

import app.mobile.api.apis.MentionsApi
import app.mobile.api.models.MentionListMine200ResponseItemsInner
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.ThreadsList200ResponseRepliesInner
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.data.local.ConversationKind
import app.mobile.di.ApplicationScope
import app.mobile.files.UploadApiException
import app.mobile.realtime.UnconfirmedRows
import app.mobile.tasks.TaskPlaques
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import app.mobile.tasks.isRefusal
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import retrofit2.HttpException

/** A message that mentions the reader, as "My work" lists it (UL-661). */
data class MyMention(
    /** Of the mention, not of the message. */
    val id: String,
    val messageId: String,
    val channelId: String,
    val channelName: String?,
    /** Null for a kind this app does not know yet. */
    val kind: ConversationKind?,
    val authorName: String,
    /** The beginning of the text, without markup. */
    val excerpt: String,
    /** The whole channel was mentioned. */
    val isOfAll: Boolean,
    /** The number of a message of the channel; null for a reply in a thread. */
    val seq: Long?,
    val threadRootId: String?,
    /** Epoch milliseconds. */
    val createdAt: Long,
)

/** The reader's mentions in the workspace [slug]. */
data class MentionListState(
    val slug: String,
    /** The newest first; null until a read succeeds, and after the workspace refused one. */
    val mentions: List<MyMention>? = null,
    val loading: Boolean = false,
    /** The last read failed: [mentions] may be out of date. */
    val failed: Boolean = false,
    val hasOlder: Boolean = false,
    val loadingOlder: Boolean = false,
    val olderFailed: Boolean = false,
    /** Some are left out: their channels are closed to the reader. */
    val hidesClosed: Boolean = false,
    /** The chats of the workspace are closed: only a list of them opens it. */
    val isClosed: Boolean = false,
)

/**
 * The messages of the workspace that mention the reader (UL-661), in memory only: the second half of "My work". No event tells of a mention in full, so
 * the list is read when it comes on screen, when the reader asks, after a reconnect and when something in it may have changed: all pages that are
 * here, swapped in at once.
 *
 * A row shows only while the page that brought it was asked for after the last loss of its channel, of the channel's project and of the workspace was
 * heard: by the moments of [TaskRepository.asking] for the channel, which [TaskPlaques] keeps for every refusal, and the project, by those of
 * [ReactionLedger] for the workspace. A row that was lost is thrown away and comes back by a later read only. A page let in after that, while the channel itself is still
 * closed, is kept and does not show: the list is no read of the channel's messages, which alone opens it. After a connect the rows go by [UnconfirmedRows].
 */
@Singleton
class MentionRepository @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val mentionsApi: SessionApi<MentionsApi>,
    private val signIns: SignIns,
    @ApplicationScope private val scope: CoroutineScope,
    private val tasks: TaskRepository? = null,
) : SignOutHook {
    /** [askedAt]: when its page was, by [TaskRepository.asking]. */
    private class Row(val askedAt: Long, val mention: MyMention)

    private class Reading(val at: Long, val isOlder: Boolean)

    private class Listing(val slug: String) {
        var rows: List<Row>? = null
        var cursor: String? = null
        var pages = 0
        var reading: Reading? = null
        var isWanted = false

        /** The reader waits for that read: no pause holds it back. */
        var isAsked = false
        var isOlderWanted = false
        var failed = false
        var olderFailed = false

        /** The newest refusal of the workspace that is dealt with here. */
        var bar = 0L

        /** Not read since the workspace was refused. */
        var isOutdated = false

        /** The projects of the channels, as the lists named them last: a channel that is lost is in none. */
        val projects = mutableMapOf<String, String>()

        /** [TaskRepository.returnsOf] that is dealt with here. */
        var returns = 0L

        /** Closed channels that lost rows here: the list is read once they are open again. */
        val cut = mutableSetOf<String>()

        /** Messages that were edited while [reading] was out: its answer may be older. */
        val edited = mutableSetOf<String>()

        /** Messages that were deleted while [reading] was out. */
        val deleted = mutableSetOf<String>()
    }

    private val ledger = messages.reactions
    private val closed = messages.closedChannels
    private val plaques = messages.plaques

    private val listState = MutableStateFlow<MentionListState?>(null)

    /** Null without a workspace. */
    val list: StateFlow<MentionListState?> = listState.asStateFlow()

    private val lock = Any()

    // All below under [lock].
    private var listing: Listing? = null
    private var isShown = false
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

    /** The server has asked for them (429). No read goes out by itself meanwhile. */
    private val pauses = mutableSetOf<Job>()

    /** The refusals (429) since a read was last answered. */
    private var limited = 0
    private var isLive = false

    /** When the server was found to answer again on this connection, see [recovered]. */
    private var recoveredAt = 0L

    private val slugs = MutableStateFlow<String?>(null)

    init {
        scope.launch {
            combine(ledger.changes, plaques.changes, closed.workspaces, tasks?.accessChanges ?: flowOf(0L), signIns.changes) { _, _, _, _, _ -> }.collect { change {} }
        }
        scope.launch { messages.answers.collect { if (it.deleted) it.id?.let(::noteDeleted) } }
        scope.launch { slugs.collectLatest { if (it != null) followProjects(it) } }
    }

    private suspend fun followProjects(slug: String) {
        while (true) {
            try {
                return conversations.observe(slug).collect { rows ->
                    change {
                        val list = listing?.takeIf { it.slug == slug } ?: return@collect
                        rows.forEach { row -> row.projectKey?.let { list.projects[row.id.lowercase()] = it.uppercase() } }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Room failed. A channel without a project counts as one of any project that is lost.
                delay(ROOM_PAUSE_MS)
            }
        }
    }

    /** Everything goes through here: first what became of the sign-in and of the places, at the end what shows. Never a [SignedIn.write] in it. */
    private inline fun <T> change(block: () -> T): T = synchronized(lock) {
        checkOwner()
        checkPlaces()
        try {
            block()
        } finally {
            checkPlaces()
            show()
        }
    }

    /** [change] with the answer to a request of [signIn]; nothing changes once that sign-in is over. */
    private suspend fun land(signIn: Int, block: () -> Unit) = signIns.boundOr(Unit, signIn) { write { change(block) } }

    private fun checkOwner() {
        val now = signIns.current
        if (now == owner) return
        // Without a sign-in there was only the workspace.
        if (owner != null) clear()
        owner = now
    }

    // What was lost.

    private fun isLost(list: Listing, row: Row): Boolean {
        val channelId = row.mention.channelId
        if (row.askedAt <= plaques.refusedAt(channelId)) return true
        val isOfProject = row.mention.kind != ConversationKind.DIRECT && row.mention.kind != ConversationKind.GROUP
        return isOfProject && row.askedAt <= (tasks?.lostAt(list.slug, list.projects[channelId]) ?: 0)
    }

    private fun checkPlaces() {
        val list = listing ?: return
        checkWorkspace(list)
        val lost = list.rows.orEmpty().filter { isLost(list, it) }
        if (lost.isNotEmpty()) {
            list.rows = list.rows.orEmpty() - lost.toSet()
            val (shut, others) = lost.map { it.mention.channelId }.toSet().partition(ledger::isRefused)
            list.cut += shut
            // Closed by a project or a list: it may have been the reader's again by then.
            if (others.isNotEmpty()) wantList()
        }
        // Nothing else tells that there are mentions of its channels again.
        val returns = tasks?.returnsOf(list.slug) ?: 0
        if (returns > list.returns) {
            list.returns = returns
            wantList()
        }
        val back = list.cut.filterNot(ledger::isRefused)
        if (back.isNotEmpty()) {
            list.cut -= back.toSet()
            wantList()
        }
    }

    /** The workspace was refused, whoever asked: what was known or asked for before is worth nothing, not even its failure. One read follows once it is open. */
    private fun checkWorkspace(list: Listing) {
        val refusedAt = closed.workspaceRefusedAt(list.slug)
        if (refusedAt > list.bar) {
            list.bar = refusedAt
            if (list.reading?.let { it.at < refusedAt } == true) list.reading = null
            list.drop()
            list.cut.clear()
            list.failed = false
            list.isOutdated = true
        }
        if (!list.isOutdated || closed.isRefusedWorkspace(list.slug)) return
        list.isOutdated = false
        if (list.reading == null) wantList()
    }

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

    // The screen.

    /** The list of the workspace came on screen, or the reader asks for it again. */
    fun openList(slug: String): Unit = change {
        if (signIns.current == null) return
        enter(slug)
        isShown = true
        val list = listing ?: return
        if (list.reading?.isOlder == false) return
        list.isAsked = true
        if (list.reading == null) read(isOlder = false)
    }

    fun closeList(): Unit = change { isShown = false }

    fun loadOlder(): Unit = change {
        val list = listing ?: return
        when {
            list.cursor == null || list.reading?.isOlder == true -> Unit
            list.reading != null -> list.isOlderWanted = true
            else -> read(isOlder = true)
        }
    }

    // The connection, from its one owner.

    /** The workspace on screen. */
    fun openWorkspace(slug: String?): Unit = change {
        if (slug == listing?.slug) return
        enter(slug)
        if (isShown) wantList()
    }

    private fun enter(slug: String?) {
        if (slug == listing?.slug) return
        listing?.reading = null
        unconfirmed.settle()
        listing = slug?.let(::Listing)?.also { it.returns = tasks?.returnsOf(it.slug) ?: 0 }
        slugs.value = slug
    }

    /** The catch-up of a connect is over. */
    fun connected(): Unit = change {
        isLive = true
        recoveredAt = 0
        listing?.let { list ->
            list.reading = null
            if (unconfirmed.connected(scope, hasRows = list.rows != null, isShown)) list.drop()
        }
        if (isShown) wantList()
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
        if (isShown && list.failed && list.reading == null) wantList()
    }

    // The messages.

    /** `message:updated` and `message:deleted`. */
    fun applyMessage(wire: MessagesList200ResponseMessagesInner) = if (wire.deletedAt != null) noteDeleted("${wire.id}") else noteEdited("${wire.id}")

    /** The same of a reply in a thread. */
    fun applyReply(reply: ThreadsList200ResponseRepliesInner) = if (reply.deletedAt != null) noteDeleted("${reply.id}") else noteEdited("${reply.id}")

    private fun noteDeleted(messageId: String): Unit = change {
        val list = listing ?: return
        val id = messageId.lowercase()
        if (list.reading != null) list.deleted += id
        list.rows = list.rows?.filterNot { it.mention.messageId == id }
    }

    /** Its text is another one now, and it may mention the reader no more. */
    private fun noteEdited(messageId: String): Unit = change {
        val list = listing ?: return
        val id = messageId.lowercase()
        if (list.reading != null) list.edited += id else if (list.rows.orEmpty().any { it.mention.messageId == id }) wantList()
    }

    // The reads.

    private fun wantList() {
        val list = listing ?: return
        if (!isShown) {
            // The list may be back before the read that is out.
            if (list.reading != null) list.isWanted = true
            return
        }
        if (list.reading == null && (list.isAsked || pauses.isEmpty())) read(isOlder = false) else list.isWanted = true
    }

    /** Reads the next older page, or again all pages that are here. */
    private fun read(isOlder: Boolean) {
        val list = listing ?: return
        val signIn = signIns.current ?: return
        val reading = Reading(ledger.nextMoment(), isOlder)
        list.reading = reading
        list.edited.clear()
        list.deleted.clear()
        if (isOlder) {
            list.isOlderWanted = false
        } else {
            list.isWanted = false
            list.isAsked = false
        }
        val pages = if (isOlder) 1 else list.pages.coerceAtLeast(1)
        var cursor = list.cursor.takeIf { isOlder }
        scope.launch {
            try {
                signIns.bound(signIn) {
                    val rows = mutableListOf<Row>()
                    var read = 0
                    do {
                        val askedAt = plaques.asking()
                        val page = hearingWorkspace(tasks, list.slug) { mentionsApi { mentionListMine(list.slug, cursor, PAGE_LIMIT) } }
                        page.items.mapNotNullTo(rows) { item -> mentionOf(item)?.let { Row(askedAt, it) } }
                        cursor = page.nextCursor
                        read += 1
                    } while (cursor != null && read < pages && synchronized(lock) { list.reading === reading })
                    write { change { land(list, reading, rows, cursor, read) } }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SignInChangedException) {
            } catch (error: Exception) {
                val answer = (error as? HttpException)?.let(UploadApiException::of)
                land(signIn) {
                    hold(answer)
                    fail(list, reading, answer)
                }
            }
        }
    }

    private fun land(list: Listing, reading: Reading, answer: List<Row>, cursor: String?, pages: Int) {
        if (list.reading !== reading) return
        list.reading = null
        limited = 0
        val former = if (reading.isOlder) list.rows.orEmpty() else emptyList()
        list.rows = (former + answer.filter { it.mention.messageId !in list.deleted }).distinctBy { it.mention.id }
        list.cursor = cursor
        list.pages = if (reading.isOlder) list.pages + 1 else pages
        list.olderFailed = false
        if (!reading.isOlder) {
            list.failed = false
            unconfirmed.settle()
        }
        readOn(list)
    }

    private fun fail(list: Listing, reading: Reading, answer: UploadApiException?) {
        if (list.reading !== reading) return
        list.reading = null
        if (reading.isOlder) list.olderFailed = true else list.failed = true
        if (isRefusal(answer?.status, answer?.code)) {
            list.drop()
            list.cut.clear()
            list.failed = true
        } else {
            if (!reading.isOlder && unconfirmed.failed(isLive)) list.drop()
            if (recoveredAt > reading.at) list.isWanted = true
        }
        readOn(list)
    }

    /** What waited for the read that has ended. */
    private fun readOn(list: Listing) {
        if (list.edited.isNotEmpty() && list.rows.orEmpty().any { it.mention.messageId in list.edited }) list.isWanted = true
        list.edited.clear()
        if (list.isWanted || list.isAsked) wantList()
        if (list.reading == null && list.isOlderWanted) if (list.cursor != null) read(isOlder = true) else list.isOlderWanted = false
    }

    /** After a 429 no read goes out by itself before the server's time, or after a pause that grows. What the reader presses does. */
    private fun hold(answer: UploadApiException?) {
        if (answer?.status != 429) return
        val wait = answer.retryAfterMs ?: (FIRST_PAUSE_MS shl limited.coerceAtMost(PAUSE_DOUBLINGS)).coerceAtMost(LONGEST_PAUSE_MS)
        limited += 1
        val pause = scope.launch(start = CoroutineStart.LAZY) {
            delay(wait)
            change {
                pauses -= coroutineContext.job
                if (pauses.isEmpty() && listing?.run { isWanted && reading == null } == true) wantList()
            }
        }
        pauses += pause
        pause.start()
    }

    /** Null for a row that nothing could open. */
    private fun mentionOf(item: MentionListMine200ResponseItemsInner): MyMention? {
        val message = item.message
        val seq = message.seq?.let { it.toLongOrNull() ?: return null }
        if (seq == null && message.threadRootId == null) return null
        return MyMention(
            id = "${item.id}",
            messageId = "${message.id}",
            channelId = "${message.channelId}",
            channelName = item.channel.name,
            kind = when (item.channel.type) {
                "PUBLIC", "PRIVATE" -> ConversationKind.CHANNEL
                "DM" -> ConversationKind.DIRECT
                "GROUP" -> ConversationKind.GROUP
                else -> null
            },
            authorName = message.author.name,
            // The server cuts it by code points, and does not say that it did.
            excerpt = if (message.excerpt.codePointCount(0, message.excerpt.length) >= EXCERPT_LENGTH) "${message.excerpt.trimEnd()}…" else message.excerpt,
            isOfAll = item.kind == "HERE",
            seq = seq,
            threadRootId = message.threadRootId?.toString(),
            createdAt = item.createdAt.toInstant().toEpochMilli(),
        )
    }

    private fun show() {
        listState.value = listing?.run {
            val isClosed = closed.isRefusedWorkspace(slug)
            val (hidden, open) = this.rows.orEmpty().partition { ledger.isRefused(it.mention.channelId) }
            MentionListState(
                slug = slug,
                mentions = if (this.rows == null || isClosed) null else open.map { it.mention },
                // During a pause nothing is on its way: the reader can ask themselves.
                loading = reading?.isOlder == false || ((isWanted || isAsked) && pauses.isEmpty()),
                // Also when nothing was read yet and the read has to wait for a pause.
                failed = failed || (this.rows == null && reading == null && isWanted && pauses.isNotEmpty()),
                hasOlder = cursor != null,
                loadingOlder = reading?.isOlder == true || isOlderWanted,
                olderFailed = olderFailed,
                hidesClosed = hidden.isNotEmpty() || cut.isNotEmpty(),
                isClosed = isClosed,
            )
        }
    }

    override suspend fun onSignOut(): Unit = change(::clear)

    private fun clear() {
        listing?.reading = null
        unconfirmed.settle()
        listing = null
        slugs.value = null
        isShown = false
        pauses.forEach(Job::cancel)
        pauses.clear()
        limited = 0
        recoveredAt = 0
    }

    private companion object {
        const val PAGE_LIMIT = "50"

        /** `MY_MENTION_EXCERPT_LENGTH` of packages/contracts/src/mention.ts, in code points. */
        const val EXCERPT_LENGTH = 140
        const val ROOM_PAUSE_MS = 1_000L
        const val FIRST_PAUSE_MS = 10_000L
        const val LONGEST_PAUSE_MS = 300_000L
        const val PAUSE_DOUBLINGS = 5
    }
}

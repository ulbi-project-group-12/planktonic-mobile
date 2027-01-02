package app.mobile.realtime

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.MessagesList200ResponseMessagesInnerThread
import app.mobile.api.models.NotificationList200ResponseItemsInner
import app.mobile.api.models.PinsList200ResponsePinsInner
import app.mobile.api.models.ThreadsList200ResponseRepliesInner
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ChannelAnswer
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MentionRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.PendingRemovals
import app.mobile.chats.PinRepository
import app.mobile.chats.PresenceRepository
import app.mobile.chats.ReactionChange
import app.mobile.chats.ReactionCount
import app.mobile.chats.SavedRepository
import app.mobile.chats.ThreadChange
import app.mobile.chats.ThreadRepository
import app.mobile.chats.ThreadWork
import app.mobile.chats.TypingRepository
import app.mobile.chats.of
import app.mobile.data.local.MessageTask
import app.mobile.di.ApplicationScope
import app.mobile.files.AttachmentUploads
import app.mobile.tasks.MessageRef
import app.mobile.notifications.NotificationCenter
import app.mobile.projects.NewProjects
import app.mobile.projects.ProjectPages
import app.mobile.tasks.Place
import app.mobile.tasks.TaskRepository
import app.mobile.workspace.WorkspaceMembersRepository
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

/**
 * What the app does with the realtime connection (UL-518): events of packages/contracts/src/realtime.ts
 * go into Room, where the screens see them; each connect first catches up through REST.
 */
@Singleton
class RealtimeSync @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val workspaces: WorkspaceRepository,
    private val signIns: SignIns,
    @ApplicationScope private val scope: CoroutineScope,
    private val uploads: AttachmentUploads? = null,
    private val random: Random = Random.Default,
    private val removals: PendingRemovals = PendingRemovals(),
    private val tasks: TaskRepository? = null,
    private val presence: PresenceRepository? = null,
    private val threads: ThreadRepository? = null,
    private val threadWork: ThreadWork? = null,
    private val pins: PinRepository? = null,
    private val saved: SavedRepository? = null,
    private val typing: TypingRepository? = null,
    private val mentions: MentionRepository? = null,
    private val notifications: NotificationCenter? = null,
    private val projectPages: ProjectPages? = null,
    private val newProjects: NewProjects? = null,
    private val members: WorkspaceMembersRepository? = null,
) : RealtimeHandler, SignOutHook {
    /** One live position waiting for the profile or for the channel's first list row. */
    private data class PendingMessage(val channelId: String, val seq: Long, val authorId: String, val mention: Boolean = false)

    /**
     * Events that wait for the profile (is it the user's own?), in arrival order: counts are no seq
     * distances, so every position matters. Once authorship is known the ledger accepts positions
     * even before the channel's row exists. Past [PENDING_LIMIT] the oldest go, and the list is read
     * again once the profile is there: its counts have them.
     */
    private val pendingMessages = linkedSetOf<PendingMessage>()
    private var pendingDropped = false

    private data class WaitingRead(val seq: Long, val unreadCount: Int?, val mentionCount: Int?)

    /** `read:updated` events that wait for the channel's list row, the furthest of each channel. */
    private val pendingReads = mutableMapOf<String, WaitingRead>()
    private val pendingLock = Mutex()

    /** How many live events of each channel came: only its members get them. */
    private val channelEvents = ConcurrentHashMap<String, Int>()

    /** See [notices]. */
    private val channelNotices = ConcurrentHashMap<String, Int>()
    private val projectsJoined = AtomicInteger()

    /**
     * How often the current list was asked for, and how many of those requests a read that began after them
     * covers, whoever made it: the reload or a connect. See [listsServed].
     */
    private val listRequests = MutableStateFlow(0L)
    private val coveredRequests = MutableStateFlow(0L)

    /** Doubtful counts and failed list reads, see [settleCounts]. */
    private val settlements = Channel<Unit>(Channel.CONFLATED)

    /** List reads in the order they started. */
    private val listReads = AtomicLong()

    /** The newest of them that was answered, per workspace. */
    private val answeredReads = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** What the catch-up of a connect could not read with [slug] open: its list, whose read comes after number [list], or else feeds. */
    private class Missed(val slug: String, val list: Long?)

    /** That of this connection. */
    private val missed = MutableStateFlow<Missed?>(null)

    /** Per workspace, the read that failed or is missing: only one that started later makes up for it. */
    private val owedLists = ConcurrentHashMap<String, Long>()

    /** By workspace, how often it had closed before this connection, see [followRefusedWorkspaces]. */
    @Volatile
    private var closingsBefore = emptyMap<String, Int>()

    @Volatile
    private var currentUserId: String? = null

    /** The workspace on screen, as Room said last. */
    @Volatile
    private var shownSlug: String? = null

    /** The connection has begun with the workspace [slug] on screen, null while nobody knows which. */
    private class Begun(val slug: String?)

    /** That of this connection, see [beginConnect]. */
    private val begun = MutableStateFlow<Begun?>(null)

    /** Whether the connection is up and its catch-up over; it never is in the background or without a network. */
    private val connected = MutableStateFlow(false)

    /**
     * Whether [listRequests] are served: from the moment the connect has read the list itself until the
     * connection is lost. What is asked for meanwhile waits, and the read of the next connect covers it.
     */
    private val listsServed = MutableStateFlow(false)

    /** Told whenever the server or Room may answer now. */
    private val lostChannels = LostChannels(this, messages, conversations, uploads, threadWork, removals, signIns, scope, connected)

    init {
        // Beside the connection, not in it: a slow list must hold up neither the next event nor the
        // answer to a ping, and a burst of changes is one reload.
        scope.launch {
            var pause = FIRST_SETTLE_PAUSE_MS
            while (true) {
                combine(listsServed, listRequests, coveredRequests) { served, asked, covered -> served && asked > covered }.first { it }
                pause = try {
                    refreshCurrentList()
                    FIRST_SETTLE_PAUSE_MS
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Room failed around the list read, whose own failure is owed already.
                    askForList()
                    delay(pause)
                    minOf(pause * 2, LONGEST_SETTLE_PAUSE_MS)
                }
            }
        }
        scope.launch { conversations.countSettlementRequests.collect { settlements.trySend(Unit) } }
        scope.launch { tasks?.projectListReloads?.collect { askForList() } }
        scope.launch { keepCollecting { messages.plaques.saves.collect { messages.saveReactions() } } }
        scope.launch { settleCounts() }
        scope.launch { repairFeeds() }
        scope.launch { missed.collectLatest { if (it != null) noteRecovery(it) } }
        scope.launch { lostChannels.run() }
        // Feeds of every workspace are read, also when its list is old.
        scope.launch { messages.refused.collect { if (it.isNotEmpty()) lostChannels.ask() } }
        scope.launch { followClosed() }
        scope.launch { followRefusedWorkspaces() }
        scope.launch { askOtherWorkspaces() }
        scope.launch { closeUnlisted() }
        scope.launch { sendAtOpenings() }
        scope.launch { answerPresses() }
        scope.launch {
            conversations.storedLists.collect {
                lostChannels.ask()
            }
        }
        // Room is the invalidation signal: a row added by any list refresh lets waiting events in.
        scope.launch {
            keepCollecting {
                workspaces.current.collectLatest { workspace ->
                    shownSlug = workspace?.slug
                    // The catch-up may be past its list by now.
                    if (workspace != null && noteOpened(workspace.slug)) askForList()
                    presence?.open(workspace?.slug)
                    pins?.openWorkspace(workspace?.slug)
                    saved?.openWorkspace(workspace?.slug)
                    mentions?.openWorkspace(workspace?.slug)
                    typing?.openWorkspace(workspace?.slug)
                    if (workspace == null) return@collectLatest
                    // Its debt could not be paid while another workspace was open.
                    if (owesList(workspace.slug)) settlements.trySend(Unit)
                    conversations.observe(workspace.slug).collect { flushPendingMessages() }
                }
            }
        }
        scope.launch {
            keepCollecting {
                messages.observeCurrentUserId().collect { userId ->
                    currentUserId = userId
                    // No profile is not a sign-out (a refresh replaces the row): onSignOut clears.
                    if (userId != null) signIns.boundOr(Unit) { counting { replayPending(userId) } }
                    if (userId != null) messages.resumeSending()
                }
            }
        }
    }

    /** What was [missed] is there: the server answers again, and who is online may have been asked for in vain. */
    private suspend fun noteRecovery(missed: Missed) {
        connected.first { it }
        // A read that began before belongs to an earlier connection.
        if (missed.list != null) answeredReads.first { (it[missed.slug] ?: 0) > missed.list } else combine(messages.failing, messages.refused) { failing, refused -> failing - refused }.first { it.isEmpty() }
        // The connection may have ended just now, and another one be up.
        if (this.missed.value !== missed) return
        presence?.recovered(missed.slug)
        pins?.recovered(missed.slug)
        saved?.recovered(missed.slug)
        mentions?.recovered(missed.slug)
        notifications?.recovered()
    }

    /** A channel that closes is asked about, by [lostChannels] alone. One that opens again reads what it missed, and a list that lacks it is read. */
    private suspend fun followClosed() {
        var (closed, closings) = messages.closedChannels.snapshot().let { it.ids to it.closings }
        var signIn = signIns.current
        combine(messages.closedChannels.ids, messages.closedChannels.closings, messages.refused, signIns.changes) { _, _, _, _ -> }.collect {
            // As they are now, of one moment.
            val current = messages.closedChannels.snapshot()
            val ids = current.ids
            // Also one that opened and closed again unseen, or was refused again.
            val news = current.closings.filter { (id, closing) -> closings[id] != closing }
            val reopened = news.filter { (id, closing) -> closings[id].let { it != null && it.since != closing.since } }.keys
            closings = current.closings
            // Those that the end of a sign-in opened are nobody's to read.
            if (signIn != signIns.current) closed = ids
            val now = signIns.current
            signIn = now
            if (now == null) return@collect
            val opened = closed - ids
            lostChannels.noteOpened(opened + reopened)
            // Not those that were removed: there is nothing to ask before a list has them.
            lostChannels.noteClosed(news)
            closed = ids
            if (opened.isNotEmpty() || messages.refused.value.any { it.lowercase() !in ids }) messages.catchUpOpened(opened, now)
            if (opened.isEmpty()) return@collect
            val isListed = try {
                conversations.listedChannels().mapTo(mutableSetOf()) { it.lowercase() }.containsAll(opened)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!isListed) lostChannels.askForList()
        }
    }

    /**
     * What waited for a closed channel goes out when it opens (UL-1079), the messages here and the replies in `ThreadComposers`. One pass of a channel
     * at a time, and its openings meanwhile are one more; a pass ends with its sign-in, as the worker does.
     */
    private suspend fun sendAtOpenings() = signIns.changes.collectLatest { signIn ->
        if (signIn == null) return@collectLatest
        val openings = messages.closedChannels.openings
        coroutineScope {
            val watched = mutableSetOf<String>()
            openings.collect { all ->
                for (channelId in all.keys.filter(watched::add)) {
                    launch { openings.mapNotNull { it[channelId] }.distinctUntilChanged().collect { messages.sendAtOpening(channelId) } }
                }
            }
        }
    }

    /** "Try again" of a closed channel goes out at once, also in the time of a 429; one at a time for each. */
    private suspend fun answerPresses() {
        val asking = messages.closedChannels.asking
        messages.closedChannels.presses.collect { channelId ->
            val id = channelId.lowercase()
            if (id in asking.value) return@collect
            asking.update { it + id }
            scope.launch {
                try {
                    signIns.boundOr(Unit) {
                        when (val answer = messages.askAccess(channelId)) {
                            ChannelAnswer.Lost, ChannelAnswer.Refused -> lostChannels.askSoon(channelId)
                            // The limit is the user's: the loop keeps to it, other presses do not.
                            is ChannelAnswer.Limited -> with(lostChannels) { limitAfterPress(answer.retryAfterMs) }
                            else -> Unit
                        }
                    }
                } catch (_: SignInChangedException) {
                } finally {
                    asking.update { it - id }
                }
            }
        }
    }

    /**
     * The open workspace was refused (UL-1100), maybe to another request than its list: that is read then, as after a failed read of it, with the
     * same growing pause until it is let in. When the list lets the reader in and something else refuses them each time, the two would close and
     * open it without end: after [WORKSPACE_TRIES] times in a connection each next list waits, longer each time. One that the server's list of
     * workspaces lacks waits for that list, see [owesList].
     */
    private suspend fun followRefusedWorkspaces() = keepCollecting {
        val closed = messages.closedChannels
        combine(closed.workspaces, closed.goneWorkspaces, workspaces.current) { refused, gone, workspace -> workspace?.slug?.takeIf { it in refused && it !in gone }?.let { it to closed.closingsOf(it) } }.distinctUntilChanged().collectLatest { now ->
            val (slug, closings) = now ?: return@collectLatest
            val more = closings - (closingsBefore[slug] ?: 0) - WORKSPACE_TRIES
            if (more > 0) delay((LONGEST_SETTLE_PAUSE_MS shl minOf(more - 1, 10)).coerceAtMost(LostChannels.LONGEST_PAUSE_MS))
            oweList(slug, listReads.get())
        }
    }

    /** Room could not say which channels a refused workspace has: it is asked again with a growing pause, also without a connection. */
    private suspend fun closeUnlisted() = messages.unlisted.map { it.isNotEmpty() }.distinctUntilChanged().collectLatest { isOwed ->
        var pause = FIRST_SETTLE_PAUSE_MS
        while (isOwed) {
            signIns.boundOr(Unit) { messages.closeUnlisted() }
            delay(pause)
            pause = minOf(pause * 2, LONGEST_SETTLE_PAUSE_MS)
        }
    }

    /** Of the refused workspaces that are not open nobody else asks the lists, and what is not sent there waits: at each connect, then with a growing pause. Not those that the server's list of workspaces lacks. */
    private suspend fun askOtherWorkspaces() = keepCollecting {
        combine(listsServed, messages.closedChannels.workspaces, messages.closedChannels.goneWorkspaces, workspaces.current) { served, refused, gone, workspace -> if (served) refused.keys - gone - workspace?.slug else emptySet() }
            .distinctUntilChanged().collectLatest { others ->
                var pause = LostChannels.FIRST_PAUSE_MS
                while (others.isNotEmpty()) {
                    others.forEach { slug -> if (slug != null) readList(slug) }
                    delay(pause)
                    pause = minOf(pause * 2, LostChannels.LONGEST_PAUSE_MS)
                }
            }
    }

    private enum class Repair { NONE, BEHIND }

    /**
     * A feed that lacks messages reads them, at once and then with a growing pause: the connection can
     * outlive a failed read, and nothing else would ask again. One that the server refuses waits for
     * [lostChannels]. One coroutine per channel, so one that cannot be read holds up no other; it waits while
     * nothing is missing, and without a connection, since the next one catches up. The pauses vary, so
     * feeds that failed together do not all ask together, and only [REPAIRS_AT_ONCE] ask at one time. One that is closed with its workspace
     * waits for that (UL-1100).
     */
    private suspend fun repairFeeds() {
        val watched = mutableSetOf<String>()
        val turns = Semaphore(REPAIRS_AT_ONCE)
        messages.behind.collect { channels ->
            for (channelId in channels.filter(watched::add)) {
                scope.launch {
                    combine(connected, messages.behind, messages.closedChannels.closings) { up, behind, _ ->
                        if (up && channelId in behind && messages.closedChannels.workspaceOf(channelId) == null) Repair.BEHIND else Repair.NONE
                    }.distinctUntilChanged().collectLatest { repair ->
                        when (repair) {
                            Repair.NONE -> Unit
                            Repair.BEHIND -> repairFeed(channelId, turns)
                        }
                    }
                }
            }
        }
    }

    /** Until the caller sees that nothing is missing any more, and cancels this. */
    private suspend fun repairFeed(channelId: String, turns: Semaphore) {
        var pause = FIRST_SETTLE_PAUSE_MS
        suspend fun rest() {
            delay(random.nextLong(pause * 3 / 4, pause + 1))
            pause = minOf(pause * 2, LONGEST_SETTLE_PAUSE_MS)
        }
        // The catch-up of the connect has asked just now, for every channel.
        if (channelId in messages.failing.value) rest()
        while (true) {
            if (turns.withPermit { messages.repair(channelId) }) pause = FIRST_SETTLE_PAUSE_MS
            rest()
        }
    }

    /** Each collector is launched once, so a Room read that fails must not be its end. */
    private suspend fun keepCollecting(collect: suspend () -> Unit) {
        var pause = FIRST_SETTLE_PAUSE_MS
        while (true) {
            try {
                return collect()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                delay(pause)
                pause = minOf(pause * 2, LONGEST_SETTLE_PAUSE_MS)
            }
        }
    }

    /** Here and not from a screen: what a drop makes doubtful is doubtful for every channel and every feed. */
    override fun onState(state: ConnectionState) {
        messages.noteConnection(state)
        threads?.noteConnection(state)
        typing?.noteConnection(state)
        if (state != ConnectionState.CONNECTED) missed.value = null
        // Not before the catch-up is over: its lists say who left the workspace. And before [noteRecovery] sees the connection.
        if (state == ConnectionState.CONNECTED) presence?.connected() else presence?.disconnected()
        when (state) {
            // The connect itself: the time of the rows of before runs from here, whatever the catch-up waits for (UL-1122). None of these reads needs it.
            ConnectionState.SYNCING -> {
                pins?.connected()
                saved?.connected()
                mentions?.connected()
                notifications?.connected()
                projectPages?.connected()
                members?.connected()
                shownSlug?.let(::readRight)
                beginConnect(shownSlug)
            }
            ConnectionState.CONNECTED -> Unit
            else -> {
                begun.value = null
                pins?.disconnected()
                saved?.disconnected()
                mentions?.disconnected()
                notifications?.disconnected()
                members?.disconnected()
                conversations.disconnected()
                tasks?.disconnected()
            }
        }
        connected.value = state == ConnectionState.CONNECTED
        listsServed.value = state == ConnectionState.CONNECTED
    }

    /** No step keeps the next ones from running: nobody would make up for them before the next connect. */
    override suspend fun onConnected() {
        var failure: Exception? = null
        suspend fun step(run: suspend () -> Unit) {
            try {
                run()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = failure ?: error
            }
        }
        closingsBefore = messages.closedChannels.workspaceClosings
        step { messages.resumeSending() }
        val before = listReads.get()
        var slug: String? = null
        step { slug = readListOfConnect() }
        val missesList = (answeredReads.value[slug] ?: 0) <= before
        // Another workspace may have been opened meanwhile.
        step { currentSlug()?.takeIf { it != slug }?.let { tasks?.refresh(it) } }
        listsServed.value = true
        // Also when that list could not be read.
        lostChannels.noteConnected()
        step { messages.catchUpAll() }
        step { flushPendingMessages() }
        if (missesList || (messages.failing.value - messages.refused.value).isNotEmpty()) missed.value = slug?.let { Missed(it, before.takeIf { missesList }) }
        failure?.let { throw it }
    }

    /** Channel lists may have changed while away (joined, left, renamed): reads the current one, and says of which workspace. */
    private suspend fun readListOfConnect(): String? {
        val slug = try {
            currentSlug()
        } catch (error: Exception) {
            if (error !is CancellationException && begun.value == null) beginConnect(null)
            // Room could not say which list it is: the reload asks again, with a pause.
            askForList()
            throw error
        }
        // Another workspace may have been opened since: its chats wait for the read below.
        val now = begun.value
        if (now == null) beginConnect(slug) else if (slug != null && slug != now.slug) tasks?.refresh(slug)
        if (slug == null) return null
        coverRequests(listRequests.value)
        readList(slug)
        return slug
    }

    /** What the lists of the workspace [shown] and of the others have is from before this connect (UL-1122). The tasks are read beside the chats, which may take longer than the rows may wait. */
    private fun beginConnect(shown: String?) {
        begun.value = Begun(shown)
        conversations.connected(scope, shown)
        tasks?.connected()
        // It may have become known while this began.
        if (shown != null) tasks?.refresh(shown) else shownSlug?.let(::noteOpened)
    }

    /** Whether the user may create a project in [slug]: no list says it. */
    private fun readRight(slug: String) {
        signIns.current?.let { newProjects?.readRight(Place(it, slug)) }
    }

    /** Nobody knew at the connect that [slug] is on screen, which is said once: its rows have what is left of the time since then. */
    private fun noteOpened(slug: String): Boolean {
        val now = begun.value
        if (now == null || now.slug != null || !begun.compareAndSet(now, Begun(slug))) return false
        conversations.opened(slug)
        tasks?.refresh(slug)
        return true
    }

    /** An event belongs to the account of its connection, and may still be in hand when that changes. */
    override suspend fun onEvent(name: String, payload: JsonElement?) = signIns.bound { apply(name, payload) }

    /** At once, before any lock: a leave that is on its way is told (UL-938). */
    private fun noteChannelEvent(name: String, data: JsonObject) {
        if (name == CHANNEL_REMOVED) return
        if (name == PROJECT_ADDED) projectsJoined.incrementAndGet()
        val id = text(data, "channelId") ?: ((data["message"] ?: data["reply"] ?: data["pin"]) as? JsonObject)?.let { text(it, "channelId") } ?: return
        (if (name in LIST_EVENTS) channelNotices else channelEvents).merge(id.lowercase(), 1, Int::plus)
    }

    /**
     * How often an event said that a list changed around the channel, or that the user came into a project, whose
     * channels it does not name. The list read for the former may fail, and none is read for the latter
     * ([PROJECT_ADDED]): `LostChannels` asks again. The pushes of its messages count here too. A leave does not count
     * any of these, see [LIST_EVENTS] and [ConversationRepository.pushes].
     */
    internal fun notices(channelId: String): Int =
        (channelNotices[channelId.lowercase()] ?: 0) + projectsJoined.get() + conversations.pushes(channelId)

    private suspend fun SignedIn.apply(name: String, payload: JsonElement?) {
        val data = payload as? JsonObject ?: return
        noteChannelEvent(name, data)
        when (name) {
            MESSAGE_NEW -> data["message"]?.let { element ->
                // First: whatever becomes of the message here, its author has written it.
                (element as? JsonObject)?.let { typing?.wrote(uuid(it, "channelId") ?: return@let, uuid(it, "authorId") ?: return@let) }
                val message = decodeMessage(element)
                val seq = message.seq.toLongOrNull() ?: return@let
                val channelId = message.channelId.toString()
                beforeLive(channelId) { applyMessageCounter(channelId, seq, message.authorId.toString()) }
                messages.receiveLive(LiveMessageKind.NEW, message)
            }
            MESSAGE_UPDATED, MESSAGE_DELETED -> {
                (data["message"] as? JsonObject)?.let {
                    val decoded = runCatching { decodeMessage(it) }
                    // First: Room may fail below, and neither the pins nor the saved messages are in it.
                    decoded.getOrNull()?.let { message ->
                        pins?.applyMessage(message)
                        saved?.applyMessage(message)
                        mentions?.applyMessage(message)
                    }
                    // An edit can remove a mention and a deletion always does: the list has the count. One
                    // more doubt, so that edits without end are no requests without end.
                    uuid(it, "channelId")?.let { id -> write { conversations.doubtCount(id) } }
                    val message = decoded.getOrThrow()
                    val kind = if (name == MESSAGE_UPDATED) LiveMessageKind.UPDATED else LiveMessageKind.DELETED
                    val seq = message.seq.toLongOrNull()
                    if (kind == LiveMessageKind.DELETED && seq != null) {
                        val channelId = message.channelId.toString()
                        beforeLive(channelId) { write { conversations.applyDeleted(channelId, seq) } }
                    }
                    messages.receiveLive(kind, message)
                }
            }
            READ_UPDATED -> {
                val channelId = text(data, "channelId") ?: return
                val seq = text(data, "lastReadSeq")?.toLongOrNull() ?: return
                val read = WaitingRead(seq, number(data, "unreadCount"), number(data, "mentionCount"))
                orDoubt(channelId) { applyReadCounter(channelId, read) }
            }
            MENTION_NEW -> {
                val channelId = text(data, "channelId") ?: return
                val seq = text(data, "seq")?.toLongOrNull() ?: return
                orDoubt(channelId) { applyMentionCounter(channelId, seq, text(data, "authorId").orEmpty()) }
            }
            FILE_READY -> {
                val channelId = uuid(data, "channelId") ?: return
                val messageId = uuid(data, "messageId") ?: return
                val fileId = uuid(data, "fileId") ?: return
                when (text(data, "status")) {
                    "READY" -> {
                        val width = number(data, "width")?.takeIf { it > 0 } ?: return
                        val height = number(data, "height")?.takeIf { it > 0 } ?: return
                        messages.applyFileReady(channelId, messageId, fileId, "READY", width, height)
                    }
                    "REJECTED" -> messages.applyFileReady(channelId, messageId, fileId, "REJECTED")
                }
            }
            REACTION_CHANGED -> reactionChange(data)?.let { messages.applyReaction(it) }
            PIN_ADDED -> pinAdded(data)?.let { pins?.applyAdded(it) }
            PIN_REMOVED -> pins?.applyRemoved(uuid(data, "channelId") ?: return, uuid(data, "messageId") ?: return)
            // No message of the channel: it counts nowhere, and waits for nothing that those wait for.
            THREAD_REPLY_NEW, THREAD_REPLY_UPDATED, THREAD_REPLY_DELETED -> threadChange(data, isNew = name == THREAD_REPLY_NEW)?.let { change ->
                if (name != THREAD_REPLY_NEW) mentions?.applyReply(change.reply)
                threads?.apply(change)
            }
            CHANNEL_REMOVED -> {
                val ids = (data["channelIds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: return
                var failure: Exception? = null
                // Each on its own: one that fails keeps nothing else on the device.
                suspend fun done(removal: suspend () -> Unit): Boolean = try {
                    removal()
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure = failure ?: error
                    false
                }
                counting {
                    val noted = signIns.currentId?.let { removals.note(it, ids) }.orEmpty()
                    uploads?.removeChannels(ids)
                    // First the rows: what is in the threads is told in the same step, see [LostTexts].
                    val emptied = ids.filter { id -> done { messages.removeChannels(listOf(id)) } }
                    ids.forEach { threadWork?.removeChannel(it) }
                    if (done { conversations.removeChannels(ids) }) {
                        noted.filter { note -> emptied.any { it.equals(note.channelId, ignoreCase = true) } }.forEach(removals::finish)
                    }
                    forgetWaiting(ids)
                }
                // A list read before the removal may still be on its way and bring the channel back.
                askForList()
                failure?.let { throw it }
            }
            PRESENCE_CHANGED -> {
                val userId = uuid(data, "userId") ?: return
                // A status of a newer server does not say "online".
                presence?.apply(userId, isOnline = (text(data, "status") ?: return) == ONLINE)
            }
            // Of every workspace. One that cannot be read still says that something has come.
            NOTIFICATION_NEW -> notifications?.heardNew(
                runCatching { Serializer.kotlinxSerializationJson.decodeFromJsonElement(NotificationList200ResponseItemsInner.serializer(), data.getValue("notification")) }.getOrNull(),
            )
            NOTIFICATION_READ -> {
                uuid(data, "id")?.let { return notifications?.heardRead(it) ?: Unit }
                val upTo = text(data, "upTo")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return
                notifications?.heardReadAll(upTo.toEpochMilli())
            }
            TypingRepository.TYPING -> typing?.heard(uuid(data, "channelId") ?: return, uuid(data, "userId") ?: return)
            TASK_CREATED, TASK_UPDATED -> {
                val slug = text(data, "workspaceSlug") ?: return
                val task = data["task"] as? JsonObject ?: return
                val key = text(task, "key") ?: return
                val projectKey = text(task, "projectKey") ?: return
                val plaque = plaque(task)
                val version = number(data, "version")
                val source = if (name == TASK_CREATED) MessageRef(uuid(data, "channelId") ?: return, uuid(data, "messageId") ?: return) else null
                // Of any workspace: the rows of all of them count as current while the connection is up.
                if (plaque != null && version != null) {
                    write { if (source != null) messages.plaques.hearCreated(slug, source, plaque, version) else messages.plaques.hearUpdated(slug, plaque, version) }
                }
                // The account may have changed while the workspace was asked for.
                if (slug == currentSlug()) write { tasks?.taskUpdated(slug, projectKey, key) }
            }
            PROJECT_ADDED, PROJECT_REMOVED -> {
                val slug = (data["workspaceSlug"] as? JsonPrimitive)?.contentOrNull ?: return
                val projectKey = (data["projectKey"] as? JsonPrimitive)?.contentOrNull ?: return
                write { messages.plaques.run { if (name == PROJECT_ADDED) regain(slug) else lose(slug, projectKey.uppercase()) } }
                // Also of a workspace that is not open: something may still wait to be sent there (UL-1095).
                if (name == PROJECT_REMOVED) write { tasks?.projectRemoved(slug, projectKey) }
                if (slug == currentSlug()) {
                    askForList()
                    if (name == PROJECT_ADDED) write { tasks?.projectAdded(slug, projectKey) }
                }
                if (name == PROJECT_ADDED) write { projectPages?.changed(slug, projectKey.uppercase()) }
            }
            // The user's role in a project, or in the workspace: what they may do there is read again, and nothing is taken from the event (UL-631).
            PROJECT_CHANGED, WORKSPACE_CHANGED -> {
                val slug = text(data, "workspaceSlug") ?: return
                val projectKey = text(data, "projectKey")?.uppercase()
                if (name == PROJECT_CHANGED && projectKey == null) return
                write {
                    projectPages?.changed(slug, projectKey.takeIf { name == PROJECT_CHANGED })
                    if (name == WORKSPACE_CHANGED) members?.changed(slug)
                }
                if (slug != currentSlug()) return
                if (name == WORKSPACE_CHANGED) write { readRight(slug) }
                askForList()
            }
            DIRECT_MESSAGES_CHANGED, CHANNEL_CHANGED, CHANNEL_UPDATED -> {
                // The user's role there, or the channel itself: what of it was refused may be let in now.
                uuid(data, "channelId")?.let { messages.closedChannels.renew(it, isEvent = true) }
                val slug = (data["workspaceSlug"] as? JsonPrimitive)?.contentOrNull ?: return
                // Only the shown workspace's list is kept fresh; another one is read when opened.
                if (slug == currentSlug()) askForList()
            }
        }
    }

    /**
     * What tells one membership of a channel from the next on this device: a removal, a list that has the
     * channel again, any answer about it or a list that still has it ([ChannelAccess]), its live events, and what the user
     * wrote or attached. The server sends no event for a return.
     */
    data class Membership(val removals: Int, val listings: Int, val accesses: Int, val events: Int, val writings: Int, val uploads: Set<String>) {
        /** Whether there is no sign of a return since [earlier]: at most removals, as the leave's own event is one. */
        fun hasNoSignOfReturnSince(earlier: Membership): Boolean =
            accesses == earlier.accesses && events == earlier.events && listings == earlier.listings && writings == earlier.writings && earlier.uploads.containsAll(uploads)
    }

    fun membership(channelId: String) = Membership(
        messages.removals(channelId),
        conversations.listings(channelId),
        conversations.accesses(channelId),
        channelEvents[channelId.lowercase()] ?: 0,
        messages.writings(channelId),
        uploads?.of(channelId).orEmpty().mapTo(mutableSetOf()) { it.id },
    )

    /** Why [removeMembership] is asked for: the server said that the user is out, and */
    enum class RemovalCause {
        /** nobody was told of it ([LostChannels]): "not found", which also repeats a removal that was not done. */
        LOSS,

        /** the same, but the channel refused the user, which repeats none. */
        REFUSAL,

        /** the user has asked to leave, but the server did not confirm that: it may be a loss of before. */
        LEAVE,

        /** it took the user's leave (a 204). */
        CONFIRMED_LEAVE,
    }

    enum class RemovalResult {
        /** It was not as asked, or could not be noted. */
        NOTHING_DELETED,

        /** A loss: no more went than was named, and the chat stays open with the rest. */
        CHAT_STAYS,

        /** A leave: everything went, and the chat closes. */
        CHAT_CLOSES,
    }

    /**
     * Does what [CHANNEL_REMOVED] does when the server said that the user is out, and closes the chat of a leave, but
     * only when [isLeft] says so of the membership of that moment: nothing is deleted otherwise.
     * See [MessageRepository.leaveChannel]; the lists and the events wait meanwhile too. Throws when the rows could
     * not be deleted; they are all there then, and noted for [LostChannels].
     *
     * One step, so that nothing falls between a decision and its deletion (UL-889):
     * - [isAsNoted], [isLeft] and the note of this deletion are under the lock of the notes. A leave that begins at that
     *   moment is noted before, and [isAsNoted] tells, or after, and its note is not this one's.
     * - What goes is what was there then. A repeated deletion takes the same ([PendingRemovals.Note.only]) if nobody
     *   told the user of the loss, and does not begin before that is on the disk: nothing is deleted when it does not get
     *   there. A confirmed leave takes everything, whatever was named before it.
     * - Any other leave is a loss when the channel is known as lost at that moment, see [noteFor]. With nothing on the
     *   device the chat closes all the same, unless something is written or attached meanwhile.
     * - Files go once Room has committed. Those of a chat that closes go first: the user is out for certain, and nothing
     *   more is sent.
     */
    suspend fun removeMembership(
        channelId: String,
        cause: RemovalCause,
        isAsNoted: () -> Boolean = { true },
        isLeft: (Membership) -> Boolean,
    ): RemovalResult = signIns.bound {
        // What comes after this is a change that [isLeft] sees.
        val closesEmpty = cause == RemovalCause.LEAVE && isEmptied(channelId)
        val isLeave = cause == RemovalCause.LEAVE || cause == RemovalCause.CONFIRMED_LEAVE
        var closesChat = isLeave
        var removed = false
        counting {
            lateinit var note: PendingRemovals.Note
            var files = emptySet<String>()
            var replies = emptySet<String>()
            var writings = 0
            // Once the rows are gone, and in one step with what is attached. A leave that takes everything closes in any case.
            fun closes(): Boolean {
                if (closesChat && note.only != null) closesChat = messages.writings(channelId) == writings && uploads?.closeIfEmpty(channelId) != false
                return closesChat
            }
            removed = messages.leaveChannel(channelId, ::closes) { unsent, delete ->
                // Compared with every lock in hand: from here on nothing waits but Room's own transaction.
                conversations.removeChannels(
                    listOf(channelId),
                    confirm = {
                        synchronized(removals) {
                            val now = membership(channelId)
                            if (!isAsNoted() || !isLeft(now)) return@removeChannels false
                            note = noteFor(cause, channelId, there = unsent + now.uploads + threadWork.of(channelId).names) ?: return@removeChannels false
                            writings = now.writings
                            if (cause == RemovalCause.LEAVE) closesChat = note.only == null || closesEmpty
                            files = note.only?.intersect(now.uploads) ?: now.uploads
                            replies = note.only ?: threadWork.of(channelId).names
                        }
                        if (closesChat) uploads?.removeAll(channelId, files)
                        true
                    },
                    deleteRows = { delete(note.only) },
                )
            }
            if (removed) {
                // Before the note is done: else a process that ends here would leave them to the next one.
                threadWork?.removeChannel(channelId, only = replies.takeUnless { closesChat && note.only == null })
                removals.finish(note)
                forgetWaiting(listOf(channelId))
                // Attached during the deletion, in a chat that closes; from here on nothing is. In one that stays open it
                // was no part of the answer, and stays: the server refuses it, and the composer says so.
                if (closesChat && note.only == null) uploads?.removeChannels(listOf(channelId)) else uploads?.removeAll(channelId, files)
            }
        }
        // [LostChannels] asks once for all it removes.
        if (removed && isLeave) askForList()
        if (!removed) RemovalResult.NOTHING_DELETED else if (closesChat) RemovalResult.CHAT_CLOSES else RemovalResult.CHAT_STAYS
    }

    /**
     * What a deletion may take, as its note: [PendingRemovals.Note.only], null for everything. Null when it may take
     * nothing. The only place that decides it, with the notes' lock. A note may outlive its removal, since the disk can miss
     * its end, so one without names counts only for those who had that right before there were names:
     *
     * | [cause] | no note | names | without names |
     * |---|---|---|---|
     * | [RemovalCause.LOSS] | nothing newer than a removal that is done, else names what is [there] | the names | everything: repeats that removal (UL-902, UL-941) |
     * | [RemovalCause.REFUSAL] | the same | the names | nothing |
     * | [RemovalCause.LEAVE] | nothing newer than a removal that is done, else everything | the names | everything |
     * | [RemovalCause.CONFIRMED_LEAVE] | everything | everything | everything |
     */
    private fun noteFor(cause: RemovalCause, channelId: String, there: Set<String>): PendingRemovals.Note? {
        val signInId = signIns.currentId.orEmpty()
        val noted = removals.of(channelId)?.takeIf { it.signInId == signInId }
        val nothingNewer = emptySet<String>().takeIf { conversations.isRemoved(channelId) }
        fun note(only: Set<String>?) = removals.note(signInId, listOf(channelId), only).single()
        // Asked about although it is removed: it was refused once more since, and that is no loss of what came after the removal (UL-1083).
        fun named() = removals.noteOnDisk(signInId, channelId, nothingNewer ?: there)
        return when (cause) {
            RemovalCause.LOSS -> noted ?: named()
            RemovalCause.REFUSAL -> if (noted == null) named() else noted.takeIf { it.only != null }
            RemovalCause.LEAVE -> noted ?: note(only = nothingNewer)
            RemovalCause.CONFIRMED_LEAVE -> noted?.takeIf { it.only == null } ?: note(only = null)
        }
    }

    /** The server cannot be asked under the lock of this call: beside it. */
    override suspend fun onStart() = lostChannels.ask()

    /** See [PendingRemovals.hold]. Without the sign-in lock, which may be held for long: a note of an ended sign-in does nothing. */
    fun holdRemoval(work: SignedIn, channelId: String): PendingRemovals.Note =
        removals.hold(channelId, isDone = { conversations.isRemoved(channelId) }) {
            val signInId = signIns.currentId.orEmpty()
            // The id is the one of [work] then.
            work.ensureCurrent()
            signInId
        }

    /** See [PendingRemovals.release]. Nobody asked about the channel while the leave was out: if it was refused meanwhile, that is owed. */
    fun releaseRemoval(note: PendingRemovals.Note, open: Boolean) {
        removals.release(note, open)
        if (note.channelId.lowercase() in messages.closedChannels.refused) lostChannels.ask()
    }

    /** The channel was removed from the device, all of it, and nothing has had it since: what is there came later. */
    fun isDone(channelId: String): Boolean = conversations.isRemoved(channelId) && removals.of(channelId) == null

    /** Whether nothing of the channel is on the device, once a removal that is being handled is through. */
    suspend fun isEmptied(channelId: String): Boolean = signIns.bound {
        var emptied = false
        counting {
            emptied = conversations.observeListed(channelId).first() == null && !messages.hasStored(channelId) &&
                uploads?.of(channelId).isNullOrEmpty() && threadWork.of(channelId).names.isEmpty()
        }
        emptied
    }

    /** Under [pendingLock]. */
    private fun forgetWaiting(ids: List<String>) {
        pendingMessages.removeAll { waiting -> ids.any { it.equals(waiting.channelId, ignoreCase = true) } }
        pendingReads.keys.removeAll { waiting -> ids.any { it.equals(waiting, ignoreCase = true) } }
    }

    /** The counts take an event before the feed does. When they fail the feed never hears of it. */
    private suspend fun SignedIn.beforeLive(channelId: String, count: suspend () -> Unit) {
        try {
            orDoubt(channelId, count)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            messages.doubt(channelId)
            throw error
        }
    }

    /** An event that [count] could not take is not told again: the list has to say what it changed. */
    private suspend fun SignedIn.orDoubt(channelId: String, count: suspend () -> Unit) {
        try {
            count()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            write { conversations.doubtCount(channelId) }
            throw error
        }
    }

    internal suspend fun currentSlug(): String? = workspaces.current.first()?.slug

    /**
     * One list reload for a doubtful count or a failed read, after a pause that collects what else comes. The pause
     * starts at once and never restarts, so steady traffic cannot postpone the reload; it doubles
     * while doubts keep coming, so a busy channel is no request loop.
     */
    private suspend fun settleCounts() {
        var pause = FIRST_SETTLE_PAUSE_MS
        var asked = false
        while (true) {
            if (!asked) settlements.receive()
            delay(pause)
            settlements.tryReceive()
            // Any other reload may have settled it meanwhile.
            try {
                val slug = currentSlug()
                if (slug != null && owesList(slug)) askForList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Room could not say: the question stays, after the next and longer pause.
                settlements.trySend(Unit)
            }
            asked = withTimeoutOrNull(SETTLE_BACKOFF_WINDOW_MS) { settlements.receive() } != null
            pause = if (asked) minOf(pause * 2, LONGEST_SETTLE_PAUSE_MS) else FIRST_SETTLE_PAUSE_MS
        }
    }

    /** A failed read or a doubtful count waits for a list of [slug]. Not of a workspace that the server's list of all lacks: [followRefusedWorkspaces] owes it again once that has it. */
    private suspend fun owesList(slug: String): Boolean =
        slug !in messages.closedChannels.goneWorkspaces.value && (owedLists.containsKey(slug) || conversations.needsSettling(slug))

    internal fun askForList() = listRequests.update { it + 1 }

    /** The read that begins now, or that nobody needs, is for the first [requests] of [listRequests]. */
    private fun coverRequests(requests: Long) = coveredRequests.update { maxOf(it, requests) }

    private suspend fun refreshCurrentList() {
        val asked = listRequests.value
        try {
            signIns.bound {
                val slug = currentSlug() ?: return@bound coverRequests(asked)
                // The connection may be lost since: the request waits for the next one, whose read may have covered it already.
                if (!listsServed.value || coveredRequests.value >= asked) return@bound
                coverRequests(listRequests.value)
                if (readList(slug)) flushPendingMessages()
            }
        } catch (_: SignInChangedException) {
            coverRequests(asked)
        }
    }

    /**
     * A read that fails is owed: nobody else may ask again, since the connection can outlive a
     * timeout. [settleCounts] repeats it, with the same growing pause whatever the failure was.
     */
    private suspend fun readList(slug: String): Boolean {
        val read = listReads.incrementAndGet()
        val closings = messages.closedChannels.closingsOf(slug)
        return try {
            conversations.refresh(slug)
            answeredReads.update { it + (slug to maxOf(it[slug] ?: 0, read)) }
            owedLists.computeIfPresent(slug) { _, owed -> owed.takeIf { it >= read } }
            // The workspace was refused while the list was out: only one that is asked for now opens it (UL-1100). Not when it was open meanwhile and
            // closed again: [followRefusedWorkspaces] and [askOtherWorkspaces] count that.
            if (messages.closedChannels.let { it.isRefusedWorkspace(slug) && it.closingsOf(slug) == closings }) oweList(slug, read)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SignInChangedException) {
            // Nobody is left to owe it to.
            false
        } catch (_: Exception) {
            oweList(slug, read)
            false
        }
    }

    private fun oweList(slug: String, read: Long) {
        owedLists.merge(slug, read, ::maxOf)
        settlements.trySend(Unit)
    }

    /** What changes the counts or waits to: never in between the parts of an account's purge. */
    private suspend fun SignedIn.counting(apply: suspend () -> Unit) = write { pendingLock.withLock { apply() } }

    /**
     * Counts a live message once the profile says whether it is the user's own. Until then the event
     * waits rather than guessing. The user's own waits for a read of its channel that waits, see [flushPendingLocked].
     */
    private suspend fun SignedIn.applyMessageCounter(channelId: String, seq: Long, authorId: String) {
        counting {
            val userId = userId()
            val own = authorId.equals(userId, ignoreCase = true)
            if (userId != null && !(own && channelId in pendingReads)) {
                conversations.applyMessage(channelId, seq, own)
                return@counting
            }
            wait(PendingMessage(channelId, seq, authorId))
        }
    }

    /** A mention implies its foreign message; both facts are replayed together once the row exists. */
    private suspend fun SignedIn.applyMentionCounter(channelId: String, seq: Long, authorId: String) {
        counting {
            if (userId() != null) {
                conversations.applyMention(channelId, seq)
                return@counting
            }
            wait(PendingMessage(channelId, seq, authorId, mention = true))
        }
    }

    /** Under [pendingLock]. */
    private fun wait(message: PendingMessage) {
        pendingMessages += message
        if (pendingMessages.size > PENDING_LIMIT) {
            pendingMessages.remove(pendingMessages.first())
            pendingDropped = true
        }
    }

    /** A read on another device; one whose list row is still loading waits for it. */
    private suspend fun SignedIn.applyReadCounter(channelId: String, read: WaitingRead) {
        counting {
            if (conversations.observeUnread(channelId).first() != null) {
                conversations.applyRead(channelId, read.seq, read.unreadCount, read.mentionCount)
                return@counting
            }
            val furthest = pendingReads[channelId]
            if (furthest == null && pendingReads.size >= PENDING_LIMIT) return@counting
            if (furthest == null || read.seq > furthest.seq) pendingReads[channelId] = read
        }
    }

    /** The collector may not have delivered the already cached profile yet: Room is asked too. */
    private suspend fun userId(): String? =
        currentUserId ?: messages.observeCurrentUserId().first()?.also { currentUserId = it }

    private suspend fun flushPendingMessages() = signIns.boundOr(Unit) {
        counting {
            // Whose read it is needs no profile.
            if (pendingReads.isNotEmpty()) replaying { flushPendingReads() }
            if (pendingMessages.isNotEmpty()) userId()?.let { replayPending(it) }
        }
    }

    /**
     * Under [pendingLock]. A replay that fails keeps what is waiting, which may be applied twice, and
     * must not end the caller: those are the only readers of their signals. The next list read tries again.
     */
    private suspend fun replaying(replay: suspend () -> Unit) {
        try {
            replay()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentSlug()?.let { oweList(it, listReads.get()) }
        }
    }

    private suspend fun replayPending(userId: String) = replaying { flushPendingLocked(userId) }

    /** Under [pendingLock]: the reads whose channel is listed by now. */
    private suspend fun flushPendingReads() {
        if (pendingReads.isEmpty()) return
        val counted = conversations.countedChannels()
        for ((channelId, read) in pendingReads.filterKeys { it in counted }) {
            try {
                conversations.applyRead(channelId, read.seq, read.unreadCount, read.mentionCount)
                pendingReads -= channelId
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // It goes on waiting and holds up no other channel; its count is in doubt now, and the list read for that tries again.
            }
        }
    }

    /**
     * Under [pendingLock]. The reads first: an own message moves the pointer only from where it is by now,
     * so it stays as long as a read of its channel waits. A foreign one counts the same before and after it.
     */
    private suspend fun flushPendingLocked(userId: String) {
        if (pendingDropped) {
            pendingDropped = false
            askForList()
        }
        flushPendingReads()
        val held = mutableListOf<PendingMessage>()
        for (waiting in pendingMessages) {
            val own = userId.equals(waiting.authorId, ignoreCase = true)
            when {
                waiting.mention -> conversations.applyMention(waiting.channelId, waiting.seq)
                own && waiting.channelId in pendingReads -> held += waiting
                else -> conversations.applyMessage(waiting.channelId, waiting.seq, own)
            }
        }
        pendingMessages.clear()
        pendingMessages += held
    }

    override suspend fun onSignOut() {
        currentUserId = null
        lostChannels.reset()
        owedLists.clear()
        pendingLock.withLock {
            pendingMessages.clear()
            pendingDropped = false
            pendingReads.clear()
        }
    }

    companion object {
        /** See [followRefusedWorkspaces]. */
        private const val WORKSPACE_TRIES = 3
        const val MESSAGE_NEW = "message:new"
        const val MESSAGE_UPDATED = "message:updated"
        const val MESSAGE_DELETED = "message:deleted"
        const val CHANNEL_REMOVED = "channel:removed"
        const val DIRECT_MESSAGES_CHANGED = "direct-messages:changed"
        const val CHANNEL_CHANGED = "channel:changed"
        const val CHANNEL_UPDATED = "channel:updated"
        const val READ_UPDATED = "read:updated"
        const val MENTION_NEW = "mention:new"
        const val FILE_READY = "file:ready"
        const val REACTION_CHANGED = "reaction:changed"
        const val PROJECT_ADDED = "project:added"
        const val PROJECT_REMOVED = "project:removed"
        const val PROJECT_CHANGED = "project:changed"
        const val WORKSPACE_CHANGED = "workspace:changed"
        const val TASK_CREATED = "task:created"
        const val TASK_UPDATED = "task:updated"
        const val PRESENCE_CHANGED = "presence:changed"
        private const val ONLINE = "online"
        const val PIN_ADDED = "pin:added"
        const val PIN_REMOVED = "pin:removed"
        const val NOTIFICATION_NEW = "notification:new"
        const val NOTIFICATION_READ = "notification:read"
        const val THREAD_REPLY_NEW = "thread:reply:new"
        const val THREAD_REPLY_UPDATED = "thread:reply:updated"
        const val THREAD_REPLY_DELETED = "thread:reply:deleted"

        /** They say that a list changed, also to somebody who is not in the channel. */
        private val LIST_EVENTS = setOf(DIRECT_MESSAGES_CHANGED, CHANNEL_CHANGED, CHANNEL_UPDATED)
        private const val PENDING_LIMIT = 500

        internal const val FIRST_SETTLE_PAUSE_MS = 2_000L
        internal const val LONGEST_SETTLE_PAUSE_MS = 60_000L

        /** Feeds that are read at one time to make up for what they lack. */
        internal const val REPAIRS_AT_ONCE = 4

        /** Doubts again within this time after a settling reload double the pause before the next one. */
        private const val SETTLE_BACKOFF_WINDOW_MS = 120_000L

        private fun text(data: JsonObject, key: String): String? = (data[key] as? JsonPrimitive)?.contentOrNull

        private fun number(data: JsonObject, key: String): Int? = text(data, key)?.toIntOrNull()

        private fun uuid(data: JsonObject, key: String): String? = text(data, key)?.let { value ->
            try {
                java.util.UUID.fromString(value).toString()
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun plaque(task: JsonObject): MessageTask? = MessageTask(
            key = text(task, "key")?.uppercase() ?: return null,
            projectKey = text(task, "projectKey")?.uppercase() ?: return null,
            title = text(task, "title") ?: return null,
            status = text(task, "status") ?: return null,
        )

        /** Null when anything of it is missing: half of a change would show wrong chips. */
        private fun reactionChange(data: JsonObject): ReactionChange? {
            val counts = (data["reactions"] as? JsonArray ?: return null).map { element ->
                val chip = element as? JsonObject ?: return null
                ReactionCount(text(chip, "emoji") ?: return null, number(chip, "count") ?: return null)
            }
            return ReactionChange(
                channelId = uuid(data, "channelId") ?: return null,
                messageId = uuid(data, "messageId") ?: return null,
                actorId = text(data, "actorId") ?: return null,
                emoji = text(data, "emoji") ?: return null,
                actorReacted = (data["actorReacted"] as? JsonPrimitive)?.booleanOrNull ?: return null,
                counts = counts.filter { it.count > 0 },
            )
        }

        /** `{ pin }`; null for a payload of another shape. */
        private fun pinAdded(data: JsonObject): PinsList200ResponsePinsInner? = try {
            data["pin"]?.let { Serializer.kotlinxSerializationJson.decodeFromJsonElement(PinsList200ResponsePinsInner.serializer(), it) }
        } catch (_: IllegalArgumentException) {
            null
        }

        /** `{ reply, thread }` of a new reply, `{ reply }` of a changed one. Null for a payload of another shape. */
        private fun threadChange(data: JsonObject, isNew: Boolean): ThreadChange? = try {
            val json = Serializer.kotlinxSerializationJson
            data["reply"]?.let { reply ->
                ThreadChange(
                    json.decodeFromJsonElement(ThreadsList200ResponseRepliesInner.serializer(), reply),
                    data["thread"]?.takeIf { isNew }?.let { json.decodeFromJsonElement(MessagesList200ResponseMessagesInnerThread.serializer(), it) },
                )
            }
        } catch (_: IllegalArgumentException) {
            null
        }

        /** `MessageResponse`, read with the generated client's JSON setup (UUID, dates). */
        fun decodeMessage(element: JsonElement): MessagesList200ResponseMessagesInner {
            fun read(from: JsonElement) = Serializer.kotlinxSerializationJson.decodeFromJsonElement(MessagesList200ResponseMessagesInner.serializer(), from)
            return try {
                read(element)
            } catch (failure: RuntimeException) {
                // A date that cannot be read is no IllegalArgumentException. Without the quoted message (UL-608) the rest still counts.
                val message = element as? JsonObject
                if (message == null || "forwarded" !in message) throw failure
                read(JsonObject(message - "forwarded"))
            }
        }
    }
}

package app.mobile.ui.feed

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.TokenStore
import app.mobile.chats.ChangeResult
import app.mobile.chats.ConversationRepository
import app.mobile.chats.HistoryWindow
import app.mobile.chats.LiveMessage
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.chats.SeqRange
import app.mobile.chats.WindowChangeResult
import app.mobile.data.Clock
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

/** One message as the feed shows it. [authorName] is null when the author is not a member any more. */
data class FeedItem(
    val authorId: String,
    val clientMsgId: String,
    val authorName: String?,
    val body: String,
    val createdAt: Long,
    val edited: Boolean,
    val deleted: Boolean,
    val deletedByModerator: Boolean,
    val status: MessageStatus,
    /** The channel sequence number; null while the message is only in the outbox. */
    val seq: Long?,
    /** Written by the signed-in user. */
    val own: Boolean = false,
) {
    /** Stable across the local copy and the server's: (author, clientMsgId). */
    val key: String get() = "$authorId:$clientMsgId"

    /** The menu's edit (UL-519): the user's own message, on the server, not deleted. */
    val canEdit: Boolean get() = own && status == MessageStatus.SENT && !deleted

    /** Delete also takes back a message that never went out. */
    val canDelete: Boolean get() = own && !deleted && status != MessageStatus.PENDING
}

/** Why the last edit or delete did not go through (UL-519); shown once, then cleared. */
enum class FeedNotice { EDIT_CONFLICT, FORBIDDEN, GONE, OFFLINE, UNAVAILABLE }

/**
 * A channel's feed (UL-517), one view model per open channel ([open]). Room holds only the newest
 * gapless run. A detached history window (UL-780) lives in memory: live messages below it are
 * counted, paging down joins it into Room when the two runs touch, and the newest navigation owns
 * the answer through a generation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FeedViewModel @Inject constructor(
    private val messages: MessageRepository,
    workspaces: WorkspaceRepository,
    realtime: Realtime,
    private val conversations: ConversationRepository,
    private val tokens: TokenStore,
    private val clock: Clock,
) : ViewModel() {
    /** The live connection (UL-518): new messages arrive through it while CONNECTED. */
    val connection: StateFlow<ConnectionState> = realtime.state

    /** Same across rotation, new after process death: saved feed tokens must not outlive it. */
    val restorationId: String = UUID.randomUUID().toString()

    private val channel = MutableStateFlow<String?>(null)
    private val slug = workspaces.current.map { it?.slug }.distinctUntilChanged()

    private val names = slug.flatMapLatest { current -> current?.let(messages::observeMemberNames) ?: flowOf(emptyMap()) }

    private val windowState = MutableStateFlow<HistoryWindow?>(null)

    /** Oldest first; null until the feed answers. A window replaces Room's run while it is detached. */
    val items: StateFlow<List<FeedItem>?> = channel
        .flatMapLatest { id ->
            if (id == null) {
                flowOf(null)
            } else {
                combine(messages.observe(id), names, messages.observeCurrentUserId(), windowState) { rows, authors, me, window ->
                    (window?.messages ?: rows).map { it.toItem(authors, me) }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val roomHasMoreBefore = channel
        .flatMapLatest { id -> id?.let(messages::observeHasMoreBefore) ?: flowOf(false) }

    val hasMoreBefore: StateFlow<Boolean> = combine(roomHasMoreBefore, windowState) { room, window ->
        window?.hasMoreBefore ?: room
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Newer messages exist below the shown window. False for Room's newest run. */
    val hasMoreAfter: StateFlow<Boolean> = windowState
        .map { it?.hasMoreAfter ?: false }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Whether the feed currently shows a detached window rather than Room's run. */
    val windowActive: StateFlow<Boolean> = windowState
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val refreshingState = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = refreshingState.asStateFlow()

    private val loadingOlderState = MutableStateFlow(false)
    val loadingOlder: StateFlow<Boolean> = loadingOlderState.asStateFlow()

    private val loadingNewerState = MutableStateFlow(false)
    val loadingNewer: StateFlow<Boolean> = loadingNewerState.asStateFlow()

    private val newerFailedState = MutableStateFlow(false)

    /** The last page toward the end failed; the window's retry control asks for it again. */
    val newerFailed: StateFlow<Boolean> = newerFailedState.asStateFlow()

    private val syncFailedState = MutableStateFlow(false)

    /** The last read failed: what shows is what was stored. */
    val syncFailed: StateFlow<Boolean> = syncFailedState.asStateFlow()

    private val editingState = MutableStateFlow<FeedItem?>(null)

    /** The message being edited in the composer, or null. */
    val editing: StateFlow<FeedItem?> = editingState.asStateFlow()

    private val noticeState = MutableStateFlow<FeedNotice?>(null)
    val notice: StateFlow<FeedNotice?> = noticeState.asStateFlow()

    private val firstUnreadSeqState = MutableStateFlow<Long?>(null)

    /** The first unread seq frozen when the channel opened; the divider uses it for the session. */
    val firstUnreadSeq: StateFlow<Long?> = firstUnreadSeqState.asStateFlow()

    private val newBelowCountState = MutableStateFlow(0)

    /** Live messages counted below a detached window, and kept when it joins Room's run. */
    val newBelowCount: StateFlow<Int> = newBelowCountState.asStateFlow()

    private val jumpSeqState = MutableStateFlow<Long?>(null)

    /** Where the newest navigation wants the list, or null for the end. */
    val jumpSeq: StateFlow<Long?> = jumpSeqState.asStateFlow()

    private val jumpTokenState = MutableStateFlow(0)

    /** Changes whenever [jumpSeq] is a new navigation instruction, even to the same seq. */
    val jumpToken: StateFlow<Int> = jumpTokenState.asStateFlow()

    private val historyTokenState = MutableStateFlow(0)

    /** Changes when a window load or page changes where the unread/new-below baseline lies. */
    val historyToken: StateFlow<Int> = historyTokenState.asStateFlow()

    private val ownSendTokenState = MutableStateFlow(0)

    /** An own send in Room's run returns the list to the end without a fresh navigation. */
    val ownSendToken: StateFlow<Int> = ownSendTokenState.asStateFlow()

    private val navigationLoadingState = MutableStateFlow(false)

    /** A window load or jump is under way; rows merely passing do not count as read. */
    val navigationLoading: StateFlow<Boolean> = navigationLoadingState.asStateFlow()

    /** Rows on screen, whether or not their unread state is known yet. */
    private val visibleSeqs = mutableSetOf<Long>()
    private val markJobs = mutableMapOf<Long, Job>()

    /** Rows whose second is over while a newer row was on screen: they need no second one. */
    private val readRows = mutableSetOf<Long>()

    /** The furthest mark sent: it spoke for every row below it, so those start a new second. */
    private var triedSeq = 0L
    private var readingActive = false
    private var lastReadSeq: Long? = null

    /** The newest navigation owns the feed; a late answer of an older one changes nothing. */
    private var navigationGeneration = 0
    private var loadingOlderGeneration = 0
    private var loadingNewerGeneration = 0
    private var refreshingOperations = 0
    private var refreshingGeneration = 0
    private var missedArrivalSeq: Long? = null
    private var retryJumpSeq: Long? = null
    private var conversationSeen = false
    private var watchedSlug: String? = null
    private var watchedSignIn: Int? = null

    init {
        viewModelScope.launch {
            channel.flatMapLatest { id -> id?.let(conversations::observeUnread) ?: flowOf(null) }.collect { state ->
                if (state != null) {
                    conversationSeen = true
                } else if (conversationSeen) {
                    // The channel left the list (`channel:removed`): no stale window or divider.
                    clearNavigationState()
                }
                updateReadState(state)
            }
        }
        // Rows still visible after a reconnect try a failed mark again.
        var previous: ConnectionState? = null
        viewModelScope.launch {
            connection.collect { state ->
                if (state == ConnectionState.CONNECTED && previous != ConnectionState.CONNECTED) retryVisibleReads()
                previous = state
            }
        }
        viewModelScope.launch {
            messages.liveMessages.collect(::onLiveMessage)
        }
        viewModelScope.launch {
            slug.collect { current ->
                if (watchedSlug != null && current != watchedSlug) clearNavigationState()
                if (current != null) watchedSlug = current
            }
        }
        viewModelScope.launch {
            tokens.session.collect { session ->
                val signIn = session?.signIn
                if (watchedSignIn != null && signIn != watchedSignIn) clearNavigationState()
                if (signIn != null) watchedSignIn = signIn
            }
        }
        // Author names follow the workspace; a failure keeps the stored ones.
        viewModelScope.launch {
            slug.filterNotNull().collectLatest { current ->
                try {
                    messages.refreshMembers(current)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
        }
    }

    fun open(channelId: String) {
        if (channel.value == channelId) return
        cancelMarks()
        visibleSeqs.clear()
        lastReadSeq = null
        firstUnreadSeqState.value = null
        jumpSeqState.value = null
        windowState.value = null
        newBelowCountState.value = 0
        conversationSeen = false
        channel.value = channelId
        val generation = beginNavigation(suppressReads = true)
        viewModelScope.launch { openChannel(channelId, generation) }
    }

    private suspend fun openChannel(id: String, generation: Int) {
        try {
            val unread = conversations.observeUnread(id).first()
            val target = unread
                ?.takeIf { it.unreadCount > 0 }
                ?.lastReadSeq
                ?.plus(1)
            if (isCurrent(id, generation)) firstUnreadSeqState.value = target
            if (target == null) {
                loadLatestForNavigation(id, generation)
                return
            }

            val unreadCount = unread.unreadCount
            val stored = messages.seqRange(id)
            if (stored?.contains(target) == true) {
                if (loadLatestForNavigation(id, generation)) {
                    val fresh = messages.seqRange(id)
                    if (fresh?.contains(target) == true) commitLocalJump(id, generation, target) else jumpToInternal(id, target, generation)
                } else if (messages.seqRange(id)?.contains(target) == true) {
                    // The stored page already has the first unread: an offline open still positions there.
                    commitLocalJump(id, generation, target)
                }
                return
            }

            if (unreadCount <= WINDOW_PAGE_LIMIT) {
                if (loadLatestForNavigation(id, generation)) {
                    val fresh = messages.seqRange(id)
                    if (fresh?.contains(target) == true) commitLocalJump(id, generation, target) else jumpToInternal(id, target, generation)
                }
            } else {
                jumpToInternal(id, target, generation)
            }
        } finally {
            finishNavigation(generation)
        }
    }

    fun refresh() {
        val retry = retryJumpSeq
        if (retry != null) {
            retryJumpSeq = null
            jumpTo(retry)
            return
        }
        val id = channel.value ?: return
        if (refreshingState.value) return
        val refreshing = beginRefreshing()
        viewModelScope.launch {
            try {
                val ok = fetchLatest(id)
                if (ok) syncFailedState.value = false else syncFailedState.value = true
            } finally {
                endRefreshing(refreshing)
            }
        }
    }

    /** One entry point for first unread now and pins, saved, search and notifications later. */
    fun jumpTo(seq: Long) {
        val id = channel.value ?: return
        if (seq <= 0) return
        val generation = beginNavigation(suppressReads = true)
        viewModelScope.launch { jumpToInternal(id, seq, generation) }
    }

    /** Back to Room's newest run; used by the pill and by an own send from a window. */
    fun jumpToLatest() {
        val id = channel.value ?: return
        val generation = beginNavigation(suppressReads = true)
        viewModelScope.launch { jumpToLatestInternal(id, generation) }
    }

    private suspend fun jumpToInternal(id: String, seq: Long, generation: Int): Boolean {
        try {
            val range = messages.seqRange(id)
            if (range?.contains(seq) == true) {
                if (isCurrent(id, generation)) commitLocalJump(id, generation, seq)
                return isCurrent(id, generation)
            }

            val page = try {
                messages.readWindowAround(id, seq, WINDOW_PAGE_LIMIT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent(id, generation)) {
                    // The fallback is the end, with the ordinary sync error left visible.
                    retryJumpSeq = seq
                    syncFailedState.value = true
                    windowState.value = null
                    newBelowCountState.value = 0
                    jumpSeqState.value = null
                    jumpTokenState.value += 1
                    val refreshing = beginRefreshing()
                    try {
                        fetchLatest(id)
                    } finally {
                        endRefreshing(refreshing)
                    }
                }
                return false
            }
            if (!isCurrent(id, generation)) return false

            val initial = HistoryWindow(
                targetSeq = seq,
                messages = page.messages,
                hasMoreBefore = page.hasMoreBefore,
                hasMoreAfter = page.hasMoreAfter,
            )
            val withArrivals = missedArrivalSeq?.let(initial::noteArrival) ?: initial
            val adjusted = if ((withArrivals.highestArrivalSeq ?: 0) > (withArrivals.endSeq ?: 0)) {
                withArrivals.copy(hasMoreAfter = true)
            } else {
                withArrivals
            }
            val run = messages.seqRange(id)
            if (canJoin(adjusted, run) && messages.joinWindow(id, adjusted.messages, adjusted.hasMoreBefore)) {
                windowState.value = null
                newBelowCountState.value = 0
            } else {
                windowState.value = adjusted
                newBelowCountState.value = adjusted.newBelowCount
            }
            retryJumpSeq = null
            syncFailedState.value = false
            jumpSeqState.value = seq
            jumpTokenState.value += 1
            historyTokenState.value += 1
            return true
        } finally {
            finishNavigation(generation)
        }
    }

    /** A window can become Room's run only when it overlaps it or, with no run yet, reaches the live end. */
    private fun canJoin(window: HistoryWindow, run: SeqRange?): Boolean =
        if (run == null) !window.hasMoreAfter else window.touches(run)

    private fun commitLocalJump(id: String, generation: Int, seq: Long) {
        if (!isCurrent(id, generation)) return
        windowState.value = null
        newBelowCountState.value = 0
        retryJumpSeq = null
        jumpSeqState.value = seq
        jumpTokenState.value += 1
    }

    private suspend fun jumpToLatestInternal(id: String, generation: Int) {
        try {
            val refreshing = beginRefreshing()
            val ok = try {
                fetchLatest(id)
            } finally {
                endRefreshing(refreshing)
            }
            if (!isCurrent(id, generation)) return
            if (ok) {
                syncFailedState.value = false
                retryJumpSeq = null
                windowState.value = null
                newBelowCountState.value = 0
                jumpSeqState.value = null
                jumpTokenState.value += 1
            } else {
                syncFailedState.value = true
            }
        } finally {
            finishNavigation(generation)
        }
    }

    private suspend fun loadLatestForNavigation(id: String, generation: Int): Boolean {
        if (!isCurrent(id, generation)) return false
        val refreshing = beginRefreshing()
        val ok = try {
            fetchLatest(id)
        } finally {
            endRefreshing(refreshing)
        }
        if (isCurrent(id, generation)) syncFailedState.value = !ok
        return ok && isCurrent(id, generation)
    }

    private suspend fun fetchLatest(id: String): Boolean {
        return try {
            messages.refreshLatest(id)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private fun beginRefreshing(): Int {
        refreshingOperations += 1
        refreshingState.value = true
        return refreshingGeneration
    }

    private fun endRefreshing(generation: Int) {
        if (generation != refreshingGeneration) return
        refreshingOperations -= 1
        if (refreshingOperations == 0) refreshingState.value = false
    }

    /** Reads superseded by a newer navigation no longer own the refresh indicator. */
    private fun invalidateRefreshing() {
        refreshingGeneration += 1
        refreshingOperations = 0
        refreshingState.value = false
    }

    private fun beginNavigation(suppressReads: Boolean): Int {
        navigationGeneration += 1
        invalidateRefreshing()
        retryJumpSeq = null
        missedArrivalSeq = null
        if (suppressReads) {
            navigationLoadingState.value = true
            newerFailedState.value = false
            cancelMarks()
            visibleSeqs.clear()
        }
        return navigationGeneration
    }

    private fun finishNavigation(generation: Int) {
        if (generation == navigationGeneration) {
            navigationLoadingState.value = false
            missedArrivalSeq = null
        }
    }

    private fun isCurrent(id: String, generation: Int): Boolean =
        generation == navigationGeneration && channel.value == id

    private fun clearNavigationState() {
        navigationGeneration += 1
        invalidateRefreshing()
        navigationLoadingState.value = false
        windowState.value = null
        newBelowCountState.value = 0
        firstUnreadSeqState.value = null
        jumpSeqState.value = null
        retryJumpSeq = null
        missedArrivalSeq = null
        visibleSeqs.clear()
        cancelMarks()
    }

    /** The stored messages now on screen; rows that left cancel their one-second wait. */
    fun noteVisibleSeqs(seqs: Collection<Long>) {
        if (navigationLoadingState.value) {
            visibleSeqs.clear()
            cancelMarks()
            return
        }
        val next = seqs.toSet()
        val removed = visibleSeqs - next
        val added = next - visibleSeqs
        visibleSeqs.removeAll(removed)
        removed.forEach { seq ->
            markJobs.remove(seq)?.cancel()
            readRows.remove(seq)
        }
        added.forEach(::noteVisible)
        // The highest visible row posts for every row below it. It may be a new one now, or one whose
        // mark failed: a scroll is a reason to try again.
        if (removed.isNotEmpty() || added.isNotEmpty()) visibleSeqs.maxOrNull()?.let(::markHighest)
    }

    /** The app's foreground state. Time in the background never counts toward the second. */
    fun setReadingActive(active: Boolean) {
        if (readingActive == active) return
        readingActive = active
        if (active && !navigationLoadingState.value) visibleSeqs.forEach(::scheduleMark) else cancelMarks()
    }

    private fun noteVisible(seq: Long) {
        val pointer = lastReadSeq
        if (pointer != null && seq <= pointer) return
        visibleSeqs += seq
        scheduleMark(seq)
    }

    private fun updateReadState(state: ChannelUnread?) {
        if (state == null) {
            lastReadSeq = null
            cancelMarks()
            return
        }
        val current = lastReadSeq
        if (current == null || state.lastReadSeq > current) lastReadSeq = state.lastReadSeq
        val pointer = lastReadSeq ?: return
        markJobs.keys.filter { it <= pointer }.forEach { seq ->
            markJobs.remove(seq)?.cancel()
        }
        if (readingActive && !navigationLoadingState.value) visibleSeqs.forEach(::scheduleMark)
    }

    private fun scheduleMark(seq: Long) {
        val pointer = lastReadSeq ?: return
        if (!readingActive || navigationLoadingState.value || seq <= pointer || markJobs.containsKey(seq)) return
        val signIn = tokens.session.value?.signIn ?: return
        markJobs[seq] = viewModelScope.launch {
            delay(READ_PAUSE_MS)
            markJobs.remove(seq)
            if (visibleSeqs.maxOrNull() == seq) markIfStillVisible(seq, signIn) else if (seq > triedSeq) readRows += seq
        }
    }

    private fun markHighest(seq: Long) {
        val signIn = tokens.session.value?.signIn
        if (signIn != null && readRows.remove(seq)) {
            viewModelScope.launch { markIfStillVisible(seq, signIn) }
        } else {
            scheduleMark(seq)
        }
    }

    private suspend fun markIfStillVisible(seq: Long, signIn: Int) {
        // Only the highest visible row posts: reading it covers every visible row below it.
        val pointer = lastReadSeq ?: return
        val id = channel.value ?: return
        if (!readingActive || navigationLoadingState.value || !visibleSeqs.contains(seq) || visibleSeqs.maxOrNull() != seq || seq <= pointer) return
        triedSeq = maxOf(triedSeq, seq)
        readRows.removeAll { it <= seq }
        try {
            conversations.markRead(id, seq, signIn)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // No loop: the row entering again, a newer message or a reconnect tries again.
        }
    }

    private fun retryVisibleReads() {
        if (readingActive && !navigationLoadingState.value) visibleSeqs.forEach(::scheduleMark)
    }

    private fun cancelMarks() {
        markJobs.values.forEach { it.cancel() }
        markJobs.clear()
        readRows.clear()
        triedSeq = 0
    }

    /** The page above the oldest shown message; one at a time, and only while there is more. */
    fun loadOlder() {
        val id = channel.value ?: return
        val window = windowState.value
        if (loadingOlderState.value || refreshingState.value || !hasMoreBefore.value) return
        val generation = ++loadingOlderGeneration
        val navigation = navigationGeneration
        loadingOlderState.value = true
        viewModelScope.launch {
            try {
                if (window == null) {
                    messages.loadOlder(id)
                } else {
                    loadWindowOlder(id, window, generation, navigation)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent(id, navigation) && loadingOlderGeneration == generation) syncFailedState.value = true
            } finally {
                if (loadingOlderGeneration == generation) loadingOlderState.value = false
            }
        }
    }

    private suspend fun loadWindowOlder(id: String, started: HistoryWindow, generation: Int, navigation: Int) {
        val first = started.firstSeq ?: return
        val page = messages.readWindowBefore(id, first, WINDOW_PAGE_LIMIT)
        if (!isCurrent(id, navigation) || loadingOlderGeneration != generation) return
        val current = windowState.value?.takeIf { it.targetSeq == started.targetSeq }
        if (current != null) {
            windowState.value = current.merged(page.messages).copy(hasMoreBefore = page.hasMoreBefore)
            historyTokenState.value += 1
            return
        }
        // A newer page may have joined the window to Room first; the older page belongs there then.
        if (windowState.value == null && messages.joinWindow(id, page.messages, page.hasMoreBefore)) {
            historyTokenState.value += 1
        }
    }

    /** The next page toward the end of a detached window. */
    fun loadNewer() {
        val id = channel.value ?: return
        val window = windowState.value ?: return
        if (loadingNewerState.value || refreshingState.value || !window.hasMoreAfter) return
        val end = window.endSeq ?: return
        val generation = ++loadingNewerGeneration
        val navigation = navigationGeneration
        loadingNewerState.value = true
        newerFailedState.value = false
        viewModelScope.launch {
            try {
                val page = messages.readWindowAfter(id, end, WINDOW_PAGE_LIMIT)
                if (!isCurrent(id, navigation) || loadingNewerGeneration != generation) return@launch
                val current = windowState.value?.takeIf { it.targetSeq == window.targetSeq } ?: return@launch
                var updated = current.merged(page.messages)
                val hasMore = page.hasMoreAfter || (updated.highestArrivalSeq ?: 0) > (updated.endSeq ?: 0)
                updated = updated.copy(hasMoreAfter = hasMore)
                val run = messages.seqRange(id)
                if (canJoin(updated, run) && messages.joinWindow(id, updated.messages, updated.hasMoreBefore)) {
                    // The window ends here; its counted live messages transfer to the ordinary pill.
                    windowState.value = null
                } else {
                    windowState.value = updated
                }
                newerFailedState.value = false
                historyTokenState.value += 1
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent(id, navigation) && loadingNewerGeneration == generation) {
                    newerFailedState.value = true
                    syncFailedState.value = true
                }
            } finally {
                if (loadingNewerGeneration == generation) loadingNewerState.value = false
            }
        }
    }

    /** The ordinary pill's count is the list's; only the count carried from a window is cleared here. */
    fun clearNewBelow() {
        newBelowCountState.value = 0
    }

    private fun onLiveMessage(event: LiveMessage) {
        val id = channel.value ?: return
        if (!event.message.channelId.toString().equals(id, ignoreCase = true)) return
        when (event.kind) {
            LiveMessageKind.NEW -> {
                val seq = event.message.seq.toLongOrNull() ?: return
                val window = windowState.value
                if (window != null) {
                    val counted = window.noteArrival(seq)
                    windowState.value = counted
                    newBelowCountState.value = counted.newBelowCount
                } else if (navigationLoadingState.value) {
                    missedArrivalSeq = maxOf(seq, missedArrivalSeq ?: 0)
                }
            }
            LiveMessageKind.UPDATED, LiveMessageKind.DELETED -> {
                val entity = messages.entityFromWire(event.message)
                windowState.value?.let { windowState.value = it.replaceChanged(entity) }
            }
        }
    }

    /** False when [text] cannot be sent (blank or too long), so the composer keeps it. */
    fun send(text: String): Boolean {
        val id = channel.value ?: return false
        if (!canSend(text)) return false
        viewModelScope.launch {
            if (messages.send(id, text) == SendResult.Queued) returnToEnd()
        }
        return true
    }

    private fun returnToEnd() {
        if (windowState.value != null) {
            jumpToLatest()
        } else {
            ownSendTokenState.value += 1
        }
    }

    fun retry(item: FeedItem) {
        viewModelScope.launch { messages.retry(item.authorId, item.clientMsgId) }
    }

    fun startEdit(item: FeedItem) {
        if (item.canEdit) editingState.value = item
    }

    fun cancelEdit() {
        editingState.value = null
    }

    /** False when [text] cannot be saved (blank or too long), so the composer keeps it. */
    fun saveEdit(text: String): Boolean {
        val item = editingState.value ?: return false
        if (!canSend(text)) return false
        editingState.value = null
        val windowBefore = windowEntity(item)
        if (windowBefore != null) {
            windowState.value = windowState.value?.replaceLocal(
                windowBefore.copy(body = text, editedAt = clock.now()),
            )
            viewModelScope.launch {
                completeWindowChange(windowBefore, messages.editWindow(windowBefore, text))
            }
        } else {
            viewModelScope.launch { report(messages.edit(item.authorId, item.clientMsgId, text)) }
        }
        return true
    }

    fun delete(item: FeedItem) {
        if (!item.canDelete) return
        if (editingState.value?.key == item.key) editingState.value = null
        val windowBefore = windowEntity(item)
        if (windowBefore != null) {
            windowState.value = windowState.value?.replaceLocal(windowBefore.copy(body = "", deleted = true))
            viewModelScope.launch {
                completeWindowChange(windowBefore, messages.deleteWindow(windowBefore))
            }
        } else {
            viewModelScope.launch { report(messages.delete(item.authorId, item.clientMsgId)) }
        }
    }

    private fun windowEntity(item: FeedItem): MessageEntity? = windowState.value?.messages?.firstOrNull {
        it.authorId == item.authorId && it.clientMsgId == item.clientMsgId
    }

    private fun completeWindowChange(before: MessageEntity, result: WindowChangeResult) {
        when (result) {
            is WindowChangeResult.Done -> result.message?.let { answer ->
                windowState.value = windowState.value?.replaceChanged(answer)
            }
            else -> windowState.value = windowState.value?.rolledBack(before)
        }
        reportWindow(result)
    }

    fun consumeNotice() {
        noticeState.value = null
    }

    private fun report(result: ChangeResult) {
        noticeState.value = when (result) {
            ChangeResult.Done, ChangeResult.Invalid -> null
            ChangeResult.Conflict -> FeedNotice.EDIT_CONFLICT
            ChangeResult.Forbidden -> FeedNotice.FORBIDDEN
            ChangeResult.Gone -> FeedNotice.GONE
            ChangeResult.Offline -> FeedNotice.OFFLINE
            ChangeResult.Unavailable -> FeedNotice.UNAVAILABLE
        }
    }

    private fun reportWindow(result: WindowChangeResult) {
        noticeState.value = when (result) {
            is WindowChangeResult.Done, WindowChangeResult.Invalid -> null
            WindowChangeResult.Conflict -> FeedNotice.EDIT_CONFLICT
            WindowChangeResult.Forbidden -> FeedNotice.FORBIDDEN
            WindowChangeResult.Gone -> FeedNotice.GONE
            WindowChangeResult.Offline -> FeedNotice.OFFLINE
            WindowChangeResult.Unavailable -> FeedNotice.UNAVAILABLE
        }
    }

    companion object {
        internal const val READ_PAUSE_MS = 1_000L
        internal const val WINDOW_PAGE_LIMIT = 100

        fun canSend(text: String) = text.isNotBlank() && text.length <= MESSAGE_BODY_MAX_LENGTH

        private fun MessageEntity.toItem(authors: Map<String, String>, me: String?) = FeedItem(
            authorId = authorId,
            clientMsgId = clientMsgId,
            authorName = authors[authorId],
            body = body,
            createdAt = createdAt,
            edited = editedAt != null,
            deleted = deleted,
            deletedByModerator = deletedByModerator,
            status = status,
            seq = seq,
            own = me != null && authorId == me,
        )
    }
}

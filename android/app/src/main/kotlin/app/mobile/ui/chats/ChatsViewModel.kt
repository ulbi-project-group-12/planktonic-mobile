package app.mobile.ui.chats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.OfSignIn
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.onlyFor
import app.mobile.chats.ChannelOpening
import app.mobile.chats.Conversation
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.LostText
import app.mobile.chats.LostTexts
import app.mobile.chats.Member
import app.mobile.chats.NewGroups
import app.mobile.chats.OpenResult
import app.mobile.data.local.ConversationKind
import app.mobile.push.PendingPushOpen
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectRepository
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The people list of "New message": loading, ready, or failed to load. */
sealed interface NewMessageState {
    data object Loading : NewMessageState

    data class Ready(
        val members: List<Member>,
        val opening: Boolean = false,
        val failed: OpenResult? = null,
        /** The ids of the people ticked, in or out of the current search (UL-625). */
        val picked: Set<String> = emptySet(),
        val query: String = "",
    ) : NewMessageState {
        /** The people the search leaves on screen. */
        val shown: List<Member> get() = members.filter { it.name.contains(query.trim(), ignoreCase = true) }

        /** One person is a direct message, never a group. */
        val isGroup: Boolean get() = picked.size > 1

        val canSubmit: Boolean get() = !opening && picked.size in 1..GROUP_MAX_OTHERS

        /** A group's POST is out: the sheet stays, or a second one could be sent beside it. */
        val creating: Boolean get() = opening && isGroup
    }

    data object Failed : NewMessageState
}

/** GROUP_CONVERSATION_MAX_OTHER_PARTICIPANTS in packages/contracts. */
const val GROUP_MAX_OTHERS = 49

/** The sections of the list, and the rows of the archived channels it leaves out (UL-834). */
data class ChatsList(val sections: List<ChannelSection>, val archived: List<ChannelRow>, val slug: String?)

/**
 * The chats tab of the current workspace (UL-516). The list comes from Room; it is refreshed when the
 * workspace changes, when the app comes back to the foreground ([refresh] from the screen), on a
 * pull, and by realtime events (UL-518, RealtimeSync). There is no polling.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ChatsViewModel @Inject constructor(
    private val workspaces: WorkspaceRepository,
    private val conversations: ConversationRepository,
    realtime: Realtime,
    private val pushOpen: PendingPushOpen,
    private val signIns: SignIns,
    private val groups: NewGroups,
    private val departedChats: DepartedChats,
    private val projects: ProjectRepository = ProjectRepository(),
    private val closedChannels: ClosedChannels = ClosedChannels(),
    private val lostTexts: LostTexts = LostTexts(),
) : ViewModel() {
    /** The live connection (UL-518): the list says when it may be behind. */
    val connection: StateFlow<ConnectionState> = realtime.state

    private val slug: StateFlow<String?> = workspaces.current
        .map { it?.slug }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The list and the archived channels beside it, of one read; null until Room answers for the first time. */
    val list: StateFlow<ChatsList?> = combine(slug, signIns.changes, ::Pair)
        .flatMapLatest { (current, signIn) ->
            val shown = if (current == null) {
                flowOf(ChatsList(emptyList(), emptyList(), slug = null))
            } else {
                // The projects too: one without channels has a section, with its "New channel" (UL-619).
                val known = signIn?.let { projects.observeForChannels(it, current) } ?: flowOf(null)
                combine(conversations.observe(current), known, conversations.observeReadProjects(current)) { rows, listed, read ->
                    ChatsList(sectionsOf(rows, listed, read), archivedOf(rows), current)
                }
            }
            shown.map { OfSignIn<ChatsList?>(signIn, it) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        .onlyFor(combine(signIns.changes, closedChannels.ids, ::Pair), { it.told() }) { signIns.current }

    /** Without the names of the channels that are closed now. */
    private fun ChatsList.told(): ChatsList {
        fun List<ChannelRow>.told() = map { if (it.id in closedChannels) it.untold() else it }
        return copy(sections = sections.map { it.copy(rows = it.rows.told()) }, archived = archived.told())
    }

    /** What was sent into channels that are lost: the list has none of them any more. */
    val lost: StateFlow<List<LostText>?> = lostTexts.of(signIns.changes)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        .onlyFor(signIns.changes) { signIns.current }

    /** By id in lower case. */
    val closed: StateFlow<Set<String>> get() = closedChannels.ids

    fun closeLost(keys: List<String>) = lostTexts.close(keys)

    private val refreshingState = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = refreshingState.asStateFlow()

    private val syncFailedState = MutableStateFlow(false)

    /** The last refresh failed: the list shown is the stored one. */
    val syncFailed: StateFlow<Boolean> = syncFailedState.asStateFlow()

    private val refreshRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val newMessageState = MutableStateFlow<NewMessageState?>(null)
    val newMessage: StateFlow<NewMessageState?> = newMessageState.asStateFlow()
    private var newMessageJob: Job? = null

    /** Grows when the picker opens, submits or closes: an answer asked before that has no place in it. */
    private var pickerGeneration = 0

    /** Whose picker a request was made for. */
    private data class Asked(val slug: String, val generation: Int)

    private val Asked.stillCurrent: Boolean get() = generation == pickerGeneration && slug == this@ChatsViewModel.slug.value

    private val openings = pushOpen.openings

    /** Conversations to close: the screen closes them, then calls [consumeDeparted]. */
    val departed: StateFlow<Set<String>> = departedChats.ids

    /** A conversation to open, whoever asked for it: the shell opens it if [take] says so. */
    val opened: StateFlow<ChannelOpening?> = openings.waiting

    init {
        viewModelScope.launch {
            // A new workspace or a new request restarts the refresh; a stale one is cancelled.
            combine(slug.filterNotNull(), refreshRequests.onStart { emit(Unit) }) { current, _ -> current }
                .collectLatest(::load)
        }
        // The people and a request that is out belong to the workspace they were asked in (UL-625).
        viewModelScope.launch { slug.drop(1).collect { cancelNewMessage() } }
        // A tapped notification (UL-520): its workspace, then its conversation.
        viewModelScope.launch { pushOpen.opening.filterNotNull().collectLatest { openFromPush() } }
        // The activity keeps this model across accounts: the last one's sheet and errors go.
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                cancelNewMessage()
                openings.clear()
                departedChats.closed(departedChats.ids.value)
                syncFailedState.value = false
            }
        }
    }

    private suspend fun openFromPush() {
        val opening = pushOpen.take() ?: return
        try {
            open(opening)
        } finally {
            opening.isOpen.complete(false)
        }
    }

    private suspend fun open(opening: PendingPushOpen.Opening) = signIns.boundOr(Unit) {
        val target = opening.target
        val slugOfTarget = workspaces.slugOf(target.workspaceId) ?: run {
            // A workspace joined since the list was stored.
            try {
                workspaces.refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
            workspaces.slugOf(target.workspaceId)
        } ?: return@boundOr
        // Nor to its workspace: the user asked for something else since, and is there.
        if (openings.isOvertaken(opening.asked)) return@boundOr
        val shown = slug.value
        if (shown != slugOfTarget) {
            val choice = workspaces.switchTo(slugOfTarget)
            // Opened once the screen shows that workspace, so the switch does not drop it; a switch
            // that does not take (the workspace just went) opens nothing.
            withTimeoutOrNull(SWITCH_TIMEOUT_MS) { slug.first { it == slugOfTarget } } ?: run {
                // Or it would switch later, when the workspace is listed again.
                if (shown != null) workspaces.undoSwitch(choice, shown) { openings.isAdopted(slugOfTarget, opening.asked) }
                return@boundOr
            }
            // The user asked for something else while the switch waited its turn.
            if (openings.isOvertaken(opening.asked)) {
                if (shown != null) workspaces.undoSwitch(choice, shown) { openings.isAdopted(slugOfTarget, opening.asked) }
                return@boundOr
            }
        } else {
            // A conversation that may be newer than the stored list.
            refresh()
        }
        ensureCurrent()
        val handed = ChannelOpening(target.channelId, signIn, slugOfTarget, opening.asked) { opening.isOpen.complete(it) }
        openings.offer(handed)
        try {
            opening.isOpen.await()
        } finally {
            // Taken back, or replaced by the next one, before the shell opened it.
            openings.withdraw(handed)
        }
    }

    fun refresh() {
        refreshRequests.tryEmit(Unit)
    }

    fun startNewMessage() {
        val current = slug.value ?: return
        if (creating()) return
        openings.ask()
        val asked = nextRequest(current)
        newMessageState.value = NewMessageState.Loading
        newMessageJob = viewModelScope.launch {
            val answer = try {
                NewMessageState.Ready(conversations.members(current))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SignInChangedException) {
                null
            } catch (_: Exception) {
                NewMessageState.Failed
            }
            if (asked.stillCurrent) newMessageState.value = answer
        }
    }

    /** Stops what the picker asked before; the request made next is the only one with a say in it. */
    private fun nextRequest(slug: String): Asked {
        newMessageJob?.cancel()
        return Asked(slug, ++pickerGeneration)
    }

    /** The user closes the sheet: not while a group's POST is out. */
    fun dismissNewMessage() {
        if (!creating()) cancelNewMessage()
    }

    private fun creating(): Boolean = (newMessageState.value as? NewMessageState.Ready)?.creating == true

    /** Closes the sheet whatever it does: another account or workspace. */
    private fun cancelNewMessage() {
        newMessageJob?.cancel()
        pickerGeneration++
        newMessageState.value = null
    }

    fun togglePerson(userId: String) = updateReady { it.copy(picked = if (userId in it.picked) it.picked - userId else it.picked + userId) }

    fun searchPeople(query: String) = updateReady { it.copy(query = query) }

    /** A change to the picker, unless a request is out. */
    private fun updateReady(change: (NewMessageState.Ready) -> NewMessageState.Ready) {
        val ready = newMessageState.value as? NewMessageState.Ready ?: return
        if (!ready.opening) newMessageState.value = change(ready)
    }

    /** The sheet's button: a direct message with the one person picked, or a group with several (UL-625). */
    fun submitNewMessage() {
        val signIn = signIns.current ?: return
        val current = slug.value ?: return
        val ready = newMessageState.value as? NewMessageState.Ready ?: return
        if (!ready.canSubmit) return
        val asked = nextRequest(current)
        newMessageState.value = ready.copy(opening = true, failed = null)
        val wish = openings.ask()
        newMessageJob = viewModelScope.launch {
            val sent = conversations.asking()
            val result = if (ready.isGroup) {
                groups.create(current, ready.picked.toList())
            } else {
                conversations.openDirectMessage(current, ready.picked.single())
            }
            if (!asked.stillCurrent) return@launch
            var isThere = true
            if (result is OpenResult.Opened) {
                // Named and known for a group even when the list cannot be read.
                isThere = list(current, result.channelId, ready, sent)
                if (!asked.stillCurrent) return@launch
            }
            when (result) {
                is OpenResult.Opened -> {
                    newMessageState.value = null
                    // At once: an opening that waited for the list could take the user away from
                    // wherever they went meanwhile, with a draft there. The list catches up behind.
                    if (isThere) openings.offer(ChannelOpening(result.channelId, signIn, current, wish, yields = true))
                    refresh()
                }
                OpenResult.SignInEnded -> newMessageState.value = null
                else -> {
                    // Released at once; what is read next must not hold the sheet.
                    newMessageState.value = ready.copy(opening = false, failed = result)
                    if (result == OpenResult.MayHaveBeenCreated) {
                        refresh()
                    } else if (result == OpenResult.Forbidden || result == OpenResult.GroupRefused) {
                        val members = reloadedMembers(current) ?: return@launch
                        if (!asked.stillCurrent) return@launch
                        val there = members.mapTo(mutableSetOf()) { it.userId }
                        updateReady { it.copy(members = members, picked = it.picked.filterTo(mutableSetOf()) { id -> id in there }) }
                    }
                }
            }
        }
    }

    /** False when the user is out of it again. */
    private suspend fun list(slug: String, channelId: String, ready: NewMessageState.Ready, sent: ConversationRepository.Asked): Boolean {
        val name = ready.members.filter { it.userId in ready.picked }.joinToString(", ") { it.name }
        return try {
            conversations.addCreated(slug, channelId, if (ready.isGroup) ConversationKind.GROUP else ConversationKind.DIRECT, name, asked = sent)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // It exists on the server; the list read brings it.
            true
        }
    }

    /** Null when they cannot be read: the list on screen stays. */
    private suspend fun reloadedMembers(slug: String): List<Member>? = try {
        conversations.members(slug)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    fun consumeDeparted(channelIds: Set<String>) = departedChats.closed(channelIds)

    /** Whether the shell is to show [opening] now: only in its own workspace and sign-in, and if nothing newer was asked for. */
    fun take(opening: ChannelOpening): Boolean = openings.take(opening, signIns.current, slug.value)

    /** The user went on to something else: what was asked for before does not take them away from there. */
    fun leave() {
        openings.ask()
    }

    /** The user opens a conversation or a message in it from another tab: that is where the last wish leads. */
    fun go() = openings.go(slug.value)

    /** The user opens a conversation from the list of [listed]: after a switch the rows of the last workspace are still there for a moment. */
    fun pick(listed: String?) = openings.go(listed)

    /** The shell shows the conversation [channelId] now, or none; with [isWish] it was the user who went there. */
    fun show(channelId: String?, isWish: Boolean) {
        if (isWish) leave()
        openings.show(channelId)
    }

    private suspend fun load(current: String) {
        refreshingState.value = true
        try {
            conversations.refresh(current)
            syncFailedState.value = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SignInChangedException) {
            // The next sign-in reads its own.
        } catch (_: Exception) {
            syncFailedState.value = true
        } finally {
            refreshingState.value = false
        }
    }

    companion object {
        private const val SWITCH_TIMEOUT_MS = 5_000L

        /**
         * Channels under their project, in the server's order; then direct messages and groups. With the project list
         * [known], it says which projects there are: each has a section, and a channel of any other is not shown. [read]
         * are the projects whose channels [list] has.
         */
        fun sectionsOf(list: List<Conversation>, known: List<Project>? = null, read: Set<String> = emptySet()): List<ChannelSection> {
            val (channels, direct) = list.filterNot { it.archived }.partition { it.kind == ConversationKind.CHANNEL }
            val byProject = channels.groupBy { it.projectKey }
            val sections = known?.map { project ->
                ChannelSection(
                    "project:${project.key}",
                    SectionTitle.Project(project.name),
                    byProject[project.key].orEmpty().map(::rowOf),
                    newChannelIn = project.key.takeIf { project.canCreateChannel },
                    isRead = project.key in read,
                )
            } ?: byProject.map { (key, rows) ->
                ChannelSection("project:$key", SectionTitle.Project(rows.first().projectName ?: key.orEmpty()), rows.map(::rowOf))
            }
            val dms = if (direct.isEmpty()) emptyList() else listOf(ChannelSection(DIRECT_KEY, SectionTitle.Direct, direct.map(::rowOf)))
            return sections + dms
        }

        private const val DIRECT_KEY = "direct"

        /** The rows [sectionsOf] leaves out. */
        fun archivedOf(list: List<Conversation>): List<ChannelRow> = list.filter { it.archived }.map(::rowOf)

        private fun ChannelRow.untold() = copy(name = "", preview = null, active = true, unread = null, mentions = null, isClosed = true)

        private fun rowOf(conversation: Conversation) = ChannelRow(
            id = conversation.id,
            name = conversation.name,
            preview = null,
            kind = conversation.kind,
            isPrivate = conversation.isPrivate,
            active = conversation.active,
            archived = conversation.archived,
            unread = conversation.unreadCount,
            mentions = conversation.mentionCount,
        )
    }
}

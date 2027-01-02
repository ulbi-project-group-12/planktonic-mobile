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
import app.mobile.chats.CreateGroupResult
import app.mobile.chats.DepartedChats
import app.mobile.chats.FoundGroup
import app.mobile.chats.GroupAttempts
import app.mobile.chats.LostText
import app.mobile.chats.LostTexts
import app.mobile.chats.Member
import app.mobile.chats.NewGroups
import app.mobile.chats.OpenResult
import app.mobile.data.CreateAttempt
import app.mobile.data.CreateFailure
import app.mobile.data.local.ConversationKind
import app.mobile.push.PendingPushOpen
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.ListTrust
import app.mobile.realtime.Realtime
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectRepository
import app.mobile.workspace.WorkspaceRepository
import app.mobile.workspace.enter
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

/** What the "New message" sheet says of the groups asked for in this workspace, by this sheet or an earlier one (UL-1061). It forbids nothing. */
sealed interface GroupNotice {
    /** No clear answer to the POST of the people ticked: their group may exist. */
    data object MayExist : GroupNotice

    /** The same for people ticked earlier: if that group exists, this one is not made yet. */
    data object EarlierMayExist : GroupNotice

    /** A group of people ticked earlier exists, and this one was not made; [names] of who is in it, when they are known. */
    data class EarlierExists(val names: String?) : GroupNotice

    /** A group was made earlier, and the user is not in it. */
    data object EarlierLeft : GroupNotice

    /** Another sheet has just made a group of the people ticked. */
    data object JustMade : GroupNotice
}

/** The people of an open "New message" after a refusal of the workspace: [Read] again, still asked for, or not to be had. */
enum class SheetPeople { Read, Awaited, Failed }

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
        val notice: GroupNotice? = null,
        /** A group may exist, whoever is ticked now: the sheet keeps the room for the words about it. */
        val hasDoubt: Boolean = false,
        /** A group is being asked for, by this sheet or another one. */
        val waits: Boolean = false,
        /** What is out is not a new conversation: the group of [notice] is being opened. */
        val finding: Boolean = false,
        /** The server refuses the workspace (UL-1100): none of its people is shown. */
        val isRefused: Boolean = false,
        /** Unless they are [SheetPeople.Read], [members] is empty: those of before a refusal are not named again. */
        val people: SheetPeople = SheetPeople.Read,
    ) : NewMessageState {
        /** The people the search leaves on screen. */
        val shown: List<Member> get() = members.filter { it.name.contains(query.trim(), ignoreCase = true) }

        /** One person is a direct message, never a group. */
        val isGroup: Boolean get() = picked.size > 1

        val canSubmit: Boolean get() = !opening && !isRefused && people == SheetPeople.Read && picked.size in 1..GROUP_MAX_OTHERS && !(isGroup && waits)

        /** A group's POST is out: the sheet stays, or nothing would tell the user what came of it. */
        val creating: Boolean get() = opening && isGroup && !finding

        /** The sheet says that a group exists which the user can read. */
        val canOpenEarlier: Boolean get() = !opening && (notice is GroupNotice.EarlierExists || notice == GroupNotice.JustMade)
    }

    data object Failed : NewMessageState

    /** The same, and the server refuses the whole workspace. */
    data object WorkspaceGone : NewMessageState
}

/** GROUP_CONVERSATION_MAX_OTHER_PARTICIPANTS in packages/contracts. */
const val GROUP_MAX_OTHERS = 49

/** The sections of the list, and the rows of the archived channels it leaves out (UL-834). */
data class ChatsList(
    val sections: List<ChannelSection>,
    val archived: List<ChannelRow>,
    val slug: String?,
    /** The server refuses the workspace (UL-1100): nothing of it is told. */
    val isRefused: Boolean = false,
    /** Unless it is [ListTrust.SHOWN] there are no [sections]: all rows are in [archived], where an open conversation finds its name (UL-1122). */
    val trust: ListTrust = ListTrust.SHOWN,
)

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
    private val attempts: GroupAttempts = GroupAttempts(),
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
                combine(conversations.observeList(current), known, conversations.observeReadProjects(current)) { (rows, trust), listed, read ->
                    if (trust == ListTrust.SHOWN) ChatsList(sectionsOf(rows, listed, read), archivedOf(rows), current) else ChatsList(emptyList(), rows.map(::rowOf), current, trust = trust)
                }
            }
            shown.map { OfSignIn<ChatsList?>(signIn, it) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        .onlyFor(combine(signIns.changes, closedChannels.ids, closedChannels.workspaces, ::Triple), { it.told() }) { signIns.current }

    /** Without the names of the channels that are closed now, and with nothing of a refused workspace. */
    private fun ChatsList.told(): ChatsList {
        if (closedChannels.isRefusedWorkspace(slug)) return ChatsList(emptyList(), emptyList(), slug, isRefused = true)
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

    /** One stay of the sheet on screen, and the groups being created where it was opened. */
    private class Form(val signIn: Int, val slug: String, val attempt: CreateAttempt<Set<String>>) {
        val opening = attempt.open()

        /** A group that exists and the people in it by its row, asked for only when what was ticked does not tell. */
        var row: Pair<String, String?>? = null

        /** The group's POST that is out. */
        var sending: CreateAttempt.Sending<Set<String>>? = null
    }

    private var form: Form? = null
    private var formJob: Job? = null

    /** Reads the people again on the return of the workspace. Beside what hears of refusals, which waits for no request. */
    private var peopleJob: Job? = null

    /**
     * When the people on the sheet were asked for. After a later refusal of the workspace they are not shown, and a read of them is owed
     * until one succeeds.
     */
    private var peopleAskedAt = 0L

    /** The read that is owed got no answer: the next one waits for "Try again" or a list, as the one that opens the workspace again. */
    private var isPeopleReadFailed = false

    /** Whose picker a request was made for, and when. */
    private data class Asked(val slug: String, val generation: Int, val at: Long)

    /** The workspace was refused since: the answer names nobody, unticks nobody and tells no failure. */
    private val Asked.isOutdated: Boolean get() = closedChannels.isOutdated(slug, at)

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
        // An open "New message" names nobody of a refused workspace. What was ticked and typed stays, and the people are read again on the return.
        viewModelScope.launch {
            var before = emptySet<String>()
            // The closings too: a return may follow before this has seen the refusal.
            combine(closedChannels.workspaces, closedChannels.closingsTold) { refused, closings -> refused.keys to closings }.distinctUntilChanged().collect { (refused, _) ->
                val slug = form?.slug
                val isBack = slug in before && slug !in refused
                before = refused
                // Of another workspace it says nothing.
                if (slug in refused) peopleJob?.cancel()
                when (val state = newMessageState.value) {
                    is NewMessageState.Ready, NewMessageState.Failed -> show(state)
                    NewMessageState.WorkspaceGone -> if (isBack) startNewMessage()
                    // Its answer would be from before the refusal, and may take long.
                    NewMessageState.Loading -> if (slug in refused) {
                        newMessageJob?.cancel()
                        show(NewMessageState.WorkspaceGone)
                    }
                    null -> Unit
                }
            }
        }
        // The server answers again: a read of the people that failed after a refusal is tried once for each list.
        viewModelScope.launch { conversations.storedLists.collect { readPeopleAgain() } }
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
        // Or whoever asked for it has given up, and said so.
        val isWanted = { opening.isOpen.isActive && !openings.isOvertaken(opening.asked) && (!opening.yields || openings.isNewest(opening.asked)) }
        if (!isWanted()) return@boundOr
        if (slug.value != slugOfTarget) {
            // Opened once the screen shows that workspace, so the switch does not drop it; a switch
            // that does not take (the workspace just went) opens nothing.
            if (!workspaces.enter(slugOfTarget, slug, isWanted, over = opening.isOpen) { openings.isAdopted(slugOfTarget, opening.asked) }) return@boundOr
        } else {
            // A conversation that may be newer than the stored list.
            refresh()
        }
        ensureCurrent()
        val handed = ChannelOpening(target.channelId, signIn, slugOfTarget, opening.asked, opening.yields, isWanted = { opening.isOpen.isActive }, seq = target.seq, threadRootId = target.threadRootId) { opening.isOpen.complete(it) }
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
        val signIn = signIns.current ?: return
        openings.ask()
        // "Retry" is of the same stay.
        if (form?.let { it.signIn == signIn && it.slug == current } != true) follow(Form(signIn, current, attempts.of(signIn, current)))
        readPeople(current)
    }

    private fun readPeople(current: String) {
        val asked = nextRequest(current)
        show(NewMessageState.Loading)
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
            if (!asked.stillCurrent) return@launch
            when {
                answer == null || !asked.isOutdated -> {
                    peopleAskedAt = asked.at
                    show(answer)
                }
                closedChannels.isRefusedWorkspace(current) -> show(NewMessageState.WorkspaceGone)
                // Open again already: once for each refusal.
                else -> readPeople(current)
            }
        }
    }

    /** What is known of the groups changes the words of an open sheet at once. */
    private fun follow(next: Form) {
        formJob?.cancel()
        form = next
        formJob = viewModelScope.launch {
            next.attempt.state.flatMapLatest { state ->
                val id = state.earlier(next.opening, emptySet())?.takeIf { it.content == null }?.id ?: return@flatMapLatest flowOf(null)
                combine(conversations.observe(next.slug), closedChannels.ids) { rows, _ ->
                    id to rows.firstOrNull { it.id == id && id !in closedChannels }?.name
                }
            }.collect {
                next.row = it
                if (form === next) newMessageState.value?.let(::show)
            }
        }
    }

    private fun show(state: NewMessageState?) {
        val now = form
        newMessageState.value = when {
            now == null -> state
            state is NewMessageState.Ready -> state.ofNow(now).told(now)
            state == NewMessageState.Failed && closedChannels.isRefusedWorkspace(now.slug) -> NewMessageState.WorkspaceGone
            else -> state
        }
        if (state == null) {
            formJob?.cancel()
            form = null
        }
        val ready = newMessageState.value as? NewMessageState.Ready ?: return
        if (ready.people != SheetPeople.Awaited || ready.isRefused || ready.opening || peopleJob?.isActive == true) return
        peopleJob = viewModelScope.launch { refreshPeople() }
    }

    /** Without the people of before a refusal, whoever kept this state. */
    private fun NewMessageState.Ready.ofNow(form: Form): NewMessageState.Ready {
        val isOwed = closedChannels.isOutdated(form.slug, peopleAskedAt)
        return copy(
            members = if (isOwed) emptyList() else members,
            isRefused = closedChannels.isRefusedWorkspace(form.slug),
            people = if (!isOwed) SheetPeople.Read else if (isPeopleReadFailed) SheetPeople.Failed else SheetPeople.Awaited,
        )
    }

    /**
     * With the words about the groups of its workspace. An api from before the key ignores it, and nothing in its answers says
     * so: the words for a lost answer promise no more than "should" and "may".
     */
    private fun NewMessageState.Ready.told(form: Form): NewMessageState.Ready {
        val state = form.attempt.state.value
        val earlier = state.earlier(form.opening, picked)
        val notice = when {
            earlier != null -> when {
                earlier.id == null -> GroupNotice.EarlierLeft
                earlier.isJustMade -> GroupNotice.JustMade
                else -> GroupNotice.EarlierExists(namesOf(earlier, form))
            }
            // One person is a direct message, which is never made twice.
            !isGroup || state.isSending || state.unanswered.isEmpty() -> null
            state.unanswered.all { it == picked } -> GroupNotice.MayExist
            else -> GroupNotice.EarlierMayExist
        }
        return copy(notice = notice, hasDoubt = state.unanswered.isNotEmpty(), waits = state.isSending)
    }

    private fun NewMessageState.Ready.namesOf(earlier: CreateAttempt.Earlier<Set<String>>, form: Form): String? {
        val names = earlier.content?.let { made -> members.filter { it.userId in made }.joinToString(", ") { it.name } }
            ?: form.row?.takeIf { it.first == earlier.id }?.second
        if (names.isNullOrBlank()) return null
        if (names.length <= NAMES_MAX) return names
        val cut = if (names[NAMES_MAX - 1].isHighSurrogate()) NAMES_MAX - 1 else NAMES_MAX
        return names.take(cut).trimEnd(' ', ',') + "\u2026"
    }

    /** Stops what the picker asked before; the request made next is the only one with a say in it. */
    private fun nextRequest(slug: String): Asked {
        newMessageJob?.cancel()
        return Asked(slug, ++pickerGeneration, closedChannels.nextMoment())
    }

    /** The user closes the sheet: not while a group's POST is out. */
    fun dismissNewMessage() {
        if (creating()) return
        cancelNewMessage()
    }

    private fun creating(): Boolean = (newMessageState.value as? NewMessageState.Ready)?.creating == true

    /** Closes the sheet whatever it does: another account or workspace. */
    private fun cancelNewMessage() {
        newMessageJob?.cancel()
        pickerGeneration++
        form?.giveUp()
        show(null)
    }

    /** Whatever its answer will be, nobody is told: the group may exist, and the next press finds it. */
    private fun Form.giveUp() {
        sending?.let { attempt.failed(CreateFailure.Lost, it) }
        sending = null
    }

    override fun onCleared() {
        form?.giveUp()
    }

    fun togglePerson(userId: String) = updateReady { it.copy(picked = if (userId in it.picked) it.picked - userId else it.picked + userId) }

    fun searchPeople(query: String) = updateReady { it.copy(query = query) }

    /** A change to the picker, unless a request is out. */
    private fun updateReady(change: (NewMessageState.Ready) -> NewMessageState.Ready) {
        val ready = newMessageState.value as? NewMessageState.Ready ?: return
        if (!ready.opening) show(change(ready))
    }

    /**
     * The sheet's button: a direct message with the one person picked, or a group with several (UL-625). A press sends one
     * request, and nothing is sent without one. A group's repeats its key while an earlier answer is missing: the server then
     * opens the group it has made (UL-1061).
     */
    fun submitNewMessage() {
        // The sheet's own workspace, also when the user is just leaving it.
        val form = form ?: return
        val current = form.slug
        val ready = newMessageState.value as? NewMessageState.Ready ?: return
        if (!ready.canSubmit) return
        // The screen may not have heard of it yet.
        if (closedChannels.isRefusedWorkspace(current)) return show(ready)
        if (ready.isGroup) {
            form.sending = form.attempt.begin(ready.picked, form.opening) ?: return
        }
        val asked = nextRequest(current)
        show(ready.copy(opening = true, failed = null))
        val wish = openings.ask()
        val sending = form.sending
        newMessageJob = viewModelScope.launch {
            // Of the sheet's own sign-in to the end.
            signIns.boundOr(Unit, form.signIn) {
                val sent = conversations.asking()
                if (sending != null) {
                    val result = groups.create(current, ready.picked.toList(), sending.key)
                    if (!asked.stillCurrent) return@boundOr
                    groupAnswered(result, form, sending, ready, asked, sent, wish)
                } else {
                    val result = conversations.openDirectMessage(current, ready.picked.single())
                    if (!asked.stillCurrent) return@boundOr
                    if (result is OpenResult.Opened) openMade(result.channelId, form, ready, asked, sent, wish) else notOpened(result, ready, asked)
                }
            }
        }
    }

    private suspend fun groupAnswered(
        result: CreateGroupResult,
        form: Form,
        sending: CreateAttempt.Sending<Set<String>>,
        ready: NewMessageState.Ready,
        asked: Asked,
        sent: ConversationRepository.Asked,
        wish: Int,
    ) {
        when (result) {
            is CreateGroupResult.Created -> openMade(result.channelId, form, ready, asked, sent, wish)
            is CreateGroupResult.Failed -> {
                val failure = result.failure
                form.sending = null
                form.attempt.failed(failure, sending)
                if (failure == CreateFailure.Refused) {
                    notOpened(if (result.neverLeft) OpenResult.Offline else OpenResult.GroupRefused, ready, asked)
                } else {
                    // The attempt says it. Released at once; what is read next must not hold the sheet.
                    show(ready.copy(opening = false, failed = null))
                    if (failure is CreateFailure.KeyUsed) failure.id?.takeIf { conversations.mayBring(asked.slug, it, sent) }?.let(conversations::noteSeen)
                    refresh()
                }
            }
            CreateGroupResult.SignInEnded -> show(null)
        }
    }

    /** The server has made or found it: the sheet goes, and the conversation opens. */
    private suspend fun openMade(channelId: String, form: Form, ready: NewMessageState.Ready, asked: Asked, sent: ConversationRepository.Asked, wish: Int) {
        if (conversations.mayBring(asked.slug, channelId, sent)) conversations.noteSeen(channelId)
        // Named and known for a group even when the list cannot be read. False when the user is out of it again, or the workspace was refused since.
        val isThere = list(asked.slug, channelId, ready, sent)
        if (!asked.stillCurrent) return
        val sending = form.sending
        form.sending = null
        if (!conversations.mayBring(asked.slug, channelId, sent)) {
            // As good as lost (UL-1110): a list that is asked for from now on may name it, and the next press finds it. Who was ticked stays.
            sending?.let { form.attempt.made(channelId, it, isShown = false) }
            releaseOutdated(ready)
            if (!closedChannels.isRefusedWorkspace(asked.slug)) refresh()
            return
        }
        show(null)
        // In doubt until the shell shows it: a newer wish, a removal or the end of the process may come first, and nobody is
        // told of the group then. The next press finds it.
        sending?.let { form.attempt.made(channelId, it, isShown = false) }
        val opening = ChannelOpening(channelId, form.signIn, asked.slug, wish, yields = true, isWanted = { conversations.mayBring(asked.slug, channelId, sent) }) { isOpen ->
            if (isOpen) sending?.let { form.attempt.shown(channelId, it) }
        }
        // At once: an opening that waited for the list could take the user away from
        // wherever they went meanwhile, with a draft there. The list catches up behind.
        if (isThere) openings.offer(opening)
        refresh()
    }

    private suspend fun notOpened(result: OpenResult, ready: NewMessageState.Ready, asked: Asked) {
        if (result == OpenResult.SignInEnded) return show(null)
        if (asked.isOutdated) return releaseOutdated(ready)
        // Released at once; what is read next must not hold the sheet.
        show(ready.copy(opening = false, failed = result))
        if (result != OpenResult.Forbidden && result != OpenResult.GroupRefused) return
        val readAt = closedChannels.nextMoment()
        val members = reloadedMembers(asked.slug) ?: return
        if (!asked.stillCurrent || closedChannels.isOutdated(asked.slug, readAt)) return
        val there = members.mapTo(mutableSetOf()) { it.userId }
        updateReady { it.copy(members = members, picked = it.picked.filterTo(mutableSetOf()) { id -> id in there }) }
    }

    /** The workspace was refused after the press: its answer changes nothing, and the people are read once it is open. */
    private fun releaseOutdated(ready: NewMessageState.Ready) {
        show(ready.copy(opening = false, failed = null))
    }

    /**
     * The button of a notice that a group exists already. One that is listed and not closed here opens at once. Any other is
     * asked for itself: a list can lack a group that exists, and a row can outlive a removal. Only its refusal or a removal
     * heard meanwhile says that the user is out.
     */
    fun openEarlierGroup() {
        // The sheet's own workspace, also when the user is just leaving it.
        val form = form ?: return
        val current = form.slug
        val ready = newMessageState.value as? NewMessageState.Ready ?: return
        if (ready.opening) return
        val id = form.attempt.state.value.earlier(form.opening, ready.picked)?.id ?: return
        val asked = nextRequest(current)
        show(ready.copy(opening = true, finding = true, failed = null))
        val wish = openings.ask()
        newMessageJob = viewModelScope.launch {
            signIns.boundOr(Unit, form.signIn) {
                val failed = if (id !in closedChannels && isListed(current, id)) null else ask(form, id)
                if (!asked.stillCurrent) return@boundOr
                // Refused since, also when the group was found: the sheet stays as it was.
                if (asked.isOutdated) return@boundOr releaseOutdated(ready)
                if (failed != null) return@boundOr show(ready.copy(opening = false, failed = failed.reason))
                show(null)
                openings.offer(ChannelOpening(id, form.signIn, current, wish, yields = true, isWanted = { !asked.isOutdated }))
                // The group answers: its messages are asked for again, and that opens it.
                if (id in closedChannels) closedChannels.retry(id)
                refresh()
            }
        }
    }

    /** [reason] is null when the notice itself says it. */
    private class NotFound(val reason: OpenResult?)

    /** Null when the group can open. */
    private suspend fun ask(form: Form, id: String): NotFound? {
        val sent = conversations.asking()
        val seen = conversations.accesses(id)
        val askedAt = closedChannels.nextMoment()
        val found = groups.find(form.slug, id)
        val isGone = when (found) {
            is FoundGroup.Readable ->
                if (add(form.slug, id, ConversationKind.GROUP, found.name, sent)) return null else conversations.isRemovedSince(id, sent)
            // Let in since the question: the refusal is the older news.
            FoundGroup.Gone -> conversations.accesses(id) == seen && !closedChannels.isOutdated(form.slug, askedAt) || conversations.isRemovedSince(id, sent)
            is FoundGroup.Unknown -> conversations.isRemovedSince(id, sent)
        }
        if (!isGone) return NotFound((found as? FoundGroup.Unknown)?.reason ?: OpenResult.Unavailable)
        form.attempt.earlierIsGone(id)
        return NotFound(reason = null)
    }

    /** False also when Room fails: the server is asked then. */
    private suspend fun isListed(slug: String, channelId: String): Boolean = try {
        conversations.isListed(slug, channelId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /** False when the user is out of it again. */
    private suspend fun list(slug: String, channelId: String, ready: NewMessageState.Ready, sent: ConversationRepository.Asked): Boolean {
        val name = ready.members.filter { it.userId in ready.picked }.joinToString(", ") { it.name }
        return add(slug, channelId, if (ready.isGroup) ConversationKind.GROUP else ConversationKind.DIRECT, name, sent)
    }

    private suspend fun add(slug: String, channelId: String, kind: ConversationKind, name: String, sent: ConversationRepository.Asked): Boolean = try {
        conversations.addCreated(slug, channelId, kind, name, asked = sent, isFound = true)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // It exists on the server; the list read brings it.
        true
    }

    /** Nobody who was ticked is dropped: the list may be the one that lacks them. */
    private suspend fun refreshPeople() {
        val form = form ?: return
        val asked = Asked(form.slug, pickerGeneration, closedChannels.nextMoment())
        val members = reloadedMembers(asked.slug)
        peopleJob = null
        val ready = newMessageState.value as? NewMessageState.Ready ?: return
        // Pressed since: they are still owed, and read once that has ended. So are those of before another refusal, by [peopleAskedAt].
        if (!asked.stillCurrent) return show(ready)
        if (members == null) isPeopleReadFailed = true else peopleAskedAt = asked.at
        show(if (members == null) ready else ready.copy(members = members))
    }

    private fun readPeopleAgain() {
        val ready = newMessageState.value as? NewMessageState.Ready ?: return
        if (ready.people != SheetPeople.Failed) return
        isPeopleReadFailed = false
        show(ready)
    }

    /** "Try again" of the sheet: of a refused workspace its list decides. What was ticked stays. */
    fun retryNewMessage() {
        if (closedChannels.isRefusedWorkspace(form?.slug)) refresh() else if (newMessageState.value is NewMessageState.Ready) readPeopleAgain() else startNewMessage()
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

        /** Of the names in a notice, in characters. */
        private const val NAMES_MAX = 40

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

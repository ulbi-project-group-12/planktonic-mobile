package app.mobile.ui.chats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ChannelAsk
import app.mobile.chats.ChannelClosure
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.chats.GroupMembership
import app.mobile.chats.LeaveResult
import app.mobile.chats.Participant
import app.mobile.chats.Unsent
import app.mobile.data.local.ConversationKind
import app.mobile.realtime.UnconfirmedRows
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * "About channel" of a group conversation (UL-625) or a project channel (UL-621); [participants] is null until they are
 * read, and again when they go by [UnconfirmedRows]. The people of a project channel are [ChannelMembersViewModel]'s.
 */
data class ChannelInfoState(
    val channelId: String = "",
    /** As it was listed; null until that is read. */
    val kind: ConversationKind? = null,
    /** Only a private channel can be left. */
    val isPrivate: Boolean = false,
    /** The group's own workspace: where it was listed when first read. Every request goes there. */
    val slug: String? = null,
    /** The group is not listed here (unless leaving it has just failed), or another workspace is shown: the screen goes. */
    val closed: Boolean = false,
    val participants: List<Participant>? = null,
    val loadFailed: Boolean = false,
    val leaving: Boolean = false,
    val leaveFailed: Boolean = false,
    /** The user is out; the shell closes the conversation ([app.mobile.chats.DepartedChats]). */
    val left: Boolean = false,
    /** What a leave would delete (UL-939); null until it is read, and while it cannot be. */
    val unsent: Unsent? = null,
    /** The read of [unsent] has failed: what is there is not known. */
    val unsentFailed: Boolean = false,
    /** The channel is not open to the user (UL-1055): who is in it is not told. Leaving it is possible. */
    val isRefused: Boolean = false,
    /** And that for certain: there is nothing to try. */
    val isLost: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ChannelInfoViewModel @Inject constructor(
    private val workspaces: WorkspaceRepository,
    private val membership: GroupMembership,
    private val conversations: ConversationRepository,
    signIns: SignIns,
    private val closedChannels: ClosedChannels = ClosedChannels(),
) : ViewModel() {
    private val mutableState = MutableStateFlow(ChannelInfoState())
    val state: StateFlow<ChannelInfoState> = mutableState.asStateFlow()
    private var loadJob: Job? = null
    private var leaveJob: Job? = null
    private var unsentJob: Job? = null

    /** How often the screen was left. */
    private var visits = 0

    /** The channel and the visit that have had their new tries, see [ClosedChannels.renew]: the background and a rotation are none. */
    private var renewed: Pair<String, Int>? = null

    /** [GroupMembership.removals] before the last leave: one that came since may have done its work. */
    private var removalsBeforeLeave = 0

    /** A connect came while nobody looked: the screen reads on its return. */
    private var isOutdated = false
    private val unconfirmed = UnconfirmedRows { isDue -> if (isDue()) mutableState.update { it.copy(participants = null, loadFailed = it.loadFailed || loadJob?.isActive != true) } }

    init {
        viewModelScope.launch {
            conversations.connects.distinctUntilChangedBy { it.count }.drop(1).collect {
                val state = mutableState.value
                if (state.channelId.isEmpty() || state.left) return@collect
                val isShown = unsentJob?.isActive == true
                loadJob?.cancel()
                if (unconfirmed.connected(viewModelScope, hasRows = state.participants != null, isShown)) mutableState.update { it.copy(participants = null) }
                isOutdated = true
                if (isShown) read(state.channelId)
            }
        }
        // The activity keeps this model across accounts.
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                loadJob?.cancel()
                leaveJob?.cancel()
                unsentJob?.cancel()
                mutableState.value = ChannelInfoState()
            }
        }
        viewModelScope.launch {
            combine(state.map { it.channelId }.distinctUntilChanged(), closedChannels.ids) { id, closed -> id to (id.lowercase() in closed) }.distinctUntilChanged().collect { (id, isRefused) ->
                val wasRefused = mutableState.value.isRefused
                mutableState.update { if (it.channelId != id) it else it.copy(isRefused = isRefused, participants = it.participants.takeUnless { isRefused }) }
                if (wasRefused && !isRefused) read(id)
            }
        }
        viewModelScope.launch {
            state.map { it.channelId }.distinctUntilChanged().flatMapLatest { id -> closedChannels.observe(id, conversations.observeLost(id)).map { id to (it == ChannelClosure.LOST) } }
                .collect { (id, isLost) -> mutableState.update { if (it.channelId != id) it else it.copy(isLost = isLost) } }
        }
        // After a failed leave: the group may have gone meanwhile, and a later removal may change no title.
        viewModelScope.launch {
            state.map { it.channelId.takeIf { _ -> it.leaveFailed } }.distinctUntilChanged().collectLatest { failed ->
                if (failed != null) membership.observeRemovals(failed).collect { read(failed) }
            }
        }
    }

    /** The screen of [channelId] is there; whichever of its effects comes first says so. */
    private fun visit(channelId: String) {
        val visit = channelId to visits
        if (renewed != visit) closedChannels.renew(channelId, ChannelAsk.PARTICIPANTS)
        renewed = visit
        show(channelId)
    }

    private fun show(channelId: String) =
        mutableState.update { if (it.channelId == channelId) it else ChannelInfoState(channelId, isRefused = channelId in closedChannels) }

    /** The screen is left, which a rotation or the background is not. */
    fun endVisit() {
        visits++
    }

    /**
     * Follows what a leave of [channelId] would delete, while the screen is shown: this model lives as long as the
     * activity. Beside the leave, which never waits for it. A failed read is tried again after a growing pause.
     */
    fun watchUnsent(channelId: String) {
        visit(channelId)
        if (isOutdated) read(channelId)
        unsentJob?.cancel()
        unsentJob = viewModelScope.launch {
            membership.observeUnsent(channelId)
                .retryWhen { failure, attempt ->
                    if (failure !is Exception || failure is CancellationException) return@retryWhen false
                    emit(null)
                    delay(minOf(LONGEST_UNSENT_RETRY_MS, UNSENT_RETRY_MS shl minOf(attempt, 4L).toInt()))
                    true
                }
                .collect { unsent -> mutableState.update { it.copy(unsent = unsent, unsentFailed = unsent == null) } }
        }
    }

    /** What was read ages unseen: the next [watchUnsent] starts from "not read". */
    fun stopWatchingUnsent() {
        unsentJob?.cancel()
        mutableState.update { it.copy(unsent = null, unsentFailed = false) }
    }

    /** "Try again" of a channel that is not open. */
    fun retryAccess() = closedChannels.retry(mutableState.value.channelId)

    /** "Try again". */
    fun reload(channelId: String) {
        closedChannels.renew(channelId, ChannelAsk.PARTICIPANTS)
        read(channelId)
    }

    /** Reads who is in [channelId], again when the screen or the name in the list changes. */
    fun load(channelId: String) {
        visit(channelId)
        read(channelId)
    }

    /** Also when nobody sees it: that is no visit. */
    private fun read(channelId: String) {
        loadJob?.cancel()
        show(channelId)
        isOutdated = false
        mutableState.update { it.copy(loadFailed = false, closed = false) }
        loadJob = viewModelScope.launch {
            val connect = conversations.connects.value.count
            try {
                val shown = workspaces.current.filterNotNull().first().slug
                val slug = mutableState.value.slug ?: shown
                val row = if (shown == slug) conversations.observe(slug).first().firstOrNull { it.id == channelId } else null
                val state = mutableState.value
                // After a leave without a clear answer the row can be gone because it worked, and this
                // screen is the only place to try again. Not once a removal has emptied the device.
                val canRetry = state.leaveFailed && !membership.isRemoved(channelId, since = removalsBeforeLeave)
                if (row == null && !(shown == slug && canRetry)) {
                    // While the user leaves, the row going is the leave's own doing.
                    if (shown != slug || !(state.leaving || state.left)) mutableState.update { it.copy(closed = true) }
                    return@launch
                }
                mutableState.update { it.copy(slug = slug, kind = row?.kind ?: it.kind, isPrivate = row?.isPrivate ?: it.isPrivate) }
                if (mutableState.value.kind == ConversationKind.CHANNEL || channelId in closedChannels) return@launch
                if (!membership.mayAsk(channelId)) {
                    mutableState.update { it.copy(loadFailed = true) }
                    return@launch
                }
                val participants = membership.participants(slug, channelId)
                // From before a connect, which reads them again.
                if (conversations.connects.value.count != connect) return@launch
                unconfirmed.settle()
                mutableState.update { it.copy(participants = participants.takeUnless { _ -> channelId in closedChannels }) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (conversations.connects.value.count != connect) return@launch
                val isUnconfirmed = unconfirmed.failed(conversations.connects.value.isLive)
                mutableState.update { it.copy(participants = it.participants.takeUnless { isUnconfirmed }, loadFailed = true) }
            }
        }
    }

    fun leave() {
        val channelId = mutableState.value.channelId
        // Never the workspace of this moment: a 404 from another one would pass for "already left".
        val slug = mutableState.value.slug ?: return
        if (mutableState.value.leaving) return
        mutableState.update { it.copy(leaving = true, leaveFailed = false) }
        leaveJob = viewModelScope.launch {
            removalsBeforeLeave = membership.removals(channelId)
            val result = membership.leave(slug, channelId)
            mutableState.update {
                // Another group is on screen meanwhile: its state is its own.
                if (it.channelId != channelId) {
                    it
                } else {
                    it.copy(
                        leaving = false,
                        leaveFailed = result == LeaveResult.FAILED,
                        left = result == LeaveResult.LEFT,
                        // The shell closes only what was left; here the chat stays, and this screen has nothing more to do.
                        closed = it.closed || result == LeaveResult.OUT,
                    )
                }
            }
        }
    }

    internal companion object {
        const val UNSENT_RETRY_MS = 2_000L
        const val LONGEST_UNSENT_RETRY_MS = 30_000L
    }
}

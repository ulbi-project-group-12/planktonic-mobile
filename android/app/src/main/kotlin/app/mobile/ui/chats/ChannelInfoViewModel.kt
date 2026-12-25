package app.mobile.ui.chats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ConversationRepository
import app.mobile.chats.GroupMembership
import app.mobile.chats.LeaveResult
import app.mobile.chats.Participant
import app.mobile.chats.Unsent
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** "About channel" of a group conversation (UL-625); [participants] is null until they are read. */
data class ChannelInfoState(
    val channelId: String = "",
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
    /** What a leave would delete (UL-939); null until it is read, and when it cannot be. */
    val unsent: Unsent? = null,
)

@HiltViewModel
class ChannelInfoViewModel @Inject constructor(
    private val workspaces: WorkspaceRepository,
    private val membership: GroupMembership,
    private val conversations: ConversationRepository,
    signIns: SignIns,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ChannelInfoState())
    val state: StateFlow<ChannelInfoState> = mutableState.asStateFlow()
    private var loadJob: Job? = null
    private var leaveJob: Job? = null
    private var unsentJob: Job? = null

    /** [GroupMembership.removals] before the last leave: one that came since may have done its work. */
    private var removalsBeforeLeave = 0

    init {
        // The activity keeps this model across accounts.
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                loadJob?.cancel()
                leaveJob?.cancel()
                unsentJob?.cancel()
                mutableState.value = ChannelInfoState()
            }
        }
        // After a failed leave: the group may have gone meanwhile, and a later removal may change no title.
        viewModelScope.launch {
            state.map { it.channelId.takeIf { _ -> it.leaveFailed } }.distinctUntilChanged().collectLatest { failed ->
                if (failed != null) membership.observeRemovals(failed).collect { load(failed) }
            }
        }
    }

    /** Reads who is in [channelId], again when the screen or the group's name in the list changes. */
    fun load(channelId: String) {
        loadJob?.cancel()
        mutableState.update {
            if (it.channelId == channelId) it.copy(loadFailed = false, closed = false) else ChannelInfoState(channelId)
        }
        // Beside the leave, which never waits for it. A new start also reads again after a failure.
        unsentJob?.cancel()
        unsentJob = viewModelScope.launch {
            membership.observeUnsent(channelId)
                .map<Unsent, Unsent?> { it }
                .catch { emit(null) }
                .collect { unsent -> mutableState.update { it.copy(unsent = unsent) } }
        }
        loadJob = viewModelScope.launch {
            try {
                val shown = workspaces.current.filterNotNull().first().slug
                val slug = mutableState.value.slug ?: shown
                val listed = shown == slug && conversations.observe(slug).first().any { it.id == channelId }
                val state = mutableState.value
                // After a leave without a clear answer the row can be gone because it worked, and this
                // screen is the only place to try again. Not once a removal has emptied the device.
                val canRetry = state.leaveFailed && !membership.isRemoved(channelId, since = removalsBeforeLeave)
                if (!listed && !(shown == slug && canRetry)) {
                    // While the user leaves, the row going is the leave's own doing.
                    if (shown != slug || !(state.leaving || state.left)) mutableState.update { it.copy(closed = true) }
                    return@launch
                }
                mutableState.update { it.copy(slug = slug) }
                val participants = membership.participants(slug, channelId)
                mutableState.update { it.copy(participants = participants) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableState.update { it.copy(loadFailed = true) }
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
                    it.copy(leaving = false, leaveFailed = result == LeaveResult.FAILED, left = result == LeaveResult.LEFT)
                }
            }
        }
    }
}

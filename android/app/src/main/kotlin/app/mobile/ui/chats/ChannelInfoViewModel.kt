package app.mobile.ui.chats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ConversationRepository
import app.mobile.chats.GroupMembership
import app.mobile.chats.LeaveResult
import app.mobile.chats.Participant
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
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

    /** [GroupMembership.removals] when leaving failed last. */
    private var removalsAtFailure = 0

    init {
        // The activity keeps this model across accounts.
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                loadJob?.cancel()
                leaveJob?.cancel()
                mutableState.value = ChannelInfoState()
            }
        }
    }

    /** Reads who is in [channelId], again when the screen or the group's name in the list changes. */
    fun load(channelId: String) {
        loadJob?.cancel()
        mutableState.update {
            if (it.channelId == channelId) it.copy(loadFailed = false, closed = false) else ChannelInfoState(channelId)
        }
        loadJob = viewModelScope.launch {
            try {
                val shown = workspaces.current.filterNotNull().first().slug
                val slug = mutableState.value.slug ?: shown
                val listed = shown == slug && conversations.observe(slug).first().any { it.id == channelId }
                val state = mutableState.value
                // After a leave without a clear answer the row can be gone because it worked, and this
                // screen is the only place to try again. A removal since then says that the user is out.
                val canRetry = state.leaveFailed && membership.removals(channelId) == removalsAtFailure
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
            val result = membership.leave(slug, channelId)
            if (mutableState.value.channelId == channelId) removalsAtFailure = membership.removals(channelId)
            mutableState.update {
                // Another group is on screen meanwhile: its state is its own.
                if (it.channelId != channelId) {
                    it
                } else {
                    it.copy(leaving = false, leaveFailed = result == LeaveResult.FAILED, left = result == LeaveResult.LEFT)
                }
            }
            // The group may have left the list while the request was out, which load() let pass then.
            if (result == LeaveResult.FAILED && mutableState.value.channelId == channelId) load(channelId)
        }
    }
}

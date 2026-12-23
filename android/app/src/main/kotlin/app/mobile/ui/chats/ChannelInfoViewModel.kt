package app.mobile.ui.chats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** "About channel" of a group conversation (UL-625); [participants] is null until they are read. */
data class ChannelInfoState(
    val channelId: String = "",
    val participants: List<Participant>? = null,
    val loadFailed: Boolean = false,
    val leaving: Boolean = false,
    val leaveFailed: Boolean = false,
    /** The user is out: the screen closes the conversation, then calls [ChannelInfoViewModel.consumeLeft]. */
    val left: Boolean = false,
)

@HiltViewModel
class ChannelInfoViewModel @Inject constructor(
    private val workspaces: WorkspaceRepository,
    private val membership: GroupMembership,
    signIns: SignIns,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ChannelInfoState())
    val state: StateFlow<ChannelInfoState> = mutableState.asStateFlow()
    private var loadJob: Job? = null
    private var leaveJob: Job? = null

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

    /** Reads who is in [channelId], again when the screen or the group changes. */
    fun load(channelId: String) {
        loadJob?.cancel()
        mutableState.update {
            if (it.channelId == channelId) it.copy(loadFailed = false) else ChannelInfoState(channelId)
        }
        loadJob = viewModelScope.launch {
            try {
                val slug = workspaces.current.first()?.slug ?: return@launch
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
        if (channelId.isEmpty() || mutableState.value.leaving) return
        mutableState.update { it.copy(leaving = true, leaveFailed = false) }
        leaveJob = viewModelScope.launch {
            val slug = workspaces.current.first()?.slug
            val result = slug?.let { membership.leave(it, channelId) } ?: LeaveResult.ABANDONED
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

    fun consumeLeft() {
        mutableState.update { it.copy(left = false) }
    }
}

package app.mobile.ui.chats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.AcceptResult
import app.mobile.chats.ChannelInviteLink
import app.mobile.chats.ChannelInvites
import app.mobile.chats.PendingChannelInvite
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The invitation on screen. [link] is null for a damaged one, whose [result] is [AcceptResult.UNAVAILABLE] from the start.
 * A press is for the [opening] and the [signIn] that were shown, never for what came in their place.
 */
data class ChannelInviteState(
    val link: ChannelInviteLink?,
    val busy: Boolean = false,
    val result: AcceptResult? = null,
    val opening: Int = 0,
    val signIn: Int? = null,
) {
    /** Pressing again could change something. */
    val canAccept: Boolean get() = !busy && result != AcceptResult.EXPIRED && result != AcceptResult.UNAVAILABLE
}

/** [name] is null when the stored list has no such workspace: what a link calls it is anybody's text and is not shown. */
data class WorkspaceSwitch(val name: String?)

/** An opened invitation to a private channel (UL-621), over whatever the signed-in user is looking at. */
@HiltViewModel
class ChannelInviteViewModel @Inject constructor(
    private val pending: PendingChannelInvite,
    private val invites: ChannelInvites,
    signIns: SignIns,
    workspaces: WorkspaceRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow<ChannelInviteState?>(null)

    /** Null when there is none for this user. */
    val state: StateFlow<ChannelInviteState?> = mutableState.asStateFlow()

    /**
     * The workspace the app goes to when the channel opens; null while that is the one shown. Nothing the user has
     * written is lost by that: drafts, chosen files and an open edit belong to their channel and wait there.
     */
    val switchesTo: StateFlow<WorkspaceSwitch?> = combine(mutableState, workspaces.workspaces, workspaces.current) { shown, all, current ->
        val slug = shown?.link?.slug
        if (slug == null || current == null || current.slug == slug) null else WorkspaceSwitch(all.firstOrNull { it.slug == slug }?.name)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private var acceptJob: Job? = null

    init {
        viewModelScope.launch {
            var openings = 0
            combine(pending.opened, signIns.changes, signIns.user) { _, _, _ -> }.collect {
                val opened = pending.claim()
                val shown = mutableState.value
                // The same link tapped again changes nothing while its screen is open.
                if (opened != null && shown != null && shown.link == opened.link && shown.signIn == opened.signIn) return@collect
                acceptJob?.cancel()
                mutableState.value = opened?.let {
                    ChannelInviteState(it.link, result = AcceptResult.UNAVAILABLE.takeIf { _ -> it.link == null }, opening = ++openings, signIn = it.signIn)
                }
            }
        }
    }

    /** [seen]: the state of the dialog that was pressed. */
    fun accept(seen: ChannelInviteState) {
        val shown = mutableState.value?.takeIf { it.opening == seen.opening } ?: return
        val link = shown.link ?: return
        if (!shown.canAccept) return
        mutableState.value = shown.copy(busy = true, result = null)
        acceptJob = viewModelScope.launch {
            // After a list that failed only the list is missing: the invitation is used.
            val result = if (shown.result == AcceptResult.JOINED) invites.enter(link, shown.signIn) else invites.accept(link, shown.signIn)
            when (result) {
                AcceptResult.OPENED -> pending.close(link)
                AcceptResult.SIGN_IN_ENDED -> Unit
                else -> mutableState.value = shown.copy(result = result)
            }
        }
    }

    /** Not while the answer is out: the channel would open later, out of nowhere. */
    fun dismiss(seen: ChannelInviteState) {
        val shown = mutableState.value?.takeIf { it.opening == seen.opening } ?: return
        if (!shown.busy) pending.close(shown.link)
    }
}

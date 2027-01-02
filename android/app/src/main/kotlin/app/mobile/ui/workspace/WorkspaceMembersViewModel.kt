package app.mobile.ui.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.Reauthentication
import app.mobile.auth.SignIns
import app.mobile.chats.ChannelOpening
import app.mobile.chats.ConversationRepository
import app.mobile.chats.OpenResult
import app.mobile.data.local.ConversationKind
import app.mobile.push.PendingPushOpen
import app.mobile.tasks.Place
import app.mobile.workspace.WorkspaceMember
import app.mobile.workspace.WorkspaceMembersRepository
import app.mobile.workspace.WorkspaceMembersState
import app.mobile.workspace.WorkspaceRepository
import app.mobile.workspace.WorkspaceRole
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** "Message" in the list: the conversation with somebody is asked for, or could not be opened. */
sealed interface MemberConversation {
    data object Opening : MemberConversation
    data class Failed(val result: OpenResult) : MemberConversation
}

/** What the list shows, with the place that it is of: one value, so that no row is ever taken for one of another workspace. */
data class ShownMembers(val place: Place? = null, val state: WorkspaceMembersState = WorkspaceMembersState())

/** The people of the workspace that is open (UL-627). What the screen shows is in [WorkspaceMembersRepository]. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class WorkspaceMembersViewModel @Inject constructor(
    workspaces: WorkspaceRepository,
    private val members: WorkspaceMembersRepository,
    private val conversations: ConversationRepository,
    pushOpen: PendingPushOpen,
    private val signIns: SignIns,
) : ViewModel() {
    private val openings = pushOpen.openings

    /** Null without a workspace. Changes when the list must be shown anew. */
    val place: StateFlow<Place?> = combine(signIns.changes, workspaces.current.map { it?.slug }.distinctUntilChanged()) { signIn, slug -> if (signIn == null || slug == null) null else Place(signIn, slug) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val shown: StateFlow<ShownMembers> = place.flatMapLatest { at -> if (at == null) flowOf(ShownMembers()) else members.stateWithBlocked(at).map { ShownMembers(at, it) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ShownMembers())

    /** The reader's own id, null while it is not known. */
    val viewerId: StateFlow<String?> get() = signIns.user

    /** "Confirm it's you", for a transfer. */
    val reauthentication: Reauthentication get() = members.reauthentication

    private val conversationState = MutableStateFlow<MemberConversation?>(null)
    val conversation: StateFlow<MemberConversation?> = conversationState.asStateFlow()
    private var opening: Job? = null

    private val wishState = MutableStateFlow(false)

    /** "Members" was picked in the menu of the workspaces, in whichever tab: the shell opens the list, once. */
    val wish: StateFlow<Boolean> = wishState.asStateFlow()

    init {
        viewModelScope.launch {
            place.collect {
                wishState.value = false
                leave()
            }
        }
    }

    fun wishOpen() {
        members.start(place.value ?: return)
        leave()
        wishState.value = true
    }

    /** True once for each wish. */
    fun takeWish(): Boolean = wishState.compareAndSet(expect = true, update = false)

    /** The list is on screen; the result takes it off again, for the place that it was in. */
    fun show(): () -> Unit {
        val shown = place.value ?: return {}
        members.show(shown)
        return { members.hide(shown) }
    }

    // Each with the place of the [shown] rows that were pressed: they stay on screen for a moment after a switch, and the next workspace can have the same people.

    fun refresh(at: Place?) = on(at, members::refresh)
    fun setRole(at: Place?, userId: String, role: WorkspaceRole) = on(at) { members.setRole(it, userId, role) }
    fun remove(at: Place?, userId: String) = on(at) { members.remove(it, userId) }
    fun transfer(at: Place?, userId: String) = on(at) { members.transfer(it, userId) }

    /** The dialog of a transfer opens or closes. */
    fun endTransfer(at: Place?) = on(at, members::endTransfer)

    private fun on(at: Place?, act: (Place) -> Unit) {
        if (at != null && at == place.value) act(at)
    }

    /** Opens the direct message with [person], as "New message" does. Not with somebody whose account is blocked. */
    fun message(at: Place?, person: WorkspaceMember) = on(at) { ask(it, person) }

    private fun ask(at: Place, person: WorkspaceMember) {
        if (conversationState.value == MemberConversation.Opening) return
        // Also when the list has said so since the press.
        if (person.isBlocked || shown.value.state.people.orEmpty().any { it.userId == person.userId && it.isBlocked }) return
        conversationState.value = MemberConversation.Opening
        val wish = openings.ask()
        opening = viewModelScope.launch {
            signIns.boundOr(Unit, at.signIn) {
                val sent = conversations.asking()
                val result = conversations.openDirectMessage(at.slug, person.userId)
                if (result is OpenResult.Opened) opened(at, person, result.channelId, sent, wish) else failed(at, result)
            }
        }
    }

    private suspend fun opened(at: Place, person: WorkspaceMember, channelId: String, sent: ConversationRepository.Asked, wish: Int) {
        conversationState.value = null
        // False when the reader is out of it again, or the workspace was refused since.
        val isThere = try {
            conversations.addCreated(at.slug, channelId, ConversationKind.DIRECT, person.name, asked = sent, isFound = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // It exists on the server; the list brings it.
            true
        }
        if (isThere) openings.offer(ChannelOpening(channelId, at.signIn, at.slug, wish, yields = true, isWanted = { conversations.mayBring(at.slug, channelId, sent) }))
        // Not in this job, which ends with the screen that the conversation takes the place of.
        viewModelScope.launch {
            signIns.boundOr(Unit, at.signIn) {
                try {
                    conversations.refresh(at.slug)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The next read of the list makes up for it.
                }
            }
        }
    }

    private fun failed(at: Place, result: OpenResult) {
        conversationState.value = if (result == OpenResult.SignInEnded) null else MemberConversation.Failed(result)
        // They may be out of the workspace.
        if (result == OpenResult.Forbidden) members.reread(at)
    }

    /** The screen is gone: a conversation that is not ready yet opens over nothing else, and nothing more is sent for a transfer. */
    fun leave() {
        members.leaveTransfers()
        opening?.cancel()
        opening = null
        conversationState.value = null
    }
}

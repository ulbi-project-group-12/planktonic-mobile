package app.mobile.ui.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.OfSignIn
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.onlyFor
import app.mobile.push.PendingPushOpen
import app.mobile.workspace.InviteLink
import app.mobile.workspace.InvitePreview
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.Workspace
import app.mobile.workspace.WorkspaceRepository
import app.mobile.workspace.WorkspaceResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The list as the screens see it. [synced]: the server answered at least once since launch. */
data class WorkspacesState(
    val workspaces: List<Workspace>,
    val current: Workspace?,
    val synced: Boolean,
    val syncFailed: Boolean,
)

/** An invitation being looked at: loading, ready to accept, or failed with [result]. */
sealed interface InviteState {
    data object Loading : InviteState

    data class Ready(val preview: InvitePreview) : InviteState

    data class Failed(val result: WorkspaceResult) : InviteState
}

data class WorkspaceFormState(val busy: Boolean = false, val result: WorkspaceResult? = null)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class WorkspaceViewModel @Inject constructor(
    private val repository: WorkspaceRepository,
    private val pendingInvite: PendingInvite,
    private val signIns: SignIns,
    private val pushOpen: PendingPushOpen = PendingPushOpen(),
) : ViewModel() {
    private val synced = MutableStateFlow(false)
    private val syncFailed = MutableStateFlow(false)

    val state: StateFlow<WorkspacesState?> =
        signIns.changes.flatMapLatest { signIn ->
            combine(repository.workspaces, repository.current, synced, syncFailed) { list, current, ok, failed ->
                OfSignIn<WorkspacesState?>(signIn, WorkspacesState(list, current, ok, failed))
            }
        }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
            .onlyFor(signIns.changes) { signIns.current }

    /** The pending invitation's details, fetched whenever a new token arrives or another user signs in. */
    val invite: StateFlow<InviteState?> = combine(pendingInvite.token, signIns.changes) { token, signIn -> token.takeIf { signIn != null } to signIn }
        .flatMapLatest { (token, signIn) ->
            val shown = if (token == null) {
                flowOf<InviteState?>(null)
            } else {
                flow<InviteState?> {
                    emit(InviteState.Loading)
                    val (preview, result) = repository.previewInvite(token)
                    if (result != WorkspaceResult.SignInEnded) emit(preview?.let(InviteState::Ready) ?: InviteState.Failed(result))
                }
            }
            shown.map { OfSignIn(signIn, it) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        .onlyFor(signIns.changes) { signIns.current }

    private val creatingState = MutableStateFlow(false)

    /** The create form is open; it closes by itself once the workspace exists (the user is in it). */
    val creating: StateFlow<Boolean> = creatingState.asStateFlow()

    private val formState = MutableStateFlow(WorkspaceFormState())
    val form: StateFlow<WorkspaceFormState> = formState.asStateFlow()

    private var submitting: Job? = null

    init {
        // The activity keeps this model across accounts: each sign-in starts afresh, with its own list.
        viewModelScope.launch {
            signIns.changes.collect { signIn ->
                submitting?.cancel()
                formState.value = WorkspaceFormState()
                creatingState.value = false
                synced.value = false
                syncFailed.value = false
                if (signIn != null) refresh()
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            try {
                repository.refresh()
                synced.value = true
                syncFailed.value = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SignInChangedException) {
                // The next sign-in reads its own.
            } catch (_: Exception) {
                syncFailed.value = true
            }
        }
    }

    /** A conversation that the user opened after this choice and before its answer is where they stay. */
    fun select(slug: String) = submit {
        val asked = pushOpen.openings.ask()
        repository.select(slug) { !pushOpen.openings.isOvertaken(asked) }
    }

    fun startCreate() {
        clearResult()
        creatingState.value = true
    }

    fun cancelCreate() {
        clearResult()
        creatingState.value = false
    }

    fun create(name: String, slug: String) = submit {
        repository.create(name, slug).also { if (it is WorkspaceResult.Success) creatingState.value = false }
    }

    /** A pasted invitation link or token; false when it is not one, so the field can say so. */
    fun openInvite(text: String): Boolean {
        val token = InviteLink.token(text) ?: return false
        formState.value = WorkspaceFormState()
        pendingInvite.set(token)
        return true
    }

    fun acceptInvite() {
        val token = pendingInvite.token.value ?: return
        submit { repository.acceptInvite(token) }
    }

    fun dismissInvite() {
        pendingInvite.set(null)
        formState.value = WorkspaceFormState()
    }

    fun clearResult() {
        if (!formState.value.busy) formState.value = WorkspaceFormState()
    }

    private fun submit(action: suspend () -> WorkspaceResult) {
        if (formState.value.busy) return
        formState.value = WorkspaceFormState(busy = true)
        submitting = viewModelScope.launch {
            val result = action()
            formState.value = WorkspaceFormState(result = result.takeUnless { it is WorkspaceResult.Success })
        }
    }
}

package app.mobile.ui.saved

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.MessageRepository
import app.mobile.chats.SavedEntry
import app.mobile.chats.SavedListState
import app.mobile.chats.SavedNotice
import app.mobile.chats.SavedRepository
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The "Saved" list of the workspace on screen (UL-606); what it knows is the [SavedRepository]'s. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SavedViewModel @Inject constructor(
    private val saved: SavedRepository,
    private val messages: MessageRepository,
    workspaces: WorkspaceRepository,
    private val signIns: SignIns,
) : ViewModel() {
    private val slug = workspaces.current.map { it?.slug }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Null until the workspace is known. */
    val list: StateFlow<SavedListState?> = combine(saved.list, slug) { state, slug -> state?.takeIf { it.slug == slug } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** By user id in lower case. */
    val names: StateFlow<Map<String, String>> = slug
        .flatMapLatest { current -> current?.let(messages::observeMemberNames)?.catch { emit(emptyMap()) } ?: flowOf(emptyMap()) }
        .map { all -> all.mapKeys { it.key.lowercase() } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val readerId: StateFlow<String?> = messages.observeCurrentUserId().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val noticeState = MutableStateFlow<SavedNotice?>(null)
    val notice: StateFlow<SavedNotice.Kind?> = noticeState.map { it?.kind }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var showing: Job? = null

    init {
        viewModelScope.launch { saved.notices.filter { it.fromList && it.slug == slug.value && it.signIn == signIns.current }.collect { noticeState.value = it } }
        // Also while the screen is closed: this model outlives the sign-in.
        viewModelScope.launch { signIns.changes.collect { current -> noticeState.update { notice -> notice?.takeIf { it.signIn == current } } } }
    }

    /** The screen appeared; it follows the workspace until [hide]. */
    fun show() {
        showing?.cancel()
        showing = viewModelScope.launch {
            slug.collectLatest { current ->
                // It stays when the screen is only made anew.
                noticeState.update { notice -> notice?.takeIf { it.slug == current } }
                if (current == null) return@collectLatest
                saved.openList(current)
                try {
                    messages.refreshMembers(current)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The stored names stay.
                }
            }
        }
    }

    fun hide() {
        showing?.cancel()
        showing = null
        saved.closeList()
    }

    fun reload() {
        slug.value?.let(saved::openList)
    }

    fun loadOlder() = saved.loadOlder()

    fun remove(entry: SavedEntry) {
        noticeState.value = null
        saved.set(entry.message.channelId, entry.messageId, on = false, fromList = true)
    }

    fun consumeNotice() {
        noticeState.value = null
    }
}

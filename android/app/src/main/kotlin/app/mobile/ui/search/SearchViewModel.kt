package app.mobile.ui.search

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ClosedChannels
import app.mobile.chats.Conversation
import app.mobile.chats.ConversationRepository
import app.mobile.data.local.ConversationKind
import app.mobile.realtime.ListTrust
import app.mobile.search.SearchFilters
import app.mobile.search.SearchRepository
import app.mobile.search.SearchState
import app.mobile.tasks.Place
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectRepository
import app.mobile.workspace.WorkspaceMembersRepository
import app.mobile.workspace.WorkspaceMembersState
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the screen offers to choose from and names conversations by; empty for a workspace that is refused. */
data class SearchOffer(
    val projects: List<Project> = emptyList(),
    val conversations: List<Conversation> = emptyList(),
) {
    /** Of a project, the archived ones too. */
    fun channelsOf(projectId: String?): List<Conversation> {
        val key = projects.firstOrNull { it.id == projectId }?.key ?: return emptyList()
        return conversations.filter { it.kind == ConversationKind.CHANNEL && it.projectKey == key }
    }

    fun nameOf(channelId: String): String? = conversations.firstOrNull { it.id.equals(channelId, ignoreCase = true) }?.name
}

/**
 * The "Search" tab (UL-679). It lives as long as the signed-in shell, so leaving the tab keeps the field; what was
 * found is the [SearchRepository]'s.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SearchViewModel @Inject constructor(
    private val search: SearchRepository,
    workspaces: WorkspaceRepository,
    conversations: ConversationRepository,
    projects: ProjectRepository,
    private val members: WorkspaceMembersRepository,
    closed: ClosedChannels,
    signIns: SignIns,
) : ViewModel() {
    private val place: StateFlow<Place?> = combine(workspaces.current.map { it?.slug }, signIns.changes) { slug, signIn ->
        if (slug == null || signIn == null) null else Place(signIn, slug)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    var text by mutableStateOf("")
        private set

    /** The place in the results: a jump to a message leaves the tab. */
    var list by mutableStateOf(LazyListState())
        private set

    val state: StateFlow<SearchState?> = combine(search.state, place) { state, place -> state.takeIf { it.slug == place?.slug && place != null } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val isRefused = combine(place, closed.workspaces) { place, refused -> place?.slug in refused }.distinctUntilChanged()

    private val listed = place.flatMapLatest { at ->
        if (at == null) flowOf(null) else projects.observe(at.signIn, at.slug)
    }

    val offer: StateFlow<SearchOffer> = combine(
        listed,
        place.flatMapLatest { at -> at?.let { conversations.observeList(it.slug) } ?: flowOf(null) },
        isRefused,
    ) { rows, chats, refused ->
        if (refused) SearchOffer() else SearchOffer(rows.orEmpty(), chats?.takeIf { it.trust == ListTrust.SHOWN }?.rows.orEmpty())
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SearchOffer())

    val authors: StateFlow<WorkspaceMembersState> = place.flatMapLatest { at -> at?.let(members::state) ?: flowOf(WorkspaceMembersState()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, WorkspaceMembersState())

    private var authorsShown: Place? = null

    init {
        viewModelScope.launch {
            var last: Place? = null
            place.collect { now ->
                // Of another workspace or account nothing stays in the field.
                if (last != null && now != last) {
                    text = ""
                    list = LazyListState()
                }
                if (now != null) last = now
                search.openWorkspace(now?.slug)
            }
        }
        viewModelScope.launch { listed.collect { rows -> search.offer(rows?.mapTo(mutableSetOf()) { it.id }) } }
    }

    fun show() = search.show()

    fun hide() = search.hide()

    fun type(next: String) {
        text = next
        search.type(next)
    }

    fun submit() = search.submit(text)

    fun applyFilters(filters: SearchFilters) = search.applyFilters(filters)

    fun retry() = search.retry()

    fun loadMore() = search.loadMore()

    /** The filter sheet is open: the people for "Author" are read, by the rules of the members' list. */
    fun showAuthors() {
        hideAuthors()
        authorsShown = place.value?.also(members::show)
    }

    fun hideAuthors() {
        authorsShown?.let(members::hide)
        authorsShown = null
    }

    fun reloadAuthors() {
        authorsShown?.let(members::refresh)
    }
}

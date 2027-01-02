package app.mobile.ui.projects

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.projects.NewProjectState
import app.mobile.projects.NewProjects
import app.mobile.projects.ProjectField
import app.mobile.projects.ProjectPage
import app.mobile.projects.ProjectPages
import app.mobile.projects.ProjectPlace
import app.mobile.tasks.Place
import app.mobile.ui.feed.SavedTexts
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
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

/** The screens of projects (UL-631) in the workspace that is open. What they show and what is typed in them is in [ProjectPages] and [NewProjects]. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ProjectsViewModel @Inject constructor(
    workspaces: WorkspaceRepository,
    private val pages: ProjectPages,
    private val new: NewProjects,
    private val signIns: SignIns,
    savedState: SavedStateHandle,
    savedTexts: SavedTexts,
) : ViewModel() {
    private val drafts = ProjectDrafts(savedState, savedTexts)

    /** Null without a workspace. */
    val workspaceName: StateFlow<String?> = workspaces.current.map { it?.name }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val place: StateFlow<Place?> = combine(signIns.changes, workspaces.current.map { it?.slug }.distinctUntilChanged()) { signIn, slug -> if (signIn == null || slug == null) null else Place(signIn, slug) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val newProject: StateFlow<NewProjectState> = place.flatMapLatest { it?.let(new::state) ?: flowOf(NewProjectState()) }.stateIn(viewModelScope, SharingStarted.Eagerly, NewProjectState())

    private val newWishState = MutableStateFlow(false)

    /** "New project" was picked in the menu of the workspaces, in whichever tab: the shell opens the form, once. */
    val newWish: StateFlow<Boolean> = newWishState.asStateFlow()

    init {
        viewModelScope.launch {
            var restored: String? = null
            combine(signIns.changes, pages.edits, new.forms) { signIn, edits, forms -> Triple(signIn, edits, forms) }.collect { (signIn, edits, forms) ->
                val owner = signIns.currentId
                // Once for each sign-in, before anything is written over it.
                if (signIn != null && owner != null && restored != owner) {
                    restored = owner
                    for (saved in drafts.of(owner)) {
                        val at = Place(signIn, saved.slug)
                        if (saved.projectKey == null) new.restore(at, ProjectDrafts.formOf(saved)) else pages.restore(ProjectPlace(at, saved.projectKey), ProjectDrafts.draftsOf(saved))
                    }
                }
                // As they are now, with what was just put back.
                val mine = pages.edits.value.entries.filter { it.key.place.signIn == signIn }
                drafts.put(owner.takeIf { signIn != null }, mine.groupBy({ it.key.place }) { it.key.key to it.value }.mapValues { it.value.toMap() }, new.forms.value.filterKeys { it.signIn == signIn })
            }
        }
        viewModelScope.launch { place.collect { at -> newWishState.value = false; at?.let(new::readRight) } }
    }

    override fun onCleared() = drafts.release()

    private fun at(slug: String, key: String): ProjectPlace? = place.value?.takeIf { it.slug == slug }?.let { ProjectPlace(it, key) }

    /** Nothing while another workspace is open than that of the page. */
    fun page(slug: String, key: String): Flow<ProjectPage> = place.flatMapLatest { if (it?.slug == slug) pages.page(ProjectPlace(it, key)) else flowOf(ProjectPage()) }

    /** The page is on screen; the result takes it off again, for the place that it was in. */
    fun show(slug: String, key: String): () -> Unit {
        val shown = at(slug, key) ?: return {}
        pages.show(shown)
        return { pages.hide(shown) }
    }

    /** Changes when a page must be shown anew. */
    val places: StateFlow<Place?> get() = place

    fun retry(slug: String, key: String) = on(slug, key, pages::retry)
    fun startEdit(slug: String, key: String) = on(slug, key, pages::startEdit)
    fun type(slug: String, key: String, field: ProjectField, text: String) = on(slug, key) { pages.type(it, field, text) }
    fun save(slug: String, key: String) = on(slug, key, pages::save)
    fun dropEdit(slug: String, key: String) = on(slug, key, pages::drop)
    fun keepMine(slug: String, key: String) = on(slug, key, pages::keepMine)
    fun keepTheirs(slug: String, key: String) = on(slug, key, pages::keepTheirs)
    fun closeQuestion(slug: String, key: String) = on(slug, key, pages::closeQuestion)

    private fun on(slug: String, key: String, act: (ProjectPlace) -> Unit) {
        at(slug, key)?.let(act)
    }

    fun wishNew() {
        if (newProject.value.canCreate != true) return
        place.value?.let(new::start)
        newWishState.value = true
    }

    /** True once for each wish. */
    fun takeNewWish(): Boolean = newWishState.compareAndSet(expect = true, update = false)

    fun typeNewName(text: String) = onNew { new.typeName(it, text) }
    fun typeNewKey(text: String) = onNew { new.typeKey(it, text) }
    fun typeNewDescription(text: String) = onNew { new.typeDescription(it, text) }
    fun submitNew() = onNew(new::submit)
    fun dropNew() = onNew(new::drop)
    fun openedNew() = onNew(new::opened)

    private fun onNew(act: (Place) -> Unit) {
        place.value?.let(act)
    }
}

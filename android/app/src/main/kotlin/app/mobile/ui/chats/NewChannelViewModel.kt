package app.mobile.ui.chats

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.Conversation
import app.mobile.chats.ConversationRepository
import app.mobile.chats.CreateChannelResult
import app.mobile.chats.NewChannels
import app.mobile.data.local.ConversationKind
import app.mobile.push.PendingPushOpen
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.trimmedByApi
import app.mobile.ui.feed.SavedTexts
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** `CHANNEL_NAME_MAX_LENGTH` and `CHANNEL_DESCRIPTION_MAX_LENGTH` in packages/contracts; both count UTF-16 units. */
const val CHANNEL_NAME_MAX = 80
const val CHANNEL_DESCRIPTION_MAX = 1000

/** What the project of the sheet allows, by the newest project list. */
enum class ProjectAccess { LOADING, OPEN, FORBIDDEN, GONE }

enum class NewChannelFailure {
    NAME_REQUIRED,
    NAME_TOO_LONG,
    NAME_NULL,
    NAME_TAKEN,
    NAME_REFUSED,
    DESCRIPTION_TOO_LONG,
    DESCRIPTION_NULL,
    DESCRIPTION_REFUSED,
    FORBIDDEN,
    REFUSED,
    RATE_LIMITED,
    OFFLINE,
    UNKNOWN;

    val isOfName: Boolean get() = this == NAME_REQUIRED || this == NAME_TOO_LONG || this == NAME_NULL || this == NAME_TAKEN || this == NAME_REFUSED

    val isOfDescription: Boolean get() = this == DESCRIPTION_TOO_LONG || this == DESCRIPTION_NULL || this == DESCRIPTION_REFUSED
}

data class FoundChannel(val id: String, val name: String)

/**
 * The "New channel" sheet. [projectName] is null while the project may not be named. [mayExist]: an earlier press may
 * have made a channel; [found] is a channel of that name that the project did not have before it.
 */
data class NewChannelState(
    val projectKey: String,
    val projectName: String? = null,
    val access: ProjectAccess = ProjectAccess.LOADING,
    val name: String = "",
    val description: String = "",
    val isPrivate: Boolean = false,
    val submitting: Boolean = false,
    val resting: Boolean = false,
    val failure: NewChannelFailure? = null,
    val mayExist: Boolean = false,
    val found: FoundChannel? = null,
    val cut: Boolean = false,
    val keptInFull: Boolean = true,
) {
    val canSubmit: Boolean get() = access == ProjectAccess.OPEN && !submitting && !resting
}

/**
 * "New channel" of a project (UL-619). The POST has no idempotency key, so it goes once per press. Without a clear
 * answer the sheet says that the channel may exist, reads the list and names a channel of that name that was not there
 * before; a name is one in the workspace, so another press cannot make a second channel of it.
 */
@HiltViewModel
class NewChannelViewModel @Inject constructor(
    workspaces: WorkspaceRepository,
    private val conversations: ConversationRepository,
    private val projects: ProjectRepository,
    private val channels: NewChannels,
    private val pushOpen: PendingPushOpen,
    private val signIns: SignIns,
    savedState: SavedStateHandle,
    savedTexts: SavedTexts,
) : ViewModel() {
    private class Sheet(val key: NewChannelKey, val signIn: Int, var form: ChannelForm) {
        var failure: NewChannelFailure? = null
        var submitting = false
        var projects: List<Project>? = null
        /** Null until the stored list was read: without it a new channel cannot be told from an older one. */
        var rows: List<Conversation>? = null
        var following: Job? = null

        val project: Project? get() = projects?.firstOrNull { it.key == key.projectKey }

        val access: ProjectAccess
            get() = when {
                projects == null -> ProjectAccess.LOADING
                project == null -> ProjectAccess.GONE
                project?.canCreateChannel == false -> ProjectAccess.FORBIDDEN
                else -> ProjectAccess.OPEN
            }

        fun projectChannels() = rows.orEmpty().filter { it.kind == ConversationKind.CHANNEL && it.projectKey == key.projectKey }

        fun found(): FoundChannel? {
            if (access == ProjectAccess.GONE) return null
            return projectChannels().firstOrNull { row ->
                !row.archived && form.doubts.any { it.name.equals(row.name, ignoreCase = true) && row.id !in it.before }
            }?.let { FoundChannel(it.id, it.name) }
        }
    }

    private val mutableState = MutableStateFlow<NewChannelState?>(null)
    val state: StateFlow<NewChannelState?> = mutableState.asStateFlow()

    private val openedState = MutableStateFlow<String?>(null)

    /** A channel to open, once: the screen opens it, then calls [consumeOpened]. */
    val opened: StateFlow<String?> = openedState.asStateFlow()

    private val slug: StateFlow<String?> = workspaces.current
        .map { it?.slug }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var sheet: Sheet? = null

    /** Sheets that went away while their request was out. */
    private val unanswered = mutableMapOf<NewChannelKey, Sheet>()

    /** Runs through the wait of a 429. */
    private var rest: Job? = null

    private val drafts = NewChannelDrafts(savedState, savedTexts) { key, fits ->
        if (sheet?.key == key) mutableState.value = mutableState.value?.copy(keptInFull = fits)
    }

    init {
        // The saved state may outlive the sign-in that wrote it.
        drafts.keepOnly(signIns.currentId)
        viewModelScope.launch {
            combine(signIns.changes, slug) { account, workspace -> account to workspace }.distinctUntilChanged().collect { (account, workspace) ->
                val open = sheet
                if (open != null && (open.signIn != account || open.key.slug != workspace)) park()
                if (account != null && workspace != null) restore(account, workspace)
            }
        }
        // The activity keeps this model across accounts.
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                sheet?.takeIf { it.signIn != signIns.current }?.let { close() }
                unanswered.clear()
                rest?.cancel()
                openedState.value = null
                drafts.keepOnly(signIns.currentId)
            }
        }
    }

    override fun onCleared() = drafts.release()

    fun start(projectKey: String) {
        if (sheet != null) return
        val account = signIns.current ?: return
        val workspace = slug.value ?: return
        val owner = signIns.currentId ?: return
        if (projects.current(account, workspace)?.any { it.key == projectKey && it.canCreateChannel } != true) return
        open(account, NewChannelKey(owner, workspace, projectKey))
    }

    fun updateName(value: String) = edit { it.copy(name = value) }

    fun updateDescription(value: String) = edit { it.copy(description = value) }

    fun updatePrivate(value: Boolean) = edit { it.copy(isPrivate = value) }

    private fun edit(change: (ChannelForm) -> ChannelForm) {
        val open = sheet ?: return
        if (open.submitting) return
        open.form = change(open.form).copy(cut = false)
        open.failure = null
        show(open)
    }

    fun submit() {
        val pressed = sheet ?: return
        if (pressed.submitting || rest?.isActive == true || pressed.access != ProjectAccess.OPEN || pressed.rows == null) return
        val name = pressed.form.name.trimmedByApi()
        val description = pressed.form.description.trimmedByApi()
        val problem = when {
            name.isEmpty() -> NewChannelFailure.NAME_REQUIRED
            name.length > CHANNEL_NAME_MAX -> NewChannelFailure.NAME_TOO_LONG
            NUL in name -> NewChannelFailure.NAME_NULL
            description.length > CHANNEL_DESCRIPTION_MAX -> NewChannelFailure.DESCRIPTION_TOO_LONG
            NUL in description -> NewChannelFailure.DESCRIPTION_NULL
            else -> null
        }
        pressed.failure = problem
        pressed.submitting = problem == null
        show(pressed)
        if (problem != null) return
        val isPrivate = pressed.form.isPrivate
        val tapsBefore = pushOpen.count
        val attempt = ChannelAttempt(name, pressed.projectChannels().map { it.id })
        pressed.form = pressed.form.copy(sending = attempt)
        show(pressed)
        viewModelScope.launch {
            val result = channels.create(pressed.signIn, pressed.key.slug, pressed.key.projectKey, name, description, isPrivate)
            answered(pressed, attempt, result, tapsBefore)
        }
    }

    private suspend fun answered(pressed: Sheet, attempt: ChannelAttempt, result: CreateChannelResult, tapsBefore: Int) {
        val key = pressed.key
        unanswered.remove(key, pressed)
        pressed.submitting = false
        pressed.form = pressed.form.copy(sending = null)
        if (result is CreateChannelResult.Created) {
            created(pressed, result, tapsBefore)
            return
        }
        pressed.failure = when (result) {
            CreateChannelResult.NameTaken -> NewChannelFailure.NAME_TAKEN
            CreateChannelResult.Forbidden -> NewChannelFailure.FORBIDDEN
            CreateChannelResult.NameRefused -> NewChannelFailure.NAME_REFUSED
            CreateChannelResult.DescriptionRefused -> NewChannelFailure.DESCRIPTION_REFUSED
            CreateChannelResult.Refused -> NewChannelFailure.REFUSED
            CreateChannelResult.Offline -> NewChannelFailure.OFFLINE
            CreateChannelResult.Unknown -> NewChannelFailure.UNKNOWN
            is CreateChannelResult.RateLimited -> NewChannelFailure.RATE_LIMITED
            // Gone is said by the project's own state; a sheet of a sign-in that ended is not shown at all.
            else -> null
        }
        if (result == CreateChannelResult.Unknown) pressed.form = pressed.form.copy(doubts = pressed.form.doubts + attempt)
        if (result is CreateChannelResult.RateLimited) {
            rest = viewModelScope.launch {
                delay(result.waitMs)
                rest = null
                sheet?.let(::show)
            }
        }
        show(pressed)
        if (result == CreateChannelResult.Forbidden || result == CreateChannelResult.Gone) {
            signIns.boundOr(Unit, pressed.signIn) {
                conversations.refusedCreate(key.slug, key.projectKey, gone = result == CreateChannelResult.Gone)
            }
            reload(key.slug)
        }
        // Once, to name what a lost answer may have made.
        if (result == CreateChannelResult.Unknown || (result == CreateChannelResult.NameTaken && pressed.form.doubts.isNotEmpty())) reload(key.slug)
    }

    private suspend fun created(pressed: Sheet, made: CreateChannelResult.Created, tapsBefore: Int) {
        val key = pressed.key
        val isShown = sheet === pressed
        val projectName = pressed.project?.name
        if (isShown) close()
        drafts.remove(key)
        signIns.boundOr(Unit, pressed.signIn) {
            try {
                conversations.addCreated(
                    key.slug, made.channelId, ConversationKind.CHANNEL, made.name,
                    projectKey = key.projectKey, projectName = projectName, isPrivate = made.isPrivate,
                ) {
                    // Not over what the user asked for meanwhile, and only in its own workspace.
                    if (isShown && tapsBefore == pushOpen.count && slug.value == key.slug) openedState.value = made.channelId
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // It exists on the server; the list read brings it.
                write { if (isShown && tapsBefore == pushOpen.count && slug.value == key.slug) openedState.value = made.channelId }
            }
        }
        reload(key.slug)
    }

    /** Opens the channel that [NewChannelState.found] names. */
    fun openFound() {
        val open = sheet ?: return
        val found = open.found() ?: return
        if (open.submitting) return
        viewModelScope.launch {
            signIns.boundOr(Unit, open.signIn) {
                write {
                    if (sheet === open) {
                        close()
                        drafts.remove(open.key)
                        openedState.value = found.id
                    }
                }
            }
        }
    }

    fun consumeOpened() {
        openedState.value = null
    }

    /** The user puts the text away, except while a request is out: what becomes of it is not known yet. */
    fun dismiss() {
        val open = sheet ?: return
        if (open.submitting) return
        close()
        drafts.remove(open.key)
    }

    private fun reload(slug: String) {
        viewModelScope.launch {
            try {
                conversations.refresh(slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The sheet keeps what it says; a later list read can still name the channel.
            }
        }
    }

    private fun open(account: Int, key: NewChannelKey) {
        // One whose request is still out comes back as it is, or a second one could be sent beside it.
        val opened = unanswered.remove(key)?.takeIf { it.signIn == account }
            ?: Sheet(key, account, drafts.find(key) ?: ChannelForm())
        opened.projects = projects.current(account, key.slug)
        sheet = opened
        show(opened)
        opened.following = viewModelScope.launch {
            combine(projects.observe(account, key.slug), conversations.observe(key.slug), ::Pair).collect { (list, rows) ->
                opened.projects = list
                opened.rows = rows
                show(opened)
            }
        }
    }

    /** What the sheet shows is what is saved. A sheet that is away is only saved. */
    private fun show(shown: Sheet) {
        if (shown.signIn != signIns.current) return
        if (sheet !== shown) {
            // A newer sheet of the same project has its own text.
            if (sheet?.key != shown.key) drafts.put(shown.key, shown.form, open = false)
            return
        }
        val form = shown.form
        val kept = drafts.put(shown.key, form, open = true)
        mutableState.value = NewChannelState(
            projectKey = shown.key.projectKey,
            projectName = shown.project?.name,
            access = shown.access,
            name = form.name,
            description = form.description,
            isPrivate = form.isPrivate,
            submitting = shown.submitting,
            resting = rest?.isActive == true,
            failure = shown.failure,
            mayExist = form.doubts.isNotEmpty(),
            found = shown.found(),
            cut = form.cut,
            keptInFull = kept,
        )
    }

    /** The sheet goes, its text stays for the next one of its project. */
    private fun park() {
        val open = sheet ?: return
        close()
        if (open.signIn != signIns.current) return
        drafts.put(open.key, open.form, open = false)
        if (open.submitting) unanswered[open.key] = open
    }

    private fun close() {
        sheet?.following?.cancel()
        sheet = null
        mutableState.value = null
    }

    /** After the process ended the sheet comes back; it sends nothing itself. */
    private fun restore(account: Int, slug: String) {
        if (sheet != null) return
        val key = signIns.currentId?.let { drafts.openIn(it, slug) } ?: return
        open(account, key)
    }

    private companion object {
        const val NUL = '\u0000'
    }
}

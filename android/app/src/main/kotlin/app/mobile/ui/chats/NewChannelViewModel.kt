package app.mobile.ui.chats

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ChannelOpening
import app.mobile.chats.Conversation
import app.mobile.chats.ClosedChannels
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
import kotlinx.coroutines.job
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
    REFUSED,
    RATE_LIMITED,
    OFFLINE,
    UNKNOWN;

    val isOfName: Boolean get() = this == NAME_REQUIRED || this == NAME_TOO_LONG || this == NAME_NULL || this == NAME_TAKEN || this == NAME_REFUSED

    val isOfDescription: Boolean get() = this == DESCRIPTION_TOO_LONG || this == DESCRIPTION_NULL || this == DESCRIPTION_REFUSED
}

data class FoundChannel(val id: String, val name: String)

/** A channel that was created while the user went on to something else: it is told of, not opened. */
data class MadeChannel(val id: String, val name: String)

/**
 * The "New channel" sheet. [projectName] is null while the project may not be named. [mayExist]: an earlier press may
 * have made a channel; [found] is a channel of that name that the project did not have before it. [isListRead]: the stored
 * list was read, without which a new channel could not be told from an older one, so nothing is sent before.
 */
data class NewChannelState(
    val projectKey: String,
    val projectName: String? = null,
    val access: ProjectAccess = ProjectAccess.LOADING,
    /** Why it is [ProjectAccess.GONE]: the server refuses the whole workspace (UL-1100). */
    val isWorkspaceGone: Boolean = false,
    val isListRead: Boolean = true,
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
    val canSubmit: Boolean get() = access == ProjectAccess.OPEN && isListRead && !submitting && !resting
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
    pushOpen: PendingPushOpen,
    private val signIns: SignIns,
    savedState: SavedStateHandle,
    savedTexts: SavedTexts,
    private val closedChannels: ClosedChannels = ClosedChannels(),
) : ViewModel() {
    private inner class Sheet(val key: NewChannelKey, val signIn: Int, var form: ChannelForm) {
        var failure: NewChannelFailure? = null
        var submitting = false
        /** None in a refused workspace (UL-1100): the sheet names nothing of it and sends nothing there. */
        var projects: List<Project>? = null
            get() = if (isWorkspaceGone) emptyList() else field
        val isWorkspaceGone: Boolean get() = closedChannels.isRefusedWorkspace(key.slug)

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
            val doubt = form.doubt ?: return null
            val before = doubt.before ?: return null
            return projectChannels().firstOrNull { !it.archived && doubt.has(it.name) && it.id !in before }?.let { FoundChannel(it.id, it.name) }
        }
    }

    private val mutableState = MutableStateFlow<NewChannelState?>(null)
    val state: StateFlow<NewChannelState?> = mutableState.asStateFlow()

    private val madeState = MutableStateFlow<MadeChannel?>(null)

    /** The channel to tell of: in its own workspace, and only while the list has it. */
    val made: StateFlow<MadeChannel?> = madeState.asStateFlow()

    private val openings = pushOpen.openings

    private val slug: StateFlow<String?> = workspaces.current
        .map { it?.slug }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var sheet: Sheet? = null

    /** Sheets that went away while their request was out. */
    private val unanswered = mutableMapOf<NewChannelKey, Sheet>()

    /** Runs through the wait of a 429. */
    private var rest: Job? = null

    /** What a 201 said. */
    private class Made(val signIn: Int, val key: NewChannelKey, val id: String, /** Null when a list named it. */ val sent: ConversationRepository.Asked? = null)

    private var told: Made? = null
    private var telling: Job? = null

    private val drafts = NewChannelDrafts(savedState, savedTexts) { key, fits ->
        if (sheet?.key == key) mutableState.value = mutableState.value?.copy(keptInFull = fits)
    }

    init {
        // The saved state may outlive the sign-in that wrote it.
        drafts.keepOnly(signIns.currentId)
        viewModelScope.launch {
            combine(signIns.changes, slug) { account, workspace -> account to workspace }.distinctUntilChanged().collect { (account, workspace) ->
                val open = sheet
                forgetMade()
                if (open != null && (open.signIn != account || open.key.slug != workspace)) park()
                if (account != null && workspace != null) restore(account, workspace)
            }
        }
        // The user is there, by whatever way: nothing is left to tell.
        viewModelScope.launch { openings.shown.collect { told?.let { if (openings.isShown(it.id)) forgetMade() } } }
        // The activity keeps this model across accounts.
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                sheet?.takeIf { it.signIn != signIns.current }?.let { close() }
                unanswered.clear()
                rest?.cancel()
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
        if (projects.currentForChannels(account, workspace)?.any { it.key == projectKey && it.canCreateChannel } != true) return
        val key = NewChannelKey(owner, workspace, projectKey)
        // Another sheet is a newer wish than a channel that is still being created; the same one is not.
        if (key !in unanswered) openings.ask()
        open(account, key)
    }

    fun updateName(value: String) = edit { it.copy(name = value, nameCut = false) }

    fun updateDescription(value: String) = edit { it.copy(description = value, descriptionCut = false) }

    fun updatePrivate(value: Boolean) = edit { it.copy(isPrivate = value) }

    private fun edit(change: (ChannelForm) -> ChannelForm) {
        val open = sheet ?: return
        if (open.submitting) return
        open.form = change(open.form)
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
        val wish = openings.ask()
        val attempt = ChannelDoubt.after(pressed.form.doubt, name, pressed.projectChannels())
        pressed.form = pressed.form.copy(sending = attempt)
        show(pressed)
        viewModelScope.launch {
            val sent = conversations.asking()
            val result = channels.create(pressed.signIn, pressed.key.slug, pressed.key.projectKey, name, description, isPrivate)
            answered(pressed, attempt, result, wish, sent)
        }
    }

    private suspend fun answered(pressed: Sheet, attempt: ChannelDoubt, answer: CreateChannelResult, wish: Int, sent: ConversationRepository.Asked) {
        val key = pressed.key
        // Refused since the press, also when that is over: the answer is as good as lost, and the sheet names the channel once a list does (UL-1110).
        val result = if (answer is CreateChannelResult.Created && !conversations.mayBring(key.slug, answer.channelId, sent)) CreateChannelResult.Unknown else answer
        // First, so that the sheet is not open for another press in between.
        if (result == CreateChannelResult.Forbidden || result == CreateChannelResult.Gone) {
            signIns.boundOr(Unit, pressed.signIn) {
                conversations.refusedCreate(key.slug, key.projectKey, gone = result == CreateChannelResult.Gone)
            }
            // At once: what the sheet follows reaches it a moment later.
            pressed.projects = projects.currentForChannels(pressed.signIn, key.slug)
        }
        unanswered.remove(key, pressed)
        pressed.submitting = false
        pressed.form = pressed.form.copy(sending = null)
        if (result is CreateChannelResult.Created) {
            created(pressed, attempt, result, wish, sent)
            return
        }
        pressed.failure = when (result) {
            CreateChannelResult.NameTaken -> NewChannelFailure.NAME_TAKEN
            CreateChannelResult.NameRefused -> NewChannelFailure.NAME_REFUSED
            CreateChannelResult.DescriptionRefused -> NewChannelFailure.DESCRIPTION_REFUSED
            CreateChannelResult.Refused -> NewChannelFailure.REFUSED
            CreateChannelResult.Offline -> NewChannelFailure.OFFLINE
            CreateChannelResult.Unknown -> NewChannelFailure.UNKNOWN
            is CreateChannelResult.RateLimited -> NewChannelFailure.RATE_LIMITED
            // Forbidden and gone are said by the project's own state, until a list says otherwise; a sheet of a sign-in that ended is not shown at all.
            else -> null
        }
        if (result == CreateChannelResult.Unknown) pressed.form = pressed.form.copy(doubt = attempt)
        if (result is CreateChannelResult.RateLimited) {
            val former = rest
            rest = viewModelScope.launch {
                delay(result.waitMs)
                // The wait of another workspace may be the longer one: it ends with the later of them.
                former?.join()
                if (rest === coroutineContext.job) rest = null
                sheet?.let(::show)
            }
        }
        show(pressed)
        if (result == CreateChannelResult.Forbidden || result == CreateChannelResult.Gone) reload(key.slug)
        // Once, to name what a lost answer may have made.
        if (result == CreateChannelResult.Unknown || (result == CreateChannelResult.NameTaken && pressed.form.doubt != null)) reload(key.slug)
    }

    private suspend fun created(pressed: Sheet, attempt: ChannelDoubt, answer: CreateChannelResult.Created, wish: Int, sent: ConversationRepository.Asked) {
        val key = pressed.key
        val isShown = sheet === pressed
        val projectName = pressed.project?.name
        if (isShown) close()
        drafts.remove(key)
        val made = Made(pressed.signIn, key, answer.channelId, sent)
        signIns.boundOr(Unit, pressed.signIn) {
            val isThere = try {
                conversations.addCreated(
                    key.slug, made.id, ConversationKind.CHANNEL, answer.name,
                    projectKey = key.projectKey, projectName = projectName, isPrivate = answer.isPrivate, asked = sent,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // It exists on the server; the list read brings it.
                true
            }
            write {
                when {
                    // Refused while it was stored: the next sheet of the project has the text.
                    !conversations.mayBring(key.slug, made.id, sent) -> {
                        pressed.form = pressed.form.copy(doubt = attempt)
                        show(pressed)
                    }
                    !isThere -> Unit
                    isShown -> openings.offer(openingOf(made, wish) { tell(made) })
                    else -> tell(made)
                }
            }
        }
        reload(key.slug)
    }

    /** [onLost]: the user asked for something else since. */
    private fun openingOf(made: Made, wish: Int, onLost: () -> Unit = {}) =
        ChannelOpening(made.id, made.signIn, made.key.slug, wish, yields = true, isWanted = { made.mayShow() }) { isOpen ->
            // Told wherever a sign-out runs.
            if (!isOpen) viewModelScope.launch { onLost() }
        }

    /** Neither the channel nor its project was lost since, nor the workspace refused. */
    private fun Made.mayShow(): Boolean =
        !conversations.isLost(id) && !closedChannels.isRefusedWorkspace(key.slug) && (sent == null || conversations.mayBring(key.slug, id, sent)) && projects.currentForChannels(signIn, key.slug)?.none { it.key == key.projectKey } != true

    private fun tell(made: Made) {
        if (made.signIn != signIns.current || made.key.slug != slug.value || !made.mayShow()) return
        // The user is there already.
        if (openings.isShown(made.id)) return
        forgetMade()
        told = made
        telling = viewModelScope.launch {
            combine(conversations.observe(made.key.slug), projects.observeForChannels(made.signIn, made.key.slug), closedChannels.workspaces) { rows, _, _ ->
                rows.firstOrNull { it.id == made.id && !it.archived && made.mayShow() }
            }.collect { row ->
                // Shown before and lost now: it does not come back later.
                if (row == null && madeState.value != null) forgetMade() else madeState.value = row?.let { MadeChannel(it.id, it.name) }
            }
        }
    }

    /** It was read, or is not to be told any more. */
    fun forgetMade() {
        told = null
        madeState.value = null
        telling?.cancel()
    }

    /** Opens the channel that [made] names. */
    fun openMade() {
        val made = told ?: return
        forgetMade()
        openings.offer(openingOf(made, openings.ask()))
    }

    /** Opens the channel that [NewChannelState.found] names. */
    fun openFound() {
        val open = sheet ?: return
        val found = open.found() ?: return
        if (open.submitting || open.signIn != signIns.current) return
        close()
        drafts.remove(open.key)
        openings.offer(openingOf(Made(open.signIn, open.key, found.id), openings.ask()))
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
        opened.projects = projects.currentForChannels(account, key.slug)
        sheet = opened
        show(opened)
        opened.following = viewModelScope.launch {
            combine(projects.observeForChannels(account, key.slug), conversations.observe(key.slug), closedChannels.workspaces) { list, rows, _ -> list to rows }.collect { (list, rows) ->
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
            isWorkspaceGone = shown.isWorkspaceGone,
            isListRead = shown.rows != null,
            name = form.name,
            description = form.description,
            isPrivate = form.isPrivate,
            submitting = shown.submitting,
            resting = rest?.isActive == true,
            failure = shown.failure,
            mayExist = form.doubt != null,
            found = shown.found(),
            cut = form.nameCut || form.descriptionCut,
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

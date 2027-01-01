package app.mobile.ui.feed

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SignIns
import app.mobile.chats.ChannelOpening
import app.mobile.chats.Conversation
import app.mobile.chats.ConversationRepository
import app.mobile.chats.ForwardAnswer
import app.mobile.chats.ForwardKeys
import app.mobile.chats.ForwardPair
import app.mobile.chats.ForwardTarget
import app.mobile.chats.ForwardTargets
import app.mobile.chats.ForwardedCopy
import app.mobile.chats.Forwards
import app.mobile.chats.FoundMessage
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MessageRepository
import app.mobile.chats.Uuid7
import app.mobile.chats.forwardTargets
import app.mobile.data.Clock
import app.mobile.data.local.ForwardedOriginal
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.forwarded
import app.mobile.push.PendingPushOpen
import app.mobile.realtime.ListTrust
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectRepository
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Why nothing of the message shows. */
enum class ForwardHidden {
    /** Its channel cannot be read. */
    CHANNEL,

    /** It was deleted, or is not there. */
    MESSAGE,

    /** The server has not said whether it can still be read. */
    UNCONFIRMED,
}

enum class ForwardFailure {
    OFFLINE,

    /** No clear answer: the message may have been forwarded. Of those that follow it, no try can be made again. */
    UNCLEAR,
    UNCLEAR_TARGET_GONE,
    UNCLEAR_TARGET_ARCHIVED,

    /** Readable, but not offered any more, as a direct message whose other person has left. */
    UNCLEAR_TARGET_CLOSED,
    UNCLEAR_SOURCE_GONE,
    SEND_FORBIDDEN,
    FORWARD_FORBIDDEN,
    TARGET_GONE,
    RATE_LIMITED,

    /** See [app.mobile.chats.ForwardKeys.hasNoRoomFor]. */
    TOO_MANY_DOUBTS,
    FAILED,
}

/** The targets of one project; [sharesName]: another project offered has the same name. */
data class ForwardProject(val key: String, val name: String, val sharesName: Boolean, val targets: List<ForwardTarget>)

data class ForwardState(
    /** What the copy will quote: the original's text, never the note of a copy that is forwarded on. */
    val preview: String? = null,
    val hidden: ForwardHidden? = null,
    /** "Try again" of the hidden message is out. */
    val checking: Boolean = false,
    /** That there is something to try: a removed channel is gone for certain. */
    val canCheck: Boolean = false,
    /** Null until the lists of the workspace were read. */
    val targets: ForwardTargets? = null,
    val listsFailed: Boolean = false,
    val query: String = "",
    val picked: ForwardTarget? = null,
    val note: String = "",
    val sending: Boolean = false,
    val failure: ForwardFailure? = null,
    /** An earlier try with another target or note may have gone through. */
    val otherMayExist: Boolean = false,
    val canSubmit: Boolean = false,
    val cut: Boolean = false,
    val keptInFull: Boolean = true,
) {
    val noteTooLong: Boolean get() = note.length > ForwardViewModel.NOTE_MAX

    /** Those that the search leaves. */
    val shown: List<ForwardTarget>
        get() {
            val needle = query.trim()
            return targets?.rows.orEmpty().filter { needle.isEmpty() || it.label.contains(needle, ignoreCase = true) }
        }

    /** The project channels of [shown]. Only the key of a project is unique. */
    val projects: List<ForwardProject>
        get() {
            val keysOfName = targets?.rows.orEmpty().filter { it.projectKey != null }.groupBy({ it.projectName }, { it.projectKey }).mapValues { it.value.toSet().size }
            return shown.filter { it.projectKey != null }.groupBy { it.projectKey }.map { (key, rows) ->
                val name = rows.first().projectName
                ForwardProject(key.orEmpty(), name ?: key.orEmpty(), sharesName = (keysOfName[name] ?: 0) > 1, rows)
            }
        }
}

/** Told over the shell. Each is another one, so that it has its own time. */
sealed interface ForwardNotice {
    class Forwarded(internal val copy: ForwardedCopy) : ForwardNotice

    /** "Open": the copy's channel is not there for the reader any more. */
    class CopyGone : ForwardNotice

    /** "Open original": it cannot be read, or is not there. */
    class OriginalGone : ForwardNotice

    /** The same without an answer: worth another try. */
    class OriginalFailed : ForwardNotice
}

/**
 * "Forward" from a message (UL-608) and "Open original" of a forwarded one. The sheet belongs to the workspace and the
 * sign-in it was opened in: another workspace puts it away with its note and keys until the reader is back, and a sign-out
 * ends it. What a late answer says reaches the sheet, not the screen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ForwardViewModel @Inject constructor(
    workspaces: WorkspaceRepository,
    private val conversations: ConversationRepository,
    private val projects: ProjectRepository,
    private val messages: MessageRepository,
    private val forwards: Forwards,
    pushOpen: PendingPushOpen,
    private val signIns: SignIns,
    savedState: SavedStateHandle,
    savedTexts: SavedTexts,
    private val clock: Clock,
) : ViewModel() {
    private data class Place(val signIn: Int, val slug: String)

    /** The newest copy of the message that the server has told of. */
    private class Copy(val body: String, val original: String?, val version: Int, val deleted: Boolean)

    /** What the screens around the sheet know. */
    private class Around(val rows: List<Conversation>, val projects: List<Project>?, val lists: ConversationRepository.ListAnswer?, val listsFailed: Boolean)

    private inner class Sheet(val place: Place, val key: ForwardKey, val channelId: String, val messageId: String, draft: ForwardDraft?) {
        var note = draft?.note.orEmpty()
        var cut = draft?.cut == true
        var query = ""

        /** By id, in lower case. */
        var picked = draft?.target
        val keys = ForwardKeys(draft?.doubts.orEmpty())
        var sending: ForwardPair? = null

        /** How the last press ended, until another target is picked. Never "may have been forwarded": the keys tell that. */
        var failure: ForwardFailure? = null
        var copy: Copy? = null
        var around: Around? = null

        /** `message.not_found`. */
        var isGone = draft?.isGone == true

        /** The order of what was asked about the source, when a doubt about it was asked for last, and a proof that it can be read. */
        var moment = if (draft?.isDoubted == true) 1 else 0
        var doubtedAt = moment
        var provenAt = 0
        var wasClosed = false

        /** The channel is open again, and the read of the message that this asks for has not gone out yet. */
        var isToRead = false
        var checking: Job? = null

        /** Refused as unreadable, with the last list request before that. */
        val refused = mutableMapOf<String, Long>()
        var following: List<Job> = emptyList()

        /** Room and the lists have said what they know. */
        val isListed = CompletableDeferred<Unit>()

        val source: Conversation? get() = around?.rows?.firstOrNull { it.id.equals(channelId, ignoreCase = true) }

        /** Deleted, or not there any more, whoever said so. Room may not know. */
        val isLost: Boolean get() = isGone || copy?.deleted == true || messages.plaques.isDeleted(messageId)

        /** Until a read asked for from now on has the message, nothing of it may show. For the next process too. */
        val isDoubted: Boolean get() = doubtedAt > provenAt || wasClosed

        val hidden: ForwardHidden?
            get() = when {
                channelId in messages.closedChannels || (around != null && source == null) -> ForwardHidden.CHANNEL
                isLost -> ForwardHidden.MESSAGE
                doubtedAt > provenAt || copy == null -> ForwardHidden.UNCONFIRMED
                else -> null
            }

        fun isRefused(id: String): Boolean {
            val at = refused[id.lowercase()] ?: return false
            return around?.lists?.let { it.request > at && id.lowercase() in it.channels } != true
        }

        /** Null until the lists were read. */
        fun targets(): ForwardTargets? {
            val now = around ?: return null
            val list = now.projects ?: return null
            if (hidden == ForwardHidden.CHANNEL) return ForwardTargets()
            return forwardTargets(now.rows, list, channelId, messages.closedChannels.ids.value).let { all -> all.copy(rows = all.rows.filterNot { isRefused(it.id) }) }
        }

        fun target(offered: ForwardTargets? = targets()): ForwardTarget? = offered?.rows?.firstOrNull { it.id.lowercase() == picked }

        /** A longer note was never sent. */
        fun pair(): ForwardPair? = picked?.takeIf { note.length <= NOTE_MAX }?.let { ForwardPair.of(it, note) }

        /** The warning of a lost answer stands whenever its target and note are the chosen ones, also after other presses. */
        fun shownFailure(target: ForwardTarget?, pair: ForwardPair?): ForwardFailure? {
            if (sending != null) return null
            if (pair != null && keys.hasNoRoomFor(pair)) return ForwardFailure.TOO_MANY_DOUBTS
            // Newer lists offer it again: whether it can be read now is not known.
            if (pair == null || !keys.isDoubtful(pair)) return if (failure == ForwardFailure.TARGET_GONE && target != null) ForwardFailure.FAILED else failure
            if (hidden == ForwardHidden.CHANNEL || hidden == ForwardHidden.MESSAGE) return ForwardFailure.UNCLEAR_SOURCE_GONE
            if (target != null || around?.projects == null) return ForwardFailure.UNCLEAR
            val row = around?.rows?.firstOrNull { it.id.lowercase() == pair.target }
            return when {
                row == null || isRefused(pair.target) || pair.target in messages.closedChannels -> ForwardFailure.UNCLEAR_TARGET_GONE
                row.archived -> ForwardFailure.UNCLEAR_TARGET_ARCHIVED
                else -> ForwardFailure.UNCLEAR_TARGET_CLOSED
            }
        }

        fun canSubmit(target: ForwardTarget?): Boolean =
            pair()?.let(keys::hasNoRoomFor) != true && sending == null && rest?.isActive != true && target != null && note.length <= NOTE_MAX && hidden.let { it == null || it == ForwardHidden.UNCONFIRMED }
    }

    private val mutableState = MutableStateFlow<ForwardState?>(null)

    /** The sheet on screen. */
    val state: StateFlow<ForwardState?> = mutableState.asStateFlow()

    private val noticeState = MutableStateFlow<ForwardNotice?>(null)
    val notice: StateFlow<ForwardNotice?> = noticeState.asStateFlow()

    private val openings = pushOpen.openings
    private val place: StateFlow<Place?> = combine(signIns.changes, workspaces.current.map { it?.slug }) { signIn, slug -> if (signIn == null || slug == null) null else Place(signIn, slug) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** For the mentions of the preview. */
    val names: StateFlow<Map<String, String>> = place.flatMapLatest { it?.let { messages.observeMemberNames(it.slug).again() } ?: flowOf(emptyMap()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private var sheet: Sheet? = null

    /** Sheets of other workspaces, by those: one whose request is still out comes back as it is. */
    private val parked = mutableMapOf<Place, Sheet>()
    private var opening: Job? = null
    private var looking: Job? = null

    /** Runs through the wait of a 429. */
    private var rest: Job? = null

    private val drafts = ForwardDrafts(savedState, savedTexts)

    init {
        viewModelScope.launch {
            place.collect { now ->
                giveUpOpening()
                looking?.cancel()
                forgetNotice()
                sheet?.takeIf { it.place != now }?.let(::park)
                if (now != null) restore(now)
            }
        }
        // The activity keeps this model across accounts, and a sign-out may be followed by a sign-in before a place is known.
        viewModelScope.launch {
            signIns.changes.collect {
                (parked.values + listOfNotNull(sheet)).filter { it.place.signIn != signIns.current }.forEach(::end)
                rest?.cancel()
                // At the start too: the saved state may outlive the sign-in that wrote it.
                drafts.keepOnly(signIns.currentId)
            }
        }
    }

    override fun onCleared() = drafts.release()

    /** "Forward" of a message in the feed. */
    fun start(channelId: String, item: FeedItem) {
        val now = place.value ?: return
        val owner = signIns.currentId ?: return
        val messageId = item.id ?: return
        if (sheet != null || opening?.isActive == true || now.signIn != signIns.current || !item.canForward) return
        // Another sheet is a newer wish than a conversation that is still on its way.
        openings.ask()
        looking?.cancel()
        forgetNotice()
        val started = Sheet(now, ForwardKey(owner, now.slug), channelId, messageId, draft = null)
        started.copy = Copy(item.body, item.forwarded?.body, item.version, deleted = false)
        follow(started)
        opening = viewModelScope.launch {
            // Room says in a moment whether the channel is here, and what is offered: until then a sheet would only blink.
            withTimeoutOrNull(OPENING_MS) { started.isListed.await() }
            opening = null
            sheet = started
            show(started)
        }.also { job -> job.invokeOnCompletion { if (it is CancellationException) stop(started) } }
    }

    /** The reader goes to another tab or screen: a sheet on its way does not come over it. One that is there stays. */
    fun leave() = giveUpOpening()

    private fun giveUpOpening() {
        opening?.cancel()
        opening = null
    }

    fun search(query: String) = edit(whileSending = true) { it.query = query }

    fun pick(id: String) = edit {
        it.picked = id.lowercase()
        it.failure = null
    }

    fun updateNote(note: String) = edit {
        it.note = note
        it.cut = false
    }

    /** What goes out is what the reader sees: neither the note nor the target changes meanwhile. */
    private fun edit(whileSending: Boolean = false, change: (Sheet) -> Unit) {
        val open = sheet ?: return
        if (open.sending != null && !whileSending) return
        change(open)
        show(open)
    }

    /** The reader puts the sheet away, except while a request is out: what becomes of the note is not known yet. */
    fun dismiss() {
        val open = sheet ?: return
        if (open.sending == null) end(open)
    }

    /** One request a press. */
    fun submit() {
        val open = sheet ?: return
        val target = open.target()
        if (open.place.signIn != signIns.current || !open.canSubmit(target) || target == null) return
        val pair = open.pair() ?: return
        val note = open.note
        val key = open.keys.keyFor(pair) { Uuid7.generate(clock.now()) }
        open.sending = pair
        open.failure = null
        val asked = ++open.moment
        show(open)
        viewModelScope.launch {
            var answer: ForwardAnswer = ForwardAnswer.Lost
            var askedAgain = 0
            var source: FoundMessage? = null
            // One limit for the POST and the read that may follow it: the sheet cannot be closed meanwhile.
            withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) {
                val said = forwards.send(open.place.signIn, open.channelId, open.messageId, target.id, key, note)
                answer = said
                if (said is ForwardAnswer.Refused && said.status == 404 && said.code == ForwardAnswer.NO_CHANNEL) {
                    open.doubtedAt = maxOf(open.doubtedAt, asked)
                    show(open)
                    askedAgain = ++open.moment
                    source = readFor(open)
                }
            }
            // Only then is it known which of the two channels it was.
            if (source is FoundMessage.Here || source == FoundMessage.Gone || source == FoundMessage.Missing) forwards.noteTargetGone(open.place.signIn, target.id)
            answered(open, pair, answer, asked, source, askedAgain)
        }
    }

    /** The write of the row into Room ends no sooner for a caller that gives up, so nobody waits for it past the time limit. */
    private suspend fun readFor(open: Sheet): FoundMessage {
        val reading = viewModelScope.async { forwards.read(open.place.signIn, open.channelId, open.messageId) }
        try {
            return reading.await()
        } finally {
            reading.cancel()
        }
    }

    /** Nothing here waits: whatever the answer was, the sheet can be used again. */
    private fun answered(open: Sheet, pair: ForwardPair, answer: ForwardAnswer, asked: Int, source: FoundMessage?, askedAgain: Int) {
        var refreshes = false
        when (answer) {
            is ForwardAnswer.Done -> {
                // No proof that the source can be read: for a key it knows the server does not look at it.
                val isShown = sheet === open
                end(open)
                if (isShown) noticeState.value = ForwardNotice.Forwarded(answer.copy)
                return
            }
            ForwardAnswer.Offline -> open.failure = ForwardFailure.OFFLINE
            ForwardAnswer.Lost, ForwardAnswer.SignInEnded -> open.keys.doubt(pair)
            is ForwardAnswer.Refused -> {
                if (answer.endsDoubt) open.keys.settle(pair)
                if (answer.provesSource) open.provenAt = maxOf(open.provenAt, asked)
                open.failure = when {
                    answer.status == 429 -> ForwardFailure.RATE_LIMITED
                    answer.code == ForwardAnswer.SEND_FORBIDDEN -> ForwardFailure.SEND_FORBIDDEN
                    answer.code == ForwardAnswer.FORWARD_FORBIDDEN -> ForwardFailure.FORWARD_FORBIDDEN
                    else -> ForwardFailure.FAILED
                }
                when (answer.code) {
                    ForwardAnswer.KEY_REUSED -> open.keys.renew(pair)
                    ForwardAnswer.NOT_FOUND -> {
                        open.isGone = true
                        open.failure = null
                        // The feed has missed the deletion.
                        messages.doubt(open.channelId)
                    }
                    // The target may be archived, or public, by now.
                    ForwardAnswer.SEND_FORBIDDEN, ForwardAnswer.FORWARD_FORBIDDEN -> refreshes = true
                    ForwardAnswer.NO_CHANNEL -> {
                        refreshes = true
                        noteSource(open, source, askedAgain)
                        if (source is FoundMessage.Here) {
                            open.refused[pair.target] = conversations.listsAsked()
                            open.failure = ForwardFailure.TARGET_GONE
                        } else if (open.hidden == ForwardHidden.CHANNEL || open.isGone) {
                            open.failure = null
                        }
                    }
                }
                if (answer.status == 429) rest(answer.waitMs ?: DEFAULT_WAIT_MS)
            }
        }
        open.sending = null
        show(open)
        if (refreshes) refreshLists(open.place)
    }

    /** What a read of the message asked for at [asked] has said. */
    private fun noteSource(open: Sheet, answer: FoundMessage?, asked: Int) {
        when (answer) {
            is FoundMessage.Here -> {
                take(open, answer.row)
                open.provenAt = maxOf(open.provenAt, asked)
            }
            FoundMessage.Gone -> open.isGone = true
            // A refusal closes the channel, unless something read it since.
            else -> Unit
        }
    }

    /** "Try again" of the hidden message. That of a closed channel is the question its feed asks, too. */
    fun check() {
        val open = sheet ?: return
        when (open.hidden) {
            ForwardHidden.CHANNEL -> messages.closedChannels.retry(open.channelId)
            ForwardHidden.UNCONFIRMED -> readSource(open)
            else -> Unit
        }
    }

    private fun readSource(open: Sheet) {
        if (open.checking?.isActive == true || open.sending != null) return
        open.checking = viewModelScope.launch {
            val asked = ++open.moment
            val answer = withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) { readFor(open) }
            if (open.place.signIn != signIns.current) return@launch
            open.checking = null
            noteSource(open, answer, asked)
            show(open)
        }
        show(open)
    }

    fun refreshLists() {
        sheet?.let { refreshLists(it.place) }
    }

    private fun refreshLists(at: Place) {
        viewModelScope.launch {
            if (at.signIn != signIns.current) return@launch
            try {
                conversations.refresh(at.slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The refused target stays out until a later list has it.
            }
        }
    }

    private fun rest(waitMs: Long) {
        val former = rest
        val next = viewModelScope.launch {
            delay(waitMs)
            // The later of the two ends.
            former?.join()
        }
        rest = next
        next.invokeOnCompletion { viewModelScope.launch { sheet?.let(::show) } }
    }

    // The sheet and its place.

    private fun restore(now: Place) {
        val back = parked.remove(now)
        if (back != null) {
            sheet = back
            return show(back)
        }
        if (sheet != null) return
        val key = ForwardKey(signIns.currentId ?: return, now.slug)
        val draft = drafts.find(key) ?: return
        val opened = Sheet(now, key, draft.channelId, draft.messageId, draft)
        sheet = opened
        follow(opened)
        show(opened)
        opened.following += viewModelScope.launch {
            // The feed may have had the message without Room. Once: then it is for "Try again".
            withTimeoutOrNull(OPENING_MS) { opened.isListed.await() }
            if (opened.hidden == ForwardHidden.UNCONFIRMED) readSource(opened)
        }
    }

    private fun park(open: Sheet) {
        sheet = null
        mutableState.value = null
        if (open.place.signIn == signIns.current) parked[open.place] = open else end(open)
    }

    private fun end(ended: Sheet) {
        stop(ended)
        parked.values.remove(ended)
        drafts.remove(ended.key)
        if (sheet !== ended) return
        sheet = null
        mutableState.value = null
    }

    private fun stop(ended: Sheet) {
        ended.following.forEach(Job::cancel)
        ended.checking?.cancel()
    }

    private fun follow(followed: Sheet) {
        val place = followed.place
        val lists = combine(
            conversations.observeList(place.slug),
            projects.observe(place.signIn, place.slug),
            conversations.listAnswers.map { it[place.slug] }.distinctUntilChanged(),
            projects.observeFailure(place.signIn, place.slug),
            combine(messages.closedChannels.ids, messages.closedChannels.asking, ::Pair),
        ) { (rows, trust), list, answer, failed, _ -> Around(rows, list.takeIf { trust == ListTrust.SHOWN }, answer, failed || trust == ListTrust.FAILED) }
        fun isOfThis(row: MessageEntity) = row.id.equals(followed.messageId, ignoreCase = true)
        val copies = merge(
            messages.observeMessage(followed.messageId).again(),
            // The feed may show another part of the history, which is not in Room.
            messages.liveMessages.filter { it.message.id.toString().equals(followed.messageId, ignoreCase = true) }.map { messages.entityFromWire(it.message) },
            messages.answers.filter(::isOfThis),
            messages.rereads.filter(::isOfThis),
        )
        followed.following = listOf(
            viewModelScope.launch {
                lists.again().collect {
                    followed.around = it
                    if (followed.hidden == ForwardHidden.CHANNEL) followed.wasClosed = true
                    show(followed)
                    if (it.projects != null) followed.isListed.complete(Unit)
                }
            },
            viewModelScope.launch {
                copies.collect { row ->
                    if (row != null && take(followed, row)) show(followed)
                }
            },
            // Every deletion that the device hears of is told there.
            viewModelScope.launch { messages.plaques.changes.collect { if (messages.plaques.isDeleted(followed.messageId)) show(followed) } },
        )
    }

    /** While Room fails the last word stays. */
    private fun <T> Flow<T>.again(): Flow<T> = retryWhen { failure, _ ->
        if (failure !is CancellationException) delay(ROOM_PAUSE_MS)
        failure !is CancellationException
    }

    /** The channel was closed and is open again: the message may have gone meanwhile, so it is read once before it shows. */
    private fun noteReopened(open: Sheet) {
        if (open.hidden == ForwardHidden.CHANNEL) open.wasClosed = true
        if (open.hidden == ForwardHidden.CHANNEL) return
        if (open.wasClosed) {
            open.wasClosed = false
            open.doubtedAt = ++open.moment
            open.checking?.cancel()
            open.checking = null
            open.isToRead = true
        }
        // The answer that is out may bring such a read itself.
        if (!open.isToRead || open.sending != null) return
        open.isToRead = false
        if (open.hidden == ForwardHidden.UNCONFIRMED) readSource(open)
    }

    /** The newest copy counts, and a deleted message stays deleted. False when [row] is an older one. */
    private fun take(open: Sheet, row: MessageEntity): Boolean {
        val known = open.copy
        if (known != null && ((known.deleted && !row.deleted) || row.version < known.version)) return false
        open.copy = Copy(row.body, row.forwarded()?.body, row.version, row.deleted)
        return true
    }

    /** What the sheet holds is what is saved, whether it is on screen or not. */
    private fun show(shown: Sheet) {
        val isHere = sheet === shown
        if (shown.place.signIn != signIns.current || (!isHere && shown !in parked.values)) return
        if (isHere) noteReopened(shown)
        val draft = ForwardDraft(shown.channelId, shown.messageId, shown.note, shown.picked, shown.keys.saved(shown.sending), shown.cut, shown.isLost, shown.isDoubted)
        val kept = drafts.put(shown.key, draft)
        if (!isHere) return
        val hidden = shown.hidden
        val offered = shown.targets()
        val target = shown.target(offered)
        val pair = shown.pair()
        mutableState.value = ForwardState(
            preview = shown.copy?.takeIf { hidden == null }?.let { it.original ?: it.body },
            hidden = hidden,
            checking = shown.checking?.isActive == true || (hidden == ForwardHidden.CHANNEL && shown.channelId.lowercase() in messages.closedChannels.asking.value),
            canCheck = hidden == ForwardHidden.UNCONFIRMED || shown.channelId.lowercase() in messages.closedChannels.refused,
            targets = offered,
            listsFailed = shown.around?.listsFailed == true && offered == null,
            query = shown.query,
            picked = target,
            note = shown.note,
            sending = shown.sending != null,
            failure = shown.shownFailure(target, pair),
            otherMayExist = shown.sending == null && shown.keys.hasOther(pair) && pair?.let(shown.keys::hasNoRoomFor) != true,
            canSubmit = shown.canSubmit(target),
            cut = shown.cut,
            keptInFull = kept,
        )
    }

    // After it, and "Open original".

    /** It was read, or is not to be told any more. */
    fun forgetNotice() {
        noticeState.value = null
    }

    /** "Open" of "Message forwarded": the copy, in its channel. */
    fun openCopy() {
        val copy = (noticeState.value as? ForwardNotice.Forwarded)?.copy ?: return
        val now = place.value ?: return
        forgetNotice()
        val wish = openings.ask()
        looking?.cancel()
        looking = viewModelScope.launch {
            val isHere = copy.channelId !in messages.closedChannels && try {
                conversations.observe(now.slug).first().any { it.id.equals(copy.channelId, ignoreCase = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Its feed says what is there.
                true
            }
            if (place.value != now || !openings.isNewest(wish)) return@launch
            if (isHere) openings.offer(ChannelOpening(copy.channelId, now.signIn, now.slug, wish, yields = true, seq = copy.seq))
            else noticeState.value = ForwardNotice.CopyGone()
        }
    }

    /**
     * "Open original": the server says where it is, and whether the reader may see it. The last tap counts, and an answer
     * that comes after the reader went elsewhere opens and says nothing.
     */
    fun openOriginal(original: ForwardedOriginal) {
        val now = place.value ?: return
        if (now.signIn != signIns.current) return
        forgetNotice()
        val wish = openings.ask()
        looking?.cancel()
        looking = viewModelScope.launch {
            val answer = withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) { forwards.find(now.signIn, original) }
            if (place.value != now || !openings.isNewest(wish)) return@launch
            val found = (answer as? FoundMessage.Here)?.row
            val seq = found?.seq
            when {
                // Its place is still in the feed, without what the reader wants to see.
                found?.deleted == true -> noticeState.value = ForwardNotice.OriginalGone()
                seq != null -> openings.offer(ChannelOpening(original.channelId, now.signIn, now.slug, wish, yields = true, seq = seq))
                answer == FoundMessage.Gone || answer == FoundMessage.Refused || answer == FoundMessage.Missing -> noticeState.value = ForwardNotice.OriginalGone()
                answer != FoundMessage.SignInEnded -> noticeState.value = ForwardNotice.OriginalFailed()
            }
        }
    }

    companion object {
        const val NOTE_MAX = MESSAGE_BODY_MAX_LENGTH
        private const val OPENING_MS = 500L
        private const val ROOM_PAUSE_MS = 1_000L
        private const val DEFAULT_WAIT_MS = 10_000L
    }
}

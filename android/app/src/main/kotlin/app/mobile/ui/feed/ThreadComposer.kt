package app.mobile.ui.feed

import app.mobile.chats.ChangeResult
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DraftKey
import app.mobile.chats.LostText
import app.mobile.chats.LostTexts
import app.mobile.chats.MessageRepository
import app.mobile.chats.ThreadItems
import app.mobile.chats.ThreadRemovals
import app.mobile.chats.ThreadReply
import app.mobile.chats.ThreadRepository
import app.mobile.chats.ThreadWork
import app.mobile.chats.draftKey
import app.mobile.chats.isChannelRefusal
import app.mobile.auth.LastSignIn
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.data.Clock
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.di.ApplicationScope
import app.mobile.files.UploadApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import retrofit2.HttpException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton

/** A reply that the server has not confirmed (UL-989). [clientMsgId] is the same for every try, so it is stored once. */
data class UnsentReply(
    val clientMsgId: String,
    val authorId: String,
    val body: String,
    val createdAt: Long,
    /** [MessageStatus.PENDING] or [MessageStatus.FAILED]. */
    val status: MessageStatus = MessageStatus.PENDING,
    /** The server said no to this one, and not to those behind it: it goes again only when it is itself retried. */
    val refused: Boolean = false,
    /** A retry would get the same refusal. */
    val isFinal: Boolean = false,
    /** A try had no clear answer: the server may have it. */
    val maybeStored: Boolean = false,
)

/** The user's own change of a stored reply, from the press until the server's answer. */
sealed interface ReplyChange {
    /** The server takes it only over [version]. */
    data class Edit(val body: String, val version: Int) : ReplyChange

    data class Delete(val byModerator: Boolean) : ReplyChange
}

/** [reply] with this change over it. Past the version an edit was made on, the newer copy shows. */
fun ReplyChange?.over(reply: ThreadReply): ThreadReply = when {
    this == null || reply.deleted -> reply
    this is ReplyChange.Delete -> reply.copy(body = "", deleted = true, deletedByModerator = byModerator)
    this is ReplyChange.Edit && reply.version <= version -> reply.copy(body = body, edited = true)
    else -> reply
}

/** What of a [ThreadComposer] its screen shows beside the draft and the edit. */
data class ThreadWritten(
    /** In the order written. */
    val unsent: List<UnsentReply> = emptyList(),
    /** By the id of the reply. */
    val changes: Map<String, ReplyChange> = emptyMap(),
    val notice: FeedNotice? = null,
)

/** The open edit of one thread, for the saved state. The names are those of [ThreadItems]. */
@Serializable
internal data class ThreadTexts(
    val signIn: String,
    val channelId: String,
    val rootId: String,
    val edit: MessageEdit? = null,
    val editName: String? = null,
    /** See [ThreadRemovals.count]. */
    val removals: Int = 0,
)

/**
 * What the user writes in one thread (UL-989): the draft, the replies the server has not confirmed, and the edits and
 * deletions of stored ones. [ThreadRepository] has what the server has. [ThreadComposers] holds it, so closing the thread
 * or another workspace loses nothing. On the main thread only, except [hear].
 *
 * One reply is on its way at a time, in the order written. The app repeats none by itself: a failure of the sending stops
 * the queue, and the next press of Retry or Send takes along what it stopped, in its place.
 */
class ThreadComposer internal constructor(
    val channelId: String,
    val rootId: String,
    internal val signIn: Int,
    private val threads: ThreadRepository,
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val signIns: SignIns,
    private val clock: Clock,
    private val drafts: Drafts,
    scope: CoroutineScope,
    /** Something changed that [items], [texts] or [isIdle] tell. */
    private val onChange: () -> Unit,
) : EditTarget {
    /** What is on its way. [heard]: the server's copy that came meanwhile, whoever brought it and whether or not the thread is open. */
    private class Asked(val matches: (ThreadReply) -> Boolean) {
        @Volatile
        var heard: ThreadReply? = null
    }

    private val asked = CopyOnWriteArrayList<Asked>()
    private val workJob = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + Dispatchers.Main.immediate + workJob)
    private var sender: Job? = null

    /** The reply whose request is out. */
    private var outgoing: String? = null

    /** The unsent replies that came from the disk and that nobody has pressed since. */
    private val fromDisk = mutableSetOf<String>()

    /** Grows when everything here goes: a late answer is not for what is written since. */
    private var ends = 0

    /** Screens that show it, see [ThreadComposers.open]. */
    internal var screens = 0

    /** Whose names an edit starts with. */
    internal var names: () -> Map<String, String> = { emptyMap() }

    private val writtenState = MutableStateFlow(ThreadWritten())
    val written: StateFlow<ThreadWritten> = writtenState.asStateFlow()

    val draft = drafts.field(channelId, rootId)
    private var draftName: String? = null
    private var editName: String? = null

    /** The last edit sent as a new reply. It is saved as long as that reply is unsent, since the end of the process loses that. */
    private var sentAsNew: MessageEdit? = null

    /** Deletions that have not said yet how they ended. */
    private var deletions = 0

    /** The server's copy after the last save. */
    private var answer: ThreadReply? = null

    internal val editor = MessageEditor(work, clock, names = { names() }, target = this, onChange = { noteTyped() }, notify = ::notify)
    val editing: StateFlow<MessageEdit?> get() = editor.state

    init {
        draft.listener = ::noteTyped
        if (draft.draft.text.isNotBlank()) draftName = drafts.idOf(channelId, rootId)
    }

    private fun noteTyped() {
        // One that went with the channel keeps its name for as long as it shows.
        draftName = if (draft.draft.text.isBlank()) null else drafts.idOf(channelId, rootId) ?: draftName
        editName = if (editor.state.value == null) null else editName ?: UUID.randomUUID().toString()
        onChange()
    }

    private fun write(next: ThreadWritten.() -> ThreadWritten) {
        writtenState.update(next)
        onChange()
    }

    private fun writeUnsent(next: (List<UnsentReply>) -> List<UnsentReply>) = write { copy(unsent = next(unsent)) }

    private fun notify(notice: FeedNotice) = write { copy(notice = notice) }

    /** The user has no right to what they pressed any more. */
    fun noteForbidden() = notify(FeedNotice.FORBIDDEN)

    fun consumeNotice() = write { copy(notice = null) }

    fun noteDraft() = messages.noteWriting(channelId)

    // Sending.

    /** False when [field] cannot be sent now, so the field keeps it. */
    fun send(field: ComposerText): Boolean {
        val body = field.body
        if (editing.value != null || !FeedViewModel.canSend(body)) return false
        return add(body) { drafts.reply(it, channelId, rootId, body) }
    }

    private fun add(body: String, key: (LastSignIn) -> String): Boolean {
        val by = signIns.last?.takeIf { it.signIn == signIn && signIns.current == signIn } ?: return false
        val author = by.userId ?: return false
        if (hasLeft()) return false
        val clientMsgId = key(by)
        messages.noteWriting(channelId)
        messages.lostTexts.press(clientMsgId)
        writeUnsent { it + UnsentReply(clientMsgId, author, body, clock.now()) }
        sendWaiting()
        return true
    }

    /** Sends a failed reply again. */
    fun retry(clientMsgId: String) {
        if (writtenState.value.unsent.none { it.clientMsgId == clientMsgId && it.status == MessageStatus.FAILED && !it.isFinal }) return
        messages.noteWriting(channelId)
        messages.lostTexts.press(clientMsgId)
        fromDisk -= clientMsgId
        writeUnsent { all -> all.map { if (it.clientMsgId == clientMsgId) it.copy(refused = false) else it } }
        sendWaiting()
    }

    /** Takes back a reply that did not go out. One that the server may have after all is looked for. */
    fun discard(clientMsgId: String) {
        val reply = writtenState.value.unsent.firstOrNull { it.clientMsgId == clientMsgId && it.status == MessageStatus.FAILED } ?: return
        messages.noteWriting(channelId)
        drop(clientMsgId)
        if (reply.maybeStored) threads.noteMissed(rootId)
    }

    private fun drop(clientMsgId: String) {
        drafts.replyIsOver(channelId, rootId, clientMsgId)
        writeUnsent { all -> all.filterNot { it.clientMsgId == clientMsgId } }
    }

    /**
     * From the disk: nobody knows whether the server has it, so it says "not sent" until a copy comes. As one that was refused,
     * it goes again only on its own press.
     */
    internal fun restore(row: DraftEntity) {
        if (writtenState.value.unsent.any { it.clientMsgId == row.id }) return
        fromDisk += row.id
        writeUnsent { listOf(UnsentReply(row.id, row.authorId, row.text, row.sentAt ?: 0, MessageStatus.FAILED, refused = true, maybeStored = true)) + it }
        // Last: with neither of the two it would be given up as empty.
        if (editing.value?.isReply(row.id) == true) editor.close()
    }

    /** [clientMsgId] is the reply that this edit became, with the text it has now. */
    private fun MessageEdit.isReply(clientMsgId: String) = newMessage?.let { it.clientMsgId == clientMsgId && it.text == body } == true

    /** Whether [saved], an open edit of an ended process, comes too late: for what the user did here since, or since it is a reply here. */
    internal fun isWrittenIn(saved: MessageEdit): Boolean =
        editing.value != null || writtenState.value.unsent.any { it.clientMsgId !in fromDisk || saved.isReply(it.clientMsgId) }

    /** Those that a failure of the sending stopped go too: neither a retry nor a new reply overtakes them. */
    private fun sendWaiting() {
        writeUnsent { all -> all.map { if (it.refused) it else it.copy(status = MessageStatus.PENDING) } }
        if (sender != null) return
        // Started once it is known: it may end before the start returns.
        val started = work.launch(start = CoroutineStart.LAZY) {
            try {
                while (true) sendOne(writtenState.value.unsent.firstOrNull { it.status == MessageStatus.PENDING } ?: break)
            } finally {
                sender = null
                onChange()
            }
        }
        sender = started
        started.start()
    }

    private suspend fun sendOne(reply: UnsentReply) {
        val place = place()
        outgoing = reply.clientMsgId
        // Before the request, so that the disk has it as a reply. When it refuses, the draft there still has the reply's key.
        drafts.writeNow()
        try {
            val copy = asking({ it.clientMsgId == reply.clientMsgId && it.authorId.equals(reply.authorId, ignoreCase = true) }) { asked ->
                try {
                    signIns.bound(signIn) {
                        // Lost or archived after the press.
                        if (takesReplies()) threads.create(channelId, rootId, reply.clientMsgId, reply.body) else null
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ended: SignInChangedException) {
                    throw ended
                } catch (error: Exception) {
                    return noteFailure(reply, error, place, stored = asked.heard)
                }
            } ?: return failAll()
            // First the server's copy, then the row goes: it is on screen all the time.
            messages.lostTexts.hear(copy.authorId, copy.clientMsgId, copy.body, copy.version)
            val stays = place == place()
            if (stays) threads.showOwn(rootId, copy)
            drop(reply.clientMsgId)
            if (stays) signIns.boundOr(Unit, signIn) { messages.noteOwnReply(channelId, rootId, copy) }
        } catch (_: SignInChangedException) {
            // What is here goes with the sign-in.
            failAll()
        } finally {
            outgoing = null
        }
    }

    /** [stored]: a live event or a read has brought the reply meanwhile, and the failure says nothing of the others. */
    private fun noteFailure(reply: UnsentReply, error: Exception, place: Any, stored: ThreadReply?) {
        val refusal = (error as? HttpException)?.let(UploadApiException::of)
        noteRefusal(refusal, place, ofReply = false)
        if (stored != null) return noteStored(stored)
        val status = refusal?.status
        val isUnclear = status == null || status == 408 || status >= 500
        if (writtenState.value.unsent.none { it.clientMsgId == reply.clientMsgId }) {
            if (!isUnclear && !reply.maybeStored) messages.noteNotSent(reply.clientMsgId)
            return
        }
        val isRefusal = status in REFUSALS
        writeUnsent { all ->
            all.map {
                if (it.clientMsgId != reply.clientMsgId) {
                    it
                } else {
                    it.copy(
                        status = MessageStatus.FAILED,
                        refused = isRefusal,
                        // The key was used for another text, or the root is a reply itself.
                        isFinal = status == 409,
                        maybeStored = it.maybeStored || isUnclear,
                    )
                }
            }
        }
        // Those behind it must not overtake it.
        if (!isRefusal) failAll()
    }

    private fun failAll() = writeUnsent { all -> all.map { it.copy(status = MessageStatus.FAILED) } }

    private fun hasLeft() = messages.left.value.any { it.equals(channelId, ignoreCase = true) }

    /** The channel is in the lists and not archived. Not known, since Room failed, is no. */
    private suspend fun takesReplies(): Boolean = try {
        !hasLeft() && conversations.observeListed(channelId).first()?.archived == false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /** A refusal as the whole thread or its channel would give it hides the thread; one of the right to write does not. */
    private fun noteRefusal(refusal: UploadApiException?, place: Any, ofReply: Boolean) {
        if (refusal == null || place != place()) return
        val hides = when (refusal.status) {
            404 if !ofReply && refusal.code == "message.not_found" -> true
            403, 404 -> refusal.isChannelRefusal
            else -> false
        }
        if (hides) threads.noteRefusedWrite(rootId)
    }

    /** The same for as long as the user stays in the channel with what is written here. */
    private fun place(): Any = messages.removals(channelId) to ends

    private suspend inline fun <T> asking(noinline matches: (ThreadReply) -> Boolean, request: (Asked) -> T): T {
        val mine = Asked(matches)
        asked += mine
        try {
            return request(mine)
        } finally {
            asked -= mine
        }
    }

    // Changes of stored replies.

    /**
     * Shows [change] while [request] is out. Of an answer that is lost or a refusal the server's copy decides, if one is
     * known: a live event may have brought it, or the read here.
     */
    private suspend fun change(replyId: String, threadSeq: Long?, change: ReplyChange, request: suspend () -> ThreadReply): Pair<ChangeResult, ThreadReply?> {
        val place = place()
        write { copy(changes = changes + (replyId to change)) }
        try {
            return asking({ it.id == replyId }) { asked ->
                var copy: ThreadReply? = null
                val result = try {
                    signIns.bound(signIn) {
                        if (takesReplies()) {
                            copy = request()
                            ChangeResult.Done
                        } else {
                            ChangeResult.Unavailable
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SignInChangedException) {
                    return ChangeResult.SignInEnded to null
                } catch (error: Exception) {
                    val refusal = (error as? HttpException)?.let(UploadApiException::of)
                    noteRefusal(refusal, place, ofReply = true)
                    val isAboutReply = refusal?.status == 409 || refusal?.status == 404 && refusal.code == "message.not_found"
                    val read = if (isAboutReply && threadSeq != null) read(replyId, threadSeq, place) else null
                    copy = read?.getOrNull()
                    when {
                        // It is there: something before the api did not find it.
                        refusal?.status == 404 && (!isAboutReply || copy?.deleted == false) -> ChangeResult.Unavailable
                        else -> resultOf(refusal, error)
                    }
                }
                if (place != place()) return result to null
                copy?.let { threads.showChanged(rootId, it) }
                val known = listOfNotNull(copy, asked.heard, threads.reply(rootId, replyId)).reduceOrNull { a, b -> a.over(b) }
                if (known != null && change.isDone(known)) {
                    threads.showChanged(rootId, known)
                    return ChangeResult.Done to known
                }
                result to known
            }
        } finally {
            if (writtenState.value.changes[replyId] === change) write { copy(changes = changes - replyId) }
        }
    }

    private fun ReplyChange.isDone(known: ThreadReply): Boolean = when (this) {
        is ReplyChange.Delete -> known.deleted
        is ReplyChange.Edit -> !known.deleted && known.version > version && known.body == body
    }

    private fun resultOf(refusal: UploadApiException?, error: Exception): ChangeResult = when (refusal?.status) {
        null -> if (error is IOException) ChangeResult.Offline else ChangeResult.Unavailable
        400, 413, 422 -> ChangeResult.Refused
        401 -> ChangeResult.Unauthorized
        403 -> ChangeResult.Forbidden
        404 -> ChangeResult.Gone
        409 -> ChangeResult.Conflict
        429 -> ChangeResult.RateLimited(refusal.retryAfterMs)
        else -> ChangeResult.Unavailable
    }

    /** The reply as the server has it now; a failure when it cannot be read. */
    private suspend fun read(replyId: String, threadSeq: Long, place: Any): Result<ThreadReply?> = try {
        Result.success(signIns.bound(signIn) { threads.read(channelId, rootId, replyId, threadSeq) })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        noteRefusal((error as? HttpException)?.let(UploadApiException::of), place, ofReply = false)
        Result.failure(error)
    }

    /** Deletes a stored reply for everyone, somebody else's if [byModerator]. */
    fun delete(replyId: String, threadSeq: Long?, byModerator: Boolean) {
        // Its text is not saved yet: the edit has to end first.
        if (editing.value?.id == replyId || replyId in writtenState.value.changes) return
        messages.noteWriting(channelId)
        val place = place()
        deletions += 1
        work.launch {
            // Also when the reply turns out to be deleted: that was somebody else.
            var isForbidden = false
            try {
                val (result) = change(replyId, threadSeq, ReplyChange.Delete(byModerator)) {
                    try {
                        threads.delete(channelId, rootId, replyId)
                    } catch (error: HttpException) {
                        isForbidden = error.code() == 403
                        throw error
                    }
                }
                if (place != place()) return@launch
                if (byModerator && isForbidden) messages.noteModerationRefused(channelId)
                result.notice()?.let(::notify)
            } finally {
                deletions -= 1
                onChange()
            }
        }
    }

    // The edit, see [EditTarget].

    override fun noteWriting(edit: MessageEdit) = messages.noteWriting(channelId)

    override fun noteSave(edit: MessageEdit, save: LostText.Save?) = messages.noteSave(edit.authorId, edit.clientMsgId, save)

    override fun noteNotSaved(edit: MessageEdit, save: LostText.Save) = messages.lostTexts.refuse(LostTexts.editKey(edit.authorId, edit.clientMsgId), save)

    override suspend fun update(edit: MessageEdit, body: String): ChangeResult {
        answer = null
        val (result, copy) = change(edit.id, edit.seq, ReplyChange.Edit(body, edit.version)) { threads.update(channelId, rootId, edit.id, body, edit.version) }
        answer = copy
        // Also when it went with its channel meanwhile.
        if (result == ChangeResult.Done) messages.lostTexts.hear(edit.authorId, edit.clientMsgId, body, edit.version + 1)
        return result
    }

    override suspend fun confirmed(edit: MessageEdit): MessageEntity = answer?.takeIf { it.id == edit.id }?.toEntity() ?: shown(edit)

    override fun shown(edit: MessageEdit): MessageEntity = threads.reply(rootId, edit.id)?.toEntity() ?: edit.message

    override suspend fun read(edit: MessageEdit): EditTarget.Latest? {
        val place = place()
        val copy = read(edit.id, edit.seq ?: return null, place).getOrNull() ?: return null
        return EditTarget.Latest(copy.toEntity()) { if (place == place()) threads.showChanged(rootId, copy) }
    }

    override fun sendNew(edit: MessageEdit, new: NewMessage, done: (stored: Boolean) -> Boolean) {
        val asNew = editing.value
        // The saved edit has its text and key, see [texts].
        val isAdded = add(new.text) { new.clientMsgId }
        if (isAdded) sentAsNew = asNew
        done(isAdded)
    }

    private fun ThreadReply.toEntity() = MessageEntity(
        authorId = authorId, clientMsgId = clientMsgId, channelId = channelId, id = id, seq = threadSeq.toLong(), body = body, createdAt = createdAt,
        editedAt = null, deleted = deleted, deletedByModerator = deletedByModerator, version = version, status = MessageStatus.SENT,
    )

    // What the server has.

    /** On any thread, before the main one hears of it in [noteStored]: what is on its way may end in between. */
    internal fun hear(reply: ThreadReply) = asked.forEach { if (it.matches(reply)) it.heard = reply.over(it.heard) }

    /** The server's copy of a reply. If it is one of the unsent, that one's row goes, once the thread shows the copy. */
    internal fun noteStored(reply: ThreadReply) {
        val isUnsent = writtenState.value.unsent.any { it.clientMsgId == reply.clientMsgId && it.authorId.equals(reply.authorId, ignoreCase = true) }
        if (isUnsent) {
            threads.showOwn(rootId, reply)
            drop(reply.clientMsgId)
        }
        // Its mark could not be written before the process ended, and nobody has changed the text since.
        if (drafts.idOf(channelId, rootId) == reply.clientMsgId) draft.set(ComposerText())
        editor.hear(reply.toEntity())
    }

    // Who else decides about it.

    internal val items: ThreadItems
        get() = ThreadItems(writtenState.value.unsent.mapTo(mutableSetOf()) { it.clientMsgId }, setOfNotNull(draftName), setOfNotNull(editName))

    /** Nothing here would be missed. */
    internal val isIdle: Boolean
        get() = sender == null && deletions == 0 && items.names.isEmpty() && writtenState.value.let { it.changes.isEmpty() && it.notice == null }

    internal fun texts(signInId: String, removals: Int): ThreadTexts? {
        // With its key: sent again after the end of the process, it is the same reply.
        val edit = editing.value ?: sentAsNew?.takeIf { sent -> writtenState.value.unsent.any { it.clientMsgId == sent.newMessage?.clientMsgId } }
        return ThreadTexts(signInId, channelId, rootId, edit = edit ?: return null, editName = editName, removals = removals)
    }

    internal fun restore(texts: ThreadTexts) {
        editName = texts.editName
        texts.edit?.let(editor::restore)
        // A name without its text goes.
        noteTyped()
    }

    /** What is written here for [LostTexts]; of it, what [only] names. */
    internal fun justSent(only: Set<String>?): List<LostText> {
        fun goes(name: String?) = only == null || name in only
        val replies = writtenState.value.unsent.filter { goes(it.clientMsgId) }.map { LostText(it.clientMsgId, channelId, rootId, signIn, it.body, mayBeSent = it.maybeStored || it.clientMsgId == outgoing) }
        val edit = editor.state.value?.takeIf { goes(editName) }
        return replies + listOfNotNull(edit?.lost(signIn, rootId))
    }

    /** The user is out of the channel: everything goes, or what [only] names. */
    internal fun remove(only: Set<String>?) {
        if (only == null) {
            ends += 1
            writtenState.value = ThreadWritten()
        } else {
            writtenState.update { now -> now.copy(unsent = now.unsent.filterNot { it.clientMsgId in only }) }
        }
        if (only == null || draftName in only) draft.set(ComposerText())
        if (only == null) editor.forget() else if (editName in only) editor.close()
        onChange()
    }

    /** The sign-in is over. [givesUp]: the user signed out, and what is on its way ends too. */
    internal fun end(givesUp: Boolean) {
        remove(only = null)
        if (givesUp) work.cancel() else letGo()
    }

    /** Nobody gets it again. What it still does goes on to its end, and then nothing of it is left with the app. */
    internal fun letGo() {
        workJob.complete()
    }

    private companion object {
        /** As for a message of the channel: the server does not take this one, whenever it is asked. */
        val REFUSALS = setOf(400, 403, 404, 409, 413, 422)
    }
}

/**
 * What the user writes in the threads (UL-989), one [ThreadComposer] for each, for the sign-in. The drafts and the
 * replies that are not confirmed are in Room too ([Drafts]), and [ThreadTextsViewModel] saves the open edits. A thread with nothing written is not kept. On the main thread only, except
 * where it says so.
 */
@Singleton
class ThreadComposers @Inject constructor(
    private val threads: ThreadRepository,
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val signIns: SignIns,
    private val clock: Clock,
    @ApplicationScope private val scope: CoroutineScope,
    private val removals: ThreadRemovals = ThreadRemovals(),
    private val drafts: Drafts = Drafts(messages, signIns, clock, scope),
) : ThreadWork, SignOutHook {
    /** By the root's id in lower case. */
    private val composers = ConcurrentHashMap<String, ThreadComposer>()

    private val itemsState = MutableStateFlow<Map<String, ThreadItems>>(emptyMap())
    override val items: StateFlow<Map<String, ThreadItems>> = itemsState.asStateFlow()

    /** Whose replies are back from the disk. */
    private var restoredFor: Int? = null

    /** The user's replies that the server has shown before that, by `clientMsgId`, the deleted ones too: none of them is unsent. */
    private val heard = mutableMapOf<String, DraftKey>()

    private val textsState = MutableStateFlow<Map<String, ThreadTexts>>(emptyMap())

    /** By the root's id. */
    internal val texts: StateFlow<Map<String, ThreadTexts>> = textsState.asStateFlow()

    init {
        threads.onStored = { channelId, rootId, replies ->
            replies.forEach { messages.lostTexts.hear(it.authorId, it.clientMsgId, it.body, it.version) }
            composers[rootId.lowercase()]?.let { replies.forEach(it::hear) }
            val signIn = signIns.current
            scope.launch(Dispatchers.Main.immediate) {
                if (signIn != signIns.current) return@launch
                val user = signIns.user.value
                if (restoredFor != signIn) replies.filter { user == null || it.authorId.equals(user, ignoreCase = true) }.forEach { heard[it.clientMsgId] = draftKey(channelId, rootId) }
                composers[rootId.lowercase()]?.let { replies.forEach(it::noteStored) }
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            drafts.restoredReplies.collect { restored ->
                restoredFor = restored?.signIn
                if (restored == null || restored.signIn != signIns.current) return@collect
                // Its mark could not be written, as in [ThreadComposer.noteStored].
                heard.forEach { (id, key) -> if (drafts.idOf(key.channelId, key.slot) == id) drafts.forget(key) }
                // The oldest first at last: each goes to the front.
                restored.rows.asReversed().forEach { row ->
                    if (row.id in heard) drafts.replyIsOver(row.channelId, row.slot, row.id) else of(row.channelId, row.slot)?.restore(row)
                }
                heard.clear()
            }
        }
    }

    /** The caller closes it. Null when nobody is signed in. */
    fun open(channelId: String, rootId: String): ThreadComposer? = of(channelId, rootId)?.also { it.screens += 1 }

    fun close(composer: ThreadComposer) {
        composer.screens -= 1
        if (composer.screens <= 0) drafts.flush()
        refresh()
    }

    private fun of(channelId: String, rootId: String): ThreadComposer? {
        val signIn = signIns.current ?: return null
        composers[rootId.lowercase()]?.takeIf { it.signIn == signIn }?.let { return it }
        return ThreadComposer(channelId.lowercase(), rootId.lowercase(), signIn, threads, messages, conversations, signIns, clock, drafts, scope, ::refresh)
            .also { composers[it.rootId] = it }
    }

    /** What an ended process had. What is written since stays, and what a removal took does not come back, also when the user does. */
    internal fun restore(saved: ThreadTexts) {
        fun isGone(name: String?) = removals.took(saved.channelId, saved.removals, name)
        if (saved.signIn != signIns.currentId) return
        // An edit sent as a new reply goes by the name of that.
        val isEditGone = isGone(saved.editName) || isGone(saved.edit?.newMessage?.clientMsgId)
        if (saved.edit == null || isEditGone || composers[saved.rootId]?.isWrittenIn(saved.edit) == true) return
        of(saved.channelId, saved.rootId)?.restore(saved)
    }

    private fun refresh() {
        composers.values.removeAll { composer -> (composer.screens <= 0 && composer.isIdle).also { if (it) composer.letGo() } }
        val signInId = signIns.currentId
        itemsState.value = composers.values.groupBy { it.channelId }
            .mapValues { (_, all) -> all.map { it.items }.reduce { a, b -> ThreadItems(a.unsent + b.unsent, a.drafts + b.drafts, a.edits + b.edits) } }
            .filterValues { it.names.isNotEmpty() }
        textsState.value = if (signInId == null) emptyMap() else composers.mapNotNull { (id, composer) -> composer.texts(signInId, removals.count(composer.channelId))?.let { id to it } }.toMap()
    }

    /** On any thread. */
    override suspend fun removeChannel(channelId: String, only: Set<String>?) {
        removals.note(channelId, only)
        withContext(Dispatchers.Main.immediate) {
            val gone = composers.values.filter { it.channelId.equals(channelId, ignoreCase = true) }
            val lost = gone.flatMap { it.justSent(only) }
            gone.forEach { it.remove(only) }
            drafts.removeThreads(channelId, only, others = gone.mapTo(mutableSetOf()) { it.rootId })
            messages.tellLost(lost)
        }
    }

    /** At the press: nothing more is sent, whenever the server hears of the sign-out. */
    override suspend fun onSignOutAsked() = end(givesUp = true)

    override suspend fun onSignOut() {
        end(givesUp = false)
        removals.clear()
    }

    private suspend fun end(givesUp: Boolean) = withContext(Dispatchers.Main.immediate) {
        val all = composers.values.toList()
        composers.clear()
        heard.clear()
        all.forEach { it.end(givesUp) }
        refresh()
    }
}

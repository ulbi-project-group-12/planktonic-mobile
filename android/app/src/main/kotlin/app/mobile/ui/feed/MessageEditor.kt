package app.mobile.ui.feed

import app.mobile.chats.ChangeResult
import app.mobile.chats.LostText
import app.mobile.chats.MentionCandidate
import app.mobile.chats.MessageRepository
import app.mobile.chats.Uuid7
import app.mobile.chats.decodeMentions
import app.mobile.chats.mentionedUserIds
import app.mobile.chats.withMentionLabels
import app.mobile.data.Clock
import app.mobile.data.local.MessageEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Whose messages a [MessageEditor] edits: those of a channel ([FeedViewModel]), or the replies of a thread ([ThreadComposer], UL-989). */
interface EditTarget {
    /** The user did something with the edit: a leave asked for before is not about it. */
    fun noteWriting(edit: MessageEdit)

    /** Save was pressed; null: the edit has just begun. */
    fun noteSave(edit: MessageEdit, save: LostText.Save?)

    /** The server said a clear no to this save, and has the text from no earlier one. */
    fun noteNotSaved(edit: MessageEdit, save: LostText.Save)

    /** Sends [body] over [MessageEdit.version]. */
    suspend fun update(edit: MessageEdit, body: String): ChangeResult

    /** The server's copy as it is known after [update]. */
    suspend fun confirmed(edit: MessageEdit): MessageEntity

    /** The same without Room. */
    fun shown(edit: MessageEdit): MessageEntity

    /** Asks the server for the copy of now. */
    suspend fun read(edit: MessageEdit): Latest?

    /** Sends [new] as a message of its own; [done] hears whether it is stored, and says whether the edit is still the same. */
    fun sendNew(edit: MessageEdit, new: NewMessage, done: (stored: Boolean) -> Boolean)

    /** [store] gives [copy] to whoever shows it. */
    class Latest(val copy: MessageEntity, val store: suspend () -> Unit)
}

/**
 * The one open edit of a composer (UL-872), its saves and what they meet on the server. On the main thread only.
 * [scope] ends with the sign-in. [onChange] hears every change of the edit, for its saved copy.
 */
internal class MessageEditor(
    private val scope: CoroutineScope,
    private val clock: Clock,
    /** The names of now by user id in lower case. */
    private val names: () -> Map<String, String>,
    private val target: EditTarget,
    private val onChange: (MessageEdit?) -> Unit,
    private val notify: (FeedNotice) -> Unit,
) {
    private val editState = MutableStateFlow<MessageEdit?>(null)
    val state: StateFlow<MessageEdit?> = editState.asStateFlow()

    /** How many edits were opened: the token of the last one. */
    var tokens = 0
        private set

    /** The newest live copy of the edited message: one that comes during a save counts after it. */
    private var heardOfEdited: MessageEntity? = null

    /** Cancelled edits of which a save got no answer, by message: the server may have that text. */
    private val unanswered = mutableMapOf<String, MessageEdit>()

    /** The text of the save that is out was heard as the server's, whatever came after it. */
    private var heardSaved = false

    /** Not while another edit is open: its text would be lost. */
    fun start(channelId: String, item: FeedItem, seq: Long?) {
        if (!item.canEdit || item.id == null || editState.value != null) return
        val edit = MessageEdit(
            token = ++tokens, channelId = channelId, authorId = item.authorId, clientMsgId = item.clientMsgId,
            id = item.id, seq = seq, original = item.body, version = item.version, text = item.body,
        ).withNames()
        target.noteWriting(edit)
        target.noteSave(edit, save = null)
        set(edit.copy(sent = unanswered[edit.key]?.takeIf { it.version >= edit.version }?.sent.orEmpty()))
        heardOfEdited = null
    }

    /** The stored text with the names of now in place of the mentions. */
    private fun MessageEdit.withNames(): MessageEdit {
        val known = names()
        val people = mentionedUserIds(text).mapNotNull { id -> known[id]?.let { MentionCandidate(id, it) } }
        val (shown, picks) = decodeMentions(text, withMentionLabels(people))
        return with(ComposerText(shown, picks))
    }

    fun setText(field: ComposerText) {
        val edit = editState.value ?: return
        val changed = edit.with(field)
        if (changed == edit) return
        // A caret that only moved writes nothing.
        if (changed.text != edit.text || changed.picks != edit.picks) target.noteWriting(edit)
        set(changed)
    }

    /** Not while a save is out: it can no longer be taken back. */
    fun cancel() {
        val edit = editState.value ?: return
        if (edit.saving || edit.sendingNew) return
        target.noteWriting(edit)
        if (edit.sent.isNotEmpty()) unanswered[edit.key] = edit
        set(null)
    }

    /**
     * Saves [field] over the version the edit was opened on, or over the newer one [reviewed] that a
     * conflict shows. The edit stays open until the server has the text. False when nothing can be saved now.
     */
    fun save(field: ComposerText, reviewed: Int? = null): Boolean {
        var edit = editState.value ?: return false
        if (!edit.canSave(reviewed)) return false
        if (reviewed != null) {
            // Another copy than the one on screen at the press was never seen.
            val latest = edit.latest?.takeIf { it.version == reviewed } ?: return false
            edit = edit.copy(original = latest.body, version = latest.version)
        }
        // Before the check of the text: a message with files only has none.
        if (edit.isUnchanged(field.body)) {
            target.noteWriting(edit)
            set(null)
            return true
        }
        if (!FeedViewModel.canSend(field.body)) return false
        target.noteWriting(edit)
        save(edit.with(field), field.body)
        return true
    }

    /** [body] is what was in the field at the press; more may have been typed since. */
    private fun save(edit: MessageEdit, body: String) {
        val asked = edit.copy(saving = true, sent = (edit.sent - body + body).takeLast(FeedViewModel.SENT_KEPT), problem = null, retryAt = null, latest = null)
        target.noteSave(asked, asked.save)
        set(asked)
        heardSaved = false
        scope.launch {
            var result: ChangeResult = ChangeResult.Unavailable
            var copy: MessageEntity? = null
            try {
                result = target.update(asked, body)
                copy = target.confirmed(asked)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // No answer that could be read, or Room failed while it was stored: the server may have the
                // text. A result that is already here stays when only the lookup of the copy failed.
            }
            onAnswer(asked, body, edit.sent, result, copy ?: target.shown(asked))
        }
    }

    /** Null without one. */
    private fun problemOf(result: ChangeResult): EditProblem? = when (result) {
        ChangeResult.Done, ChangeResult.SignInEnded -> null
        ChangeResult.Conflict -> EditProblem.CONFLICT
        ChangeResult.Unauthorized -> EditProblem.UNAUTHORIZED
        ChangeResult.Forbidden -> EditProblem.FORBIDDEN
        ChangeResult.Gone -> EditProblem.GONE
        ChangeResult.Refused, ChangeResult.Invalid -> EditProblem.REFUSED
        is ChangeResult.RateLimited -> EditProblem.RATE_LIMITED
        ChangeResult.Offline -> EditProblem.OFFLINE
        ChangeResult.Unavailable -> EditProblem.UNAVAILABLE
    }

    private fun onAnswer(asked: MessageEdit, body: String, sentBefore: List<String>, result: ChangeResult, copy: MessageEntity) {
        val problem = problemOf(result)
        // Also when the edit went with its channel meanwhile.
        if (problem?.unsure == false && body !in sentBefore) target.noteNotSaved(asked, asked.save)
        val edit = editState.value?.takeIf { it.token == asked.token } ?: return
        if (problem == null) {
            if (result != ChangeResult.Done) return
            // The copy may already be a later one from elsewhere, which the user has not seen.
            saved(edit, body, if (copy.body == body) copy.version else asked.version + 1)
            // Deleted before the answer came: what was typed since can still become a new message.
            noteCopy(copy)
            heardOfEdited?.let(::noteCopy)
            return
        }
        // The server had the text, and what came after it is in the feed, as after an answer that arrived.
        if (heardSaved && edit.body == body && problem != EditProblem.GONE) return closeSaved(edit)
        set(
            edit.copy(
                saving = false,
                problem = problem,
                sent = if (problem.unsure) asked.sent else sentBefore,
                retryAt = (result as? ChangeResult.RateLimited)?.retryAfterMs?.let { clock.now() + it },
            ),
        )
        noteCopy(copy)
        heardOfEdited?.let(::noteCopy)
    }

    /** The server has [body] as [version]; what was typed since is a further edit of it. */
    private fun saved(edit: MessageEdit, body: String, version: Int) {
        if (edit.body == body) return closeSaved(edit)
        unanswered -= edit.key
        set(edit.copy(original = body, version = version, saving = false, sent = emptyList(), problem = null, retryAt = null, latest = null))
    }

    private fun closeSaved(edit: MessageEdit) {
        unanswered -= edit.key
        set(null)
    }

    /** A live copy of any message: that of the edited one is remembered too, since no list may have it any more. */
    fun hear(copy: MessageEntity) {
        if (editState.value?.key != "${copy.authorId}:${copy.clientMsgId}") return
        if (heardOfEdited?.let { MessageRepository.isStaleCopy(it, copy) } != true) heardOfEdited = copy
        noteCopy(copy)
    }

    /**
     * The edited message as the server has it, from an event, a page or an answer. A save that is out settles first.
     * Nothing is ever sent from here: a text equal to an earlier save may still be from another device.
     */
    fun noteCopy(copy: MessageEntity) {
        val edit = editState.value ?: return
        if (edit.problem == EditProblem.GONE || copy.authorId != edit.authorId || copy.clientMsgId != edit.clientMsgId) return
        if (edit.saving) {
            if (!copy.deleted && copy.version > edit.version && copy.body == edit.sent.last()) heardSaved = true
            return
        }
        when {
            copy.deleted -> if (edit.problem == null && edit.isUnchanged(edit.body)) {
                set(null)
                notify(FeedNotice.GONE)
            } else {
                set(edit.copy(problem = EditProblem.GONE, retryAt = null, latest = null))
            }
            // Also a late event of a text that the one on screen has replaced.
            copy.version <= maxOf(edit.version, edit.latest?.version ?: 0) -> Unit
            // Save was pressed and the server has that very text: nothing is left to do.
            edit.problem != null && copy.body == edit.body -> closeSaved(edit)
            // A refusal keeps its reason and its wait: the next Save meets the newer text.
            edit.problem?.unsure == true -> {
                val latest = LatestText(copy.version, copy.body, sentEarlier = copy.body in edit.sent)
                // None of them can be stored any more: they named an older version.
                set(edit.copy(problem = EditProblem.CONFLICT, retryAt = null, latest = latest, sent = emptyList()))
            }
        }
    }

    /** Asks again for the newer text of a conflict. */
    fun readLatest() {
        val asked = editState.value ?: return
        if (!asked.latestFailed) return
        set(asked.copy(readingLatest = true))
        scope.launch {
            val latest = target.read(asked)
            val now = editState.value
            if (now?.token == asked.token) {
                set(now.copy(readingLatest = false))
                latest?.copy?.let(::noteCopy)
            } else if (now?.key == asked.key) {
                // The message was opened again: an old answer must not reach that edit through its row either.
                return@launch
            }
            try {
                latest?.store?.invoke()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Room failed: the row changes with the next read.
            }
        }
    }

    /**
     * The edited message is gone: [field] becomes a message of its own, without the files of the draft.
     * The edit keeps the text until the send queue has stored it.
     */
    fun sendAsNew(field: ComposerText): Boolean {
        val body = field.body
        val edit = editState.value ?: return false
        if (edit.problem != EditProblem.GONE || !FeedViewModel.canSend(body)) return false
        if (edit.sendingNew) return false
        // The same text again is the same message, should the one before be stored after all.
        val new = edit.newMessage?.takeIf { it.text == body } ?: NewMessage(Uuid7.generate(clock.now()).toString(), body)
        set(edit.with(field).copy(newMessage = new, sendingNew = true))
        target.sendNew(edit, new) { stored ->
            val now = editState.value?.takeIf { it.token == edit.token }
            if (now != null && stored) {
                set(now.afterNewMessage())
            } else if (now != null) {
                set(now.copy(sendingNew = false))
                notify(FeedNotice.NOT_STORED)
            }
            now != null
        }
        return true
    }

    /** The edit of an ended process. Whether a save that was out arrived is not known: the row says so, or the next save does. */
    fun restore(saved: MessageEdit) {
        tokens = maxOf(tokens, saved.token)
        val edit = saved.copy(readingLatest = false, sendingNew = false)
        // Save was pressed in the process that ended: should its channel go now, that is told (UL-1103).
        pressedSave(edit)?.let { save ->
            target.noteSave(edit, save)
            if (edit.sent.isEmpty()) target.noteNotSaved(edit, save)
        }
        set(if (edit.saving) edit.copy(saving = false, problem = EditProblem.INTERRUPTED) else edit)
    }

    /** What is known of the last save that the server has not confirmed. After a clear no only the field has its text. */
    private fun pressedSave(edit: MessageEdit): LostText.Save? {
        val body = edit.sent.lastOrNull()
        return when {
            body == edit.body || body == null && edit.problem in CLEAR_REFUSALS -> edit.save
            body == null -> null
            else -> LostText.Save(decodeMentions(body, withMentionLabels(edit.picks.map { MentionCandidate(it.userId, it.label) })).first, body, edit.version)
        }
    }

    /** The edit goes, whatever it has. */
    fun close() = set(null)

    /** Nothing here is for the next user. */
    fun forget() {
        close()
        unanswered.clear()
        heardOfEdited = null
    }

    private fun set(edit: MessageEdit?) {
        editState.value = edit
        onChange(edit)
    }

    private companion object {
        /** Of a save. A message that is gone may have been found so without one. */
        val CLEAR_REFUSALS = setOf(EditProblem.UNAUTHORIZED, EditProblem.FORBIDDEN, EditProblem.REFUSED, EditProblem.RATE_LIMITED)
    }
}

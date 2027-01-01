package app.mobile.ui.feed

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.chats.LostText
import app.mobile.chats.LostTexts
import app.mobile.chats.MentionPick
import app.mobile.chats.encodeMentions
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.ui.markdown.MentionNames
import kotlinx.serialization.Serializable

/** Why the text of an edit is not saved. */
enum class EditProblem {
    /** Edited elsewhere since the edit was opened: [MessageEdit.latest] is that text, once it is known. */
    CONFLICT,
    UNAUTHORIZED,
    FORBIDDEN,

    /** The message was deleted, or cannot be read any more: the text can only become a new message. */
    GONE,
    REFUSED,
    RATE_LIMITED,
    OFFLINE,
    UNAVAILABLE,

    /** The app ended before the answer came. */
    INTERRUPTED;

    /** The server may have the text all the same; a conflict may be with that very save. */
    val unsure: Boolean get() = this == CONFLICT || this == OFFLINE || this == UNAVAILABLE || this == INTERRUPTED
}

/** [clientMsgId] is chosen before the message is stored, so that it is never stored twice. */
@Serializable
data class NewMessage(val clientMsgId: String, val text: String)

/** [sentEarlier]: it equals an earlier save without an answer, though another device may have written the same. */
@Serializable
data class LatestText(val version: Int, val body: String, val sentEarlier: Boolean = false)

/** The open edit of one message (UL-872). It lives beside the composer's draft and never touches it. */
@Serializable
data class MessageEdit(
    /** Tells this edit from an earlier or a later one, of the same message too. */
    val token: Int,
    val channelId: String,
    val authorId: String,
    val clientMsgId: String,
    val id: String,
    val seq: Long?,
    /**
     * The stored text and version the user is changing. They move only when the user chose to save over a
     * newer copy they have seen: a save over the live version would overwrite unseen text.
     */
    val original: String,
    val version: Int,
    /** What is in the field, with the names of who is mentioned. */
    val text: String,
    val saving: Boolean = false,
    /** The texts of saves that are out, or that ended without a clear answer, the last one last: the server may have one. */
    val sent: List<String> = emptyList(),
    /** What Save was pressed on last, until the server has it, for [LostTexts]. */
    val pressed: LostText.Save? = null,
    val problem: EditProblem? = null,
    /** When a rate limit ends, on the wall clock. */
    val retryAt: Long? = null,
    val latest: LatestText? = null,
    val readingLatest: Boolean = false,
    /** The text of a deleted message on its way into the send queue, or the last try of that. */
    val newMessage: NewMessage? = null,
    val sendingNew: Boolean = false,
    /** Whom the names in [text] mean (UL-596). The other texts here are bodies, as the server has them. */
    val picks: List<MentionPick> = emptyList(),
    val selectionStart: Int = text.length,
    val selectionEnd: Int = text.length,
) {
    /** [text] as the server gets it. */
    val body: String get() = encodeMentions(text, picks)

    /** What a Save now is pressed on. */
    internal val save: LostText.Save get() = LostText.Save(text, body, version)

    /** For [LostTexts], which knows whether Save was pressed, and on what. */
    internal fun lost(signIn: Int, rootId: String?): LostText =
        LostText(LostTexts.editKey(authorId, clientMsgId), channelId, rootId, signIn, text, isEdit = true, authorId = authorId)

    fun with(field: ComposerText): MessageEdit = copy(
        text = field.text, picks = field.picks, selectionStart = field.value.selection.start, selectionEnd = field.value.selection.end,
    )

    fun field(): ComposerText =
        ComposerText(TextFieldValue(text, TextRange(selectionStart.coerceIn(0, text.length), selectionEnd.coerceIn(0, text.length))), picks)

    /** The send queue has [newMessage]: null, or what was typed after the press. */
    fun afterNewMessage(): MessageEdit? =
        if (body == newMessage?.text) null else copy(newMessage = null, sendingNew = false)

    /** The same as [FeedItem.key]. */
    val key: String get() = "$authorId:$clientMsgId"

    /** The message as it was when the edit was opened. */
    val message: MessageEntity
        get() = MessageEntity(
            authorId = authorId, clientMsgId = clientMsgId, channelId = channelId, id = id, seq = seq, body = original,
            createdAt = 0, editedAt = null, deleted = false, deletedByModerator = false, version = version, status = MessageStatus.SENT,
        )

    /** Nothing to save. The old text typed back is a change when an earlier save may have reached the server. */
    fun isUnchanged(body: String): Boolean = sent.isEmpty() && body == original

    /** The newer text of a conflict could not be read: it can be asked for again. */
    val latestFailed: Boolean get() = problem == EditProblem.CONFLICT && latest == null && !readingLatest

    /** One save at a time; in a conflict only over the version [reviewed]. */
    fun canSave(reviewed: Int? = null): Boolean =
        !saving && problem != EditProblem.GONE && (problem == EditProblem.CONFLICT) == (reviewed != null)
}

/** [edit] in the saved state, made in the sign-in with the id [signIn]. */
@Serializable
internal data class SavedEdit(val signIn: String, val edit: MessageEdit)

/** Over the field while a message is edited: the way out, and what went wrong. [field] is what the field has. */
@Composable
internal fun MessageEditBar(edit: MessageEdit, field: ComposerText, actions: MessageActions, mentions: MentionNames, archived: Boolean = false) {
    val fits = FeedViewModel.canSend(field.body)
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.feed_editing),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            if (edit.saving || edit.readingLatest || edit.sendingNew) {
                val waitsFor = stringResource(
                    when {
                        edit.saving -> R.string.feed_edit_saving
                        edit.sendingNew -> R.string.feed_sending
                        else -> R.string.feed_edit_latest
                    },
                )
                CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = waitsFor }, strokeWidth = 2.dp)
            }
            TextButton(onClick = actions.onCancelEdit, enabled = !edit.saving && !edit.sendingNew) { Text(stringResource(R.string.action_cancel)) }
        }
        edit.problem?.let { ProblemText(it, edit.retryAt, edit.latest?.sentEarlier == true) }
        edit.latest?.let { latest ->
            Text(
                stringResource(R.string.feed_edit_latest),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Scrolls, so that the field and Save stay on a small screen with the keyboard.
            Text(
                mentions.plain(latest.body),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth().heightIn(max = 72.dp).verticalScroll(rememberScrollState()),
            )
            TextButton(onClick = { actions.onSaveEditOver(field, latest.version) }, enabled = !archived && (fits || field.body == latest.body)) {
                Text(stringResource(R.string.feed_edit_overwrite))
            }
        }
        if (edit.latestFailed) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.feed_edit_latest_failed),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = actions.onReadLatestText) { Text(stringResource(R.string.action_retry)) }
            }
        }
        if (edit.problem == EditProblem.GONE) {
            TextButton(onClick = { actions.onSendEditAsNew(field) }, enabled = !archived && fits && !edit.sendingNew) { Text(stringResource(R.string.feed_edit_send_as_new)) }
        }
    }
}

@Composable
private fun ProblemText(problem: EditProblem, retryAt: Long?, sentEarlier: Boolean) {
    val seconds = rememberSecondsUntil(retryAt, System::currentTimeMillis)
    // Said once and when the wait is over, not again with every second.
    val first = remember(retryAt) { seconds }
    val spoken = problemText(problem, retryAt, if (seconds == 0) 0 else first, sentEarlier)
    Text(
        problemText(problem, retryAt, seconds, sentEarlier),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.clearAndSetSemantics {
            contentDescription = spoken
            liveRegion = LiveRegionMode.Polite
        },
    )
}

@Composable
private fun problemText(problem: EditProblem, retryAt: Long?, seconds: Int, sentEarlier: Boolean): String = when (problem) {
    EditProblem.CONFLICT -> stringResource(if (sentEarlier) R.string.feed_edit_conflict_earlier else R.string.feed_edit_conflict)
    EditProblem.UNAUTHORIZED -> stringResource(R.string.feed_edit_unauthorized)
    EditProblem.FORBIDDEN -> stringResource(R.string.feed_change_forbidden)
    EditProblem.GONE -> stringResource(R.string.feed_change_gone)
    EditProblem.REFUSED -> stringResource(R.string.feed_edit_refused)
    EditProblem.RATE_LIMITED -> when {
        retryAt == null -> stringResource(R.string.error_rate_limited)
        seconds <= 0 -> stringResource(R.string.error_can_retry)
        seconds > 60 -> stringResource(R.string.error_rate_limited_minutes, (seconds + 59) / 60)
        else -> stringResource(R.string.error_rate_limited_seconds, seconds)
    }
    EditProblem.OFFLINE -> stringResource(R.string.error_offline)
    EditProblem.UNAVAILABLE -> stringResource(R.string.error_unavailable)
    EditProblem.INTERRUPTED -> stringResource(R.string.feed_edit_interrupted)
}

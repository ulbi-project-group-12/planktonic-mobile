package app.mobile.chats

import app.mobile.auth.OfSignIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** What the user pressed Send or Save on in this process, and what went with a channel they lost before the server had it. */
data class LostText(
    /** The `clientMsgId`, or the name of an edit. */
    val key: String,
    val channelId: String,
    /** Null in the channel itself. */
    val rootId: String?,
    val signIn: Int,
    /** As it was typed; blank when there were only files. */
    val text: String,
    val hasFiles: Boolean = false,
    val isEdit: Boolean = false,
    /** A request with it went out and got no clear answer: the server may have it. Otherwise it never left or was refused. */
    val mayBeSent: Boolean = false,
    /** Of an edit. */
    val save: Save? = null,
) {
    /** What Save was pressed on: [text] as it was typed, [body] as the server would have it, over [version], the one the user has seen. */
    data class Save(val text: String, val body: String, val version: Int) {
        /** A page from before the save may have the same text. */
        fun isIn(body: String, version: Int) = this.body == body && version > this.version
    }
}

/**
 * Those texts, until the user closes the notice about them (UL-1055): the loss deletes them (UL-889), and nobody else would say
 * so. In memory only, and for the sign-in that wrote them. One rule: told is what was [press]ed in this process and not
 * [hear]d of from the server since, whichever comes first, the loss, the server's copy or the answer.
 *
 * What was pressed before the user asked to leave the channel goes with it: while the answer to that is out it waits, as the
 * leave's own `channel:removed` may come first and is no loss. After a 204 it is not told, unless the user is in the channel after all.
 */
@Singleton
class LostTexts @Inject constructor() {
    /** [save] is of an edit: another text of the same message is not this one. [isRefused]: the server said a clear no to that. */
    private class Press(val at: Long, val save: LostText.Save?, var isRefused: Boolean = false)

    private class Leave(val at: Long, val isDone: Boolean = false)

    /** Under the lock of this object, as everything here. */
    private var texts = emptyList<LostText>()

    /** The keys of those that wait for the answer to a leave. */
    private val held = mutableSetOf<String>()

    /** By the key of the text. */
    private val pressed = mutableMapOf<String, Press>()

    /** By lowercase id of the channel. */
    private val leaves = mutableMapOf<String, Leave>()
    private var moment = 0L

    private val state = MutableStateFlow<List<LostText>>(emptyList())
    val all: StateFlow<List<LostText>> = state.asStateFlow()

    /** With the sign-in, for [app.mobile.auth.onlyFor]: a screen's state may keep the last ones while nobody collects it. */
    fun of(signIns: Flow<Int?>): Flow<OfSignIn<List<LostText>?>> =
        combine(state, signIns) { all, signIn -> OfSignIn<List<LostText>?>(signIn, all.filter { it.signIn == signIn }) }.distinctUntilChanged()

    @Synchronized
    private fun change(block: () -> Unit) {
        block()
        held.retainAll(texts.mapTo(mutableSetOf()) { it.key })
        state.value = texts.filter { it.key !in held }
    }

    /** Send, Retry or Save. [save]: of an edit. */
    fun press(key: String, save: LostText.Save? = null): Unit = synchronized(this) { pressed[key] = Press(++moment, save) }

    /** An edit begins anew: what was saved in an earlier one is not in it. */
    fun forgetPress(key: String): Unit = synchronized(this) { pressed -= key }

    /** These went with their channel. Of an edit it is told what was saved: the field may have had more by then. */
    fun add(lost: List<LostText>) = change {
        for (text in lost) {
            val press = pressed[text.key] ?: continue
            val leave = leaves[text.channelId.lowercase()]?.takeIf { press.at < it.at }
            if (leave?.isDone == true) continue
            val told = press.save?.let { text.copy(text = it.text, mayBeSent = !press.isRefused, save = it) } ?: text
            texts = texts.filterNot { it.key == text.key } + told
            if (leave != null) held += text.key else held -= text.key
        }
    }

    /** The server said a clear no to this, maybe after the loss, and has it from no earlier try. [save]: of an edit, there may be a newer one. */
    fun refuse(key: String, save: LostText.Save? = null) = change {
        pressed[key]?.takeIf { it.save == save }?.isRefused = true
        texts = texts.map { if (it.key == key && it.save == save) it.copy(mayBeSent = false) else it }
    }

    /** The server has this copy of a message or a reply. */
    fun hear(authorId: String, clientMsgId: String, body: String, version: Int): Unit = synchronized(this) {
        if (pressed.isEmpty() && texts.isEmpty()) return
        pressed -= clientMsgId
        val edit = editKey(authorId, clientMsgId)
        if (pressed[edit]?.save?.isIn(body, version) == true) pressed -= edit
        fun LostText.isHeard() = key == clientMsgId || key == edit && save?.isIn(body, version) == true
        if (texts.any { it.isHeard() }) change { texts = texts.filterNot { it.isHeard() } }
    }

    /** The user has read of them, or it is over. */
    fun close(keys: Collection<String>) = change { texts = texts.filterNot { it.key in keys } }

    /** The user asks to leave the channel. */
    fun noteLeave(channelId: String): Unit = synchronized(this) { leaves[channelId.lowercase()] = Leave(++moment) }

    /** The answer to that. [isLeft]: a 204. Otherwise a removal that came meanwhile was a loss, as far as is known. */
    fun noteLeaveAnswer(channelId: String, isLeft: Boolean) = change {
        val id = channelId.lowercase()
        val leave = leaves[id]?.takeIf { !it.isDone } ?: return@change
        if (isLeft) leaves[id] = Leave(leave.at, isDone = true) else leaves -= id
        val waiting = texts.filter { it.key in held && it.channelId.equals(id, ignoreCase = true) }
        held -= waiting.mapTo(mutableSetOf()) { it.key }
        if (isLeft) texts = texts - waiting.toSet()
    }

    /** The user is in the channel, as the server says: what goes from now on is no part of a leave that is done. */
    fun noteBack(channelId: String): Unit = synchronized(this) { if (leaves[channelId.lowercase()]?.isDone == true) leaves -= channelId.lowercase() }

    fun clear() = change {
        texts = emptyList()
        pressed.clear()
        leaves.clear()
    }

    companion object {
        fun editKey(authorId: String, clientMsgId: String) = "edit:$authorId:$clientMsgId"
    }
}

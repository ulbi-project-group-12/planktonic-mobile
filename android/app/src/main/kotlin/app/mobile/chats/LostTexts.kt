package app.mobile.chats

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
    /** What an edit saves, as the server would have it. */
    val savedBody: String? = null,
)

/**
 * Those texts, until the user closes the notice about them (UL-1055): the loss deletes them (UL-889), and nobody else would say
 * so. In memory only, and for the sign-in that wrote them. One that the server turns out to have goes, whichever comes first.
 *
 * What goes while the user leaves the channel waits for the answer to that: the leave's own `channel:removed` may come before
 * it, and is no loss. After a 204 nothing is told, until the user is back or writes there again.
 */
@Singleton
class LostTexts @Inject constructor() {
    private enum class Leave { ASKED, DONE }

    /** Under the lock of this object, as everything here. */
    private var texts = emptyList<LostText>()

    /** The keys of what went while the user was leaving the channel. */
    private val held = mutableSetOf<String>()

    /** The messages and replies on which Send or Retry was pressed in this process, and which the server is not known to have. */
    private val pressed = mutableSetOf<String>()
    private val leaves = mutableMapOf<String, Leave>()

    private val state = MutableStateFlow<List<LostText>>(emptyList())
    val all: StateFlow<List<LostText>> = state.asStateFlow()

    fun of(signIns: Flow<Int?>): Flow<List<LostText>> = combine(state, signIns) { all, signIn -> all.filter { it.signIn == signIn } }.distinctUntilChanged()

    @Synchronized
    private fun change(block: () -> Unit) {
        block()
        held.retainAll(texts.mapTo(mutableSetOf()) { it.key })
        state.value = texts.filter { it.key !in held }
    }

    fun press(clientMsgId: String): Unit = synchronized(this) { pressed += clientMsgId }

    /** Of messages and replies only those that were [press]ed. */
    fun add(lost: List<LostText>) = change {
        val news = lost.filter { (it.isEdit || pressed.remove(it.key)) && leaves[it.channelId.lowercase()] != Leave.DONE }
        val keys = news.mapTo(mutableSetOf()) { it.key }
        texts = texts.filterNot { it.key in keys } + news
        held -= keys
        held += news.filter { leaves[it.channelId.lowercase()] == Leave.ASKED }.map { it.key }
    }

    /** The server has this copy of a message or a reply. */
    fun hear(authorId: String, clientMsgId: String, body: String): Unit = synchronized(this) {
        if (pressed.isEmpty() && texts.isEmpty()) return
        pressed -= clientMsgId
        val edit = editKey(authorId, clientMsgId)
        if (texts.any { it.isGone(clientMsgId, edit, body) }) change { texts = texts.filterNot { it.isGone(clientMsgId, edit, body) } }
    }

    private fun LostText.isGone(clientMsgId: String, edit: String, body: String) = key == clientMsgId || key == edit && savedBody == body

    /** The user has read of them, or it is over. */
    fun close(keys: Collection<String>) = change { texts = texts.filterNot { it.key in keys } }

    /** The user asks to leave the channel. */
    fun noteLeave(channelId: String): Unit = synchronized(this) { leaves[channelId.lowercase()] = Leave.ASKED }

    /** The answer to that. [isLeft]: a 204. Otherwise a removal that came meanwhile was a loss, as far as is known. */
    fun noteLeaveAnswer(channelId: String, isLeft: Boolean) = change {
        val id = channelId.lowercase()
        if (leaves[id] != Leave.ASKED) return@change
        if (isLeft) leaves[id] = Leave.DONE else leaves -= id
        val waiting = texts.filter { it.key in held && it.channelId.equals(id, ignoreCase = true) }
        held -= waiting.mapTo(mutableSetOf()) { it.key }
        if (isLeft) texts = texts - waiting.toSet()
    }

    /** The user is in the channel, as the server says or by writing there: what goes from now on is no part of a leave that is done. */
    fun noteBack(channelId: String): Unit = synchronized(this) { leaves.remove(channelId.lowercase(), Leave.DONE) }

    fun clear() = change {
        texts = emptyList()
        pressed.clear()
        leaves.clear()
    }

    companion object {
        fun editKey(authorId: String, clientMsgId: String) = "edit:$authorId:$clientMsgId"
    }
}

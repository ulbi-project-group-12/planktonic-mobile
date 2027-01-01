package app.mobile.chats

import app.mobile.auth.OfSignIn
import app.mobile.data.local.LostTextEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import javax.inject.Inject
import javax.inject.Singleton

/** What the user wrote and the server had not confirmed when they lost its channel. */
data class LostText(
    /** The `clientMsgId`, the id of a draft, or the name of an edit. */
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
    /** Only typed: Send was not pressed. */
    val isDraft: Boolean = false,
    /** Blank while it is not known: then it stays in memory. */
    val authorId: String = "",
    /** The id of [signIn] that outlives the process. */
    val signInId: String = "",
    /** When it was told; 0: not yet. */
    val lostAt: Long = 0,
) {
    /** What Save was pressed on: [text] as it was typed, [body] as the server would have it, over [version], the one the user has seen. */
    @Serializable
    data class Save(val text: String, val body: String, val version: Int) {
        /** A page from before the save may have the same text. */
        fun isIn(body: String, version: Int) = this.body == body && version > this.version
    }

    /** Null: it is for memory only. */
    internal fun toEntity(): LostTextEntity? = if (authorId.isBlank() || signInId.isBlank() || text.length > LostTexts.MAX_CHARS) null else LostTextEntity(
        authorId, key, signInId, channelId, rootId, text, hasFiles, isEdit, mayBeSent, save?.body?.takeIf { it != text }, save?.version, lostAt,
    )
}

private fun LostTextEntity.toLostText(signIn: Int) = LostText(
    key, channelId, rootId, signIn, text, hasFiles, isEdit, mayBeSent, savedVersion?.let { LostText.Save(text, savedBody ?: text, it) },
    authorId = authorId, signInId = signInId, lostAt = lostAt,
)

/** One change of the table; [row] null: the entry goes. */
class LostWrite internal constructor(val authorId: String, val key: String, val row: LostTextEntity?)

/**
 * Those texts, until the user copies them, closes the notice about them (UL-1055) or sends them again: the loss deletes them (UL-889),
 * and nobody else would say so. For the person who wrote them, and on the disk too (UL-1103): [MessageRepository] does the writes, under
 * its lock, and what the disk lacks is [due]. The newest [MAX_COUNT] with [MAX_CHARS] in all, the oldest go first.
 *
 * One rule: told is what went with its channel and was not [hear]d of from the server, whichever comes first, the loss, the server's copy
 * or the answer. It does not matter which process wrote it. An edit counts only once Save was [press]ed on it.
 *
 * What was written before the user asked to leave the channel goes with it: while the answer to that is out it waits, as the
 * leave's own `channel:removed` may come first and is no loss. After a 204 it is not told, unless the user is in the channel after all.
 * Of a process that ends while it waits nobody learns the answer, and the next one tells it.
 */
@Singleton
class LostTexts @Inject constructor() {
    /** [save] is of an edit: another text of the same message is not this one. [isRefused]: the server said a clear no to that. */
    private class Press(val at: Long, val save: LostText.Save?, var isRefused: Boolean = false)

    private class Leave(val at: Long, val isDone: Boolean = false)

    /** Under the lock of this object, as everything here. The oldest first, by [LostText.lostAt]. */
    private var texts = emptyList<LostText>()

    /** The keys of those that wait for the answer to a leave. */
    private val held = mutableSetOf<String>()

    /** By the key of the text. */
    private val pressed = mutableMapOf<String, Press>()

    /** When the user last wrote in a channel, by its lowercase id: of what has no press, only typed or from an earlier process. */
    private val writings = mutableMapOf<String, Long>()

    /** The server has these, or the user is done with them: the same loss may be told again. The last [OVER_KEPT]. */
    private val over = LinkedHashSet<String>()

    /** By lowercase id of the channel. */
    private val leaves = mutableMapOf<String, Leave>()
    private var moment = 0L

    /** What the disk has of this sign-in's person, as far as is known. */
    private val onDisk = mutableMapOf<String, LostTextEntity>()

    /** What ended sign-ins could not write any more. Of what a sign-out covers nothing is written. */
    private var former = emptyList<LostWrite>()

    /** The sign-in whose texts were read from the disk. */
    private var readFor: Int? = null

    /** The server's copies heard before that, text and version, by the name of an edit of them: an edit on the disk may be among them. */
    private val early = LinkedHashMap<String, Set<Pair<String, Int>>>()

    private val state = MutableStateFlow<List<LostText>>(emptyList())
    val all: StateFlow<List<LostText>> = state.asStateFlow()

    private val changesState = MutableStateFlow(0)

    /** Grows with each change that the disk may lack. */
    val changes: StateFlow<Int> = changesState.asStateFlow()

    /** With the sign-in, for [app.mobile.auth.onlyFor]: a screen's state may keep the last ones while nobody collects it. */
    fun of(signIns: Flow<Int?>): Flow<OfSignIn<List<LostText>?>> =
        combine(state, signIns) { all, signIn -> OfSignIn<List<LostText>?>(signIn, all.filter { it.signIn == signIn }) }.distinctUntilChanged()

    @Synchronized
    private fun change(block: () -> Unit) {
        block()
        var chars = 0
        texts = texts.takeLast(MAX_COUNT).takeLastWhile { text ->
            // One that is not stored takes no room there.
            if (text.text.length <= MAX_CHARS) chars += text.text.length
            chars <= MAX_CHARS
        }
        held.retainAll(texts.mapTo(mutableSetOf()) { it.key })
        state.value = texts.filter { it.key !in held }
        changesState.update { it + 1 }
    }

    private fun finish(keys: Collection<String>) {
        over += keys
        if (over.size > OVER_KEPT) over.iterator().run { repeat(over.size - OVER_KEPT) { next(); remove() } }
    }

    /** Send, Retry or Save. [save]: of an edit. */
    fun press(key: String, save: LostText.Save? = null): Unit = synchronized(this) {
        pressed[key] = Press(++moment, save)
        over -= key
    }

    /** An edit begins anew: what was saved in an earlier one is not in it. */
    fun forgetPress(key: String): Unit = synchronized(this) { pressed -= key }

    /** The user writes in the channel. */
    fun noteWriting(channelId: String): Unit = synchronized(this) { writings[channelId.lowercase()] = ++moment }

    /** The leave that [text] is a part of. */
    private fun leaveOf(text: LostText): Leave? {
        val id = text.channelId.lowercase()
        val writtenAt = pressed[text.key]?.at ?: writings[id] ?: 0
        return leaves[id]?.takeIf { writtenAt < it.at }
    }

    /** Null: it is not to be told. */
    private fun judge(text: LostText, now: Long): LostText? {
        val press = pressed[text.key]
        val known = texts.firstOrNull { it.key == text.key }
        val told = press?.save?.let { text.copy(text = it.text, mayBeSent = !press.isRefused, save = it) } ?: text
        fun LostText.isSame() = channelId.equals(text.channelId, ignoreCase = true) && rootId == text.rootId && this.text == text.text
        return when {
            // Of an edit that counts what was saved: the field may be empty by now.
            told.text.isBlank() && !told.hasFiles -> null
            if (text.isEdit) press == null else press == null && text.key in over -> null
            // What was told before stays told.
            known == null && leaveOf(text)?.isDone == true -> null
            // A field that still shows what was told of it has it as a new draft.
            text.isDraft && known == null && texts.any { it.isSame() } -> null
            else -> told.copy(lostAt = known?.lostAt ?: text.lostAt.takeIf { it > 0 } ?: maxOf(now, (texts.lastOrNull()?.lostAt ?: 0) + 1))
        }
    }

    /** What of these [add] would tell now, for the transaction that deletes what they were. */
    @Synchronized
    fun judge(lost: List<LostText>, now: Long): List<LostText> {
        var last = now - 1
        return lost.mapNotNull { text -> judge(text, last + 1)?.also { last = maxOf(last, it.lostAt) } }
    }

    /** These went with their channel. Of an edit it is told what was saved: the field may have had more by then. */
    fun add(lost: List<LostText>, now: Long = 0) = change {
        for (text in lost) {
            val told = judge(text, now) ?: continue
            val isKnown = texts.any { it.key == told.key }
            // Told twice by two who know of it, it is as it was. An edit may have been saved again.
            if (!isKnown) texts = texts + told.copy(lostAt = maxOf(told.lostAt, (texts.lastOrNull()?.lostAt ?: 0) + 1)) else if (told.isEdit) texts = texts.map { if (it.key == told.key) told else it }
            // Told before the leave, it is no part of it: the 204 must not take it.
            if (leaveOf(told) == null) held -= told.key else if (!isKnown) held += told.key
        }
    }

    /** The server said a clear no to this, maybe after the loss, and has it from no earlier try. [save]: of an edit, there may be a newer one. */
    fun refuse(key: String, save: LostText.Save? = null) = change {
        pressed[key]?.takeIf { it.save == save }?.isRefused = true
        texts = texts.map { if (it.key == key && it.save == save) it.copy(mayBeSent = false) else it }
    }

    /** The server has this copy of a message or a reply. */
    fun hear(authorId: String, clientMsgId: String, body: String, version: Int): Unit = synchronized(this) {
        pressed -= clientMsgId
        finish(listOf(clientMsgId))
        val edit = editKey(authorId, clientMsgId)
        if (pressed[edit]?.save?.isIn(body, version) == true) pressed -= edit
        if (readFor == null) {
            early[edit] = early.remove(edit).orEmpty() + (body to version)
            if (early.size > OVER_KEPT) early -= early.keys.first()
        }
        fun LostText.isHeard() = key == clientMsgId || key == edit && save?.isIn(body, version) == true
        if (texts.any { it.isHeard() }) change { texts = texts.filterNot { it.isHeard() } }
    }

    /** The user has read of them or copied them. */
    fun close(keys: Collection<String>) = change {
        texts = texts.filterNot { it.key in keys }
        pressed -= keys.toSet()
        finish(keys)
    }

    /** An edit is in its field again, and is told again when that goes. */
    fun withdraw(key: String) = change { texts = texts.filterNot { it.key == key } }

    /** The user has sent the same text there again. Without a text nobody knows that it is the same. */
    fun noteSentAgain(channelId: String, rootId: String?, text: String): Unit = synchronized(this) {
        if (text.isBlank()) return
        val again = texts.filter { !it.isEdit && it.channelId.equals(channelId, ignoreCase = true) && it.rootId.equals(rootId, ignoreCase = true) && it.text == text }
        if (again.isNotEmpty()) close(again.map { it.key })
    }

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

    // The disk. Its writes and these calls are under the lock of [MessageRepository].

    /** What the disk lacks, those of ended sign-ins first. */
    @Synchronized
    fun due(): List<LostWrite> {
        val now = texts.mapNotNull { it.toEntity() }
        val puts = now.filter { onDisk[it.key] != it }.map { LostWrite(it.authorId, it.key, it) }
        val gone = onDisk - now.mapTo(mutableSetOf()) { it.key }
        return former + gone.values.map { LostWrite(it.authorId, it.key, row = null) } + puts
    }

    val isBehind: Boolean get() = due().isNotEmpty()

    @Synchronized
    fun noteStored(writes: List<LostWrite>) {
        val now = writes - former.toSet()
        former = former - writes.toSet()
        for (write in now) if (write.row != null) onDisk[write.key] = write.row else onDisk -= write.key
    }

    @Synchronized
    fun isRead(signIn: Int): Boolean = readFor == signIn

    /** What the disk has for [signIn], the oldest first. What was lost since the start comes after it. */
    fun noteRead(signIn: Int, rows: List<LostTextEntity>) = change {
        readFor = signIn
        rows.associateByTo(onDisk) { it.key }
        val known = texts.mapTo(mutableSetOf()) { it.key }
        var last = rows.lastOrNull()?.lostAt ?: 0
        val since = texts.map { text -> text.copy(lostAt = maxOf(text.lostAt, last + 1)).also { last = it.lostAt } }
        fun LostText.isHeard() = early[key].orEmpty().any { (body, version) -> save?.isIn(body, version) == true }
        texts = rows.filter { it.key !in known && it.key !in over }.map { it.toLostText(signIn) }.filterNot { it.isHeard() } + since
        early.clear()
    }

    /** Those told until [time] are too old. */
    fun expire(time: Long) = change { texts = texts.filter { it.lostAt > time } }

    /** The sign-in is over. What the disk lacks of it is still due, see [former]. */
    fun end() = change {
        former = due()
        texts = emptyList()
        onDisk.clear()
        readFor = null
        pressed.clear()
        writings.clear()
        over.clear()
        early.clear()
        leaves.clear()
    }

    companion object {
        const val MAX_COUNT = 50

        /** In all: a row of this size can still be read, and the clipboard takes them together. */
        const val MAX_CHARS = 200_000
        private const val OVER_KEPT = 2_000

        fun editKey(authorId: String, clientMsgId: String) = "edit:$authorId:$clientMsgId"
    }
}

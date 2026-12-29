package app.mobile.chats

import app.mobile.auth.LastSignIn
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.SentDraft
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** The field of a channel, or with [slot] of the thread with that root. */
data class DraftKey(val channelId: String, val slot: String)

fun draftKey(channelId: String, rootId: String = "") = DraftKey(channelId.lowercase(), rootId.lowercase())

data class Draft(
    val id: String, val text: String, val picks: List<MentionPick> = emptyList(),
    /** From the disk and not changed since: it may have gone out as a reply with this [id], which another text must not have. */
    val isRestored: Boolean = false,
)

/** The ids of the drafts of one sign-in, by channel id in lower case, those in its threads too. Until [isRead] the disk may have more. */
data class DraftNames(val byChannel: Map<String, Set<String>> = emptyMap(), val isRead: Boolean = false)

/** Not confirmed when their process or their session ended, in the order sent. [signIn]: who has them now. */
class RestoredReplies(val signIn: Int, val rows: List<DraftEntity>)

/** One change of the table; [row] null: the reply [replyId] goes, or without one what the field has there. */
class DraftWrite internal constructor(
    val authorId: String, val signInId: String, val key: DraftKey, val row: DraftEntity?, internal val version: Int = 0, val replyId: String? = null,
)

/**
 * What the current sign-in has typed and not sent, and what of it the disk may have (UL-612). [MessageRepository] does the
 * writes, under its lock, and tells here what became of them, so a draft can neither return after its message was stored nor
 * after its channel was removed. In memory, on any thread.
 */
@Singleton
class DraftLedger @Inject constructor() {
    private class Slot(var draft: Draft? = null, var onDisk: String? = null) {
        /** The disk lags behind [draft]. */
        var isDirty = false

        /** Grows with each change: a write says nothing of a later one. */
        var version = 0

        /** Taken out of the field, before [claim]. */
        var taken: SentDraft? = null

        /** On their way into Room. Until they are over the field writes nothing: its row may be all there is of them. */
        val sends = mutableListOf<SentDraft>()
    }

    private var owner: LastSignIn? = null
    private val slots = mutableMapOf<DraftKey, Slot>()

    /** By the id of a reply: what the disk does not know of it yet. */
    private val replies = linkedMapOf<String, DraftWrite>()

    /** From the saved state of an older version, for as long as nobody knows whether the disk has something newer. */
    private val saved = mutableMapOf<DraftKey, Draft>()

    /** The disk was read for [owner]. */
    private var isRead = false

    /** What an ended sign-in did not write any more. */
    private var former = emptyList<DraftWrite>()

    private val namesState = MutableStateFlow(DraftNames())
    val names: StateFlow<DraftNames> = namesState.asStateFlow()

    private val restoredState = MutableStateFlow<RestoredReplies?>(null)

    /** The replies that the disk had at the read; null before it. */
    val restored: StateFlow<RestoredReplies?> = restoredState.asStateFlow()

    private val waitingState = MutableStateFlow(emptySet<DraftKey>())

    /** The fields whose draft of [adopt] waits for the read. */
    val waiting: StateFlow<Set<DraftKey>> = waitingState.asStateFlow()

    /** Null also when it was not read yet. */
    @Synchronized
    fun of(key: DraftKey): Draft? = slots[key]?.draft

    /** The field holds this now. A blank one has no draft. */
    @Synchronized
    fun type(by: LastSignIn, key: DraftKey, text: String, picks: List<MentionPick>, now: Long) {
        enter(by, now)
        saved -= key
        val slot = slots.getOrPut(key, ::Slot)
        slot.draft = if (text.isBlank()) null else Draft(slot.draft?.takeUnless { it.isRestored }?.id ?: Uuid7.generate(now).toString(), text, picks)
        slot.taken = null
        slot.isDirty = true
        slot.version += 1
        publish()
    }

    /**
     * A draft from the saved state of an older version. The system may give that again to each process until a new one is
     * saved, so whatever is known of the field since then is newer: what the disk has, what was typed, a removal.
     */
    @Synchronized
    fun adopt(by: LastSignIn, key: DraftKey, text: String, picks: List<MentionPick>, now: Long) {
        enter(by, now)
        if (text.isBlank() || key in slots) return
        saved[key] = Draft(Uuid7.generate(now).toString(), text, picks)
        if (isRead) takeSaved()
        publish()
    }

    private fun takeSaved() {
        for ((key, draft) in saved) if (key !in slots) slots[key] = Slot(draft).apply { isDirty = true }
        saved.clear()
    }

    /** The field is emptied to be sent. Unless the send says otherwise with [claim], that empties it on the disk too. */
    @Synchronized
    fun take(key: DraftKey) {
        val slot = slots[key] ?: return
        val draft = slot.draft ?: return
        val others = slot.sends.flatMapTo(mutableSetOf()) { it.ids.orEmpty() }
        // Not read yet: what the disk has was replaced by what was typed here.
        slot.taken = SentDraft(key.channelId, key.slot, draft.id, if (isRead) setOfNotNull(draft.id, slot.onDisk) - others else null)
        slot.draft = null
        slot.isDirty = true
        slot.version += 1
        publish()
    }

    /** What was taken last goes with its message: nothing is written until [settle]. */
    @Synchronized
    fun claim(key: DraftKey): SentDraft? {
        val slot = slots[key] ?: return null
        val sent = slot.taken ?: return null
        slot.taken = null
        slot.isDirty = false
        slot.sends += sent
        return sent
    }

    /**
     * What was taken last goes out as a reply with the `clientMsgId` returned. Its row stays, marked, until [replyIsOver]: a
     * process that ends in between has the text, and the server knows the reply again.
     */
    @Synchronized
    fun reply(by: LastSignIn, key: DraftKey, body: String, now: Long): String {
        enter(by, now)
        val slot = slots.getOrPut(key, ::Slot)
        val id = slot.taken?.id ?: Uuid7.generate(now).toString()
        slot.taken = null
        val author = by.userId ?: return id
        replies[id] = DraftWrite(author, by.id, key, DraftEntity(author, key.channelId, key.slot, id, by.id, body, sentAt = now), replyId = id)
        return id
    }

    /** The server has it, or the user deleted it. */
    @Synchronized
    fun replyIsOver(by: LastSignIn, key: DraftKey, id: String) {
        replies[id] = DraftWrite(by.userId ?: return, by.id, key, row = null, replyId = id)
    }

    /** The end of a send; when it was not [stored], the disk still has what it had. */
    @Synchronized
    fun settle(sent: SentDraft, stored: Boolean) {
        val slot = slots[DraftKey(sent.channelId, sent.slot)] ?: return
        if (slot.sends.remove(sent) && stored && (sent.ids == null || slot.onDisk in sent.ids)) slot.onDisk = null
    }

    val isBehind: Boolean
        @Synchronized get() = owner?.userId != null && (replies.isNotEmpty() || slots.values.any { it.isDue })

    private val Slot.isDue: Boolean
        get() = isDirty && sends.isEmpty() && (draft?.text?.length ?: 0) <= MAX_STORED

    /** What is to be written now. The replies first: each takes the place of the draft it was. */
    @Synchronized
    fun due(): List<DraftWrite> = replies.values + owner?.let { by -> slots.filterValues { it.isDue }.mapNotNull { (key, slot) -> slot.write(by, key, keptAt = null) } }.orEmpty()

    /** What the last sign-ins left to write. */
    @Synchronized
    fun former(): List<DraftWrite> = former

    @Synchronized
    fun noteWritten(write: DraftWrite) {
        if (write in former) {
            former = former - write
            return
        }
        if (write.replyId != null) {
            if (replies[write.replyId] === write) replies -= write.replyId
            return
        }
        val slot = slots[write.key]?.takeIf { owner?.id == write.signInId } ?: return
        slot.onDisk = write.row?.id
        if (slot.version == write.version) slot.isDirty = false
    }

    private fun Slot.write(by: LastSignIn, key: DraftKey, keptAt: Long?): DraftWrite? {
        val author = by.userId ?: return null
        val row = draft?.let { DraftEntity(author, key.channelId, key.slot, it.id, by.id, it.text, it.picks.takeIf { all -> all.isNotEmpty() }?.let(Json::encodeToString), keptAt) }
        return DraftWrite(author, by.id, key, row, version)
    }

    @Synchronized
    fun isRead(by: LastSignIn): Boolean = isRead && owner?.signIn == by.signIn

    /** What the disk has. A field that was typed in, or emptied, since the start keeps what it has. */
    @Synchronized
    fun noteRead(by: LastSignIn, rows: List<DraftEntity>, now: Long) {
        enter(by, now)
        val (sent, typed) = rows.filterNot { it.id in replies }.partition { it.sentAt != null }
        for (row in typed) {
            val key = DraftKey(row.channelId, row.slot)
            val slot = slots[key]
            if (slot == null) slots[key] = Slot(Draft(row.id, row.text, picksOf(row), isRestored = true), row.id) else slot.onDisk = slot.onDisk ?: row.id
        }
        isRead = true
        // It went out as that reply.
        sent.forEach { saved -= DraftKey(it.channelId, it.slot) }
        takeSaved()
        publish()
        // At last: who hears of it looks at the drafts too.
        restoredState.value = RestoredReplies(by.signIn, sent.sortedBy { it.sentAt })
    }

    /** A damaged list costs the mentions, which become plain names, and not the text. */
    private fun picksOf(row: DraftEntity): List<MentionPick> = try {
        row.picksJson?.let { Json.decodeFromString<List<MentionPick>>(it) }.orEmpty()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    /** What memory has in the channel, also of an earlier sign-in of [author] that could not write it. */
    @Synchronized
    fun idsIn(channelId: String, author: String?): Set<String> =
        namesState.value.byChannel[channelId.lowercase()].orEmpty() + saved.filterKeys { it.channelId == channelId.lowercase() }.values.map { it.id } + former.filter { it.isIn(channelId, author) }.mapNotNull { it.row?.id }

    private fun DraftWrite.isIn(channelId: String, author: String?) = authorId == author && key.channelId == channelId.lowercase()

    /**
     * The channel's drafts were deleted, or of them what [only] names, those of earlier sign-ins of [author] too. What a
     * field still shows is written again only when it changes.
     */
    @Synchronized
    fun noteRemoved(channelId: String, author: String?, only: Set<String>?) {
        former = former.filterNot { it.isIn(channelId, author) && it.row != null && (only == null || it.row.id in only) }
        replies.entries.removeAll { (id, write) -> write.key.channelId == channelId.lowercase() && (only == null || id in only) }
        saved.entries.removeAll { (key, draft) -> key.channelId == channelId.lowercase() && (only == null || draft.id in only) }
        slots.entries.removeAll { (key, slot) ->
            if (key.channelId != channelId.lowercase()) return@removeAll false
            if (only == null) return@removeAll true
            if (slot.onDisk in only) slot.onDisk = null
            if (slot.draft?.id in only) {
                slot.draft = null
                slot.isDirty = false
            }
            slot.draft == null && slot.onDisk == null && slot.sends.isEmpty()
        }
        publish()
    }

    /** The sign-in is over. What it has not written waits for the next chance, marked as kept since [now]. */
    @Synchronized
    fun end(now: Long) {
        owner?.let { by ->
            former = former + replies.values.map { DraftWrite(it.authorId, it.signInId, it.key, it.row?.copy(keptAt = now), replyId = it.replyId) }
            former = former + slots.filterValues { it.isDirty && (it.draft != null || it.sends.isEmpty()) && (it.draft?.text?.length ?: 0) <= MAX_STORED }
                .mapNotNull { (key, slot) -> slot.write(by, key, keptAt = now) }
        }
        owner = null
        slots.clear()
        replies.clear()
        saved.clear()
        waitingState.value = emptySet()
        restoredState.value = null
        isRead = false
        namesState.value = DraftNames()
    }

    private fun enter(by: LastSignIn, now: Long) {
        if (owner != null && owner?.signIn != by.signIn) end(now)
        if (owner == null || by.userId != null) owner = by
    }

    private fun publish() {
        val byChannel = slots.entries.filter { it.value.draft != null }.groupBy({ it.key.channelId }, { it.value.draft!!.id }).mapValues { it.value.toSet() }
        namesState.value = DraftNames(byChannel, isRead)
        waitingState.value = saved.keys.toSet()
    }

    internal companion object {
        /** A longer one stays in memory only: Android reads no row above 2 MB, and one paste may be of any length. */
        const val MAX_STORED = 200_000
    }
}

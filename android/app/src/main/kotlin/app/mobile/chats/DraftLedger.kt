package app.mobile.chats

import app.mobile.auth.LastSignIn
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.ReplyFailure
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

/**
 * One change of the table; [row] null: the reply [replyId] goes, or without one what the field has there. [ofField]: [row]
 * takes the place of what the field has there.
 */
class DraftWrite internal constructor(
    val authorId: String, val signInId: String, val key: DraftKey, val row: DraftEntity?, internal val version: Int = 0, val replyId: String? = null,
    val ofField: Boolean = true,
)

/**
 * What the current sign-in has typed and not sent, and what of it the disk may have (UL-612). [MessageRepository] does the
 * writes, under its lock, and tells here what became of them, so a draft can neither return after its message was stored nor
 * after its channel was removed. In memory, on any thread.
 */
@Singleton
class DraftLedger @Inject constructor() {
    /** A text that left its field to be sent. */
    private class Sending(val sent: SentDraft, val text: String) {
        /** The message is in Room. */
        var isStored = false
    }

    private class Slot(var draft: Draft? = null, var onDisk: String? = null) {
        /** The disk lags behind [draft]. */
        var isDirty = false

        /** Grows with each change: a write says nothing of a later one. */
        var version = 0

        /** Taken out of the field, before [claim]. */
        var taken: Sending? = null

        /** On their way into Room. Until they are over the field writes nothing: its row may be all there is of them. */
        val sends = mutableListOf<Sending>()

        /** Those that only memory has: the disk has an older text of them, or none. */
        val waiting get() = (sends + listOfNotNull(taken)).filterNot { it.isStored }
    }

    private var owner: LastSignIn? = null
    private val slots = mutableMapOf<DraftKey, Slot>()

    /** By the id of a reply: what the disk does not know of it yet. */
    private val replies = linkedMapOf<String, DraftWrite>()

    /** The replies that are not over, by id, as they are now. */
    private val unconfirmed = mutableMapOf<String, DraftEntity>()

    /** Those of them that the disk has. */
    private val stored = mutableSetOf<String>()

    /** `sentAt` of the last one. It only grows, also when the clock is set back: the order hangs on it. */
    private var lastSentAt = 0L

    /** The disk was read for [owner]. */
    private var isRead = false

    private val formerState = MutableStateFlow(emptyList<DraftWrite>())

    /** What ended sign-ins could not write any more. It is still due, whoever is signed in; what a sign-out covers is dropped by then. */
    val former: StateFlow<List<DraftWrite>> = formerState.asStateFlow()

    private val namesState = MutableStateFlow(DraftNames())
    val names: StateFlow<DraftNames> = namesState.asStateFlow()

    private val restoredState = MutableStateFlow<RestoredReplies?>(null)

    /** The replies that the disk had at the read; null before it. */
    val restored: StateFlow<RestoredReplies?> = restoredState.asStateFlow()

    /** Null also when it was not read yet. */
    @Synchronized
    fun of(key: DraftKey): Draft? = slots[key]?.draft

    /** The field holds this now. A blank one has no draft. */
    @Synchronized
    fun type(by: LastSignIn, key: DraftKey, text: String, picks: List<MentionPick>, now: Long) {
        enter(by, now)
        val slot = slots.getOrPut(key, ::Slot)
        slot.draft = if (text.isBlank()) null else Draft(slot.draft?.takeUnless { it.isRestored }?.id ?: Uuid7.generate(now).toString(), text, picks)
        slot.taken = null
        slot.isDirty = true
        slot.version += 1
        publish()
    }

    /** The field is emptied to be sent. Unless the send says otherwise with [claim], that empties it on the disk too. */
    @Synchronized
    fun take(key: DraftKey) {
        val slot = slots[key] ?: return
        val draft = slot.draft ?: return
        val others = slot.sends.flatMapTo(mutableSetOf()) { it.sent.ids.orEmpty() }
        // Not read yet: what the disk has was replaced by what was typed here.
        slot.taken = Sending(SentDraft(key.channelId, key.slot, draft.id, if (isRead) setOfNotNull(draft.id, slot.onDisk) - others else null), draft.text)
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
        return sent.sent
    }

    /**
     * What was taken last goes out as a reply with the `clientMsgId` returned. Its row stays, marked, until [replyIsOver]: a
     * process that ends in between has the text, and the server knows the reply again. With [asNew], its key, it comes from
     * elsewhere, and the field keeps what it has.
     */
    @Synchronized
    fun reply(by: LastSignIn, key: DraftKey, body: String, now: Long, asNew: String? = null): String {
        enter(by, now)
        val id = asNew ?: slots.getOrPut(key, ::Slot).let { slot -> (slot.taken?.sent?.id ?: Uuid7.generate(now).toString()).also { slot.taken = null } }
        val author = by.userId ?: return id
        lastSentAt = maxOf(now, lastSentAt + 1)
        val row = DraftEntity(author, key.channelId, key.slot, id, by.id, body, sentAt = lastSentAt)
        unconfirmed[id] = row
        replies[id] = DraftWrite(author, by.id, key, row, replyId = id, ofField = asNew == null)
        return id
    }

    /** What became of the reply [id]; null: it is on its way again. False when that is known. */
    @Synchronized
    fun noteFailure(id: String, failure: ReplyFailure?): Boolean {
        rewrite(unconfirmed[id]?.takeIf { it.failure != failure }?.copy(failure = failure) ?: return false)
        return true
    }

    /** The field may have a later text by now: only the first write takes its place, see also [noteWritten]. */
    private fun rewrite(row: DraftEntity) {
        unconfirmed[row.id] = row
        replies[row.id] = DraftWrite(row.authorId, row.signInId, DraftKey(row.channelId, row.slot), row, replyId = row.id, ofField = replies[row.id]?.ofField == true)
    }

    /** The next process has the reply [id] from the disk. */
    @Synchronized
    fun isStored(id: String): Boolean = id in stored

    /** The server has it, or the user deleted it. */
    @Synchronized
    fun replyIsOver(by: LastSignIn, key: DraftKey, id: String) {
        unconfirmed -= id
        stored -= id
        replies[id] = DraftWrite(by.userId ?: return, by.id, key, row = null, replyId = id)
    }

    /** In the step that puts the message of [sent] into Room: from here on that is the text. */
    @Synchronized
    fun noteSent(sent: SentDraft) {
        slots[DraftKey(sent.channelId, sent.slot)]?.sends?.forEach { if (it.sent === sent) it.isStored = true }
    }

    /** The end of a send; when it was not [stored], the disk still has what it had. */
    @Synchronized
    fun settle(sent: SentDraft, stored: Boolean) {
        val slot = slots[DraftKey(sent.channelId, sent.slot)] ?: return
        if (slot.sends.removeAll { it.sent === sent } && stored && (sent.ids == null || slot.onDisk in sent.ids)) slot.onDisk = null
    }

    val isBehind: Boolean
        @Synchronized get() = former.value.isNotEmpty() || owner?.userId != null && (replies.isNotEmpty() || slots.values.any { it.isDue })

    private val Slot.isDue: Boolean
        get() = isDirty && sends.isEmpty() && (draft?.text?.length ?: 0) <= MAX_STORED

    /** What is to be written now. The replies first: each takes the place of the draft it was. */
    @Synchronized
    fun due(): List<DraftWrite> = replies.values + owner?.let { by -> slots.filterValues { it.isDue }.mapNotNull { (key, slot) -> slot.write(by, key, keptAt = null) } }.orEmpty()

    @Synchronized
    fun noteWritten(write: DraftWrite) {
        if (write in former.value) {
            formerState.value -= write
            return
        }
        if (write.replyId != null) {
            if (write.replyId in unconfirmed) stored += write.replyId
            val next = replies[write.replyId]
            // It has taken the field's place: one that was asked for meanwhile must not do so again.
            if (next === write) replies -= write.replyId else if (next != null) replies[write.replyId] = DraftWrite(next.authorId, next.signInId, next.key, next.row, replyId = next.replyId, ofField = false)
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
        // Those sent since the start come after all that the disk had, also when the clock was set back in between.
        var last = sent.filter { it.id !in unconfirmed }.maxOfOrNull { it.sentAt ?: 0 } ?: 0
        for (row in unconfirmed.values.sortedBy { it.sentAt }) {
            last = maxOf(row.sentAt ?: 0, last + 1)
            if (row.sentAt != last) rewrite(row.copy(sentAt = last))
        }
        lastSentAt = maxOf(lastSentAt, last)
        sent.forEach { unconfirmed.putIfAbsent(it.id, it) }
        stored += sent.map { it.id }
        isRead = true
        publish()
        // At last: who hears of it looks at the drafts too.
        restoredState.value = RestoredReplies(by.signIn, sent.map { unconfirmed.getValue(it.id) }.sortedBy { it.sentAt })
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
        namesState.value.byChannel[channelId.lowercase()].orEmpty() + slots.filterKeys { it.channelId == channelId.lowercase() }.values.flatMap { slot -> slot.waiting.map { it.sent.id } } + former.value.filter { it.isIn(channelId, author) }.mapNotNull { it.row?.id }

    /**
     * What [author] has typed in the channel and its threads, or sent there as replies that are not confirmed: [stored], which the
     * disk has, with what it does not know yet.
     */
    @Synchronized
    fun textsIn(channelId: String, author: String?, stored: List<DraftEntity>): List<DraftEntity> {
        val id = channelId.lowercase()
        val rows = stored.associateByTo(linkedMapOf()) { it.id }
        fun empty(slot: String) = rows.values.removeAll { it.slot == slot && it.sentAt == null }
        for (write in former.value.filter { it.isIn(channelId, author) } + replies.values.filter { it.key.channelId == id }) {
            if (write.replyId == null || write.row != null && write.ofField) empty(write.key.slot)
            if (write.row != null) rows[write.row.id] = write.row else if (write.replyId != null) rows -= write.replyId
        }
        for ((key, slot) in slots) {
            if (key.channelId != id) continue
            empty(key.slot)
            val texts = slot.waiting.map { it.sent.id to it.text } + listOfNotNull(slot.draft?.let { it.id to it.text })
            texts.associateTo(rows) { (name, text) -> name to DraftEntity(owner?.userId.orEmpty(), id, key.slot, name, owner?.id.orEmpty(), text) }
        }
        return rows.values.toList()
    }

    private fun DraftWrite.isIn(channelId: String, author: String?) = authorId == author && key.channelId == channelId.lowercase()

    /**
     * The channel's drafts were deleted, or of them what [only] names, those of earlier sign-ins of [author] too. What a
     * field still shows is written again only when it changes.
     */
    @Synchronized
    fun noteRemoved(channelId: String, author: String?, only: Set<String>?) {
        formerState.value = former.value.filterNot { it.isIn(channelId, author) && it.row != null && (only == null || it.row.id in only) }
        replies.entries.removeAll { (id, write) -> write.key.channelId == channelId.lowercase() && (only == null || id in only) }
        unconfirmed.values.removeAll { it.channelId == channelId.lowercase() && (only == null || it.id in only) }
        stored.retainAll(unconfirmed.keys)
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
            val sent = replies.values.map { DraftWrite(it.authorId, it.signInId, it.key, it.row?.copy(keptAt = now), replyId = it.replyId, ofField = it.ofField) }
            formerState.value += sent + slots.filterValues { it.isDirty && (it.draft != null || it.sends.isEmpty()) && (it.draft?.text?.length ?: 0) <= MAX_STORED }
                .mapNotNull { (key, slot) -> slot.write(by, key, keptAt = now) }
        }
        owner = null
        slots.clear()
        replies.clear()
        unconfirmed.clear()
        stored.clear()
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
    }

    internal companion object {
        /** A longer one stays in memory only: Android reads no row above 2 MB, and one paste may be of any length. */
        const val MAX_STORED = 200_000
    }
}

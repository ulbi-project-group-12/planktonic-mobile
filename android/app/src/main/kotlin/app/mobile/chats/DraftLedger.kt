package app.mobile.chats

import app.mobile.auth.LastSignIn
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.SentDraft
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** The field of a channel, or with [slot] of the thread with that root. */
data class DraftKey(val channelId: String, val slot: String)

fun draftKey(channelId: String, rootId: String = "") = DraftKey(channelId.lowercase(), rootId.lowercase())

data class Draft(val id: String, val text: String, val picks: List<MentionPick> = emptyList())

/** The ids of the drafts of one sign-in, by channel id in lower case, those in its threads too. */
data class DraftNames(val byChannel: Map<String, Set<String>> = emptyMap(), val readFailed: Boolean = false)

/** One change of the table; [row] null: what the field has there goes. */
class DraftWrite internal constructor(val authorId: String, val signInId: String, val key: DraftKey, val row: DraftEntity?, internal val version: Int)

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

    /** The disk was read for [owner]. */
    private var isRead = false

    /** What an ended sign-in did not write any more. */
    private var former = emptyList<DraftWrite>()

    private val namesState = MutableStateFlow(DraftNames())
    val names: StateFlow<DraftNames> = namesState.asStateFlow()

    /** Null also when it was not read yet. */
    @Synchronized
    fun of(key: DraftKey): Draft? = slots[key]?.draft

    /** The field holds this now. A blank one has no draft. */
    @Synchronized
    fun type(by: LastSignIn, key: DraftKey, text: String, picks: List<MentionPick>, now: Long) {
        enter(by, now)
        val slot = slots.getOrPut(key, ::Slot)
        slot.draft = if (text.isBlank()) null else Draft(slot.draft?.id ?: UUID.randomUUID().toString(), text, picks)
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
        val others = slot.sends.flatMapTo(mutableSetOf()) { it.ids.orEmpty() }
        // Not read yet: what the disk has was replaced by what was typed here.
        slot.taken = SentDraft(key.channelId, key.slot, if (isRead) setOfNotNull(draft.id, slot.onDisk) - others else null)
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

    /** The end of a send; when it was not [stored], the disk still has what it had. */
    @Synchronized
    fun settle(sent: SentDraft, stored: Boolean) {
        val slot = slots[DraftKey(sent.channelId, sent.slot)] ?: return
        if (slot.sends.remove(sent) && stored && (sent.ids == null || slot.onDisk in sent.ids)) slot.onDisk = null
    }

    val isBehind: Boolean
        @Synchronized get() = owner?.userId != null && slots.values.any { it.isDue }

    private val Slot.isDue: Boolean
        get() = isDirty && sends.isEmpty() && (draft?.text?.length ?: 0) <= MAX_STORED

    /** What is to be written now. */
    @Synchronized
    fun due(): List<DraftWrite> = owner?.let { by -> slots.filterValues { it.isDue }.mapNotNull { (key, slot) -> slot.write(by, key, keptAt = null) } }.orEmpty()

    /** What the last sign-ins left to write. */
    @Synchronized
    fun former(): List<DraftWrite> = former

    @Synchronized
    fun noteWritten(write: DraftWrite) {
        if (write in former) {
            former = former - write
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
        for (row in rows) {
            val key = DraftKey(row.channelId, row.slot)
            val slot = slots[key]
            if (slot == null) slots[key] = Slot(Draft(row.id, row.text, picksOf(row)), row.id) else slot.onDisk = slot.onDisk ?: row.id
        }
        isRead = true
        namesState.value = DraftNames()
        publish()
    }

    @Synchronized
    fun noteReadFailed() {
        namesState.value = namesState.value.copy(readFailed = !isRead)
    }

    /** A damaged list costs the mentions, which become plain names, and not the text. */
    private fun picksOf(row: DraftEntity): List<MentionPick> = try {
        row.picksJson?.let { Json.decodeFromString<List<MentionPick>>(it) }.orEmpty()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    /** The channel's drafts were deleted, or of them what [only] names. What a field still shows is written again only when it changes. */
    @Synchronized
    fun noteRemoved(channelId: String, only: Set<String>?) {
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
            former = former + slots.filterValues { it.isDirty && (it.draft != null || it.sends.isEmpty()) && (it.draft?.text?.length ?: 0) <= MAX_STORED }
                .mapNotNull { (key, slot) -> slot.write(by, key, keptAt = now) }
        }
        owner = null
        slots.clear()
        isRead = false
        namesState.value = DraftNames()
    }

    private fun enter(by: LastSignIn, now: Long) {
        if (owner != null && owner?.signIn != by.signIn) end(now)
        if (owner == null || by.userId != null) owner = by
    }

    private fun publish() {
        val byChannel = slots.entries.filter { it.value.draft != null }.groupBy({ it.key.channelId }, { it.value.draft!!.id }).mapValues { it.value.toSet() }
        namesState.value = namesState.value.copy(byChannel = byChannel)
    }

    internal companion object {
        /** A longer one stays in memory only: Android reads no row above 2 MB, and one paste may be of any length. */
        const val MAX_STORED = 200_000
    }
}

package app.mobile.ui.feed

import app.mobile.auth.LastSignIn
import app.mobile.auth.SignIns
import app.mobile.chats.DraftKey
import app.mobile.chats.MessageRepository
import app.mobile.chats.RestoredReplies
import app.mobile.chats.draftKey
import app.mobile.data.Clock
import app.mobile.data.local.SentDraft
import app.mobile.data.local.ReplyFailure
import app.mobile.di.ApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The fields of all channels and threads, and their copies on the disk (UL-612): each has one [ComposerState] for the whole
 * process, so a refused send finds it whether or not its screen is open. A change is written within [WRITE_PAUSE_MS], and at
 * once when a feed or the app goes; a refused write is repeated after 2 s, doubled up to a minute, and goes on after
 * a session that the server ended. `DraftLedger` knows what is where. On the main thread only.
 */
@Singleton
class Drafts @Inject constructor(
    private val messages: MessageRepository,
    private val signIns: SignIns,
    private val clock: Clock,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val ledger = messages.drafts
    private val fields = mutableMapOf<DraftKey, ComposerState>()

    /** Whose texts are in [fields]. */
    private var signIn: Int? = signIns.current
    private var writer: Job? = null

    /** The disk has more than before, see [isStored]. */
    internal var onStored: () -> Unit = {}

    init {
        scope.launch(Dispatchers.Main.immediate) {
            combine(signIns.changes, signIns.user) { signIn, user -> signIn to user }.distinctUntilChanged().collectLatest { (signIn, user) ->
                follow()
                if (signIn != null && user != null) read()
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            // Deleted with the chat, as the question before leaving says (UL-939).
            messages.left.collect { left -> left.forEach { field(it).set(ComposerText()) } }
        }
        scope.launch(Dispatchers.Main.immediate) { ledger.former.collect { write() } }
        // A text that the user is done with is off the disk before the next start.
        scope.launch(Dispatchers.Main.immediate) { messages.lostTexts.changes.collect { writeNow() } }
    }

    private val author: LastSignIn? get() = signIns.last?.takeIf { it.signIn == signIns.current }

    /** Typed by the user who left: not for the next one, and no change of the draft. */
    private fun follow() {
        if (signIn == signIns.current) return
        signIn = signIns.current
        fields.values.forEach { it.show(ComposerText()) }
    }

    fun field(channelId: String, rootId: String = ""): ComposerState {
        follow()
        val key = draftKey(channelId, rootId)
        return fields.getOrPut(key) {
            ComposerState(
                stored(key) ?: ComposerText(),
                onChange = { text ->
                    author?.let { ledger.type(it, key, text.text, text.picks, clock.now()) }
                    write()
                },
                onTake = { ledger.take(key) },
            )
        }
    }

    private fun stored(key: DraftKey): ComposerText? = ledger.of(key)?.let { ComposerText(it.text, it.picks) }

    /** The name of the draft, see `DraftEntity.id`; null when the field is blank or its draft went with the channel. */
    fun idOf(channelId: String, rootId: String): String? = ledger.of(draftKey(channelId, rootId))?.id

    private suspend fun read() {
        var pause = FIRST_RETRY_MS
        while (true) {
            try {
                messages.readDrafts()
                break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Until it is read the ledger says so.
            }
            delay(pause)
            pause = longer(pause)
        }
        showStored()
    }

    /** What was typed meanwhile wins. */
    private fun showStored() {
        fields.forEach { (key, field) -> if (field.draft.text.isEmpty()) stored(key)?.let(field::show) }
        flush()
    }

    val restoredReplies: StateFlow<RestoredReplies?> get() = ledger.restored

    /** What was just taken from the field of a thread goes out as [body], with the `clientMsgId` returned; see `DraftLedger.reply`. At once: it may wait behind another. */
    fun reply(by: LastSignIn, channelId: String, rootId: String, body: String): String =
        ledger.reply(by, draftKey(channelId, rootId), body, clock.now()).also { flush() }

    /** The same for a text that was not in the field: an edit that goes out as a new reply with the key [id]. */
    fun replyAsNew(by: LastSignIn, channelId: String, rootId: String, body: String, id: String): String =
        ledger.reply(by, draftKey(channelId, rootId), body, clock.now(), asNew = id).also { flush() }

    /** The next process has the reply [id] from the disk. */
    fun isStored(id: String): Boolean = ledger.isStored(id)

    /** What became of the replies, by id; null: on its way. At once, as the next process sends what is on its way. */
    fun noteReplies(failures: Map<String, ReplyFailure?>) {
        if (failures.count { (id, failure) -> ledger.noteFailure(id, failure) } > 0) flush()
    }

    /** The server has the reply [id], or the user deleted it. */
    fun replyIsOver(channelId: String, rootId: String, id: String) {
        ledger.replyIsOver(author ?: return, draftKey(channelId, rootId), id)
        flush()
    }

    /** The draft that was just taken from the field of [channelId]: it goes with its message, until [settle]. */
    fun claim(channelId: String): SentDraft? = ledger.claim(draftKey(channelId))

    fun settle(sent: SentDraft, stored: Boolean) {
        ledger.settle(sent, stored)
        write()
    }

    /**
     * The user is out of the channel: the fields of its threads that have no composer ([others]: those that have one) are emptied,
     * or of them those that [only] names and those whose draft is gone already.
     */
    fun removeThreads(channelId: String, only: Set<String>?, others: Set<String>) {
        for ((key, field) in fields) {
            if (key.channelId != channelId.lowercase() || key.slot.isEmpty() || key.slot in others) continue
            val name = ledger.of(key)?.id
            if (only == null || name == null || name in only) field.set(ComposerText())
        }
    }

    /** What the field has was sent before the process ended. The field may not show it yet. */
    fun forget(key: DraftKey) {
        ledger.type(author ?: return, key, "", emptyList(), clock.now())
        fields[key]?.show(ComposerText())
        write()
    }

    /** What is not written yet, now. */
    fun flush() {
        scope.launch(Dispatchers.Main.immediate) { writeNow() }
    }

    suspend fun writeNow() {
        if (isBehind && !store()) write()
    }

    /** The texts that went with a channel are stored here too (UL-1103). */
    private val isBehind: Boolean get() = ledger.isBehind || messages.lostTexts.isBehind

    private fun write() {
        if (writer?.isActive == true || !isBehind) return
        writer = scope.launch(Dispatchers.Main.immediate) {
            var pause = WRITE_PAUSE_MS
            while (isBehind) {
                delay(pause)
                pause = if (store()) WRITE_PAUSE_MS else longer(pause)
            }
        }
    }

    private suspend fun store(): Boolean = try {
        messages.storeDrafts()
        onStored()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun longer(pause: Long) = (pause * 2).coerceAtMost(LONGEST_RETRY_MS)

    internal companion object {
        const val WRITE_PAUSE_MS = 1_000L
        const val FIRST_RETRY_MS = 2_000L
        const val LONGEST_RETRY_MS = 60_000L
    }
}

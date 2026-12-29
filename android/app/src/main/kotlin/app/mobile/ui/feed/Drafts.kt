package app.mobile.ui.feed

import app.mobile.auth.LastSignIn
import app.mobile.auth.SignIns
import app.mobile.chats.DraftKey
import app.mobile.chats.MentionPick
import app.mobile.chats.MessageRepository
import app.mobile.chats.RestoredReplies
import app.mobile.chats.draftKey
import app.mobile.data.Clock
import app.mobile.data.local.SentDraft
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
import kotlinx.serialization.Serializable
import javax.inject.Inject
import javax.inject.Singleton

/** A draft in the saved state of a version from before the table, with its caret; [SavedDrafts]: those of the channels. */
@Serializable
internal data class SavedText(val text: String, val picks: List<MentionPick>, val start: Int, val end: Int)

@Serializable
internal data class SavedDrafts(val signIn: String, val drafts: Map<String, SavedText>)

/**
 * The fields of all channels and threads, and their copies on the disk (UL-612): each has one [ComposerState] for the whole
 * process, so a refused send finds it whether or not its screen is open. A change is written within [WRITE_PAUSE_MS], and at
 * once when a feed or the app goes; a refused write is repeated after 2 s, doubled up to a minute, as long as the sign-in
 * lasts. `DraftLedger` knows what is where. On the main thread only.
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
        write()
    }

    val restoredReplies: StateFlow<RestoredReplies?> get() = ledger.restored

    /** What was just taken from the field of a thread goes out as [body], with the `clientMsgId` returned; see `DraftLedger.reply`. */
    fun reply(by: LastSignIn, channelId: String, rootId: String, body: String): String =
        ledger.reply(by, draftKey(channelId, rootId), body, clock.now()).also { write() }

    /** The server has the reply [id], or the user deleted it. */
    fun replyIsOver(channelId: String, rootId: String, id: String) {
        ledger.replyIsOver(author ?: return, draftKey(channelId, rootId), id)
        write()
    }

    /** The draft that was just taken from the field of [channelId]: it goes with its message, until [settle]. */
    fun claim(channelId: String): SentDraft? = ledger.claim(draftKey(channelId))

    fun settle(sent: SentDraft, stored: Boolean) {
        ledger.settle(sent, stored)
        write()
    }

    /**
     * A draft from the saved state, where an older version of the app had it: the update to this one may come in between. It
     * shows once the disk is read, if that has nothing newer. As long as it is [waiting] it has to stay in the saved state.
     */
    internal fun adopt(saved: SavedText, channelId: String, rootId: String = "") {
        ledger.adopt(author ?: return, draftKey(channelId, rootId), saved.text, saved.picks, clock.now())
        showStored()
    }

    val waiting: StateFlow<Set<DraftKey>> get() = ledger.waiting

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
        if (ledger.isBehind && !store()) write()
    }

    private fun write() {
        if (writer?.isActive == true || !ledger.isBehind) return
        writer = scope.launch(Dispatchers.Main.immediate) {
            var pause = WRITE_PAUSE_MS
            while (ledger.isBehind) {
                delay(pause)
                pause = if (store()) WRITE_PAUSE_MS else longer(pause)
            }
        }
    }

    private suspend fun store(): Boolean = try {
        messages.storeDrafts()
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

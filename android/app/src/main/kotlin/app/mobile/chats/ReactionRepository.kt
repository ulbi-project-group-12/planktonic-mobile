package app.mobile.chats

import app.mobile.api.apis.ReactionsApi
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.data.local.Reaction
import app.mobile.di.ApplicationScope
import app.mobile.files.UploadApiException
import app.mobile.realtime.RealtimeSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import retrofit2.HttpException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Why a tap was not saved, for whoever has [channelId] open. */
data class ReactionNotice(val channelId: String, val kind: Kind) {
    enum class Kind {
        FAILED,

        /** Nobody can react there: archived meanwhile, or the other person of a direct message left. */
        FORBIDDEN,
        MESSAGE_GONE,
    }
}

/**
 * The reader's reactions (UL-602): each shows at once ([ReactionLedger]) and goes out in the order tapped, one request
 * per channel at a time, also when the feed is left meanwhile. Where an answer leaves open what is stored, the message
 * is read again.
 */
@Singleton
class ReactionRepository @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val reactionsApi: SessionApi<ReactionsApi>,
    private val signIns: SignIns,
    @ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    private val ledger = messages.reactions

    private val noticesFlow = MutableSharedFlow<ReactionNotice>(extraBufferCapacity = 16)
    val notices: SharedFlow<ReactionNotice> = noticesFlow

    /** Guards the two maps: the one job of a channel that sends, and the one that reads again. */
    private val jobs = Any()
    private val senders = mutableMapOf<String, Job>()
    private val readers = mutableMapOf<String, Job>()

    /** Puts [emoji] on a message, or takes it back if the reader has it; [shown] are its chips on screen, null if not known. */
    fun toggle(channelId: String, messageId: String, seq: Long, shown: List<Reaction>?, emoji: String) {
        ledger.tap(channelId, messageId, seq, shown, emoji, signIns.current ?: return)
        runWhile(senders, channelId, next = { ledger.next(channelId) }) { perform(it) }
    }

    /** One job per channel in [running]: [work] on each [next], and what is added at the very end starts another. */
    private fun <T : Any> runWhile(running: MutableMap<String, Job>, channelId: String, next: () -> T?, work: suspend (T) -> Unit) {
        synchronized(jobs) {
            if (channelId in running) return
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext[Job]
                try {
                    while (true) {
                        work(synchronized(jobs) { next().also { if (it == null) running.remove(channelId, self) } } ?: return@launch)
                    }
                } finally {
                    synchronized(jobs) { running.remove(channelId, self) }
                }
            }
            running[channelId] = job
            job.start()
        }
    }

    private suspend fun perform(toggle: ReactionToggle) {
        val channelId = toggle.channelId
        if (!takesReactions(channelId)) {
            // Not when it was lost meanwhile, and the taps with it.
            if (ledger.drop(toggle)) noticesFlow.emit(ReactionNotice(channelId, ReactionNotice.Kind.FORBIDDEN))
            ledger.dropAll(channelId)
            readDoubts(channelId)
            return
        }
        val accesses = conversations.accesses(channelId)
        val sentAt = ledger.sending(toggle) ?: return
        val notice = try {
            // Null: the sign-in of the tap is over, and there is nobody to tell.
            val answer = signIns.boundOr(null, toggle.signIn) { reactionsApi { send(toggle) } }
            if (answer == null) ledger.drop(toggle) else ledger.land(toggle, answer)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail(toggle, sentAt, error, isOld = accesses != conversations.accesses(channelId))
        }
        notice?.let { noticesFlow.emit(ReactionNotice(channelId, it)) }
        messages.saveReactions()
        readDoubts(channelId)
    }

    /** After every end of a tap: a doubt waits while a tap of its message does. */
    private fun readDoubts(channelId: String) = runWhile(readers, channelId, next = { ledger.nextDoubt(channelId) }) { readAgain(channelId, it) }

    /** Asked before each one: the channel may have been archived while it waited. When Room fails the server decides. */
    private suspend fun takesReactions(channelId: String): Boolean = try {
        conversations.observeListed(channelId).first()?.takesReactions == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        true
    }

    private suspend fun ReactionsApi.send(toggle: ReactionToggle): List<Reaction> {
        val channelId = UUID.fromString(toggle.channelId)
        val messageId = UUID.fromString(toggle.messageId)
        val answer = if (toggle.on) reactionsAdd(channelId, messageId, toggle.emoji) else reactionsRemove(channelId, messageId, toggle.emoji)
        return answer.reactions.filter { it.count > 0 }.map { Reaction(it.emoji, it.count, it.mine) }
    }

    /** What to tell, or null. [isOld]: the server let the reader into the channel since the request went out. */
    private suspend fun fail(toggle: ReactionToggle, sentAt: Long, error: Exception, isOld: Boolean): ReactionNotice.Kind? {
        val refusal = (error as? HttpException)?.let(UploadApiException::of)
        val status = refusal?.status
        val code = refusal?.code.orEmpty()
        return when {
            status == 404 && code == "message.not_found" -> {
                val isNews = !toggle.deleted
                ReactionNotice.Kind.MESSAGE_GONE.takeIf { ledger.fail(toggle, unclear = true) && isNews }
            }
            status == 403 && code.startsWith("message.") -> {
                val isWaitedFor = ledger.fail(toggle, unclear = false)
                ledger.dropAll(toggle.channelId)
                ReactionNotice.Kind.FORBIDDEN.takeIf { isWaitedFor }
            }
            refusal?.isChannelRefusal == true -> {
                // Refused already by a page: the taps went with it.
                if (ledger.next(toggle.channelId) !== toggle) return null
                val isDecided = !isOld && messages.noteRefused(toggle.channelId, sentAt)
                if (isDecided) askAccess(toggle.channelId) else ledger.fail(toggle, unclear = true)
                ReactionNotice.Kind.FAILED
            }
            else -> {
                // No answer, one that cannot be read, or an error of the server: it may be stored all the same.
                val isUnclear = status == null || status >= 500 || status == 408
                ReactionNotice.Kind.FAILED.takeIf { ledger.fail(toggle, isUnclear) }
            }
        }
    }

    /** What the server says of a read decides, and whoever watches a refused channel hears of it. */
    private suspend fun askAccess(channelId: String) {
        try {
            messages.refreshLatest(channelId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    /** Until any page has told; when none comes, the rows on screen are left to the feed's own check. */
    private suspend fun readAgain(channelId: String, doubt: ReactionDoubt) {
        var pause = RealtimeSync.FIRST_SETTLE_PAUSE_MS
        repeat(READ_TRIES) {
            if (ledger.nextDoubt(channelId) != doubt) return
            try {
                return messages.readAgain(channelId, doubt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                delay(pause)
                pause *= 2
            }
        }
        ledger.forgetDoubt(doubt.messageId)
        messages.doubt(channelId)
    }

    /** What waits is never sent. The ledger itself goes with the messages, in [MessageRepository.onSignOut]. */
    override suspend fun onSignOut() {
        val running = synchronized(jobs) { (senders.values + readers.values).also { senders.clear(); readers.clear() } }
        running.forEach { it.cancel() }
    }

    internal companion object {
        /** About a minute with the pauses between. */
        const val READ_TRIES = 5
    }
}
